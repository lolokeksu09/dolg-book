package dev.ventry.raschet.sync

import android.content.Context
import java.security.MessageDigest
import dev.ventry.raschet.sync.SharedBookTeamHttp.Result
import dev.ventry.raschet.sync.SharedBookTeamHttp.Error
import dev.ventry.raschet.sync.SharedBookTeamHttp.Role

/**
 * Isolated unchanged-content transition. A key rotation does not authorize replacing
 * financial data. If current authenticated server content differs from the previous
 * acknowledged fingerprint, stop for reconciliation. Never discard an old pending
 * operation. Runtime must serialize jobs, restore and rotation across coordinators.
 */
internal class SharedBookEpochHandoff(context:Context,private val outbox:SharedBookOutbox,
    private val http:SharedBookHttp,private val team:SharedBookTeamHttp){
    private val active=SharedBookSecretVault(context)
    private val journal=SharedBookRotationJournal(context)
    private val received=SharedBookSecretVault(context,SharedBookSecretVault.Purpose.ROTATION_RECEIVED)
    companion object{private val lock=Any()}
    private fun clean(id:SharedBookOutbox.Identity)=outbox.baseline(id)?.takeIf{
        outbox.pending(id)==null&&outbox.intent(id)==null
    }
    private fun equal(a:ByteArray,b:ByteArray)=MessageDigest.isEqual(a,b)
    private fun storeActive(id:SharedBookSecretVault.Identity,secret:SharedBookSecretVault.Secrets){
        val existing=active.read(id)
        if(existing!=null)existing.use{
            check(equal(it.bookKey,secret.bookKey)&&equal(it.deviceToken,secret.deviceToken))
        }else SharedBookSecretVault.Secrets(secret.bookKey.copyOf(),secret.deviceToken.copyOf()).use{active.enroll(id,it)}
        // Re-read durable key before publishing the new SQLite state.
        checkNotNull(active.read(id)).use{
            check(equal(it.bookKey,secret.bookKey)&&equal(it.deviceToken,secret.deviceToken))
        }
    }

    private fun finish(id:SharedBookOutbox.Identity,before:SharedBookOutbox.Baseline,
        epoch:Long,minRevision:Long,secret:SharedBookSecretVault.Secrets,owner:Boolean):Result<SharedBookOutbox.State>{
        val self=when(val r=team.self(id.book,secret.deviceToken)){
            is Result.Ok->r.value
            is Result.Failed->return r
        }
        if(self.device!=id.device||(self.role==Role.OWNER)!=owner||self.epoch!=epoch||
            self.revision<maxOf(minRevision,before.state.revision))return Result.Failed(Error.CONFLICT)
        val snapshot=when(val r=http.download(id.book,secret.deviceToken)){
            is SharedBookHttp.Download.Snapshot->r
            SharedBookHttp.Download.Retry->return Result.Failed(Error.RETRY)
            SharedBookHttp.Download.AccessDenied->return Result.Failed(Error.DENIED)
            SharedBookHttp.Download.TlsRejected->return Result.Failed(Error.TLS)
            else->return Result.Failed(Error.INVALID)
        }
        if(snapshot.epoch!=epoch||snapshot.revision<self.revision||snapshot.envelope.isEmpty())
            return Result.Failed(Error.CONFLICT)
        val binding=SharedBookCipher.inspect(snapshot.envelope)
        require(binding.book==id.book&&binding.epoch==epoch&&binding.acceptedRevision==snapshot.revision)
        val plain=SharedBookCipher.open(snapshot.envelope,secret.bookKey,binding)
        try{
            if(SharedBookContentHash.of(plain)!=before.fingerprint)return Result.Failed(Error.CONFLICT)
        }finally{plain.fill(0)}
        if(clean(id)!=before)return Result.Failed(Error.CONFLICT)
        val target=SharedBookOutbox.State(epoch,snapshot.revision)
        val nextId=SharedBookSecretVault.Identity(id.book,id.device,epoch)
        // If interrupted here, old state still points at old key. Retry verifies
        // existing new secret, never overwrites it.
        storeActive(nextId,secret)
        if(before.state.epoch==target.epoch)return Result.Ok(before.state) // cleanup retry; normal sync owns later revisions
        if(!outbox.advanceUnchangedEpoch(id,before,target))return Result.Failed(Error.CONFLICT)
        return Result.Ok(target)
    }
    private fun <T> safely(block:()->Result<T>):Result<T> = try{block()}
        catch(_:java.security.GeneralSecurityException){Result.Failed(Error.INVALID)}
        catch(_:IllegalArgumentException){Result.Failed(Error.INVALID)}
        catch(_:IllegalStateException){Result.Failed(Error.CONFLICT)}
        catch(_:java.io.IOException){Result.Failed(Error.RETRY)}
        catch(_:org.json.JSONException){Result.Failed(Error.INVALID)}

    /** Can recover a lost rotate response by authenticating actual current server
     * state; does not trust a cached success or receipt alone. */
    fun owner(id:SharedBookOutbox.Identity):Result<SharedBookOutbox.State> = synchronized(lock){
        safely {
            val plan=journal.read(id)?:return@safely Result.Failed(Error.CONFLICT)
            val before=clean(id)?:return@safely Result.Failed(Error.CONFLICT)
            val b=plan.binding
            if(before.state.epoch!=b.epoch-1&&before.state.epoch!=b.epoch)
                return@safely Result.Failed(Error.CONFLICT)
            if(before.state.epoch==b.epoch-1&&before.state.revision!=b.baseRevision)
                return@safely Result.Failed(Error.CONFLICT)
            val secret=journal.secret(id,plan)?:return@safely Result.Failed(Error.DENIED)
            secret.use{
                val plain=SharedBookCipher.open(plan.snapshot(),it.bookKey,b)
                try{
                    if(SharedBookContentHash.of(plain)!=before.fingerprint)return@safely Result.Failed(Error.CONFLICT)
                }finally{plain.fill(0)}
                val old=active.read(SharedBookSecretVault.Identity(id.book,id.device,b.epoch-1))
                    ?:return@safely Result.Failed(Error.DENIED)
                old.use{prior->if(!equal(prior.deviceToken,it.deviceToken))return@safely Result.Failed(Error.CONFLICT)}
                val r=finish(id,before,b.epoch,b.acceptedRevision,it,true)
                if(r is Result.Ok)journal.clearCommitted(id,plan)
                r
            }
        }
    }

    /** Only after receive() has verified a signed transfer and staged its key.
     * No trust in a caller-supplied snapshot or role. */
    fun member(id:SharedBookOutbox.Identity,targetEpoch:Long):Result<SharedBookOutbox.State> = synchronized(lock){
        safely{
            val before=clean(id)?:return@safely Result.Failed(Error.CONFLICT)
            if(targetEpoch<=before.state.epoch)return@safely Result.Failed(Error.CONFLICT)
            val stage=received.read(SharedBookSecretVault.Identity(id.book,id.device,targetEpoch))
                ?:return@safely Result.Failed(Error.DENIED)
            stage.use{
                val old=active.read(SharedBookSecretVault.Identity(id.book,id.device,before.state.epoch))
                    ?:return@safely Result.Failed(Error.DENIED)
                old.use{prior->if(!equal(prior.deviceToken,it.deviceToken))return@safely Result.Failed(Error.CONFLICT)}
                finish(id,before,targetEpoch,before.state.revision+1,it,false)
            }
        }
    }
}
