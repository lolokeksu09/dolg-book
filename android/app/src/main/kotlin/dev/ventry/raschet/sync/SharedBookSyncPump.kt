package dev.ventry.raschet.sync

/**
 * One bounded attempt on an IO worker. No automatic scheduling, enrollment,
 * ledger mutation or production activation. All retryable failures preserve
 * the durable bytes; conflict and access denial require explicit resolution.
 */
internal class SharedBookSyncPump(
    private val outbox: SharedBookOutbox,
    private val vault: SharedBookSecretVault,
    private val http: SharedBookHttp
) {
    enum class Result { EMPTY, SENT, RETRY, CONFLICT, ACCESS_DENIED, INVALID_RESPONSE, TLS_REJECTED, KEY_UNAVAILABLE }
    companion object { private val lock=Any() }

    fun runOnce(id: SharedBookOutbox.Identity): Result = synchronized(lock) {
        val pending=outbox.pending(id) ?: return@synchronized Result.EMPTY
        if(pending.conflict) return@synchronized Result.CONFLICT
        val identity=SharedBookSecretVault.Identity(id.book,id.device,pending.binding.epoch)
        val secret=try { vault.read(identity) } catch (_:Exception) { null }
            ?: return@synchronized Result.KEY_UNAVAILABLE
        secret.use {
            // Never transmit a snapshot that no longer authenticates under the enrolled key.
            val plain=try {
                SharedBookCipher.open(pending.envelope,it.bookKey,pending.binding)
            } catch (_:java.security.GeneralSecurityException) {
                return@synchronized Result.KEY_UNAVAILABLE
            } catch (_:IllegalArgumentException) {
                return@synchronized Result.KEY_UNAVAILABLE
            }
            val sentFingerprint=try { SharedBookContentHash.of(plain) } finally { plain.fill(0) }
            when(val reply=http.upload(pending,it.deviceToken)) {
                is SharedBookHttp.Upload.Accepted ->
                    if(outbox.acknowledge(id,reply.receipt,sentFingerprint)) Result.SENT else Result.INVALID_RESPONSE
                SharedBookHttp.Upload.Conflict -> {
                    if(outbox.markConflict(id,pending.binding.operation)) Result.CONFLICT else Result.INVALID_RESPONSE
                }
                SharedBookHttp.Upload.Retry -> Result.RETRY
                SharedBookHttp.Upload.AccessDenied -> Result.ACCESS_DENIED
                SharedBookHttp.Upload.InvalidResponse -> Result.INVALID_RESPONSE
                SharedBookHttp.Upload.TlsRejected -> Result.TLS_REJECTED
            }
        }
    }
}
