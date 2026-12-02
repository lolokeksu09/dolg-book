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
    fun accept(c:SharedBookKeyTransfer.Context,role:Role,token:ByteArray,invite:ByteArray,
        trustedOwner:PublicKey,recipient:KeyPair):Result<SharedBookTeamHttp.Self> = synchronized(lock){
        require(role!=Role.OWNER&&token.size==32&&invite.size==32&&!matches(token,invite))
        // Separate namespace keyed by transfer; it is not readable as an active device credential.
        val stageId=SharedBookSecretVault.Identity(c.book,c.transfer,c.epoch)
        try{
            staging.read(stageId)?.use{
                if(!matches(it.deviceToken,token))return@synchronized Result.Failed(Error.CONFLICT)
                // A lost confirmation reply can be recovered even after invite expiry.
                val recovered=finish(c,role,token,it.bookKey)
                if(recovered is Result.Ok)return@synchronized recovered
                if(recovered !is Result.Failed||recovered.error!=Error.DENIED)return@synchronized recovered
            }
            val offer=when(val r=http.fetch(c,token,invite)){
                is Result.Ok->r.value
                is Result.Failed->return@synchronized r
            }
            val key=SharedBookKeyTransfer.open(offer.packet,c,trustedOwner,recipient)
            try{
                val proof=SharedBookKeyTransfer.openProof(offer.challenge,offer.packet,trustedOwner,recipient)
                try{
                    // Persist authenticated key before any request can create server membership.
                    storeExact(staging,stageId,key,token)
                    when(val r=http.confirm(c,token,invite,proof,offer.packet)){
                        is Result.Failed->r
                        is Result.Ok->finish(c,role,token,key)
                    }
                }finally{proof.fill(0)}
            }finally{key.fill(0)}
        }catch(_:java.security.GeneralSecurityException){Result.Failed(Error.INVALID)}
        catch(_:IllegalArgumentException){Result.Failed(Error.INVALID)}
        catch(_:IllegalStateException){Result.Failed(Error.CONFLICT)}
        catch(_:java.io.IOException){Result.Failed(Error.RETRY)}
    }
}
