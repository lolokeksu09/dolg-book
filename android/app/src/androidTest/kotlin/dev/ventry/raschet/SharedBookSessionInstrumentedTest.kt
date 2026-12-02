package dev.ventry.raschet

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ventry.raschet.sync.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URL
import java.security.cert.Certificate
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

@RunWith(AndroidJUnit4::class)
class SharedBookSessionInstrumentedTest {
    private class Wire(path:String,private val code:Int,private val bytes:ByteArray,
        private val type:String="application/json",private val fields:Map<String,String> = emptyMap()):
        HttpsURLConnection(URL("https://localhost"+path)){
        override fun connect(){connected=true}
        override fun disconnect(){connected=false}
        override fun usingProxy()=false
        override fun getCipherSuite()="test"
        override fun getLocalCertificates():Array<Certificate>?=null
        override fun getServerCertificates():Array<Certificate> = emptyArray()
        override fun getResponseCode()=code
        override fun getContentType()=type
        override fun getContentLengthLong()=bytes.size.toLong()
        override fun getInputStream()=ByteArrayInputStream(bytes)
        override fun getHeaderField(name:String?):String?=fields[name]
    }
    private fun denied(block:()->Unit){
        try{block();fail("Unexpected write")}catch(_:SharedBookWriteAuthority.Denied){}
    }
    @Test fun integratedReaderDemotionRetainsDirtyBookAndFreezesWrites(){
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val name="session-${UUID.randomUUID()}.db"
        val queue="session-outbox-${UUID.randomUUID()}.db"
        val id=SharedBookOutbox.Identity(UUID.randomUUID(),UUID.randomUUID())
        val identity=SharedBookSecretVault.Identity(id.book,id.device,1)
        val vault=SharedBookSecretVault(app)
        val key=SharedBookCipher.newBookKey()
        val token=ByteArray(32){7}
        val root=File(app.cacheDir,"session-recovery-${UUID.randomUUID()}")
        try{
            SharedBookSecretVault.Secrets(key.copyOf(),token.copyOf()).use{vault.enroll(identity,it)}
            LedgerStore(app,name).use{ledger->
                ledger.addClient("Initial","")
                SharedBookOutbox(app,queue).use{out->
                    out.initialize(id,1,1)
                    val canonical=SharedBookGuardedApply.captureBytes(ledger)
                    val baseline=SharedBookOutbox.Baseline(SharedBookOutbox.State(1,1),SharedBookContentHash.of(canonical))
                    out.enrollBaseline(id,baseline)
                    val envelope=try{SharedBookCipher.seal(canonical,key,
                        SharedBookCipher.Binding(id.book,1,UUID.randomUUID(),0))}
                        finally{canonical.fill(0)}
                    var enabled=true
                    val installation=UUID.randomUUID()
                    val subscription=UUID.randomUUID()
                    var licenseIdentity:dev.ventry.raschet.license.LicenseManager.SharedIdentity?=
                        dev.ventry.raschet.license.LicenseManager.SharedIdentity(installation.toString(),subscription.toString(),true)
                    val license=SharedBookLicenseGate(SharedBookLicenseGate.Binding(id.book,id.device,installation,subscription)){licenseIdentity}
                    var role="reader"
                    var status=200
                    var selfCalls=0
                    var snapshotCalls=0
                    var lastWire:Wire?=null
                    val team=SharedBookTeamHttp{path->
                        assertTrue(path.endsWith("/self"));selfCalls++
                        Wire(path,status,
                            """{"device_id":"${id.device}","role":"$role","revision":1,"epoch":1}""".toByteArray())
                    }
                    val http=SharedBookHttp{path->
                        snapshotCalls++
                        assertTrue(path.endsWith("/snapshot"))
                        Wire(path,200,envelope,"application/octet-stream",
                            mapOf("X-Book-Revision" to "1","X-Key-Epoch" to "1")).also{lastWire=it}
                    }
                    SharedBookSession(app,ledger,out,id,vault,http,team,RecoveryVault(root),license){enabled}.use{session->
                        denied{ledger.addClient("Before refresh","")}
                        assertEquals(SharedBookBackgroundCycle.Result.UNCHANGED,session.sync())
                        assertEquals("GET",lastWire!!.requestMethod)
                        assertEquals(1,snapshotCalls)
                        assertNull(out.pending(id))
                        denied{ledger.addClient("Reader","")}
                        role="editor"
                        assertTrue(session.refreshAccess() is SharedBookTeamHttp.Result.Ok)
                        ledger.addClient("Local edit","")
                        val dirty=ledger.exportJson()
                        role="reader"
                        assertEquals(SharedBookBackgroundCycle.Result.NEEDS_REVIEW,session.sync())
                        assertEquals(1,snapshotCalls)
                        assertNull(out.pending(id))
                        assertEquals(dirty,ledger.exportJson())
                        denied{ledger.addClient("Demoted","")}
                        role="editor";status=503
                        assertEquals(SharedBookBackgroundCycle.Result.RETRY,session.sync())
                        denied{ledger.addClient("No authority","")}
                        status=200
                        assertTrue(session.refreshAccess() is SharedBookTeamHttp.Result.Ok)
                        val verified=checkNotNull(licenseIdentity)
                        licenseIdentity=verified.copy(active=false)
                        // Matching expired license does not erase the local book or role.
                        assertTrue(session.refreshAccess() is SharedBookTeamHttp.Result.Ok)
                        assertEquals(SharedBookBackgroundCycle.Result.LICENSE_PAUSED,session.sync())
                        assertEquals(dirty,ledger.exportJson())
                        assertNull(out.pending(id))
                        assertEquals(1,snapshotCalls)
                        licenseIdentity=verified.copy(subscription=UUID.randomUUID().toString())
                        val priorCalls=selfCalls
                        assertEquals(SharedBookBackgroundCycle.Result.LICENSE_PAUSED,session.sync())
                        assertEquals(priorCalls,selfCalls)
                        denied{ledger.addClient("Changed subscription","")}
                        assertTrue(session.refreshAccess() is SharedBookTeamHttp.Result.Failed)
                        assertEquals(priorCalls,selfCalls)
                        licenseIdentity=null
                        assertEquals(SharedBookBackgroundCycle.Result.LICENSE_PAUSED,session.sync())
                        assertEquals(priorCalls,selfCalls)
                        licenseIdentity=verified
                        assertTrue(session.refreshAccess() is SharedBookTeamHttp.Result.Ok)
                        enabled=false
                        denied{ledger.addClient("Disabled","")}
                        val beforeCalls=selfCalls
                        assertEquals(SharedBookBackgroundCycle.Result.DISABLED,session.sync())
                        assertEquals(beforeCalls,selfCalls)
                        // Real platform registration/scheduling, isolated disabled session.
                        val scheduler=checkNotNull(app.getSystemService(android.app.job.JobScheduler::class.java))
                        SharedBookDebugJobs.attach(app,session).use {
                            assertTrue(SharedBookDebugJobs.schedule(periodic=true))
                            assertTrue(SharedBookDebugJobs.schedule(periodic=true))
                            val scheduled=checkNotNull(scheduler.getPendingJob(SharedBookJobPlan.PERIODIC_ID))
                            assertTrue(scheduled.isPeriodic)
                            assertFalse(scheduled.isPersisted)
                            assertEquals(SharedBookJobPlan.INTERVAL,scheduled.intervalMillis)
                            assertEquals(android.app.job.JobInfo.NETWORK_TYPE_UNMETERED,scheduled.networkType)
                        }
                        assertNull(scheduler.getPendingJob(SharedBookJobPlan.PERIODIC_ID))
                        assertNull(scheduler.getPendingJob(SharedBookJobPlan.CHANGE_ID))
                        enabled=true
                        assertTrue(session.refreshAccess() is SharedBookTeamHttp.Result.Ok)
                    }
                    denied{ledger.addClient("Closed","")}
                    assertEquals(2,ledger.clients().size)
                    assertEquals(baseline,out.baseline(id))
                }
            }
        }finally{
            key.fill(0);token.fill(0);vault.forget(identity);app.deleteDatabase(name)
            SQLiteDatabase.deleteDatabase(File(app.noBackupFilesDir,queue));root.deleteRecursively()
        }
    }

    @Test fun fixedOriginRejectsUntrustedUrlShapesWithoutConnecting(){
        val origin=SharedBookFixedOrigin("https://localhost:18972")
        val c=origin.open("/v2/books/${UUID.randomUUID()}/self")
        assertEquals("localhost",c.url.host);assertEquals(18972,c.url.port)
        assertFalse(c.instanceFollowRedirects);c.disconnect()
        for(bad in listOf("http://localhost","https://user@localhost","https://localhost/path","https://localhost?x=1")){
            try{SharedBookFixedOrigin(bad);fail("Invalid origin")}catch(_:IllegalArgumentException){}
        }
        try{origin.open("/v2/books/../other");fail("Invalid path")}catch(_:IllegalArgumentException){}
    }
}
