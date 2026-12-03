package dev.ventry.raschet.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URL
import java.security.cert.Certificate
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

@RunWith(AndroidJUnit4::class)
class SharedBookEnrollmentInstrumentedTest {
    private class Wire(path:String,private val code:Int,private val body:ByteArray,
        private val type:String="application/json",private val context:SharedBookKeyTransfer.Context?=null,
        private val beforeResponse:(Wire)->Unit={}):
        HttpsURLConnection(URL("https://localhost"+path)){
        val sent=ByteArrayOutputStream()
        override fun connect(){connected=true}
        override fun disconnect(){connected=false}
        override fun usingProxy()=false
        override fun getCipherSuite()="test"
        override fun getLocalCertificates():Array<Certificate>?=null
        override fun getServerCertificates():Array<Certificate> = emptyArray()
        override fun getResponseCode():Int{beforeResponse(this);return code}
        override fun getContentType()=type
        override fun getContentLengthLong()=body.size.toLong()
        override fun getInputStream()=ByteArrayInputStream(body)
        override fun getOutputStream()=sent
        override fun getHeaderField(name:String?):String?=when(name){
            "X-Key-Epoch"->context?.epoch?.toString()
            "X-Transfer-Id"->context?.transfer?.toString()
            else->null
        }
    }
    @Test fun signedChallengeAndLostConfirmationRecovery(){
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val c=SharedBookKeyTransfer.Context(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),1,UUID.randomUUID())
        val owner=SharedBookKeyTransfer.newSigningKey()
        val recipient=SharedBookKeyTransfer.newRecipientKey()
        val key=SharedBookCipher.newBookKey()
        val token=ByteArray(32){7};val invite=ByteArray(32){8}
        val stageId=SharedBookSecretVault.Identity(c.book,c.transfer,c.epoch)
        val deviceId=SharedBookSecretVault.Identity(c.book,c.recipient,c.epoch)
        val stage=SharedBookSecretVault(app,SharedBookSecretVault.Purpose.ENROLLMENT)
        val active=SharedBookSecretVault(app)
        val prepared=SharedBookEnrollment.prepare(key,c,owner,recipient.public)
        val offer=prepared.offer
        val proof=SharedBookKeyTransfer.openProof(offer.challenge,offer.packet,owner.public,recipient)
        try{assertEquals(prepared.proofDigest,SharedBookEnrollmentHttp.digest(proof))}finally{proof.fill(0)}
        val journalFile=File(app.noBackupFilesDir,"shared-book-enrollment-confirm-v1/${stageId.suffix}.bin")
        val exactProofs=mutableListOf<String>()
        var claims=0
        var confirmed=false
        var confirms=0
        var tampered=true
        val role=SharedBookTeamHttp.Role.EDITOR
        fun client()=SharedBookEnrollment(app,SharedBookEnrollmentHttp{path->
            if(path.endsWith("/claim")){
                claims++
                val challenge=offer.challenge.copyOf()
                if(tampered)offer.packet.copyInto(challenge,0,140,524)
                val j=JSONObject().put("epoch",c.epoch).put("transfer_id",c.transfer.toString())
                    .put("packet_hex",SharedBookEnrollmentHttp.hex(offer.packet))
                    .put("challenge_hex",SharedBookEnrollmentHttp.hex(challenge))
                Wire(path,200,j.toString().toByteArray())
            }else{
                assertTrue(path.endsWith("/confirm"))
                stage.read(stageId)!!.use{assertArrayEquals(key,it.bookKey)}
                assertNull(active.read(deviceId))
                assertTrue(journalFile.isFile)
                confirms++
                // First response fails before commit; second fails after commit.
                confirmed=confirms>=2
                Wire(path,503,byteArrayOf(),beforeResponse={wire->
                    assertEquals(SharedBookEnrollmentHttp.hex(invite),wire.getRequestProperty("X-Invite-Token"))
                    val value=checkNotNull(wire.getRequestProperty("X-Enrollment-Proof"))
                    assertEquals(64,value.length)
                    exactProofs.add(value)
                })
            }
        },SharedBookTeamHttp{path->
            assertTrue(path.endsWith("/self"))
            Wire(path,if(confirmed)200 else 404,
                """{"device_id":"${c.recipient}","role":"editor","revision":2,"epoch":1}""".toByteArray())
        })
        try{
            assertEquals(SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.INVALID),
                client().accept(c,role,token,invite,owner.public,recipient))
            assertEquals(0,confirms);assertNull(stage.read(stageId))
            tampered=false
            assertEquals(SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.RETRY),
                client().accept(c,role,token,invite,owner.public,recipient))
            assertEquals(1,confirms);assertNull(active.read(deviceId))
            assertEquals(2,claims)
            // Caller cannot replace reviewed identity/role/pins after restart.
            assertEquals(SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.CONFLICT),
                client().accept(c,SharedBookTeamHttp.Role.READER,token,invite,owner.public,recipient))
            assertEquals(1,confirms)
            val original=journalFile.readBytes()
            journalFile.writeBytes(original.copyOf().also{it[it.lastIndex]=(it.last().toInt() xor 1).toByte()})
            assertEquals(SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.INVALID),client().resume(stageId))
            assertEquals(1,confirms);assertNull(active.read(deviceId))
            journalFile.writeBytes(original);original.fill(0)
            // Resume with local transfer identity only; no private key or invitation supplied.
            assertEquals(SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.RETRY),client().resume(stageId))
            assertEquals(2,confirms);assertEquals(2,claims)
            assertEquals(exactProofs[0],exactProofs[1])
            val recovered=client().resume(stageId)
            assertTrue(recovered is SharedBookTeamHttp.Result.Ok)
            assertEquals(2,confirms);assertEquals(2,claims)
            active.read(deviceId)!!.use{assertArrayEquals(key,it.bookKey);assertArrayEquals(token,it.deviceToken)}
        }finally{
            key.fill(0);token.fill(0);invite.fill(0);stage.forget(stageId);active.forget(deviceId)
            android.util.AtomicFile(journalFile).delete()
        }
    }
}
