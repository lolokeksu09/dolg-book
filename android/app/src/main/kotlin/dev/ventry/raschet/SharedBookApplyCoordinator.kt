package dev.ventry.raschet

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import dev.ventry.raschet.sync.SharedBookOutbox
import java.util.UUID

/**
 * M-04c-b isolated two-database apply journal. The ledger marker and financial
 * mutation share one SQLite transaction. Outbox intent remains durable until
 * recovery sees that exact marker, so interrupted finalization never reimports.
 * Not a production entry point; enrollment, upload-baseline capture and all
 * runtime writers must be coordinated before activation.
 */
internal class SharedBookApplyCoordinator(private val ledger:LedgerStore,private val outbox:SharedBookOutbox) {
    enum class Recovery { IDLE, FINISHED, CANCELED }
    companion object { private val lock=Any() }

    private fun readMarker(db:SQLiteDatabase,id:SharedBookOutbox.Identity):SharedBookOutbox.ApplyIntent? {
        val exists=db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='shared_book_apply_marker'",null)
            .use { it.moveToFirst() }
        if(!exists) return null
        return db.rawQuery("SELECT operation,epoch,previous_revision,target_revision,previous_fingerprint,target_fingerprint FROM shared_book_apply_marker WHERE id=?",arrayOf(id.id)).use {
            if(!it.moveToFirst()) null else SharedBookOutbox.ApplyIntent(UUID.fromString(it.getString(0)),
                SharedBookOutbox.Baseline(SharedBookOutbox.State(it.getLong(1),it.getLong(2)),it.getString(4)),
                SharedBookOutbox.Baseline(SharedBookOutbox.State(it.getLong(1),it.getLong(3)),it.getString(5)))
        }
    }
    private fun priorMarker(marker:SharedBookOutbox.ApplyIntent?,value:SharedBookOutbox.ApplyIntent):Boolean =
        marker==null || (marker.operation!=value.operation &&
            marker.after.state.epoch<=value.before.state.epoch &&
            marker.after.state.revision<=value.before.state.revision)

    private fun mark(db:SQLiteDatabase,id:SharedBookOutbox.Identity,value:SharedBookOutbox.ApplyIntent) {
        check(db.inTransaction())
        check(priorMarker(readMarker(db,id),value)) { "Unexpected apply marker." }
        // Only the explicitly invoked, isolated sync acceptance path creates this table.
        // No LedgerSchema/backup version change or application startup migration.
        db.execSQL("CREATE TABLE IF NOT EXISTS shared_book_apply_marker(id TEXT PRIMARY KEY NOT NULL,operation TEXT NOT NULL,epoch INTEGER NOT NULL,previous_revision INTEGER NOT NULL,target_revision INTEGER NOT NULL,previous_fingerprint TEXT NOT NULL,target_fingerprint TEXT NOT NULL)")
        check(db.insertWithOnConflict("shared_book_apply_marker",null,ContentValues().apply {
            put("id",id.id);put("operation",value.operation.toString());put("epoch",value.before.state.epoch)
            put("previous_revision",value.before.state.revision);put("target_revision",value.after.state.revision)
            put("previous_fingerprint",value.before.fingerprint);put("target_fingerprint",value.after.fingerprint)
        },SQLiteDatabase.CONFLICT_REPLACE)!=-1L)
    }

    /** Run before any new sync attempt. No financial import in recovery. */
    fun recover(id:SharedBookOutbox.Identity):Recovery=synchronized(lock) {
        val value=outbox.intent(id) ?: return@synchronized Recovery.IDLE
        val marker=readMarker(ledger.writableDatabase,id)
        when {
            marker==value -> {
                outbox.finishRemote(id,value)
                Recovery.FINISHED
            }
            priorMarker(marker,value) -> {
                outbox.cancelRemote(id,value)
                Recovery.CANCELED
            }
            else -> error("Inconsistent remote apply journal; manual recovery required.")
        }
    }

    /** Caller supplies the already reviewed candidate and enrolled key. A crash
     * after marker commit leaves an intent; a crash before commit leaves no marker.
     * The optional interruption seam is used solely by synthetic acceptance. */
    fun apply(id:SharedBookOutbox.Identity,review:SharedBookGuardedApply.Review,key:ByteArray,
        recovery:RecoveryVault,afterLedgerCommit:()->Unit={}):IntArray=synchronized(lock) {
        check(outbox.intent(id)==null) { "Recover previous remote apply first." }
        val b=review.baseline
        require(b.book==id.book && b.device==id.device)
        val before=SharedBookOutbox.Baseline(SharedBookOutbox.State(b.epoch,b.revision),b.fingerprint)
        val target=SharedBookOutbox.Baseline(
            SharedBookOutbox.State(b.epoch,review.candidate.binding.acceptedRevision),review.remoteFingerprint)
        val value=SharedBookOutbox.ApplyIntent(review.candidate.binding.operation,before,target)
        check(priorMarker(readMarker(ledger.writableDatabase,id),value))
        outbox.prepareRemote(id,value)
        val counts=SharedBookGuardedApply.apply(ledger,review,key,recovery) { db -> mark(db,id,value) }
        afterLedgerCommit()
        check(readMarker(ledger.writableDatabase,id)==value)
        outbox.finishRemote(id,value)
        counts
    }

    /** Merge only the exact reviewed snapshots. Remote baseline and merged local
     * content are distinct: the next capture queues the merged difference. */
    fun applyConflict(review:SharedBookConflictResolver.Result.Ready,key:ByteArray,
        recovery:RecoveryVault,afterLedgerCommit:()->Unit={}):IntArray=synchronized(lock) {
        val id=review.id
        check(outbox.intent(id)==null && outbox.baseline(id)==review.before &&
            SharedBookConflictResolver.samePending(outbox.pending(id),review.pending))
        require(review.remoteBinding.book==id.book &&
            review.remoteBinding.epoch==review.before.state.epoch &&
            review.remoteBinding.acceptedRevision>review.before.state.revision)
        val remote=SharedBookConflictMerge.normalize(SharedBookConflictResolver.decode(
            review.remoteEnvelope,review.remoteBinding,key))
        check(SharedBookGuardedApply.fingerprint(remote)==review.remoteFingerprint)
        val sent=SharedBookConflictResolver.decode(review.pending.envelope,review.pending.binding,key)
        val db=ledger.writableDatabase
        val before=SharedBookGuardedApply.canonical(db)
        check(SharedBookGuardedApply.fingerprint(before)==review.localFingerprint) { "Local review expired." }
        val merged=SharedBookConflictMerge.merge(remote,sent,before,review.before.fingerprint)
        check(SharedBookGuardedApply.fingerprint(merged.canonical)==review.mergedFingerprint)
        val target=SharedBookOutbox.Baseline(
            SharedBookOutbox.State(review.before.state.epoch,review.remoteBinding.acceptedRevision),
            review.remoteFingerprint)
        val value=SharedBookOutbox.ApplyIntent(review.remoteBinding.operation,review.before,target)
        check(priorMarker(readMarker(db,id),value))
        outbox.prepareConflict(id,value,review.pending.binding.operation,review.pending.digest)
        // If backup fails, the intent is recoverable and the old pending bytes survive.
        recovery.createJson(before)
        val counts=run {
            db.beginTransaction()
            try {
                check(SharedBookGuardedApply.fingerprint(SharedBookGuardedApply.canonical(db))==review.localFingerprint)
                val result=java.io.StringReader(merged.canonical).use{LedgerJson.restore(db,it)}
                check(SharedBookGuardedApply.fingerprint(SharedBookGuardedApply.canonical(db))==review.mergedFingerprint)
                mark(db,id,value)
                db.setTransactionSuccessful()
                result
            } finally { db.endTransaction() }
        }
        afterLedgerCommit()
        check(readMarker(db,id)==value)
        outbox.finishRemote(id,value)
        counts
    }
}
