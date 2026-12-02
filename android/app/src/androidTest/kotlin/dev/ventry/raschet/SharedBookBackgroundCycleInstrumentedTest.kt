package dev.ventry.raschet

import android.app.job.JobInfo
import android.content.ComponentName
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ventry.raschet.sync.SharedBookCipher
import dev.ventry.raschet.sync.SharedBookContentHash
import dev.ventry.raschet.sync.SharedBookHttp
import dev.ventry.raschet.sync.SharedBookJobPlan
import dev.ventry.raschet.sync.SharedBookOutbox
import dev.ventry.raschet.sync.SharedBookSecretVault
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URL
import java.security.cert.Certificate
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SharedBookBackgroundCycleInstrumentedTest {
    private class Wire(path:String,private val status:Int,private val body:ByteArray=byteArrayOf(),
        private val revision:Long=0,private val epoch:Long=1,private val received:()->Unit={}):
        HttpsURLConnection(URL("https://localhost"+path)) {
        val sent=ByteArrayOutputStream()
        override fun connect(){connected=true}
        override fun disconnect(){connected=false}
        override fun usingProxy()=false
        override fun getCipherSuite()="test"
        override fun getLocalCertificates():Array<Certificate>?=null
        override fun getServerCertificates():Array<Certificate> = emptyArray()
        override fun getOutputStream()=sent
        override fun getResponseCode():Int { received();return status }
        override fun getContentType()=if(requestMethod=="PUT") "application/json" else "application/octet-stream"
        override fun getContentLengthLong()=body.size.toLong()
        override fun getHeaderField(name:String?):String?=when(name) {
            "X-Book-Revision"->revision.toString()
            "X-Key-Epoch"->epoch.toString()
            else->null
        }
        override fun getInputStream()=ByteArrayInputStream(body)
    }

    @Test fun schedulerPlanIsBoundedAndUsesDistinctJobs() {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        // Inspect only; never schedule the unrelated existing reminder service.
        val component=ComponentName(c,DebtReminderService::class.java)
        val periodic=SharedBookJobPlan.build(component,true)
        val changed=SharedBookJobPlan.build(component,false,true)
        assertNotEquals(periodic.id,changed.id)
        assertTrue(periodic.isPeriodic)
        assertEquals(SharedBookJobPlan.INTERVAL,periodic.intervalMillis)
        assertTrue(periodic.isPersisted)
        assertTrue(periodic.isRequireBatteryNotLow)
        assertEquals(JobInfo.NETWORK_TYPE_UNMETERED,periodic.networkType)
        assertFalse(changed.isPeriodic)
        assertEquals(JobInfo.NETWORK_TYPE_ANY,changed.networkType)
        assertEquals(JobInfo.BACKOFF_POLICY_EXPONENTIAL,changed.backoffPolicy)
        assertEquals(SharedBookJobPlan.BACKOFF,changed.initialBackoffMillis)
    }

    @Test fun cycleDoesNotUploadTwiceOrOverwriteAnEditDuringDownload() {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        val name="cycle-${UUID.randomUUID()}.db"
        val queue="cycle-outbox-${UUID.randomUUID()}.db"
        val root=File(c.cacheDir,"cycle-recovery-${UUID.randomUUID()}")
        val id=SharedBookOutbox.Identity(UUID.randomUUID(),UUID.randomUUID())
        val identity=SharedBookSecretVault.Identity(id.book,id.device,1)
        val vault=SharedBookSecretVault(c)
        val key=SharedBookCipher.newBookKey()
        val token=ByteArray(32){7}
        val path="/v2/books/${id.book}/snapshot"
        try {
            SharedBookSecretVault.Secrets(key.copyOf(),token.copyOf()).use{vault.enroll(identity,it)}
            LedgerStore(c,name).use { ledger ->
                SharedBookOutbox(c,queue).use { out ->
                    val noNetwork=SharedBookBackgroundCycle(ledger,out,vault,SharedBookHttp{error("Unexpected request")},RecoveryVault(root))
                    assertEquals(SharedBookBackgroundCycle.Result.DISABLED,noNetwork.run(id,{false},{false}))
                    assertEquals(SharedBookBackgroundCycle.Result.STOPPED,noNetwork.run(id,{true},{true}))
                    assertEquals(SharedBookBackgroundCycle.Result.NOT_ENROLLED,noNetwork.run(id,{true},{false}))
                    out.initialize(id,1,0)
                    out.enrollBaseline(id,SharedBookOutbox.Baseline(SharedBookOutbox.State(1,0),SharedBookGuardedApply.fingerprint(ledger)))
                    ledger.addClient("First","")
                    var requests=0
                    fun cycle(wire:Wire,stop:()->Boolean={false}):SharedBookBackgroundCycle.Result {
                        val runner=SharedBookBackgroundCycle(ledger,out,vault,SharedBookHttp{
                            assertEquals(path,it);requests++;wire
                        },RecoveryVault(root))
                        return runner.run(id,{true},stop)
                    }
                    val failed=Wire(path,503)
                    assertEquals(SharedBookBackgroundCycle.Result.RETRY,cycle(failed))
                    val pending=out.pending(id)!!
                    assertArrayEquals(pending.envelope,failed.sent.toByteArray())
                    val digest=pending.digest.joinToString(""){"%02x".format(it.toInt() and 255)}
                    val receipt=JSONObject().put("operation_id",pending.binding.operation.toString())
                        .put("epoch",1).put("revision",1).put("digest",digest).toString().toByteArray()
                    val accepted=Wire(path,200,receipt)
                    assertEquals(SharedBookBackgroundCycle.Result.UPLOADED,cycle(accepted))
                    assertArrayEquals(pending.envelope,accepted.sent.toByteArray())
                    assertEquals(2,requests)
                    assertNull(out.pending(id))
                    val old=ledger.exportJson()
                    val remote=JSONObject(old)
                    remote.getJSONArray("clients").put(JSONObject().put("id","remote-client").put("name","Remote").put("phone",""))
                    val binding=SharedBookCipher.Binding(id.book,1,UUID.randomUUID(),1)
                    val envelope=SharedBookCipher.seal(remote.toString().toByteArray(),key,binding)
                    var stopped=false
                    assertEquals(SharedBookBackgroundCycle.Result.STOPPED,
                        cycle(Wire(path,200,envelope,2,received={stopped=true}),{stopped}))
                    assertEquals(old,ledger.exportJson())
                    assertEquals(SharedBookBackgroundCycle.Result.DOWNLOADED,cycle(Wire(path,200,envelope,2)))
                    assertEquals(SharedBookOutbox.State(1,2),out.state(id))
                    assertEquals(2,ledger.clients().size)
                    assertEquals(old,RecoveryVault(root).readLatest())
                    assertEquals(SharedBookGuardedApply.fingerprint(ledger),out.baseline(id)!!.fingerprint)
                    val next=SharedBookCipher.seal(ledger.exportJson().toByteArray(),key,
                        binding.copy(operation=UUID.randomUUID(),baseRevision=2))
                    assertEquals(SharedBookBackgroundCycle.Result.NEEDS_REVIEW,
                        cycle(Wire(path,200,next,3,received={ledger.addClient("Local edit","")})))
                    assertEquals(3,ledger.clients().size)
                    assertEquals(SharedBookOutbox.State(1,2),out.state(id))
                    assertEquals(5,requests)
                }
            }
        } finally {
            key.fill(0);token.fill(0);vault.forget(identity);c.deleteDatabase(name)
            SQLiteDatabase.deleteDatabase(File(c.noBackupFilesDir,queue));root.deleteRecursively()
        }
    }
}
