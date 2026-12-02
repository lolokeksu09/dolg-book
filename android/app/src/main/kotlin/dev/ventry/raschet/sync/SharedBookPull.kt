package dev.ventry.raschet.sync

/**
 * Isolated authenticated download / review only. No import, local revision advance,
 * automatic epoch selection or trust of unsaved ledger edits.
 */
internal class SharedBookPull(
    private val outbox: SharedBookOutbox,
    private val vault: SharedBookSecretVault,
    private val http: SharedBookHttp
) {
    sealed interface Result {
        class Candidate internal constructor(
            val local: SharedBookOutbox.State,
            val binding: SharedBookCipher.Binding,
            envelope: ByteArray
        ) : Result {
            private val sealed = envelope.copyOf()
            fun encryptedCopy(): ByteArray = sealed.copyOf()
            override fun toString() = "SharedBookCandidate(redacted)"
        }
        data object Unchanged : Result
        data object RecoveryRequired : Result
        data object LocalPending : Result
        data object LocalStateChanged : Result
        data object NotEnrolled : Result
        data object KeyUnavailable : Result
        data object EpochChanged : Result
        data object Rollback : Result
        data object Retry : Result
        data object AccessDenied : Result
        data object InvalidResponse : Result
        data object TlsRejected : Result
    }

    /** Run on IO. A candidate is not permission to overwrite the ledger. */
    fun review(id: SharedBookOutbox.Identity): Result {
        if (outbox.intent(id)!=null) return Result.RecoveryRequired
        val local = outbox.state(id) ?: return Result.NotEnrolled
        if (outbox.pending(id) != null) return Result.LocalPending
        val identity = SharedBookSecretVault.Identity(id.book,id.device,local.epoch)
        val secrets = try { vault.read(identity) } catch (_: Exception) { null }
            ?: return Result.KeyUnavailable
        secrets.use {
            val reply = when (val response = http.download(id.book,it.deviceToken)) {
                is SharedBookHttp.Download.Snapshot -> response
                SharedBookHttp.Download.Retry -> return Result.Retry
                SharedBookHttp.Download.AccessDenied -> return Result.AccessDenied
                SharedBookHttp.Download.InvalidResponse -> return Result.InvalidResponse
                SharedBookHttp.Download.TlsRejected -> return Result.TlsRejected
            }
            // Never obtain/select a different key using server-provided epoch metadata.
            if (reply.epoch < local.epoch || reply.revision < local.revision) return Result.Rollback
            if (reply.epoch != local.epoch) return Result.EpochChanged
            val binding = if (reply.revision == 0L) null else {
                val expected = try { SharedBookCipher.inspect(reply.envelope) }
                    catch (_: IllegalArgumentException) { return Result.InvalidResponse }
                if (expected.book != id.book || expected.epoch != local.epoch ||
                    expected.acceptedRevision != reply.revision) return Result.InvalidResponse
                val plain = try { SharedBookCipher.open(reply.envelope,it.bookKey,expected) }
                    catch (_: java.security.GeneralSecurityException) { return Result.InvalidResponse }
                    catch (_: IllegalArgumentException) { return Result.InvalidResponse }
                plain.fill(0)
                expected
            }
            // Recheck after the network call; the future apply transaction MUST recheck again.
            if (outbox.intent(id)!=null || outbox.state(id) != local || outbox.pending(id) != null) return Result.LocalStateChanged
            if (reply.revision == local.revision) return Result.Unchanged
            return Result.Candidate(local,checkNotNull(binding),reply.envelope)
        }
    }
}
