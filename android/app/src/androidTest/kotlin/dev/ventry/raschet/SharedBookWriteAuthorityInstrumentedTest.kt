package dev.ventry.raschet

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ventry.raschet.sync.SharedBookCipher
import dev.ventry.raschet.sync.SharedBookOutbox
import dev.ventry.raschet.sync.SharedBookSecretVault
import dev.ventry.raschet.sync.SharedBookTeamHttp
import dev.ventry.raschet.sync.SharedBookTeamRepository
import dev.ventry.raschet.sync.SharedBookWriteAuthority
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
class SharedBookWriteAuthorityInstrumentedTest {
    private class Wire(path:String,private val code:Int,private val body:ByteArray,
        private val beforeResponse:()->Unit={}):HttpsURLConnection(URL("https://localhost"+path)){
        override fun connect(){connected=true}
        override fun disconnect(){connected=false}
        override fun usingProxy()=false
        override fun getCipherSuite()="test"
        override fun getLocalCertificates():Array<Certificate>?=null
        override fun getServerCertificates():Array<Certificate> = emptyArray()
        override fun getResponseCode():Int { beforeResponse();return code }
        override fun getContentType()="application/json"
        override fun getContentLengthLong()=body.size.toLong()
        override fun getInputStream()=ByteArrayInputStream(body)
    }
    private fun denied(block:()->Unit){
        try{block();fail("Unauthorized financial mutation")}
        catch(_:SharedBookWriteAuthority.Denied){}
    }
    @Test fun liveRoleGuardsFinancialAndDirectoryWritesWithoutChangingStandaloneBook(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val name="role-ledger-${UUID.randomUUID()}.db"
        val queue="role-outbox-${UUID.randomUUID()}.db"
        val id=SharedBookOutbox.Identity(UUID.randomUUID(),UUID.randomUUID())
        val identity=SharedBookSecretVault.Identity(id.book,id.device,1)
        val vault=SharedBookSecretVault(context)
        val key=SharedBookCipher.newBookKey()
        val token=ByteArray(32){7}
        try{
            SharedBookSecretVault.Secrets(key.copyOf(),token.copyOf()).use{vault.enroll(identity,it)}
            LedgerStore(context,name).use{ledger->
                // Existing standalone behavior, then isolated explicit binding.
                ledger.importJson("""{"version":2,"clients":[{"id":"c1","name":"Client","phone":""}],"entries":[{"id":"d1","clientId":"c1","type":"debt","amount":1000,"date":"2026-01-01T12:00:00Z","due":"","note":""}]}""")
                ledger.addClient("Standalone","")
                SharedBookOutbox(context,queue).use{out->
                    out.initialize(id,1,1)
                    var role="reader"
                    var status=200
                    var now=1000L
                    var calls=0
                    var during:()->Unit={}
                    val http=SharedBookTeamHttp{path->
                        assertEquals("/v2/books/${id.book}/self",path)
                        calls++
                        Wire(path,status,
                            """{"device_id":"${id.device}","role":"$role","revision":1,"epoch":1}""".toByteArray(),during)
                    }
                    val authority=SharedBookWriteAuthority(id,out,SharedBookTeamRepository(id,out,vault,http)){now}
                    ledger.bindSharedWriteAuthority(authority)
                    val directory=ClientDirectory(ledger)
                    val initial=ledger.exportJson()
                    denied{ledger.addClient("Denied","")}
                    assertEquals(0,calls)
                    assertTrue(authority.refresh() is SharedBookTeamHttp.Result.Ok)
                    denied{ledger.addDraftPayment("c1",100,"",UUID.randomUUID().toString())}
                    denied{ledger.editClient("c1","Changed","")}
                    denied{directory.favorite("c1",true)}
                    denied{directory.setDebtLimit("c1",1000)}
                    denied{ledger.reverseLast("c1","Reason")}
                    assertEquals(initial,ledger.exportJson())
                    assertEquals(1,calls)
                    assertEquals(2,ledger.readSnapshot().clients.size)
                    role="editor"
                    assertTrue(authority.refresh() is SharedBookTeamHttp.Result.Ok)
                    ledger.addDraftPayment("c1",100,"",UUID.randomUUID().toString())
                    directory.favorite("c1",true)
                    assertEquals(900L,LedgerStore.balance(ledger.entries(),"c1"))
                    assertTrue(directory.favorite("c1"))
                    val edited=ledger.exportJson()
                    now+=SharedBookWriteAuthority.MAX_AGE_MS
                    denied{ledger.addClient("Expired","")}
                    status=503
                    assertEquals(SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.RETRY),authority.refresh())
                    denied{directory.setDebtLimit("c1",999)}
                    status=200;role="owner"
                    during={authority.invalidate()}
                    assertEquals(SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.CONFLICT),authority.refresh())
                    denied{ledger.addClient("Stale response","")}
                    during={}
                    assertTrue(authority.refresh() is SharedBookTeamHttp.Result.Ok)
                    try{ledger.importJson(initial);fail("Shared restore bypass")}
                    catch(_:IllegalStateException){}
                    assertEquals(edited,ledger.exportJson())
                    ledger.addClient("Owner","")
                    role="reader"
                    assertTrue(authority.refresh() is SharedBookTeamHttp.Result.Ok)
                    denied{ledger.addClient("Demoted","")}
                    assertEquals(3,ledger.clients().size)
                    assertEquals(900L,LedgerStore.balance(ledger.entries(),"c1"))
                }
            }
        }finally{
            key.fill(0);token.fill(0);vault.forget(identity)
            context.deleteDatabase(name)
            SQLiteDatabase.deleteDatabase(File(context.noBackupFilesDir,queue))
        }
    }
}
