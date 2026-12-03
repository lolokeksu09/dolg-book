package dev.ventry.raschet.sync

import android.content.Context
import java.security.KeyPair
import java.security.PublicKey
import java.security.MessageDigest
import java.security.SecureRandom
import dev.ventry.raschet.sync.SharedBookTeamHttp.Result
import dev.ventry.raschet.sync.SharedBookTeamHttp.Error
import dev.ventry.raschet.sync.SharedBookTeamHttp.Role

/** Isolated enrollment coordinator. Caller must independently authenticate both
 * public-key pins and expected transfer context, and retain invitation credentials.
 * No QR trust ceremony, financial import, active outbox or license activation. */
internal class SharedBookEnrollment(context:Context,private val http:SharedBookEnrollmentHttp,
    private val team:SharedBookTeamHttp){
    private val staging=SharedBookSecretVault(context,SharedBookSecretVault.Purpose.ENROLLMENT)
    private val active=SharedBookSecretVault(context)
    private val journal=SharedBookEnrollmentJournal(context)
    companion object {
        private val lock=Any()
        class Prepared(val offer:SharedBookEnrollmentHttp.Offer,val proofDigest:String){
            override fun toString()="PreparedEnrollment(redacted)"
        }
        /** Owner retains exact prepared offer on retry; never regenerate proof for same transfer. */
        fun prepare(bookKey:ByteArray,context:SharedBookKeyTransfer.Context,owner:KeyPair,recipient:PublicKey):Prepared{
            val proof=ByteArray(32).also{SecureRandom().nextBytes(it)}
            try{
                val packet=SharedBookKeyTransfer.seal(bookKey,context,owner,recipient)
                return Prepared(SharedBookEnrollmentHttp.Offer(packet,SharedBookKeyTransfer.sealProof(proof,packet,owner,recipient)),
                    SharedBookEnrollmentHttp.digest(proof))
            }finally{proof.fill(0)}
        }
        private fun matches(a:ByteArray,b:ByteArray)=MessageDigest.isEqual(a,b)
    }
    private fun storeExact(vault:SharedBookSecretVault,id:SharedBookSecretVault.Identity,key:ByteArray,token:ByteArray){
        val existing=vault.read(id)
        if(existing!=null)existing.use{
            check(matches(it.bookKey,key)&&matches(it.deviceToken,token)){"Enrollment secret mismatch."}
        }else SharedBookSecretVault.Secrets(key.copyOf(),token.copyOf()).use{vault.enroll(id,it)}
    }
    /** Check server membership before promoting staged key; role may not be guessed from invitation. */
    private fun finish(c:SharedBookKeyTransfer.Context,role:Role,token:ByteArray,key:ByteArray):Result<SharedBookTeamHttp.Self>{
        val response=team.self(c.book,token)
        if(response is Result.Ok){
            val self=response.value
            if(self.device!=c.recipient||self.epoch!=c.epoch||self.role!=role)return Result.Failed(Error.CONFLICT)
            storeExact(active,SharedBookSecretVault.Identity(c.book,c.recipient,c.epoch),key,token)
        }
        return response
    }
    private fun confirm(value:SharedBookEnrollmentJournal.Intent,secret:SharedBookSecretVault.Secrets):Result<SharedBookTeamHttp.Self>{
        val c=value.context
        return when(val r=http.confirm(c,secret.deviceToken,value.invite,value.proof,value.packet)){
            is Result.Failed->r
            is Result.Ok->finish(c,value.role,secret.deviceToken,secret.bookKey)
        }
    }
    private fun resumeVerified(value:SharedBookEnrollmentJournal.Intent,secret:SharedBookSecretVault.Secrets):Result<SharedBookTeamHttp.Self>{
        // The confirmation may have committed even if the response was lost or
        // the invitation expired. Do not fetch a different packet on retry.
        val current=finish(value.context,value.role,secret.deviceToken,secret.bookKey)
        if(current is Result.Failed&&current.error==Error.DENIED)return confirm(value,secret)
        return current
    }
    private fun checked(block:()->Result<SharedBookTeamHttp.Self>):Result<SharedBookTeamHttp.Self> =
        try{block()}
        catch(_:java.security.GeneralSecurityException){Result.Failed(Error.INVALID)}
        catch(_:IllegalArgumentException){Result.Failed(Error.INVALID)}
        catch(_:IllegalStateException){Result.Failed(Error.CONFLICT)}
        catch(_:java.io.IOException){Result.Failed(Error.RETRY)}

    /** Resume only a previously authenticated intent selected by trusted local caller.
     * No invitation, private key or network-supplied identity is required here.
     * The caller still owns the fixed trusted origin and durable selection of
     * the enrollment identity; this does not create an outbox or financial book. */
    fun resume(stageId:SharedBookSecretVault.Identity):Result<SharedBookTeamHttp.Self> = synchronized(lock){
        checked{
            val secret=staging.read(stageId)?:return@checked Result.Failed(Error.CONFLICT)
            secret.use{
                val value=journal.read(stageId,it)?:return@checked Result.Failed(Error.CONFLICT)
                value.use{request->resumeVerified(request,it)}
            }
        }
    }
    fun accept(c:SharedBookKeyTransfer.Context,role:Role,token:ByteArray,invite:ByteArray,
        trustedOwner:PublicKey,recipient:KeyPair):Result<SharedBookTeamHttp.Self> = synchronized(lock){
        require(role!=Role.OWNER&&token.size==32&&invite.size==32&&!matches(token,invite))
        val stageId=SharedBookSecretVault.Identity(c.book,c.transfer,c.epoch)
        checked{
            staging.read(stageId)?.use{secret->
                if(!matches(secret.deviceToken,token))return@checked Result.Failed(Error.CONFLICT)
                journal.read(stageId,secret)?.use{value->
                    if(!value.matches(c,role,invite,trustedOwner,recipient.public))
                        return@checked Result.Failed(Error.CONFLICT)
                    return@checked resumeVerified(value,secret)
                }
                // A legacy or interrupted stage without authenticated context
                // is not proof of the caller's role/pins. Verify a fresh offer.
            }
            val offer=when(val r=http.fetch(c,token,invite)){
                is Result.Ok->r.value
                is Result.Failed->return@checked r
            }
            val key=SharedBookKeyTransfer.open(offer.packet,c,trustedOwner,recipient)
            try{
                val proof=SharedBookKeyTransfer.openProof(offer.challenge,offer.packet,trustedOwner,recipient)
                try{
                    storeExact(staging,stageId,key,token)
                    val secret=checkNotNull(staging.read(stageId))
                    secret.use{
                        SharedBookEnrollmentJournal.Intent(c,role,
                            SharedBookKeyTransfer.fingerprint(trustedOwner),
                            SharedBookKeyTransfer.fingerprint(recipient.public),
                            invite.copyOf(),proof.copyOf(),offer.packet.copyOf()).use{value->
                            // Both the staged secret and the authenticated exact
                            // request must be durable before membership can commit.
                            journal.save(stageId,it,value)
                            confirm(value,it)
                        }
                    }
                }finally{proof.fill(0)}
            }finally{key.fill(0)}
        }
    }
}
