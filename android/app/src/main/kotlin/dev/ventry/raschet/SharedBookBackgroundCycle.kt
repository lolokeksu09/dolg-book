package dev.ventry.raschet

import dev.ventry.raschet.sync.SharedBookHttp
import dev.ventry.raschet.sync.SharedBookOutbox
import dev.ventry.raschet.sync.SharedBookPull
import dev.ventry.raschet.sync.SharedBookSecretVault
import dev.ventry.raschet.sync.SharedBookSyncPump

/**
 * M-04d: bounded background cycle, deliberately not an activated production
 * entry point. The trusted caller must bind one enrolled identity, ledger,
 * license and fixed-origin TLS factory, with explicit opt-in.
 */
internal class SharedBookBackgroundCycle(
    private val ledger:LedgerStore,
    private val outbox:SharedBookOutbox,
    private val vault:SharedBookSecretVault,
    private val http:SharedBookHttp,
    private val recovery:RecoveryVault
) {
    enum class Result(val retry:Boolean) {
        DISABLED(false), STOPPED(true), UNCHANGED(false), UPLOADED(false), DOWNLOADED(false),
        RETRY(true), CONFLICT(false), ACCESS_DENIED(false), KEY_UNAVAILABLE(false),
        EPOCH_CHANGED(false), INVALID_RESPONSE(false), NEEDS_REVIEW(false), NOT_ENROLLED(false), LICENSE_PAUSED(false)
    }
    companion object { private val cycleLock=Any() }

    /** Never poll inside a cycle; at most one HTTPS request. Run off the main thread.
     * Cancellation is checked at phase boundaries. Once financial commit starts,
     * journal finalization must finish; no interruption inside a SQLite transaction. */
    fun run(id:SharedBookOutbox.Identity,enabled:()->Boolean,stopped:()->Boolean,allowUpload:Boolean=true,uploadPermitted:()->Boolean={true}):Result=synchronized(cycleLock) {
        fun halt():Result?=when {
            !enabled() -> Result.DISABLED
            stopped() -> Result.STOPPED
            else -> null
        }
        halt()?.let { return@synchronized it }
        val coordinator=SharedBookApplyCoordinator(ledger,outbox)
        try { coordinator.recover(id) }
        catch(_:IllegalStateException) { return@synchronized Result.NEEDS_REVIEW }
        halt()?.let { return@synchronized it }
        if(outbox.baseline(id)==null) return@synchronized Result.NOT_ENROLLED
        val capture=try {
            if(allowUpload&&uploadPermitted()) SharedBookLocalCapture(ledger,outbox,vault).capture(id)
            else {
                // A demoted device must retain unsent work, never transmit or replace it.
                val baseline=outbox.baseline(id) ?:return@synchronized Result.NOT_ENROLLED
                if(outbox.pending(id)!=null ||
                    SharedBookGuardedApply.fingerprint(ledger)!=baseline.fingerprint)
                    return@synchronized if(!uploadPermitted())Result.LICENSE_PAUSED else Result.NEEDS_REVIEW
                SharedBookLocalCapture.Result.CLEAN
            }
        } catch(_:IllegalArgumentException) { return@synchronized Result.NEEDS_REVIEW }
        halt()?.let { return@synchronized it }
        when(capture) {
            SharedBookLocalCapture.Result.QUEUED,SharedBookLocalCapture.Result.PENDING -> {
                if(!uploadPermitted())return@synchronized Result.LICENSE_PAUSED
                return@synchronized when(SharedBookSyncPump(outbox,vault,http).runOnce(id)) {
                    SharedBookSyncPump.Result.SENT -> Result.UPLOADED
                    SharedBookSyncPump.Result.EMPTY,SharedBookSyncPump.Result.RETRY -> Result.RETRY
                    SharedBookSyncPump.Result.CONFLICT -> Result.CONFLICT
                    SharedBookSyncPump.Result.ACCESS_DENIED -> Result.ACCESS_DENIED
                    SharedBookSyncPump.Result.KEY_UNAVAILABLE -> Result.KEY_UNAVAILABLE
                    SharedBookSyncPump.Result.INVALID_RESPONSE,SharedBookSyncPump.Result.TLS_REJECTED -> Result.INVALID_RESPONSE
                }
            }
            SharedBookLocalCapture.Result.CONFLICT -> return@synchronized Result.CONFLICT
            SharedBookLocalCapture.Result.NO_BASELINE -> return@synchronized Result.NOT_ENROLLED
            SharedBookLocalCapture.Result.KEY_UNAVAILABLE -> return@synchronized Result.KEY_UNAVAILABLE
            SharedBookLocalCapture.Result.RECOVERY_REQUIRED,SharedBookLocalCapture.Result.STATE_CHANGED -> return@synchronized Result.RETRY
            SharedBookLocalCapture.Result.CLEAN -> Unit
        }
        val baseline=outbox.baseline(id) ?: return@synchronized Result.NOT_ENROLLED
        val reply=SharedBookPull(outbox,vault,http).review(id)
        halt()?.let { return@synchronized it }
        when(reply) {
            SharedBookPull.Result.Unchanged -> Result.UNCHANGED
            SharedBookPull.Result.Retry,SharedBookPull.Result.LocalPending,
            SharedBookPull.Result.LocalStateChanged,SharedBookPull.Result.RecoveryRequired -> Result.RETRY
            SharedBookPull.Result.NotEnrolled -> Result.NOT_ENROLLED
            SharedBookPull.Result.KeyUnavailable -> Result.KEY_UNAVAILABLE
            SharedBookPull.Result.EpochChanged -> Result.EPOCH_CHANGED
            SharedBookPull.Result.AccessDenied -> Result.ACCESS_DENIED
            SharedBookPull.Result.Rollback,SharedBookPull.Result.InvalidResponse,
            SharedBookPull.Result.TlsRejected -> Result.INVALID_RESPONSE
            is SharedBookPull.Result.Candidate -> {
                // Never trust a changed baseline or use a new epoch just because the server says so.
                if(outbox.baseline(id)!=baseline || outbox.pending(id)!=null ||
                    outbox.intent(id)!=null || reply.local!=baseline.state) return@synchronized Result.RETRY
                val identity=SharedBookSecretVault.Identity(id.book,id.device,baseline.state.epoch)
                val secrets=try { vault.read(identity) } catch(_:Exception) { null }
                    ?:return@synchronized Result.KEY_UNAVAILABLE
                secrets.use {
                    val b=SharedBookGuardedApply.Baseline(id.book,id.device,baseline.state.epoch,
                        baseline.state.revision,baseline.fingerprint)
                    try {
                        val review=SharedBookGuardedApply.review(ledger,b,reply,it.bookKey)
                        halt()?.let { return@synchronized it }
                        coordinator.apply(id,review,it.bookKey,recovery)
                        Result.DOWNLOADED
                    } catch(_:java.security.GeneralSecurityException) { Result.INVALID_RESPONSE }
                    catch(_:IllegalArgumentException) { Result.NEEDS_REVIEW }
                    catch(_:IllegalStateException) { Result.NEEDS_REVIEW }
                    catch(_:java.io.IOException) { Result.NEEDS_REVIEW }
                    catch(_:org.json.JSONException) { Result.NEEDS_REVIEW }
                }
            }
        }
    }
}
