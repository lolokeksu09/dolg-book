package dev.ventry.raschet.sync

import android.content.Context
import java.security.KeyPair
import java.security.MessageDigest
import java.security.PublicKey
import java.util.UUID
import dev.ventry.raschet.sync.SharedBookTeamHttp.Result
import dev.ventry.raschet.sync.SharedBookTeamHttp.Error
import dev.ventry.raschet.sync.SharedBookTeamHttp.Role

/** Isolated staged rotation. No active epoch or financial database changes.
 * Caller must freeze runtime sync and bind the independently verified owner
 * signing key and member wrapping keys before exposing this feature. */
internal class SharedBookRotation(context:Context,private val outbox:SharedBookOutbox,
    private val http:SharedBookHttp,private val team:SharedBookTeamHttp){
    private val journal=SharedBookRotationJournal(context)
    private val active=SharedBookSecretVault(context)
    private val received=SharedBookSecretVault(context,SharedBookSecretVault.Purpose.ROTATION_RECEIVED)
    companion object{private val lock=Any()}
    data class Staged(val binding:SharedBookCipher.Binding,val fingerprint:String)

    private fun clean(id:SharedBookOutbox.Identity)=outbox.baseline(id)?.takeIf{
        outbox.pending(id)==null&&outbox.intent(id)==null
    }
    fun prepare(id:SharedBookOutbox.Identity,canonical:ByteArray,signing:KeyPair,
        verifiedRecipients:Map<UUID,PublicKey>,revoke:UUID?):Result<SharedBookCipher.Binding> = synchronized(lock){
        try{
            if(journal.read(id)!=null)return@synchronized Result.Failed(Error.CONFLICT)
            val baseline=clean(id)?:return@synchronized Result.Failed(Error.CONFLICT)
            if(SharedBookContentHash.of(canonical)!=baseline.fingerprint||baseline.state.epoch>=100001)
                return@synchronized Result.Failed(Error.CONFLICT)
            val old=active.read(SharedBookSecretVault.Identity(id.book,id.device,baseline.state.epoch))
                ?:return@synchronized Result.Failed(Error.DENIED)
            old.use{
                val self=when(val r=team.self(id.book,it.deviceToken)){is Result.Ok->r.value;is Result.Failed->return@synchronized r}
                if(self.device!=id.device||self.role!=Role.OWNER||self.epoch!=baseline.state.epoch||
                    self.revision!=baseline.state.revision)return@synchronized Result.Failed(Error.DENIED)
                val roster=when(val r=team.roster(id.book,it.deviceToken)){is Result.Ok->r.value;is Result.Failed->return@synchronized r}
                if(roster.epoch!=self.epoch||roster.revision!=self.revision)return@synchronized Result.Failed(Error.CONFLICT)
                val members=roster.devices.filter{!it.revoked&&it.role!=Role.OWNER}.map{it.id}.toSet()
                if(roster.devices.none{d->d.id==id.device&&d.role==Role.OWNER&&!d.revoked}||
                    (revoke!=null&&revoke !in members)||verifiedRecipients.keys!=members.filterNot{it==revoke}.toSet())
                    return@synchronized Result.Failed(Error.CONFLICT)
                val binding=SharedBookCipher.Binding(id.book,self.epoch+1,UUID.randomUUID(),self.revision)
                val key=SharedBookCipher.newBookKey()
                try{
                    val plan=SharedBookRotationFrame.prepare(canonical,key,binding,id.device,signing,verifiedRecipients,revoke)
                    if(clean(id)!=baseline)return@synchronized Result.Failed(Error.CONFLICT)
                    journal.save(id,plan,key,it.deviceToken)
                    Result.Ok(binding)
                }finally{key.fill(0)}
            }
        }catch(_:java.security.GeneralSecurityException){Result.Failed(Error.INVALID)}
        catch(_:IllegalArgumentException){Result.Failed(Error.INVALID)}
        catch(_:IllegalStateException){Result.Failed(Error.CONFLICT)}
        catch(_:java.io.IOException){Result.Failed(Error.RETRY)}
        catch(_:org.json.JSONException){Result.Failed(Error.INVALID)}
    }
    /** Retry exactly the persisted frame, including after server commit/lost receipt.
     * No implicit cancellation or new rotation. Keep the staged key after success. */
    fun submit(id:SharedBookOutbox.Identity):SharedBookHttp.Upload=synchronized(lock){
        try{
            val plan=journal.read(id)?:return@synchronized SharedBookHttp.Upload.InvalidResponse
            val baseline=clean(id)?:return@synchronized SharedBookHttp.Upload.Conflict
            if(baseline.state.epoch!=plan.binding.epoch-1||baseline.state.revision!=plan.binding.baseRevision)
                return@synchronized SharedBookHttp.Upload.Conflict
            val staged=journal.secret(id,plan)?:return@synchronized SharedBookHttp.Upload.InvalidResponse
            staged.use{
                val plain=SharedBookCipher.open(plan.snapshot(),it.bookKey,plan.binding)
                try{
                    if(SharedBookContentHash.of(plain)!=baseline.fingerprint)return@synchronized SharedBookHttp.Upload.Conflict
                }finally{plain.fill(0)}
                http.rotate(plan,it.deviceToken)
            }
        }catch(_:java.security.GeneralSecurityException){SharedBookHttp.Upload.InvalidResponse}
        catch(_:IllegalArgumentException){SharedBookHttp.Upload.InvalidResponse}
        catch(_:IllegalStateException){SharedBookHttp.Upload.Conflict}
        catch(_:java.io.IOException){SharedBookHttp.Upload.Retry}
        catch(_:org.json.JSONException){SharedBookHttp.Upload.InvalidResponse}
    }
    /** Surviving member authenticates VKT1 using independently pinned owner and
     * proves the new key decrypts a current VSB1 before staging. Old key retained. */
    fun receive(id:SharedBookOutbox.Identity,owner:UUID,trustedOwner:PublicKey,recipient:KeyPair):Result<Staged> = synchronized(lock){
        val baseline=clean(id)?:return@synchronized Result.Failed(Error.CONFLICT)
        try{
            val old=active.read(SharedBookSecretVault.Identity(id.book,id.device,baseline.state.epoch))
                ?:return@synchronized Result.Failed(Error.DENIED)
            old.use{
                val self=when(val r=team.self(id.book,it.deviceToken)){is Result.Ok->r.value;is Result.Failed->return@synchronized r}
                if(self.device!=id.device||self.role==Role.OWNER||self.epoch<=baseline.state.epoch||
                    self.revision<=baseline.state.revision)return@synchronized Result.Failed(Error.CONFLICT)
                val packet=when(val r=http.rotationKey(id.book,it.deviceToken)){is Result.Ok->r.value;is Result.Failed->return@synchronized r}
                if(packet.epoch!=self.epoch)return@synchronized Result.Failed(Error.CONFLICT)
                val context=SharedBookKeyTransfer.Context(id.book,owner,id.device,packet.epoch,packet.operation)
                val key=SharedBookKeyTransfer.open(packet.packet,context,trustedOwner,recipient)
                try{
                    val snapshot=when(val r=http.download(id.book,it.deviceToken)){
                        is SharedBookHttp.Download.Snapshot->r
                        SharedBookHttp.Download.Retry->return@synchronized Result.Failed(Error.RETRY)
                        SharedBookHttp.Download.AccessDenied->return@synchronized Result.Failed(Error.DENIED)
                        SharedBookHttp.Download.TlsRejected->return@synchronized Result.Failed(Error.TLS)
                        else->return@synchronized Result.Failed(Error.INVALID)
                    }
                    if(snapshot.epoch!=self.epoch||snapshot.revision<self.revision||snapshot.envelope.isEmpty())
                        return@synchronized Result.Failed(Error.CONFLICT)
                    val binding=SharedBookCipher.inspect(snapshot.envelope)
                    val plain=SharedBookCipher.open(snapshot.envelope,key,binding)
                    val fingerprint=try{SharedBookContentHash.of(plain)}finally{plain.fill(0)}
                    if(clean(id)!=baseline)return@synchronized Result.Failed(Error.CONFLICT)
                    val target=SharedBookSecretVault.Identity(id.book,id.device,self.epoch)
                    val existing=received.read(target)
                    if(existing!=null)existing.use{prior->
                        check(MessageDigest.isEqual(prior.bookKey,key)&&MessageDigest.isEqual(prior.deviceToken,it.deviceToken))
                    }else SharedBookSecretVault.Secrets(key.copyOf(),it.deviceToken.copyOf()).use{secret->received.enroll(target,secret)}
                    Result.Ok(Staged(binding,fingerprint))
                }finally{key.fill(0)}
            }
        }catch(_:java.security.GeneralSecurityException){Result.Failed(Error.INVALID)}
        catch(_:IllegalArgumentException){Result.Failed(Error.INVALID)}
        catch(_:IllegalStateException){Result.Failed(Error.CONFLICT)}
        catch(_:java.io.IOException){Result.Failed(Error.RETRY)}
    }
}
