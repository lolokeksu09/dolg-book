package dev.ventry.raschet

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ventry.raschet.sync.SharedBookCipher
import dev.ventry.raschet.sync.SharedBookContentHash
import dev.ventry.raschet.sync.SharedBookOutbox
import dev.ventry.raschet.sync.SharedBookSecretVault
import dev.ventry.raschet.sync.SharedBookHttp
import dev.ventry.raschet.sync.SharedBookSyncPump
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
class SharedBookLocalCaptureInstrumentedTest {
    private class Wire(path:String,private val reply:ByteArray,private val during:()->Unit):
        HttpsURLConnection(URL("https://localhost"+path)) {
        val sent=ByteArrayOutputStream()
        override fun connect(){connected=true}
        override fun disconnect(){connected=false}
        override fun usingProxy()=false
        override fun getCipherSuite()="test"
        override fun getLocalCertificates():Array<Certificate>?=null
        override fun getServerCertificates():Array<Certificate> = emptyArray()
        override fun getOutputStream()=sent
        override fun getResponseCode():Int { during();return 200 }
        override fun getContentType()="application/json"
        override fun getContentLengthLong()=reply.size.toLong()
        override fun getInputStream()=ByteArrayInputStream(reply)
    }

    @Test fun receiptAcknowledgesSentContentAndPreservesLaterLocalEdits() {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        val db="capture-${UUID.randomUUID()}.db"
        val queue="capture-outbox-${UUID.randomUUID()}.db"
        val id=SharedBookOutbox.Identity(UUID.randomUUID(),UUID.randomUUID())
        val identity=SharedBookSecretVault.Identity(id.book,id.device,1)
        val vault=SharedBookSecretVault(c)
        val key=SharedBookCipher.newBookKey()
        val token=ByteArray(32){7}
        try {
            SharedBookSecretVault.Secrets(key.copyOf(),token.copyOf()).use { vault.enroll(identity,it) }
            LedgerStore(c,db).use { ledger ->
                ledger.addClient("Тестовый клиент","")
                SharedBookOutbox(c,queue).use { out ->
                    out.initialize(id,1,1)
                    val capture=SharedBookLocalCapture(ledger,out,vault)
                    assertEquals(SharedBookLocalCapture.Result.NO_BASELINE,capture.capture(id))
                    val baseline=SharedBookOutbox.Baseline(SharedBookOutbox.State(1,1),
                        SharedBookGuardedApply.fingerprint(ledger))
                    out.enrollBaseline(id,baseline)
                    assertEquals(SharedBookLocalCapture.Result.CLEAN,capture.capture(id))
                    ledger.addClient("Вторая запись","")
                    assertEquals(SharedBookLocalCapture.Result.QUEUED,capture.capture(id))
                    val pending=out.pending(id)!!
                    val sentFingerprint=SharedBookGuardedApply.fingerprint(ledger)
                    val plaintext=SharedBookCipher.open(pending.envelope,key,pending.binding)
                    try { assertEquals(sentFingerprint,SharedBookContentHash.of(plaintext)) }
                    finally { plaintext.fill(0) }
                    assertEquals(SharedBookLocalCapture.Result.PENDING,capture.capture(id))
                    val receipt=SharedBookOutbox.Receipt(pending.binding.operation,1,2,pending.digest)
                    assertFalse(out.acknowledge(id,receipt))
                    assertEquals(baseline,out.baseline(id))
                    val digest=pending.digest.joinToString(""){"%02x".format(it.toInt() and 255)}
                    val reply=JSONObject().put("operation_id",pending.binding.operation.toString())
                        .put("epoch",1).put("revision",2).put("digest",digest).toString().toByteArray()
                    val wire=Wire("/v2/books/${id.book}/snapshot",reply){
                        ledger.addClient("Изменение во время отправки","")
                    }
                    assertEquals(SharedBookSyncPump.Result.SENT,
                        SharedBookSyncPump(out,vault,SharedBookHttp{wire}).runOnce(id))
                    assertArrayEquals(pending.envelope,wire.sent.toByteArray())
                    assertEquals(SharedBookOutbox.Baseline(SharedBookOutbox.State(1,2),sentFingerprint),out.baseline(id))
                    assertNull(out.pending(id))
                    assertNotEquals(sentFingerprint,SharedBookGuardedApply.fingerprint(ledger))
                }
            }
            LedgerStore(c,db).use { ledger ->
                SharedBookOutbox(c,queue).use { out ->
                    assertEquals(3,ledger.clients().size)
                    val capture=SharedBookLocalCapture(ledger,out,vault)
                    assertEquals(SharedBookLocalCapture.Result.QUEUED,capture.capture(id))
                    val next=out.pending(id)!!
                    assertEquals(2L,next.binding.baseRevision)
                    val plain=SharedBookCipher.open(next.envelope,key,next.binding)
                    try { assertEquals(SharedBookGuardedApply.fingerprint(ledger),SharedBookContentHash.of(plain)) }
                    finally { plain.fill(0) }
                    assertTrue(out.markConflict(id,next.binding.operation))
                    assertEquals(SharedBookLocalCapture.Result.CONFLICT,capture.capture(id))
                    assertArrayEquals(next.envelope,out.pending(id)!!.envelope)
                }
            }
        } finally {
            key.fill(0);token.fill(0);vault.forget(identity);c.deleteDatabase(db)
            SQLiteDatabase.deleteDatabase(File(c.noBackupFilesDir,queue))
        }
    }
}
