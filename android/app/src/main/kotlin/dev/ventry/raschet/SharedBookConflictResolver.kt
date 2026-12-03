package dev.ventry.raschet

import dev.ventry.raschet.sync.SharedBookCipher
import dev.ventry.raschet.sync.SharedBookHttp
import dev.ventry.raschet.sync.SharedBookOutbox
import dev.ventry.raschet.sync.SharedBookSecretVault
import java.security.MessageDigest

/** Explicit, read-only review of a rejected upload. No resolution without approval. */
internal class SharedBookConflictResolver(
    private val ledger:LedgerStore,private val outbox:SharedBookOutbox,
    private val vault:SharedBookSecretVault,private val http:SharedBookHttp
) {
    sealed interface Result {
        class Ready internal constructor(
            internal val id:SharedBookOutbox.Identity,
            internal val before:SharedBookOutbox.Baseline,
            internal val pending:SharedBookOutbox.Pending,
            internal val remoteBinding:SharedBookCipher.Binding,
            internal val remoteEnvelope:ByteArray,
            internal val localFingerprint:String,
            internal val remoteFingerprint:String,
            internal val mergedFingerprint:String,
            val clients:Int,val operations:Int
        ):Result {
            override fun toString()="ConflictReview(redacted)"
        }
        data class Manual(val reason:SharedBookConflictMerge.Reason):Result
        data object NotReady:Result
        data object Retry:Result
        data object AccessDenied:Result
        data object KeyUnavailable:Result
        data object InvalidResponse:Result
        data object EpochChanged:Result
    }
    companion object {
        internal fun decode(envelope:ByteArray,binding:SharedBookCipher.Binding,key:ByteArray):String {
            val plain=SharedBookCipher.open(envelope,key,binding)
            try { return BackupSize.readUtf8(plain.inputStream()) }
            finally { plain.fill(0) }
        }
        internal fun samePending(a:SharedBookOutbox.Pending?,b:SharedBookOutbox.Pending):Boolean =
            a!=null && a.conflict && b.conflict && a.binding==b.binding &&
                MessageDigest.isEqual(a.digest,b.digest) && a.envelope.contentEquals(b.envelope)
    }

    fun review(id:SharedBookOutbox.Identity):Result {
        if(outbox.intent(id)!=null)return Result.NotReady
        val before=outbox.baseline(id) ?:return Result.NotReady
        val pending=outbox.pending(id)?.takeIf{it.conflict} ?:return Result.NotReady
        if(pending.binding.baseRevision!=before.state.revision || pending.binding.epoch!=before.state.epoch)
            return Result.NotReady
        val identity=SharedBookSecretVault.Identity(id.book,id.device,before.state.epoch)
        val secret=try { vault.read(identity) } catch(_:Exception){null} ?:return Result.KeyUnavailable
        secret.use {
            val reply=when(val r=http.download(id.book,it.deviceToken)) {
                is SharedBookHttp.Download.Snapshot->r
                SharedBookHttp.Download.Retry->return Result.Retry
                SharedBookHttp.Download.AccessDenied->return Result.AccessDenied
                else->return Result.InvalidResponse
            }
            if(reply.epoch!=before.state.epoch)return Result.EpochChanged
            if(reply.revision<=before.state.revision)return Result.InvalidResponse
            try {
                val binding=SharedBookCipher.inspect(reply.envelope)
                require(binding.book==id.book && binding.epoch==before.state.epoch &&
                    binding.acceptedRevision==reply.revision)
                val remote=SharedBookConflictMerge.normalize(decode(reply.envelope,binding,it.bookKey))
                val sent=decode(pending.envelope,pending.binding,it.bookKey)
                val local=SharedBookGuardedApply.canonical(ledger.writableDatabase)
                val merge=SharedBookConflictMerge.merge(remote,sent,local,before.fingerprint)
                if(outbox.intent(id)!=null || outbox.baseline(id)!=before ||
                    !samePending(outbox.pending(id),pending))return Result.NotReady
                return Result.Ready(id,before,pending,binding,reply.envelope.copyOf(),
                    SharedBookGuardedApply.fingerprint(local),SharedBookGuardedApply.fingerprint(remote),
                    SharedBookGuardedApply.fingerprint(merge.canonical),merge.clients,merge.operations)
            } catch(e:SharedBookConflictMerge.Blocked){return Result.Manual(e.reason)}
            catch(_:java.security.GeneralSecurityException){return Result.InvalidResponse}
            catch(_:IllegalArgumentException){return Result.InvalidResponse}
            catch(_:java.io.IOException){return Result.InvalidResponse}
            catch(_:org.json.JSONException){return Result.InvalidResponse}
            catch(_:android.database.sqlite.SQLiteException){return Result.InvalidResponse}
        }
    }

    /** Explicit confirmation; no automatic overwrite or choice of winner. */
    fun confirm(review:Result.Ready,recovery:RecoveryVault,afterLedgerCommit:()->Unit={}):IntArray {
        val identity=SharedBookSecretVault.Identity(review.id.book,review.id.device,review.before.state.epoch)
        val secret=checkNotNull(vault.read(identity)){"Key unavailable."}
        return secret.use {
            SharedBookApplyCoordinator(ledger,outbox).applyConflict(review,it.bookKey,recovery,afterLedgerCommit)
        }
    }
}
