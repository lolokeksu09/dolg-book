package dev.ventry.raschet.sync

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URL
import java.security.cert.Certificate
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SharedBookPullInstrumentedTest {
    private class Wire(path:String, val revision:Long, val epoch:Long,
        val bytes:ByteArray, val status:Int=200, val onRead:()->Unit={}) :
        HttpsURLConnection(URL("https://localhost"+path)) {
        override fun connect(){connected=true}
        override fun disconnect(){connected=false}
        override fun usingProxy()=false
        override fun getCipherSuite()="test"
        override fun getLocalCertificates():Array<Certificate>?=null
        override fun getServerCertificates():Array<Certificate> = emptyArray()
        override fun getResponseCode()=status
        override fun getContentType()="application/octet-stream"
        override fun getContentLengthLong()=bytes.size.toLong()
        override fun getHeaderField(name:String?):String? = when(name) {
            "X-Book-Revision" -> revision.toString()
            "X-Key-Epoch" -> epoch.toString()
            else -> null
        }
        override fun getInputStream():ByteArrayInputStream {
            onRead()
            return ByteArrayInputStream(bytes)
        }
    }

    @Test fun authenticatedCandidateNeverReplacesLocalState() {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        val name="test-pull-${UUID.randomUUID()}.db"
        val id=SharedBookOutbox.Identity(UUID.randomUUID(),UUID.randomUUID())
        val identity=SharedBookSecretVault.Identity(id.book,id.device,1)
        val vault=SharedBookSecretVault(c)
        val key=SharedBookCipher.newBookKey()
        val token=ByteArray(32){7}
        val b=SharedBookCipher.Binding(id.book,1,UUID.randomUUID(),2)
        val remote=SharedBookCipher.seal(byteArrayOf(42),key,b)
        val path="/v2/books/${id.book}/snapshot"
        try {
            SharedBookSecretVault.Secrets(key.copyOf(),token.copyOf()).use{vault.enroll(identity,it)}
            SharedBookOutbox(c,name).use { box ->
                box.initialize(id,1,1)
                fun review(w:Wire):SharedBookPull.Result {
                    val result=SharedBookPull(box,vault,SharedBookHttp{requested ->
                        assertEquals(path,requested);w
                    }).review(id)
                    assertEquals("GET",w.requestMethod)
                    assertFalse(w.instanceFollowRedirects)
                    assertEquals(SharedBookOutbox.State(1,1),box.state(id))
                    return result
                }
                val candidate=review(Wire(path,3,1,remote)) as SharedBookPull.Result.Candidate
                assertEquals(b,candidate.binding)
                assertArrayEquals(remote,candidate.encryptedCopy())
                candidate.encryptedCopy().fill(0)
                assertArrayEquals(remote,candidate.encryptedCopy())
                assertEquals(SharedBookPull.Result.InvalidResponse,review(Wire(path,4,1,remote)))
                assertEquals(SharedBookPull.Result.InvalidResponse,review(Wire(path,3,1,remote.copyOf().apply {
                    this[lastIndex]=(this[lastIndex].toInt() xor 1).toByte()
                })))
                val foreign=SharedBookCipher.seal(byteArrayOf(1),key,b.copy(book=UUID.randomUUID()))
                assertEquals(SharedBookPull.Result.InvalidResponse,review(Wire(path,3,1,foreign)))
                val newer=SharedBookCipher.seal(byteArrayOf(1),key,b.copy(epoch=2))
                assertEquals(SharedBookPull.Result.EpochChanged,review(Wire(path,3,2,newer)))
                assertEquals(SharedBookPull.Result.Rollback,review(Wire(path,0,1,byteArrayOf())))
                val same=SharedBookCipher.seal(byteArrayOf(1),key,b.copy(baseRevision=0))
                assertEquals(SharedBookPull.Result.Unchanged,review(Wire(path,1,1,same)))
                assertEquals(SharedBookPull.Result.AccessDenied,review(Wire(path,3,1,byteArrayOf(),404)))
                assertEquals(SharedBookPull.Result.Retry,review(Wire(path,3,1,byteArrayOf(),503)))
                val local=SharedBookCipher.seal(byteArrayOf(99),key,b.copy(operation=UUID.randomUUID(),baseRevision=1))
                assertEquals(SharedBookPull.Result.LocalStateChanged,review(Wire(path,3,1,remote,onRead={
                    box.enqueue(id,local)
                })))
                assertEquals(SharedBookPull.Result.LocalPending,
                    SharedBookPull(box,vault,SharedBookHttp{error("Pending must not fetch")}).review(id))
                assertArrayEquals(local,box.pending(id)!!.envelope)
            }
        } finally {
            key.fill(0);token.fill(0);vault.forget(identity)
            SQLiteDatabase.deleteDatabase(File(c.noBackupFilesDir,name))
        }
    }
}
