package dev.ventry.raschet.sync

import android.content.Context
import android.util.AtomicFile
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * One immutable owner rotation frame per book/device, separate from active outbox.
 * Authenticated local record binds revocation target and every byte of the request.
 * A new key is staged before the frame; interruption before frame creation may
 * leave an orphan staged key. Do not remove the record until epoch handoff is durable.
 */
internal class SharedBookRotationJournal(context:Context){
    private val root=File(context.noBackupFilesDir,"shared-book-rotation-journal-v1")
    private val vault=SharedBookSecretVault(context,SharedBookSecretVault.Purpose.ROTATION_OWNER)
    companion object{private val lock=Any();private const val HEADER=16+8+16+4}
    private fun file(id:SharedBookOutbox.Identity)=AtomicFile(File(root,"${id.book}-${id.device}.bin"))
    private fun exists(f:AtomicFile)=f.baseFile.exists()||File(f.baseFile.path+".bak").exists()
    private fun secretId(id:SharedBookOutbox.Identity,b:SharedBookCipher.Binding)=
        SharedBookSecretVault.Identity(id.book,b.operation,b.epoch)
    private fun mac(id:SharedBookOutbox.Identity,key:ByteArray,header:ByteArray,frame:ByteArray):ByteArray {
        val derived=Mac.getInstance("HmacSHA256").run{
            init(SecretKeySpec(key,"HmacSHA256"));doFinal("VENTRY-ROTATION-JOURNAL-KEY-V1".toByteArray(Charsets.US_ASCII))
        }
        try{return Mac.getInstance("HmacSHA256").run{
            init(SecretKeySpec(derived,"HmacSHA256"))
            update(id.id.toByteArray(Charsets.US_ASCII));update(header);doFinal(frame)
        }}finally{derived.fill(0)}
    }
    fun save(id:SharedBookOutbox.Identity,plan:SharedBookRotationFrame.Plan,key:ByteArray,token:ByteArray)=synchronized(lock){
        require(plan.binding.book==id.book&&key.size==32&&token.size==32&&plan.revoke!=id.device)
        val target=file(id);check(!exists(target)){"Rotation already prepared."}
        check(root.isDirectory||root.mkdirs())
        val frame=plan.bytes()
        val revoke=plan.revoke?:UUID(0,0)
        val head=ByteBuffer.allocate(HEADER).putLong(plan.binding.operation.mostSignificantBits)
            .putLong(plan.binding.operation.leastSignificantBits).putLong(plan.binding.epoch)
            .putLong(revoke.mostSignificantBits).putLong(revoke.leastSignificantBits).putInt(frame.size).array()
        // Authenticate snapshot before persisting.
        SharedBookCipher.open(plan.snapshot(),key,plan.binding).fill(0)
        SharedBookSecretVault.Secrets(key.copyOf(),token.copyOf()).use{vault.enroll(secretId(id,plan.binding),it)}
        val output=target.startWrite()
        try{
            output.write(head);output.write(frame);output.write(mac(id,key,head,frame));target.finishWrite(output)
        }catch(e:Exception){target.failWrite(output);throw e}
        Unit
    }
    /** Presence alone freezes normal sync, including corrupt/incomplete records. */
    fun hasRequest(id:SharedBookOutbox.Identity):Boolean=synchronized(lock){exists(file(id))}
    fun read(id:SharedBookOutbox.Identity):SharedBookRotationFrame.Plan?=synchronized(lock){
        val target=file(id)
        if(!exists(target))return@synchronized null
        DataInputStream(target.openRead()).use{input->
            val head=ByteArray(HEADER);input.readFully(head)
            val h=ByteBuffer.wrap(head)
            val op=UUID(h.long,h.long);val epoch=h.long
            val revoke=UUID(h.long,h.long).takeUnless{it==UUID(0,0)}
            val size=h.int
            require(size in 90..SharedBookRotationFrame.MAX)
            val frame=ByteArray(size);input.readFully(frame)
            val tag=ByteArray(32);input.readFully(tag);require(input.read()==-1)
            val staged=checkNotNull(vault.read(SharedBookSecretVault.Identity(id.book,op,epoch)))
            staged.use{
                require(MessageDigest.isEqual(tag,mac(id,it.bookKey,head,frame)))
                val plan=SharedBookRotationFrame.decode(frame,revoke)
                require(plan.binding.book==id.book&&plan.binding.operation==op&&plan.binding.epoch==epoch)
                plan
            }
        }
    }
    /** Only after the new epoch is durable. Keep staged and historical secrets
     * for explicit lifecycle cleanup; remove just the completed request. */
    fun clearCommitted(id:SharedBookOutbox.Identity,plan:SharedBookRotationFrame.Plan)=synchronized(lock){
        val current=read(id)?:return@synchronized
        check(current.binding==plan.binding&&current.revoke==plan.revoke&&current.bytes().contentEquals(plan.bytes()))
        val target=file(id)
        target.delete()
        check(!exists(target)){"Completed rotation record could not be removed."}
    }
    fun secret(id:SharedBookOutbox.Identity,plan:SharedBookRotationFrame.Plan)=
        vault.read(secretId(id,plan.binding))
}
