package dev.ventry.raschet

import dev.ventry.raschet.sync.SharedBookCipher
import dev.ventry.raschet.sync.SharedBookContentHash
import dev.ventry.raschet.sync.SharedBookOutbox
import dev.ventry.raschet.sync.SharedBookSecretVault
import java.util.UUID

/**
 * Isolated scan-and-capture boundary. Local financial edits remain in LedgerStore;
 * an existing immutable pending snapshot is never replaced. After its receipt,
 * the next scan notices any edits made while it was in flight. No production caller.
 */
internal class SharedBookLocalCapture(
    private val ledger:LedgerStore,
    private val outbox:SharedBookOutbox,
    private val vault:SharedBookSecretVault
) {
    enum class Result { CLEAN, QUEUED, PENDING, CONFLICT, RECOVERY_REQUIRED,
        NO_BASELINE, KEY_UNAVAILABLE, STATE_CHANGED }
    fun capture(id:SharedBookOutbox.Identity):Result {
        if(outbox.intent(id)!=null) return Result.RECOVERY_REQUIRED
        outbox.pending(id)?.let { return if(it.conflict) Result.CONFLICT else Result.PENDING }
        val baseline=outbox.baseline(id) ?: return Result.NO_BASELINE
        val bytes=SharedBookGuardedApply.captureBytes(ledger)
        try {
            if(SharedBookContentHash.of(bytes)==baseline.fingerprint) {
                return if(outbox.intent(id)==null && outbox.pending(id)==null &&
                    outbox.baseline(id)==baseline) Result.CLEAN else Result.STATE_CHANGED
            }
            val identity=SharedBookSecretVault.Identity(id.book,id.device,baseline.state.epoch)
            val secret=try { vault.read(identity) } catch(_:Exception) { null }
                ?: return Result.KEY_UNAVAILABLE
            secret.use {
                val binding=SharedBookCipher.Binding(id.book,baseline.state.epoch,
                    UUID.randomUUID(),baseline.state.revision)
                val encrypted=SharedBookCipher.seal(bytes,it.bookKey,binding)
                // Atomic comparison of the durable baseline/intent/pending inside enqueue.
                // Concurrent local edits remain in the ledger for the next scan.
                try { outbox.enqueue(id,encrypted,baseline) }
                catch(_:IllegalStateException) { return Result.STATE_CHANGED }
                return Result.QUEUED
            }
        } finally { bytes.fill(0) }
    }
}
