package dev.ventry.raschet.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SharedBookOutboxInstrumentedTest {
    @Test fun exactBytesSurviveReopenConflictAndReceiptValidation() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val name="test-outbox-${UUID.randomUUID()}.db"
        val id=SharedBookOutbox.Identity(UUID.randomUUID(),UUID.randomUUID())
        val other=id.copy(device=UUID.randomUUID())
        val key=SharedBookCipher.newBookKey()
        val b=SharedBookCipher.Binding(id.book,1,UUID.randomUUID(),0)
        // Above CursorWindow capacity: storage must not query a single multi-MiB blob.
        val bytes=SharedBookCipher.seal(ByteArray(3*1024*1024){(it%251).toByte()},key,b)
        try {
            val first=SharedBookOutbox(context,name).use { box ->
                box.initialize(id,1,0)
                box.initialize(other,1,0)
                assertNull(box.pending(other))
                box.enqueue(id,bytes)
            }
            val receipt=SharedBookOutbox.Receipt(b.operation,1,1,first.digest)
            SharedBookOutbox(context,name).use { box ->
                assertArrayEquals(bytes,box.pending(id)!!.envelope)
                assertArrayEquals(bytes,box.enqueue(id,bytes).envelope)
                try {
                    box.enqueue(id,SharedBookCipher.seal(byteArrayOf(42),key,b.copy(operation=UUID.randomUUID())))
                    fail("Pending operation replaced")
                } catch (_:IllegalStateException) {}
                assertFalse(box.markConflict(id,UUID.randomUUID()))
                assertTrue(box.markConflict(id,b.operation))
                assertFalse(box.acknowledge(id,receipt.copy(revision=2)))
                assertFalse(box.acknowledge(id,receipt.copy(digest=ByteArray(32))))
                assertFalse(box.acknowledge(other,receipt))
                assertEquals(SharedBookOutbox.State(1,0),box.state(id))
            }
            SharedBookOutbox(context,name).use { box ->
                assertTrue(box.pending(id)!!.conflict)
                assertArrayEquals(bytes,box.pending(id)!!.envelope)
                assertTrue(box.acknowledge(id,receipt))
                assertNull(box.pending(id))
                assertEquals(SharedBookOutbox.State(1,1),box.state(id))
            }
            SharedBookOutbox(context,name).use { box ->
                assertTrue(box.acknowledge(id,receipt))
                try { box.initialize(id,1,0); fail("Revision reset") } catch (_:IllegalStateException) {}
                val next=b.copy(operation=UUID.randomUUID(),baseRevision=1)
                val nextBytes=SharedBookCipher.seal(byteArrayOf(99),key,next)
                box.enqueue(id,nextBytes)
                assertTrue(box.acknowledge(id,receipt))
                assertArrayEquals(nextBytes,box.pending(id)!!.envelope)
                assertEquals(SharedBookOutbox.State(1,0),box.state(other))
            }
        } finally {
            key.fill(0)
            SQLiteDatabase.deleteDatabase(File(context.noBackupFilesDir,name))
        }
    }
}
