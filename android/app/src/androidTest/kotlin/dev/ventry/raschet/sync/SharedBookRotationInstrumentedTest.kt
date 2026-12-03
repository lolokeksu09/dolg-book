package dev.ventry.raschet.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.database.sqlite.SQLiteDatabase
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import org.json.JSONArray
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URL
import java.nio.ByteBuffer
import java.security.cert.Certificate
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

@RunWith(AndroidJUnit4::class)
class SharedBookRotationInstrumentedTest {
    private class Wire(path:String,private val code:Int,private val body:ByteArray,
        private val type:String="application/json",private val fields:Map<String,String> = emptyMap()):
        HttpsURLConnection(URL("https://localhost"+path)){
        val sent=ByteArrayOutputStream()
        val headers=linkedMapOf<String,String>()
        override fun connect(){connected=true}
        override fun disconnect(){connected=false}
        override fun usingProxy()=false
        override fun getCipherSuite()="test"
        override fun getLocalCertificates():Array<Certificate>?=null
        override fun getServerCertificates():Array<Certificate> = emptyArray()
        override fun getResponseCode()=code
        override fun getContentType()=type
        override fun getContentLengthLong()=body.size.toLong()
        override fun getInputStream()=ByteArrayInputStream(body)
        override fun getOutputStream()=sent
        override fun getHeaderField(name:String?):String?=fields[name]
        override fun setRequestProperty(key:String,value:String){headers[key]=value}
    }
    private fun packet(plan:SharedBookRotationFrame.Plan):ByteArray {
        val frame=plan.bytes()
        val size=ByteBuffer.wrap(frame,4,4).int
        val manifest=JSONArray(frame.copyOfRange(8,8+size).toString(Charsets.UTF_8))
        assertEquals(1,manifest.length())
        val hex=manifest.getJSONObject(0).getString("packet_hex")
        return ByteArray(hex.length/2){hex.substring(it*2,it*2+2).toInt(16).toByte()}
    }

    @Test fun ownerRetriesDurableFrameAndSurvivorStagesOnlyAuthenticatedKey(){
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val db="rotation-${UUID.randomUUID()}.db"
        val owner=SharedBookOutbox.Identity(UUID.randomUUID(),UUID.randomUUID())
        val survivor=SharedBookOutbox.Identity(owner.book,UUID.randomUUID())
        val revoked=UUID.randomUUID()
        val active=SharedBookSecretVault(app)
        val oldOwner=SharedBookSecretVault.Identity(owner.book,owner.device,1)
        val oldSurvivor=SharedBookSecretVault.Identity(owner.book,survivor.device,1)
        val oldKey=SharedBookCipher.newBookKey()
        val ownerToken=ByteArray(32){7};val survivorToken=ByteArray(32){8}
        val signing=SharedBookKeyTransfer.newSigningKey()
        val recipient=SharedBookKeyTransfer.newRecipientKey()
        val canonical="""{"version":2,"clients":[],"entries":[]}""".toByteArray()
        val baseline=SharedBookOutbox.Baseline(SharedBookOutbox.State(1,2),SharedBookContentHash.of(canonical))
        val journal=SharedBookRotationJournal(app)
        var binding:SharedBookCipher.Binding?=null
        var sent:ByteArray?=null
        var attempt=0
        var badSnapshot=true
        try{
            SharedBookSecretVault.Secrets(oldKey.copyOf(),ownerToken.copyOf()).use{active.enroll(oldOwner,it)}
            SharedBookSecretVault.Secrets(oldKey.copyOf(),survivorToken.copyOf()).use{active.enroll(oldSurvivor,it)}
            SharedBookOutbox(app,db).use{out->
                out.initialize(owner,1,2);out.enrollBaseline(owner,baseline)
                out.initialize(survivor,1,2);out.enrollBaseline(survivor,baseline)
                val team=SharedBookTeamHttp{path->
                    val response=if(path.endsWith("/self"))
                        """{"device_id":"${owner.device}","role":"owner","revision":2,"epoch":1}"""
                    else """{"revision":2,"epoch":1,"devices":[{"device_id":"${owner.device}","role":"owner","revoked":false,"role_version":0},{"device_id":"${survivor.device}","role":"reader","revoked":false,"role_version":0},{"device_id":"$revoked","role":"editor","revoked":false,"role_version":0}],"invites":[]}"""
                    Wire(path,200,response.toByteArray())
                }
                val noNetwork=SharedBookHttp{error("Preparation must not upload")}
                val coordinator=SharedBookRotation(app,out,noNetwork,team)
                assertEquals(SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.CONFLICT),
                    coordinator.prepare(owner,canonical,signing,emptyMap(),revoked))
                assertNull(journal.read(owner))
                val prepared=coordinator.prepare(owner,canonical,signing,mapOf(survivor.device to recipient.public),revoked)
                    as SharedBookTeamHttp.Result.Ok
                binding=prepared.value
                assertEquals(2L,binding!!.epoch)
                assertEquals(3L,binding!!.acceptedRevision)
                assertNull(active.read(SharedBookSecretVault.Identity(owner.book,owner.device,2)))
                val plan=journal.read(owner)!!
                assertEquals(revoked,plan.revoke)
                assertEquals(binding,plan.binding)
                val wire=Wire("/v2/books/${owner.book}/rotate",503,byteArrayOf())
                val sender=SharedBookRotation(app,out,SharedBookHttp{path->assertEquals(wire.url.path,path);wire},team)
                assertEquals(SharedBookHttp.Upload.Retry,sender.submit(owner))
                sent=wire.sent.toByteArray()
                assertArrayEquals(plan.bytes(),sent)
                assertEquals(revoked.toString(),wire.headers["X-Revoke-Device"])
                assertEquals(binding!!.operation.toString(),wire.headers["X-Operation-Id"])
                assertEquals(SharedBookOutbox.State(1,2),out.state(owner))
            }
            SharedBookOutbox(app,db).use{out->
                val plan=SharedBookRotationJournal(app).read(owner)!!
                val receipt=JSONObject().put("operation_id",plan.binding.operation.toString())
                    .put("epoch",2).put("revision",3).put("digest",SharedBookContentHash.of(plan.snapshot()))
                val wire=Wire("/v2/books/${owner.book}/rotate",200,receipt.toString().toByteArray())
                val sender=SharedBookRotation(app,out,SharedBookHttp{path->assertEquals(wire.url.path,path);wire},
                    SharedBookTeamHttp{error("Retry must not construct a new rotation")})
                assertTrue(sender.submit(owner) is SharedBookHttp.Upload.Accepted)
                assertArrayEquals(sent,wire.sent.toByteArray())
                assertEquals(SharedBookOutbox.State(1,2),out.state(owner))
                val keyPacket=packet(plan)
                val receiver=SharedBookRotation(app,out,SharedBookHttp{path->
                    attempt++
                    if(path.endsWith("/key"))Wire(path,200,keyPacket,"application/octet-stream",
                        mapOf("X-Key-Epoch" to "2","X-Transfer-Id" to plan.binding.operation.toString()))
                    else {
                        val envelope=plan.snapshot()
                        if(badSnapshot)envelope[envelope.lastIndex]=(envelope.last().toInt() xor 1).toByte()
                        Wire(path,200,envelope,"application/octet-stream",mapOf("X-Key-Epoch" to "2","X-Book-Revision" to "3"))
                    }
                },SharedBookTeamHttp{path->Wire(path,200,
                    """{"device_id":"${survivor.device}","role":"reader","revision":3,"epoch":2}""".toByteArray())})
                val newId=SharedBookSecretVault.Identity(survivor.book,survivor.device,2)
                val received=SharedBookSecretVault(app,SharedBookSecretVault.Purpose.ROTATION_RECEIVED)
                assertEquals(SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.INVALID),
                    receiver.receive(survivor,owner.device,signing.public,recipient))
                assertNull(received.read(newId))
                badSnapshot=false
                assertTrue(receiver.receive(survivor,owner.device,signing.public,recipient) is SharedBookTeamHttp.Result.Ok)
                assertEquals(4,attempt)
                received.read(newId)!!.use{staged->
                    val opened=SharedBookCipher.open(plan.snapshot(),staged.bookKey,plan.binding)
                    try{assertArrayEquals(canonical,opened)}finally{opened.fill(0)}
                }
                assertNull(active.read(newId))
                active.read(oldSurvivor)!!.use{assertArrayEquals(oldKey,it.bookKey)}
                assertEquals(SharedBookOutbox.State(1,2),out.state(survivor))

                // A new epoch is not permission to overwrite different remote content.
                val stagedKey=received.read(newId)!!
                stagedKey.use { staged ->
                    val different=SharedBookCipher.seal("different".toByteArray(),staged.bookKey,plan.binding)
                    val wrong=SharedBookEpochHandoff(app,out,SharedBookHttp{path->
                        Wire(path,200,different,"application/octet-stream",mapOf("X-Key-Epoch" to "2","X-Book-Revision" to "3"))
                    },SharedBookTeamHttp{path->Wire(path,200,
                        """{"device_id":"${survivor.device}","role":"reader","revision":3,"epoch":2}""".toByteArray())})
                    assertEquals(SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.CONFLICT),
                        wrong.member(survivor,2))
                    assertNull(active.read(newId))
                }
                fun handoff(id:SharedBookOutbox.Identity,role:String)=SharedBookEpochHandoff(app,out,SharedBookHttp{path->
                    Wire(path,200,plan.snapshot(),"application/octet-stream",
                        mapOf("X-Key-Epoch" to "2","X-Book-Revision" to "3"))
                },SharedBookTeamHttp{path->Wire(path,200,
                    """{"device_id":"${id.device}","role":"$role","revision":3,"epoch":2}""".toByteArray())})
                val pendingDevice=SharedBookOutbox.Identity(owner.book,UUID.randomUUID())
                out.initialize(pendingDevice,1,2);out.enrollBaseline(pendingDevice,baseline)
                val localPending=SharedBookCipher.seal("local work".toByteArray(),oldKey,
                    SharedBookCipher.Binding(owner.book,1,UUID.randomUUID(),2))
                out.enqueue(pendingDevice,localPending,baseline)
                assertEquals(SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.CONFLICT),
                    handoff(pendingDevice,"reader").member(pendingDevice,2))
                assertArrayEquals(localPending,out.pending(pendingDevice)!!.envelope)
                assertFalse(out.advanceUnchangedEpoch(pendingDevice,baseline,SharedBookOutbox.State(2,3)))
                assertEquals(SharedBookOutbox.State(1,2),out.state(pendingDevice))
                assertEquals(SharedBookTeamHttp.Result.Ok(SharedBookOutbox.State(2,3)),
                    handoff(survivor,"reader").member(survivor,2))
                assertEquals(SharedBookOutbox.Baseline(SharedBookOutbox.State(2,3),baseline.fingerprint),
                    out.baseline(survivor))
                active.read(newId)!!.use { staged ->
                    assertArrayEquals(canonical,SharedBookCipher.open(plan.snapshot(),staged.bookKey,plan.binding))
                }
                // Simulate the separately durable owner key write before SQLite CAS.
                val ownerNew=SharedBookSecretVault.Identity(owner.book,owner.device,2)
                journal.secret(owner,plan)!!.use { staged ->
                    SharedBookSecretVault.Secrets(staged.bookKey.copyOf(),staged.deviceToken.copyOf()).use{active.enroll(ownerNew,it)}
                }
                assertEquals(SharedBookTeamHttp.Result.Ok(SharedBookOutbox.State(2,3)),
                    handoff(owner,"owner").owner(owner))
                assertEquals(SharedBookOutbox.Baseline(SharedBookOutbox.State(2,3),baseline.fingerprint),out.baseline(owner))
                assertNull(journal.read(owner))
                active.read(ownerNew)!!.use{staged->
                    val opened=SharedBookCipher.open(plan.snapshot(),staged.bookKey,plan.binding)
                    try{assertArrayEquals(canonical,opened)}finally{opened.fill(0)}
                }
                active.read(oldOwner)!!.use{assertArrayEquals(oldKey,it.bookKey)}
            }
        }finally{
            binding?.let{SharedBookSecretVault(app,SharedBookSecretVault.Purpose.ROTATION_OWNER)
                .forget(SharedBookSecretVault.Identity(owner.book,it.operation,it.epoch))}
            SharedBookSecretVault(app,SharedBookSecretVault.Purpose.ROTATION_RECEIVED)
                .forget(SharedBookSecretVault.Identity(survivor.book,survivor.device,2))
            File(File(app.noBackupFilesDir,"shared-book-rotation-journal-v1"),"${owner.book}-${owner.device}.bin").delete()
            active.forget(SharedBookSecretVault.Identity(owner.book,owner.device,2))
            active.forget(SharedBookSecretVault.Identity(survivor.book,survivor.device,2))
            active.forget(oldOwner);active.forget(oldSurvivor)
            oldKey.fill(0);ownerToken.fill(0);survivorToken.fill(0)
            SQLiteDatabase.deleteDatabase(File(app.noBackupFilesDir,db))
        }
    }
}
