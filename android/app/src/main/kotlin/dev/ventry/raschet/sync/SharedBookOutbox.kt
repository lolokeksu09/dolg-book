package dev.ventry.raschet.sync

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/**
 * Isolated, device-local durable sync state. Never mutates LedgerStore.
 * One immutable encrypted snapshot per identity until a matching receipt is
 * durably recorded. Caller must establish trusted initial state and serialize
 * this with ledger snapshots before enabling actual synchronization.
 */
internal class SharedBookOutbox(context: Context, name: String = "shared-book-outbox-v1.db") :
    SQLiteOpenHelper(context.applicationContext, File(context.noBackupFilesDir, name).absolutePath, null, 1) {

    data class Identity(val book: UUID, val device: UUID) {
        init { require(book != UUID(0, 0) && device != UUID(0, 0)) }
        internal val id: String get() = "$book/$device"
    }
    data class State(val epoch: Long, val revision: Long)
    data class Pending(val binding: SharedBookCipher.Binding, val envelope: ByteArray,
        val digest: ByteArray, val conflict: Boolean) {
        override fun toString() = "PendingSharedBookSnapshot(redacted)"
    }
    data class Receipt(val operation: UUID, val epoch: Long, val revision: Long, val digest: ByteArray)

    companion object {
        private const val CHUNK = 128 * 1024
        private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE state(id TEXT PRIMARY KEY NOT NULL, epoch INTEGER NOT NULL CHECK(epoch>0), revision INTEGER NOT NULL CHECK(revision>=0))")
        db.execSQL("CREATE TABLE pending(id TEXT PRIMARY KEY NOT NULL REFERENCES state(id), operation TEXT NOT NULL, epoch INTEGER NOT NULL, base INTEGER NOT NULL, size INTEGER NOT NULL CHECK(size BETWEEN 81 AND 16777216), digest BLOB NOT NULL CHECK(length(digest)=32), conflict INTEGER NOT NULL DEFAULT 0 CHECK(conflict IN (0,1)))")
        db.execSQL("CREATE TABLE chunks(id TEXT NOT NULL REFERENCES pending(id) ON DELETE CASCADE, part INTEGER NOT NULL, bytes BLOB NOT NULL CHECK(length(bytes) BETWEEN 1 AND 131072), PRIMARY KEY(id,part))")
        db.execSQL("CREATE TABLE receipts(id TEXT PRIMARY KEY NOT NULL REFERENCES state(id), operation TEXT NOT NULL, epoch INTEGER NOT NULL, revision INTEGER NOT NULL, digest BLOB NOT NULL CHECK(length(digest)=32))")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("Unsupported shared-book outbox migration.")
    }

    private fun <T> tx(block: (SQLiteDatabase) -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val result = block(db)
            db.setTransactionSuccessful()
            return result
        } finally { db.endTransaction() }
    }

    private fun state(db: SQLiteDatabase, id: Identity): State? =
        db.rawQuery("SELECT epoch,revision FROM state WHERE id=?", arrayOf(id.id)).use {
            if (it.moveToFirst()) State(it.getLong(0), it.getLong(1)) else null
        }

    /** Enrollment only. A later caller cannot silently reset acknowledged progress. */
    fun initialize(id: Identity, epoch: Long, revision: Long) = tx { db ->
        require(epoch > 0 && revision in 0 until Long.MAX_VALUE)
        val existing = state(db,id)
        if (existing == null) {
            db.insertOrThrow("state",null,ContentValues().apply {
                put("id",id.id); put("epoch",epoch); put("revision",revision)
            })
        } else check(existing == State(epoch,revision)) { "Sync state already initialized." }
        Unit
    }

    fun state(id: Identity): State? = tx { state(it,id) }

    private fun pending(db: SQLiteDatabase,id: Identity): Pending? {
        return db.rawQuery("SELECT operation,epoch,base,size,digest,conflict FROM pending WHERE id=?",arrayOf(id.id)).use { c ->
            if (!c.moveToFirst()) return@use null
            val binding = SharedBookCipher.Binding(id.book,c.getLong(1),UUID.fromString(c.getString(0)),c.getLong(2))
            val size = c.getInt(3)
            check(size in SharedBookCipher.OVERHEAD+1..SharedBookCipher.MAX)
            val expected = c.getBlob(4)
            val bytes = ByteArray(size)
            var offset = 0
            var part = 0
            db.rawQuery("SELECT part,bytes FROM chunks WHERE id=? ORDER BY part",arrayOf(id.id)).use { chunks ->
                while (chunks.moveToNext()) {
                    check(chunks.getInt(0)==part++)
                    val chunk=chunks.getBlob(1)
                    check(chunk.size==minOf(CHUNK,size-offset) && chunk.isNotEmpty())
                    chunk.copyInto(bytes,offset)
                    offset+=chunk.size
                }
            }
            check(offset==size && MessageDigest.isEqual(expected,hash(bytes))) { "Outbox integrity failure." }
            check(SharedBookCipher.inspect(bytes)==binding) { "Outbox binding mismatch." }
            Pending(binding,bytes,expected,c.getInt(5)!=0)
        }
    }

    fun pending(id: Identity): Pending? = tx { pending(it,id) }

    /** Encrypt before entering this method. Retrying the same operation must use identical bytes. */
    fun enqueue(id: Identity, envelope: ByteArray): Pending = tx { db ->
        require(envelope.size in SharedBookCipher.OVERHEAD+1..SharedBookCipher.MAX)
        val bytes=envelope.copyOf()
        val binding=SharedBookCipher.inspect(bytes)
        require(binding.book==id.book)
        val digest=hash(bytes)
        val old=pending(db,id)
        if (old!=null) {
            check(old.binding==binding && MessageDigest.isEqual(old.digest,digest)) { "Unacknowledged snapshot exists." }
            return@tx old
        }
        val current=checkNotNull(state(db,id)) { "Uninitialized sync state." }
        check(current==State(binding.epoch,binding.baseRevision)) { "Snapshot is not based on acknowledged revision." }
        db.insertOrThrow("pending",null,ContentValues().apply {
            put("id",id.id); put("operation",binding.operation.toString()); put("epoch",binding.epoch)
            put("base",binding.baseRevision); put("size",bytes.size); put("digest",digest)
        })
        var offset=0
        var part=0
        while(offset<bytes.size) {
            val end=minOf(offset+CHUNK,bytes.size)
            db.insertOrThrow("chunks",null,ContentValues().apply {
                put("id",id.id); put("part",part++); put("bytes",bytes.copyOfRange(offset,end))
            })
            offset=end
        }
        Pending(binding,bytes,digest,false)
    }

    /** Preserve bytes and base after HTTP 409; do not guess a merge or discard local work. */
    fun markConflict(id: Identity, operation: UUID): Boolean = tx { db ->
        db.update("pending",ContentValues().apply { put("conflict",1) },
            "id=? AND operation=?",arrayOf(id.id,operation.toString()))==1
    }

    /** Only call after validating a receipt from the authenticated endpoint.
     * Duplicate receipt is harmless. Conflicts are not erased by an unrelated response.
     */
    fun acknowledge(id: Identity, receipt: Receipt): Boolean = tx { db ->
        if (receipt.digest.size!=32) return@tx false
        val old=pending(db,id)
        if (old==null || old.binding.operation!=receipt.operation) {
            return@tx db.rawQuery("SELECT operation,epoch,revision,digest FROM receipts WHERE id=?",arrayOf(id.id)).use {
                it.moveToFirst() && it.getString(0)==receipt.operation.toString() &&
                    it.getLong(1)==receipt.epoch && it.getLong(2)==receipt.revision &&
                    MessageDigest.isEqual(it.getBlob(3),receipt.digest)
            }
        }
        if (old.binding.epoch!=receipt.epoch || old.binding.acceptedRevision!=receipt.revision ||
            !MessageDigest.isEqual(old.digest,receipt.digest)) return@tx false
        check(state(db,id)==State(old.binding.epoch,old.binding.baseRevision))
        check(db.update("state",ContentValues().apply { put("revision",receipt.revision) },
            "id=?",arrayOf(id.id))==1)
        check(db.insertWithOnConflict("receipts",null,ContentValues().apply {
            put("id",id.id); put("operation",receipt.operation.toString()); put("epoch",receipt.epoch)
            put("revision",receipt.revision); put("digest",receipt.digest)
        },SQLiteDatabase.CONFLICT_REPLACE)!=-1L)
        check(db.delete("pending","id=?",arrayOf(id.id))==1)
        true
    }
}
