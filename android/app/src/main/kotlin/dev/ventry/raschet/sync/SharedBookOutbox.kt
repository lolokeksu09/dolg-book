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
    SQLiteOpenHelper(context.applicationContext, File(context.noBackupFilesDir, name).absolutePath, null, 3) {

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
        createApplyJournal(db)
        createConflictJournal(db)
    }
    private fun createApplyJournal(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE baseline(id TEXT PRIMARY KEY NOT NULL REFERENCES state(id), epoch INTEGER NOT NULL, revision INTEGER NOT NULL, fingerprint TEXT NOT NULL CHECK(length(fingerprint)=64))")
        db.execSQL("CREATE TABLE remote_apply(id TEXT PRIMARY KEY NOT NULL REFERENCES state(id), operation TEXT NOT NULL, epoch INTEGER NOT NULL, previous_revision INTEGER NOT NULL, target_revision INTEGER NOT NULL CHECK(target_revision>previous_revision), previous_fingerprint TEXT NOT NULL CHECK(length(previous_fingerprint)=64), target_fingerprint TEXT NOT NULL CHECK(length(target_fingerprint)=64))")
    }
    private fun createConflictJournal(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE conflict_apply(id TEXT PRIMARY KEY NOT NULL REFERENCES remote_apply(id) ON DELETE CASCADE,operation TEXT NOT NULL,digest BLOB NOT NULL CHECK(length(digest)=32))")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion in 1..2 && newVersion==3) { "Unsupported shared-book outbox migration." }
        if(oldVersion==1) createApplyJournal(db)
        createConflictJournal(db)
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

    data class Baseline(val state: State,val fingerprint:String) {
        init { require(state.epoch>0 && state.revision>=0 && fingerprint.matches(Regex("[0-9a-f]{64}"))) }
    }
    data class ApplyIntent(val operation:UUID,val before:Baseline,val after:Baseline) {
        init {
            require(operation!=UUID(0,0) && before.state.epoch==after.state.epoch &&
                after.state.revision>before.state.revision)
        }
    }

    private fun baseline(db:SQLiteDatabase,id:Identity):Baseline? =
        db.rawQuery("SELECT epoch,revision,fingerprint FROM baseline WHERE id=?",arrayOf(id.id)).use {
            if(it.moveToFirst()) Baseline(State(it.getLong(0),it.getLong(1)),it.getString(2)) else null
        }
    private fun intent(db:SQLiteDatabase,id:Identity):ApplyIntent? =
        db.rawQuery("SELECT operation,epoch,previous_revision,target_revision,previous_fingerprint,target_fingerprint FROM remote_apply WHERE id=?",arrayOf(id.id)).use {
            if(it.moveToFirst()) ApplyIntent(UUID.fromString(it.getString(0)),
                Baseline(State(it.getLong(1),it.getLong(2)),it.getString(4)),
                Baseline(State(it.getLong(1),it.getLong(3)),it.getString(5))) else null
        }
    private fun hasPending(db:SQLiteDatabase,id:Identity):Boolean =
        db.rawQuery("SELECT 1 FROM pending WHERE id=?",arrayOf(id.id)).use { it.moveToFirst() }
    private fun putBaseline(db:SQLiteDatabase,id:Identity,value:Baseline) {
        check(db.insertWithOnConflict("baseline",null,ContentValues().apply {
            put("id",id.id);put("epoch",value.state.epoch);put("revision",value.state.revision)
            put("fingerprint",value.fingerprint)
        },SQLiteDatabase.CONFLICT_REPLACE)!=-1L)
    }

    /** Enrollment from independently verified content only, not a local hash guessed after GET. */
    fun enrollBaseline(id:Identity,value:Baseline)=tx { db ->
        check(state(db,id)==value.state && !hasPending(db,id) && intent(db,id)==null)
        val existing=baseline(db,id)
        if(existing==null) putBaseline(db,id,value) else check(existing==value)
        Unit
    }
    fun baseline(id:Identity):Baseline?=tx { db ->
        baseline(db,id)?.takeIf { it.state==state(db,id) }
    }
    fun intent(id:Identity):ApplyIntent?=tx { intent(it,id) }

    /** Only after authenticated unchanged-content epoch handoff and durable key storage.
     * Financial rows are not touched. Dirty local edits remain dirty against the same fingerprint.
     * The caller must serialize this with all runtime jobs and lifecycle operations. */
    fun advanceUnchangedEpoch(id:Identity,before:Baseline,target:State):Boolean=tx { db ->
        require(target.epoch>before.state.epoch && target.revision>before.state.revision)
        if(intent(db,id)!=null||hasPending(db,id)||state(db,id)!=before.state||baseline(db,id)!=before)
            return@tx false
        check(db.update("state",ContentValues().apply{
            put("epoch",target.epoch);put("revision",target.revision)
        },"id=?",arrayOf(id.id))==1)
        putBaseline(db,id,Baseline(target,before.fingerprint))
        true
    }

    /** Persist intent before touching financial data; it blocks all new uploads. */
    fun prepareRemote(id:Identity,value:ApplyIntent)=tx { db ->
        check(state(db,id)==value.before.state && baseline(db,id)==value.before && !hasPending(db,id))
        val existing=intent(db,id)
        if(existing!=null) check(existing==value) else {
            db.insertOrThrow("remote_apply",null,ContentValues().apply {
                put("id",id.id);put("operation",value.operation.toString());put("epoch",value.before.state.epoch)
                put("previous_revision",value.before.state.revision);put("target_revision",value.after.state.revision)
                put("previous_fingerprint",value.before.fingerprint);put("target_fingerprint",value.after.fingerprint)
            })
        }
        Unit
    }

    /** Explicit conflict review may reserve only the exact previously rejected snapshot.
     * Keep its bytes until a committed financial marker proves the merge completed. */
    fun prepareConflict(id:Identity,value:ApplyIntent,operation:UUID,digest:ByteArray)=tx { db ->
        check(intent(db,id)==null && state(db,id)==value.before.state && baseline(db,id)==value.before)
        val old=checkNotNull(pending(db,id))
        check(old.conflict && old.binding.operation==operation &&
            old.binding.book==id.book && old.binding.epoch==value.before.state.epoch &&
            old.binding.baseRevision==value.before.state.revision &&
            MessageDigest.isEqual(old.digest,digest))
        db.insertOrThrow("remote_apply",null,ContentValues().apply {
            put("id",id.id);put("operation",value.operation.toString());put("epoch",value.before.state.epoch)
            put("previous_revision",value.before.state.revision);put("target_revision",value.after.state.revision)
            put("previous_fingerprint",value.before.fingerprint);put("target_fingerprint",value.after.fingerprint)
        })
        db.insertOrThrow("conflict_apply",null,ContentValues().apply {
            put("id",id.id);put("operation",operation.toString());put("digest",digest)
        })
        Unit
    }
    private fun conflictPending(db:SQLiteDatabase,id:Identity):Boolean {
        return db.rawQuery("SELECT operation,digest FROM conflict_apply WHERE id=?",arrayOf(id.id)).use { c ->
            if(!c.moveToFirst()) {
                check(!hasPending(db,id)) { "Unexpected pending operation during apply." }
                false
            } else {
                val old=checkNotNull(pending(db,id))
                check(old.conflict && old.binding.operation.toString()==c.getString(0) &&
                    MessageDigest.isEqual(old.digest,c.getBlob(1))) { "Conflict changed during apply." }
                true
            }
        }
    }

    /** Only the coordinator may call after reading the matching committed ledger marker. */
    fun finishRemote(id:Identity,value:ApplyIntent)=tx { db ->
        check(intent(db,id)==value && state(db,id)==value.before.state &&
            baseline(db,id)==value.before)
        val discard=conflictPending(db,id)
        check(db.update("state",ContentValues().apply { put("revision",value.after.state.revision) },
            "id=?",arrayOf(id.id))==1)
        putBaseline(db,id,value.after)
        if(discard) check(db.delete("pending","id=?",arrayOf(id.id))==1)
        check(db.delete("remote_apply","id=?",arrayOf(id.id))==1)
        Unit
    }

    /** Only after coordinator proves the ledger transaction did not commit. */
    fun cancelRemote(id:Identity,value:ApplyIntent)=tx { db ->
        check(intent(db,id)==value && state(db,id)==value.before.state &&
            baseline(db,id)==value.before)
        conflictPending(db,id)
        check(db.delete("remote_apply","id=?",arrayOf(id.id))==1)
        Unit
    }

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
    fun enqueue(id: Identity, envelope: ByteArray, expectedBaseline: Baseline?=null): Pending = tx { db ->
        check(baseline(db,id)==expectedBaseline) { "Acknowledged baseline changed or missing." }
        check(intent(db,id)==null) { "Remote apply recovery required." }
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
    fun acknowledge(id: Identity, receipt: Receipt, sentFingerprint:String?=null): Boolean = tx { db ->
        if (intent(db,id)!=null) return@tx false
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
        val prior=baseline(db,id)
        if(prior!=null && (prior.state!=state(db,id) || sentFingerprint==null ||
            !sentFingerprint.matches(Regex("[0-9a-f]{64}")))) return@tx false
        check(db.update("state",ContentValues().apply { put("revision",receipt.revision) },
            "id=?",arrayOf(id.id))==1)
        check(db.insertWithOnConflict("receipts",null,ContentValues().apply {
            put("id",id.id); put("operation",receipt.operation.toString()); put("epoch",receipt.epoch)
            put("revision",receipt.revision); put("digest",receipt.digest)
        },SQLiteDatabase.CONFLICT_REPLACE)!=-1L)
        if(prior!=null) putBaseline(db,id,Baseline(State(receipt.epoch,receipt.revision),checkNotNull(sentFingerprint)))
        check(db.delete("pending","id=?",arrayOf(id.id))==1)
        true
    }
}
