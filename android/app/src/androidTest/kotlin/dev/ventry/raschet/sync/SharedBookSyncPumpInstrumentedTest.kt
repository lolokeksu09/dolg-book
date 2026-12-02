package dev.ventry.raschet.sync

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URL
import java.security.cert.Certificate
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLHandshakeException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SharedBookSyncPumpInstrumentedTest {
    private class Wire(path:String,val status:Int,val reply:ByteArray=byteArrayOf(),val failure:IOException?=null):
        HttpsURLConnection(URL("https://localhost"+path)) {
        val sent=ByteArrayOutputStream()
        val headers=linkedMapOf<String,String>()
        override fun connect() { connected=true }
        override fun disconnect() { connected=false }
        override fun usingProxy()=false
        override fun getCipherSuite()="test"
        override fun getLocalCertificates():Array<Certificate>?=null
        override fun getServerCertificates():Array<Certificate> = emptyArray()
        override fun setRequestProperty(key:String,value:String){headers[key]=value}
        override fun getOutputStream()=sent
        override fun getResponseCode():Int { failure?.let{throw it};return status }
        override fun getContentType()="application/json"
        override fun getContentLengthLong()=reply.size.toLong()
        override fun getInputStream()=ByteArrayInputStream(reply)
    }
    @Test fun lostResponseRetriesExactBytesAndRejectsBadReceiptOrConflict() {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        val name="test-sync-pump-${UUID.randomUUID()}.db"
        val id=SharedBookOutbox.Identity(UUID.randomUUID(),UUID.randomUUID())
        val identity=SharedBookSecretVault.Identity(id.book,id.device,1)
        val vault=SharedBookSecretVault(c)
        val key=SharedBookCipher.newBookKey()
        val token=ByteArray(32){7}
        val b=SharedBookCipher.Binding(id.book,1,UUID.randomUUID(),0)
        val payload=SharedBookCipher.seal(byteArrayOf(42),key,b)
        val path="/v2/books/${id.book}/snapshot"
        try {
            SharedBookSecretVault.Secrets(key.copyOf(),token.copyOf()).use { vault.enroll(identity,it) }
            val pending=SharedBookOutbox(c,name).use { box ->
                box.initialize(id,1,0);box.enqueue(id,payload)
            }
            val digest=pending.digest.joinToString(""){ "%02x".format(it.toInt() and 255) }
            fun reply(rev:Long)=JSONObject().put("operation_id",b.operation.toString()).put("epoch",1)
                .put("revision",rev).put("digest",digest).toString().toByteArray()
            fun attempt(wire:Wire,expected:SharedBookSyncPump.Result) {
                SharedBookOutbox(c,name).use { box ->
                    val pump=SharedBookSyncPump(box,vault,SharedBookHttp{ requested ->
                        assertEquals(path,requested);wire
                    })
                    assertEquals(expected,pump.runOnce(id))
                }
                assertArrayEquals(payload,wire.sent.toByteArray())
                assertFalse(wire.instanceFollowRedirects)
                assertEquals("PUT",wire.requestMethod)
                assertEquals(b.operation.toString(),wire.headers["X-Operation-Id"])
                assertEquals("0",wire.headers["X-Base-Revision"])
                assertEquals("1",wire.headers["X-Key-Epoch"])
            }
            attempt(Wire(path,200,failure=IOException("lost response")),SharedBookSyncPump.Result.RETRY)
            attempt(Wire(path,429),SharedBookSyncPump.Result.RETRY)
            attempt(Wire(path,302),SharedBookSyncPump.Result.INVALID_RESPONSE)
            attempt(Wire(path,200,reply(2)),SharedBookSyncPump.Result.INVALID_RESPONSE)
            attempt(Wire(path,404),SharedBookSyncPump.Result.ACCESS_DENIED)
            attempt(Wire(path,200,failure=SSLHandshakeException("untrusted")),SharedBookSyncPump.Result.TLS_REJECTED)
            attempt(Wire(path,200,reply(1)),SharedBookSyncPump.Result.SENT)
            SharedBookOutbox(c,name).use { box ->
                assertEquals(SharedBookOutbox.State(1,1),box.state(id))
                assertNull(box.pending(id))
                val next=b.copy(operation=UUID.randomUUID(),baseRevision=1)
                val nextBytes=SharedBookCipher.seal(byteArrayOf(99),key,next)
                box.enqueue(id,nextBytes)
                val wire=Wire(path,409)
                assertEquals(SharedBookSyncPump.Result.CONFLICT,SharedBookSyncPump(box,vault,SharedBookHttp{wire}).runOnce(id))
                assertArrayEquals(nextBytes,box.pending(id)!!.envelope)
            }
            SharedBookOutbox(c,name).use { box ->
                assertTrue(box.pending(id)!!.conflict)
                assertEquals(SharedBookSyncPump.Result.CONFLICT,
                    SharedBookSyncPump(box,vault,SharedBookHttp{error("Conflict must not send")}).runOnce(id))
            }
        } finally {
            key.fill(0);token.fill(0);vault.forget(identity)
            SQLiteDatabase.deleteDatabase(File(c.noBackupFilesDir,name))
        }
    }
}
