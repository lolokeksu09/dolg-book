package dev.ventry.raschet

import android.database.sqlite.SQLiteDatabase
import dev.ventry.raschet.sync.SharedBookCipher
import dev.ventry.raschet.sync.SharedBookOutbox
import dev.ventry.raschet.sync.SharedBookPull
import java.io.Writer
import java.security.MessageDigest
import java.util.UUID

/**
 * M-04c-a financial validation and conditional restore primitive.
 * Not a runtime sync entry point: a future coordinator must bind the acknowledged
 * baseline to durable ledger/outbox state, serialize writes and reconcile crashes.
 * Never manufacture a baseline by hashing a dirty local book after downloading.
 */
internal object SharedBookGuardedApply {
    data class Baseline(val book: UUID, val device: UUID, val epoch: Long,
        val revision: Long, val fingerprint: String) {
        init {
            require(book != UUID(0,0) && device != UUID(0,0) && epoch > 0 &&
                revision >= 0 && fingerprint.matches(Regex("[0-9a-f]{64}")))
        }
    }
    class Review internal constructor(
        internal val baseline: Baseline,
        internal val candidate: SharedBookPull.Result.Candidate,
        internal val remoteFingerprint: String,
        val clients: Int,
        val operations: Int
    ) {
        override fun toString() = "ReviewedSharedBook(redacted)"
    }

    private class BoundedWriter : Writer() {
        private val text=StringBuilder()
        override fun write(cbuf:CharArray,off:Int,len:Int) {
            require(len<=SharedBookCipher.MAX_PLAIN-text.length) { "Книга слишком большая для синхронизации." }
            text.append(cbuf,off,len)
        }
        override fun flush() {}
        override fun close() {}
        fun result():String = text.toString()
    }
    internal fun canonical(db:SQLiteDatabase):String {
        val writer=BoundedWriter()
        LedgerJson.write(db,writer)
        return writer.result()
    }
    internal fun fingerprint(json:String):String {
        val bytes=json.toByteArray(Charsets.UTF_8)
        try {
            require(bytes.size<=SharedBookCipher.MAX_PLAIN) { "Книга слишком большая для синхронизации." }
            return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
                "%02x".format(it.toInt() and 255)
            }
        } finally { bytes.fill(0) }
    }
    /** Canonical content fingerprint; NOT an assertion that this content was acknowledged. */
    fun fingerprint(ledger:LedgerStore):String = fingerprint(canonical(ledger.writableDatabase))

    /** One SQLite read transaction captures all portable fields through LedgerJson.write.
     * The bytes are caller-owned and must be cleared after encryption. */
    internal fun captureBytes(ledger:LedgerStore):ByteArray =
        canonical(ledger.writableDatabase).toByteArray(Charsets.UTF_8).also {
            if(it.size>SharedBookCipher.MAX_PLAIN) {
                it.fill(0)
                throw IllegalArgumentException("Книга слишком большая для синхронизации.")
            }
        }

    private fun verifyContext(b:Baseline,c:SharedBookPull.Result.Candidate) {
        require(c.local==SharedBookOutbox.State(b.epoch,b.revision) &&
            c.binding.book==b.book && c.binding.epoch==b.epoch &&
            c.binding.baseRevision>=b.revision && c.binding.acceptedRevision>b.revision) {
            "Снимок не соответствует подтверждённой ревизии."
        }
    }

    /** Preserve every existing financial row and its insertion order. Remote changes
     * to existing rows or missing clients require explicit reconciliation, not restore. */
    private fun preserveHistory(local:SQLiteDatabase,remote:SQLiteDatabase) {
        val clients=LedgerSql.clients(remote).mapTo(HashSet()) { it.id }
        require(LedgerSql.clients(local).all { it.id in clients }) { "В удалённой книге отсутствуют клиенты." }
        LedgerSql.entryRows(local,null).use { old ->
            LedgerSql.entryRows(remote,null).use { next ->
                while(old.moveToNext()) {
                    require(next.moveToNext() && (0 until old.columnCount).all {
                        old.getString(it)==next.getString(it)
                    }) { "Удалённая книга изменяет подтверждённую историю." }
                }
            }
        }
    }

    private fun <T> staged(candidate:SharedBookPull.Result.Candidate,key:ByteArray,
        block:(SQLiteDatabase,ByteArray,IntArray)->T):T {
        val plaintext=SharedBookCipher.open(candidate.encryptedCopy(),key,candidate.binding)
        try {
            return SQLiteDatabase.create(null).use { remote ->
                remote.setForeignKeyConstraintsEnabled(true)
                remote.execSQL("PRAGMA temp_store=MEMORY")
                LedgerSchema.create(remote)
                val counts=BackupSize.openUtf8(plaintext.inputStream()).use { LedgerJson.restore(remote,it) }
                block(remote,plaintext,counts)
            }
        } finally { plaintext.fill(0) }
    }

    private fun checkedLocal(db:SQLiteDatabase,baseline:Baseline,remote:SQLiteDatabase):String {
        val json=canonical(db)
        check(fingerprint(json)==baseline.fingerprint) { "Локальная книга изменилась после подтверждения." }
        preserveHistory(db,remote)
        return json
    }

    /** Validate decrypted JSON using the existing importer on a memory-only database.
     * The actual local database is read only, with a single SQLite transaction. */
    fun review(ledger:LedgerStore,baseline:Baseline,candidate:SharedBookPull.Result.Candidate,key:ByteArray):Review {
        verifyContext(baseline,candidate)
        return staged(candidate,key) { remote,_,counts ->
            val db=ledger.writableDatabase
            db.beginTransactionNonExclusive()
            try {
                checkedLocal(db,baseline,remote)
                val result=Review(baseline,candidate,fingerprint(canonical(remote)),counts[0],counts[1])
                db.setTransactionSuccessful()
                result
            } finally { db.endTransaction() }
        }
    }

    /**
     * Explicit conditional restore for isolated acceptance. First create an encrypted
     * point of the exact clean baseline; then recheck inside the write transaction.
     * This does NOT advance the separately stored outbox revision. Do not wire it
     * into live sync before a crash-consistent coordinator and conflict UX exist.
     */
    fun apply(ledger:LedgerStore,review:Review,key:ByteArray,recovery:RecoveryVault,
        beforeCommit:(SQLiteDatabase)->Unit = {}):IntArray {
        verifyContext(review.baseline,review.candidate)
        return staged(review.candidate,key) { remote,plaintext,counts ->
            check(fingerprint(canonical(remote))==review.remoteFingerprint) { "Проверенный снимок изменился." }
            val db=ledger.writableDatabase
            val before=run {
                db.beginTransactionNonExclusive()
                try {
                    val json=checkedLocal(db,review.baseline,remote)
                    db.setTransactionSuccessful()
                    json
                } finally { db.endTransaction() }
            }
            // Outside the SQLite transaction: do not invert RecoveryVault's file/DB lock order.
            recovery.createJson(before)
            db.beginTransaction()
            try {
                checkedLocal(db,review.baseline,remote)
                val applied=BackupSize.openUtf8(plaintext.inputStream()).use { LedgerJson.restore(db,it) }
                check(applied.contentEquals(counts) && fingerprint(canonical(db))==review.remoteFingerprint) {
                    "Результат применения не совпал с проверенной книгой."
                }
                beforeCommit(db)
                db.setTransactionSuccessful()
                applied
            } finally { db.endTransaction() }
        }
    }
}
