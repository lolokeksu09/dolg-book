package dev.ventry.raschet.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URL
import java.security.cert.Certificate
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SharedBookTeamHttpInstrumentedTest {
    private class Wire(path:String,private val code:Int,private val body:String):HttpsURLConnection(URL("https://localhost"+path)){
        val sent=ByteArrayOutputStream()
        override fun connect(){connected=true}
        override fun disconnect(){connected=false}
        override fun usingProxy()=false
        override fun getCipherSuite()="test"
        override fun getLocalCertificates():Array<Certificate>?=null
        override fun getServerCertificates():Array<Certificate> = emptyArray()
        override fun getResponseCode()=code
        override fun getContentType()="application/json"
        override fun getContentLengthLong()=body.toByteArray().size.toLong()
        override fun getInputStream()=ByteArrayInputStream(body.toByteArray())
        override fun getOutputStream()=sent
    }
    @Test fun strictSelfRosterAndExactRoleRetry(){
        val book=UUID.randomUUID();val owner=UUID.randomUUID();val member=UUID.randomUUID()
        val token=ByteArray(32){7}
        fun api(suffix:String,code:Int,json:String):Pair<SharedBookTeamHttp,Wire>{
            val path="/v2/books/$book$suffix"
            val wire=Wire(path,code,json)
            return SharedBookTeamHttp{assertEquals(path,it);wire} to wire
        }
        val self="""{"device_id":"$owner","role":"owner","revision":2,"epoch":1}"""
        assertEquals(SharedBookTeamHttp.Role.OWNER,
            (api("/self",200,self).first.self(book,token) as SharedBookTeamHttp.Result.Ok).value.role)
        assertEquals(SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.INVALID),
            api("/self",200,self.replace("owner","admin")).first.self(book,token))
        val roster="""{"revision":2,"epoch":1,"devices":[{"device_id":"$owner","role":"owner","revoked":false,"role_version":0},{"device_id":"$member","role":"editor","revoked":false,"role_version":2}],"invites":[]}"""
        val parsed=api("/team",200,roster).first.roster(book,token) as SharedBookTeamHttp.Result.Ok
        assertEquals(2,parsed.value.devices.size)
        assertEquals(2L,parsed.value.devices.single{it.id==member}.roleVersion)
        assertEquals(SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.INVALID),
            api("/team",200,roster.replace(",\"role_version\":2","")).first.roster(book,token))
        assertEquals(SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.INVALID),
            api("/team",200,roster.replace("\"role_version\":2","\"role_version\":-1")).first.roster(book,token))
        assertEquals(SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.INVALID),
            api("/team",200,roster.replace(member.toString(),owner.toString())).first.roster(book,token))
        val change=SharedBookTeamHttp.Change(UUID.randomUUID(),member,SharedBookTeamHttp.Role.EDITOR,SharedBookTeamHttp.Role.READER,2)
        val (first,wire1)=api("/team/$member/role",503,"")
        val (second,wire2)=api("/team/$member/role",200,"""{"status":"ok"}""")
        assertEquals(SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.RETRY),first.change(book,token,change))
        assertEquals(SharedBookTeamHttp.Result.Ok(Unit),second.change(book,token,change))
        assertArrayEquals(wire1.sent.toByteArray(),wire2.sent.toByteArray())
        assertFalse(wire2.instanceFollowRedirects)
        assertEquals(change.operation.toString(),JSONObject(wire2.sent.toString("UTF-8")).getString("operation_id"))
        assertEquals(2L,JSONObject(wire2.sent.toString("UTF-8")).getLong("expected_role_version"))
        assertEquals(SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.CONFLICT),api("/team/$member/role",409,"").first.change(book,token,change))
        assertEquals(SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.DENIED),
            api("/team",404,"").first.roster(book,token))
    }

    @Test fun repositoryChecksCurrentDeviceRoleBeforeManagement(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val name="team-test-${UUID.randomUUID()}.db"
        val id=SharedBookOutbox.Identity(UUID.randomUUID(),UUID.randomUUID())
        val member=UUID.randomUUID()
        val identity=SharedBookSecretVault.Identity(id.book,id.device,1)
        val vault=SharedBookSecretVault(context)
        val key=SharedBookCipher.newBookKey()
        val token=ByteArray(32){7}
        try{
            SharedBookSecretVault.Secrets(key.copyOf(),token.copyOf()).use{vault.enroll(identity,it)}
            SharedBookOutbox(context,name).use{out->
                out.initialize(id,1,1)
                var role="reader"
                var device=id.device
                var requests=mutableListOf<String>()
                val http=SharedBookTeamHttp{path->
                    requests.add(path)
                    val response=when{
                        path.endsWith("/self")->"""{"device_id":"$device","role":"$role","revision":1,"epoch":1}"""
                        path.endsWith("/team")->"""{"revision":1,"epoch":1,"devices":[{"device_id":"${id.device}","role":"owner","revoked":false,"role_version":0},{"device_id":"$member","role":"editor","revoked":false,"role_version":2}],"invites":[]}"""
                        path.endsWith("/team/audit")->"""{"events":[]}"""
                        path.endsWith("/role")->"""{"status":"ok"}"""
                        else->error("Unexpected request")
                    }
                    Wire(path,200,response)
                }
                val repository=SharedBookTeamRepository(id,out,vault,http)
                val change=SharedBookTeamHttp.Change(UUID.randomUUID(),member,SharedBookTeamHttp.Role.EDITOR,SharedBookTeamHttp.Role.READER,2)
                val reader=repository.load() as SharedBookTeamHttp.Result.Ok
                assertNull(reader.value.roster)
                assertEquals(1,requests.size)
                requests.clear()
                assertEquals(SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.DENIED),repository.change(change))
                assertEquals(1,requests.size)
                role="editor"
                requests.clear()
                assertEquals(SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.DENIED),repository.cancel(UUID.randomUUID()))
                assertEquals(1,requests.size)
                role="owner"
                requests.clear()
                assertEquals(2,(repository.load() as SharedBookTeamHttp.Result.Ok).value.roster!!.devices.size)
                assertEquals(3,requests.size)
                requests.clear()
                assertEquals(SharedBookTeamHttp.Result.Ok(Unit),repository.change(change))
                assertEquals(2,requests.size)
                device=UUID.randomUUID()
                requests.clear()
                assertEquals(SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.CONFLICT),repository.change(change))
                assertEquals(1,requests.size)
            }
        }finally{
            key.fill(0);token.fill(0);vault.forget(identity)
            SQLiteDatabase.deleteDatabase(File(context.noBackupFilesDir,name))
        }
    }
}
