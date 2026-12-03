package dev.ventry.raschet

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ventry.raschet.sync.SharedBookCipher
import dev.ventry.raschet.sync.SharedBookHttp
import dev.ventry.raschet.sync.SharedBookOutbox
import dev.ventry.raschet.sync.SharedBookSecretVault
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.URL
import java.security.cert.Certificate
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SharedBookConflictInstrumentedTest {
    private fun book(vararg entries:JSONObject):String=JSONObject().put("version",2)
        .put("clients",JSONArray(listOf(
            JSONObject().put("id","a").put("name","A").put("phone",""),
            JSONObject().put("id","b").put("name","B").put("phone",""))))
        .put("entries",JSONArray(entries.toList())).toString()
    private fun debt(id:String,client:String,amount:Long)=JSONObject()
        .put("id",id).put("clientId",client).put("type","debt").put("amount",amount)
        .put("date","2026-01-01T12:00:00Z").put("due","").put("note","")

    @Test fun independentHistoriesMergeAndDivergentHistoryIsRejected() {
        val common=debt("base","a",100)
        val remote=book(common,debt("remote","b",200))
        val local=book(common,debt("local","a",300))
        val ancestor=SharedBookGuardedApply.fingerprint(SharedBookConflictMerge.normalize(book(common)))
        val result=SharedBookConflictMerge.merge(remote,local,local,ancestor)
        assertEquals(3,result.operations)
        assertEquals(2,result.clients)
        val entries=JSONObject(result.canonical).getJSONArray("entries")
        assertEquals(listOf("base","remote","local"),List(entries.length()){entries.getJSONObject(it).getString("id")})
        try {
            SharedBookConflictMerge.merge(book(common,debt("r","a",200)),local,local,ancestor)
            fail("Competing histories accepted")
        }catch(e:SharedBookConflictMerge.Blocked){assertEquals(SharedBookConflictMerge.Reason.FINANCIAL_HISTORY,e.reason)}
        try {
            SharedBookConflictMerge.merge(book(debt("base","a",101)),local,local,ancestor)
            fail("Same ID changed")
        }catch(e:SharedBookConflictMerge.Blocked){assertEquals(SharedBookConflictMerge.Reason.DUPLICATE_ID,e.reason)}
        val changed=JSONObject(remote)
        changed.getJSONArray("clients").getJSONObject(0).put("name","Different")
        try {
            SharedBookConflictMerge.merge(changed.toString(),local,local,ancestor);fail("Metadata winner guessed")
        }catch(e:SharedBookConflictMerge.Blocked){assertEquals(SharedBookConflictMerge.Reason.CLIENT_METADATA,e.reason)}
    }

    @Test fun missingAcknowledgedRowsCannotBeResurrectedByMerge(){
        val kept=debt("kept","a",100)
        val missing=debt("restored-away","b",200)
        val ancestor=SharedBookGuardedApply.fingerprint(SharedBookConflictMerge.normalize(book(kept,missing)))
        val remote=book(kept)
        val local=book(kept,missing,debt("new","a",300))
        try{
            SharedBookConflictMerge.merge(remote,local,local,ancestor)
            fail("Missing acknowledged operation was resurrected")
        }catch(e:SharedBookConflictMerge.Blocked){
            assertEquals(SharedBookConflictMerge.Reason.ANCESTOR_UNPROVEN,e.reason)
        }
        // Even a common subset cannot replace proof of the actual acknowledged book.
        try{
            SharedBookConflictMerge.merge(remote,remote,remote,ancestor)
            fail("Common but unrelated book accepted")
        }catch(e:SharedBookConflictMerge.Blocked){
            assertEquals(SharedBookConflictMerge.Reason.ANCESTOR_UNPROVEN,e.reason)
        }
    }

    private class Wire(path:String,val envelope:ByteArray):HttpsURLConnection(URL("https://localhost"+path)) {
        override fun connect(){connected=true}
        override fun disconnect(){connected=false}
        override fun usingProxy()=false
        override fun getCipherSuite()="test"
        override fun getLocalCertificates():Array<Certificate>?=null
        override fun getServerCertificates():Array<Certificate> = emptyArray()
        override fun getResponseCode()=200
        override fun getContentType()="application/octet-stream"
        override fun getContentLengthLong()=envelope.size.toLong()
        override fun getHeaderField(name:String?):String?=when(name) {
            "X-Book-Revision"->"2"
            "X-Key-Epoch"->"1"
            else->null
        }
        override fun getInputStream()=ByteArrayInputStream(envelope)
    }
    @Test fun conflictSurvivesFailedBackupAndFinalizesAfterCommittedInterruption() {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        val name="conflict-${UUID.randomUUID()}.db"
        val queue="conflict-outbox-${UUID.randomUUID()}.db"
        val root=File(c.cacheDir,"conflict-recovery-${UUID.randomUUID()}")
        val id=SharedBookOutbox.Identity(UUID.randomUUID(),UUID.randomUUID())
        val identity=SharedBookSecretVault.Identity(id.book,id.device,1)
        val vault=SharedBookSecretVault(c)
        val key=SharedBookCipher.newBookKey()
        val token=ByteArray(32){7}
        val common=debt("base","a",100)
        val local=book(common,debt("local","a",300))
        val remote=book(common,debt("remote","b",200))
        val rb=SharedBookCipher.Binding(id.book,1,UUID.randomUUID(),1)
        val envelope=SharedBookCipher.seal(remote.toByteArray(),key,rb)
        try {
            SharedBookSecretVault.Secrets(key.copyOf(),token.copyOf()).use{vault.enroll(identity,it)}
            LedgerStore(c,name).use { ledger ->
                ledger.importJson(book(common))
                SharedBookOutbox(c,queue).use { out ->
                    out.initialize(id,1,1)
                    out.enrollBaseline(id,SharedBookOutbox.Baseline(SharedBookOutbox.State(1,1),
                        SharedBookGuardedApply.fingerprint(ledger)))
                    ledger.importJson(local)
                    assertEquals(SharedBookLocalCapture.Result.QUEUED,SharedBookLocalCapture(ledger,out,vault).capture(id))
                    val pending=out.pending(id)!!
                    assertTrue(out.markConflict(id,pending.binding.operation))
                    val resolver=SharedBookConflictResolver(ledger,out,vault,SharedBookHttp{Wire(it,envelope)})
                    val review=resolver.review(id) as SharedBookConflictResolver.Result.Ready
                    val before=ledger.exportJson()
                    assertEquals(3,review.operations)
                    assertEquals(before,ledger.exportJson())
                    val broken=File(c.cacheDir,"conflict-broken-${UUID.randomUUID()}")
                    broken.writeText("not a directory")
                    try {
                        try { resolver.confirm(review,RecoveryVault(broken));fail("Backup guard missing") }
                        catch(_:IOException){}
                        assertEquals(before,ledger.exportJson())
                        assertEquals(SharedBookApplyCoordinator.Recovery.CANCELED,SharedBookApplyCoordinator(ledger,out).recover(id))
                        assertArrayEquals(pending.envelope,out.pending(id)!!.envelope)
                    }finally{broken.delete()}
                    try { resolver.confirm(review,RecoveryVault(root)){throw IOException("interrupted")};fail("Missing interruption") }
                    catch(_:IOException){}
                    assertEquals(3,ledger.entries().size)
                    assertEquals(400L,LedgerStore.balance(ledger.entries(),"a"))
                    assertEquals(200L,LedgerStore.balance(ledger.entries(),"b"))
                    assertArrayEquals(pending.envelope,out.pending(id)!!.envelope)
                    assertNotNull(out.intent(id))
                    assertEquals(before,RecoveryVault(root).readLatest())
                }
            }
            LedgerStore(c,name).use { ledger ->
                SharedBookOutbox(c,queue).use { out ->
                    assertEquals(SharedBookApplyCoordinator.Recovery.FINISHED,SharedBookApplyCoordinator(ledger,out).recover(id))
                    assertNull(out.pending(id));assertNull(out.intent(id))
                    assertEquals(SharedBookOutbox.State(1,2),out.state(id))
                    assertEquals(3,ledger.entries().size)
                    assertNotEquals(out.baseline(id)!!.fingerprint,SharedBookGuardedApply.fingerprint(ledger))
                    assertEquals(SharedBookLocalCapture.Result.QUEUED,SharedBookLocalCapture(ledger,out,vault).capture(id))
                    assertEquals(2L,out.pending(id)!!.binding.baseRevision)
                }
            }
        }finally{
            key.fill(0);token.fill(0);vault.forget(identity);c.deleteDatabase(name)
            SQLiteDatabase.deleteDatabase(File(c.noBackupFilesDir,queue));root.deleteRecursively()
        }
    }
}
