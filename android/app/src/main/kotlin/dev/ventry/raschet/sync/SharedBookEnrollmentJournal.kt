package dev.ventry.raschet.sync

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.PublicKey
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import dev.ventry.raschet.sync.SharedBookTeamHttp.Role

/**
 * Durable confirmation intent, written only after VKT1 and the independently
 * pinned owner's signed challenge have been verified. The existing wrapped
 * stage protects both secrets used to derive a domain-separated journal key.
 * No recipient private key is exported. A stage alone cannot authorize resume.
 */
internal class SharedBookEnrollmentJournal(context:Context){
    private val root=File(context.noBackupFilesDir,"shared-book-enrollment-confirm-v1")
    companion object{
        private val lock=Any()
        private const val MAGIC=0x56454331 // VEC1
        private const val HEADER=167
        private const val MIN=12+HEADER+527+16
        private const val MAX=12+HEADER+606+16
    }
    class Intent(val context:SharedBookKeyTransfer.Context,val role:Role,
        val ownerPin:ByteArray,val recipientPin:ByteArray,val invite:ByteArray,
        val proof:ByteArray,val packet:ByteArray):AutoCloseable{
        init{
            require(role!=Role.OWNER&&listOf(ownerPin,recipientPin,invite,proof).all{it.size==32}
                &&packet.size in 527..606)
        }
        fun matches(c:SharedBookKeyTransfer.Context,r:Role,i:ByteArray,owner:PublicKey,recipient:PublicKey)=
            context==c&&role==r&&MessageDigest.isEqual(invite,i)&&
                MessageDigest.isEqual(ownerPin,SharedBookKeyTransfer.fingerprint(owner))&&
                MessageDigest.isEqual(recipientPin,SharedBookKeyTransfer.fingerprint(recipient))
        override fun close(){ownerPin.fill(0);recipientPin.fill(0);invite.fill(0);proof.fill(0);packet.fill(0)}
        override fun toString()="EnrollmentConfirmationIntent(redacted)"
    }
    private fun file(id:SharedBookSecretVault.Identity)=AtomicFile(File(root,id.suffix+".bin"))
    private fun exists(f:AtomicFile)=f.baseFile.exists()||File(f.baseFile.path+".bak").exists()
    private fun aad(id:SharedBookSecretVault.Identity)=
        ("VENTRY-ENROLLMENT-CONFIRM-V1/"+id.suffix).toByteArray(Charsets.US_ASCII)
    private fun key(id:SharedBookSecretVault.Identity,secret:SharedBookSecretVault.Secrets)=
        Mac.getInstance("HmacSHA256").run{
            init(SecretKeySpec(secret.deviceToken,"HmacSHA256"))
            update(aad(id));doFinal(secret.bookKey)
        }
    private fun contextMatches(id:SharedBookSecretVault.Identity,c:SharedBookKeyTransfer.Context)=
        id.book==c.book&&id.device==c.transfer&&id.epoch==c.epoch
    private fun encode(value:Intent):ByteArray{
        val b=ByteBuffer.allocate(HEADER+value.packet.size).putInt(MAGIC)
        fun uuid(v:UUID){b.putLong(v.mostSignificantBits).putLong(v.leastSignificantBits)}
        uuid(value.context.sender);uuid(value.context.recipient)
        b.put(if(value.role==Role.EDITOR)1.toByte() else 2.toByte())
        b.put(value.ownerPin).put(value.recipientPin).put(value.invite).put(value.proof)
        b.putShort(value.packet.size.toShort()).put(value.packet)
        return b.array()
    }
    private fun decode(id:SharedBookSecretVault.Identity,plain:ByteArray):Intent{
        require(plain.size in HEADER+527..HEADER+606)
        val b=ByteBuffer.wrap(plain)
        require(b.int==MAGIC)
        fun uuid()=UUID(b.long,b.long)
        val context=SharedBookKeyTransfer.Context(id.book,uuid(),uuid(),id.epoch,id.device)
        val role=when(b.get().toInt()){1->Role.EDITOR;2->Role.READER;else->error("Invalid enrollment role.")}
        fun bytes(n:Int)=ByteArray(n).also{b.get(it)}
        val owner=bytes(32);val recipient=bytes(32);val invite=bytes(32);val proof=bytes(32)
        val length=b.short.toInt() and 65535
        require(length in 527..606&&b.remaining()==length)
        return Intent(context,role,owner,recipient,invite,proof,bytes(length))
    }
    /** The stage must already be durable. Never replace a confirmation intent. */
    fun save(id:SharedBookSecretVault.Identity,secret:SharedBookSecretVault.Secrets,value:Intent)=synchronized(lock){
        require(contextMatches(id,value.context)&&!MessageDigest.isEqual(secret.deviceToken,value.invite))
        val target=file(id)
        check(!exists(target)){"Enrollment confirmation already prepared."}
        check(root.isDirectory||root.mkdirs())
        val plain=encode(value);val derived=key(id,secret)
        val encrypted=try{
            val cipher=Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE,SecretKeySpec(derived,"AES"))
            require(cipher.iv.size==12)
            cipher.updateAAD(aad(id))
            cipher.iv+cipher.doFinal(plain)
        }finally{plain.fill(0);derived.fill(0)}
        try{
            require(encrypted.size in MIN..MAX)
            val output=target.startWrite()
            try{output.write(encrypted);target.finishWrite(output)}
            catch(e:Exception){target.failWrite(output);throw e}
        }finally{encrypted.fill(0)}
        Unit
    }
    fun read(id:SharedBookSecretVault.Identity,secret:SharedBookSecretVault.Secrets):Intent?=synchronized(lock){
        val target=file(id)
        if(!exists(target))return@synchronized null
        val encrypted=ByteArray(MAX+1)
        val derived=key(id,secret)
        try{
            val size=target.openRead().use{input->
                var n=0
                while(n<encrypted.size){
                    val k=input.read(encrypted,n,encrypted.size-n)
                    if(k<0)break
                    n+=k
                }
                n
            }
            require(size in MIN..MAX)
            val cipher=Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE,SecretKeySpec(derived,"AES"),GCMParameterSpec(128,encrypted,0,12))
            cipher.updateAAD(aad(id))
            val plain=cipher.doFinal(encrypted,12,size-12)
            try{decode(id,plain)}finally{plain.fill(0)}
        }finally{encrypted.fill(0);derived.fill(0)}
    }
}
