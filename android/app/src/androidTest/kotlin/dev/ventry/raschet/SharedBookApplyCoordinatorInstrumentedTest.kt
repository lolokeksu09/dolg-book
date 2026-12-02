package dev.ventry.raschet

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ventry.raschet.sync.SharedBookCipher
import dev.ventry.raschet.sync.SharedBookOutbox
import dev.ventry.raschet.sync.SharedBookPull
import java.io.File
import java.io.IOException
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SharedBookApplyCoordinatorInstrumentedTest {
    private fun json(payment:Boolean):String {
        val pay=if(payment) """,{"id":"p1","clientId":"c1","type":"payment","amount":300,"date":"2026-01-02T12:00:00Z","due":"","note":""}""" else ""
        return """{"version":2,"clients":[{"id":"c1","name":"Test","phone":""}],"entries":[{"id":"d1","clientId":"c1","type":"debt","amount":1000,"date":"2026-01-01T12:00:00Z","due":"","note":""}$pay]}"""
    }
    @Test fun committedMarkerFinishesAfterReopenWithoutReimportingOrLosingLaterEdits() {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        val name="test-journal-${UUID.randomUUID()}.db"
        val queue="test-journal-outbox-${UUID.randomUUID()}.db"
        val root=File(c.cacheDir,"test-journal-recovery-${UUID.randomUUID()}")
        val id=SharedBookOutbox.Identity(UUID.randomUUID(),UUID.randomUUID())
        val key=SharedBookCipher.newBookKey()
        val b=SharedBookCipher.Binding(id.book,1,UUID.randomUUID(),1)
        val payload=SharedBookCipher.seal(json(true).toByteArray(),key,b)
        try {
            LedgerStore(c,name).use { ledger ->
                ledger.importJson(json(false))
                SharedBookOutbox(c,queue).use { out ->
                    out.initialize(id,1,1)
                    val baseline=SharedBookGuardedApply.Baseline(id.book,id.device,1,1,SharedBookGuardedApply.fingerprint(ledger))
                    out.enrollBaseline(id,SharedBookOutbox.Baseline(SharedBookOutbox.State(1,1),baseline.fingerprint))
                    val candidate=SharedBookPull.Result.Candidate(SharedBookOutbox.State(1,1),b,payload)
                    val review=SharedBookGuardedApply.review(ledger,baseline,candidate,key)
                    val intent=SharedBookOutbox.ApplyIntent(b.operation,out.baseline(id)!!,
                        SharedBookOutbox.Baseline(SharedBookOutbox.State(1,2),review.remoteFingerprint))
                    // Simulate interruption before ledger commit.
                    out.prepareRemote(id,intent)
                    assertEquals(SharedBookApplyCoordinator.Recovery.CANCELED,
                        SharedBookApplyCoordinator(ledger,out).recover(id))
                    assertEquals(1000L,LedgerStore.balance(ledger.entries(),"c1"))
                    try {
                        SharedBookApplyCoordinator(ledger,out).apply(id,review,key,RecoveryVault(root)) {
                            throw IOException("interrupted after ledger commit")
                        }
                        fail("Missing interruption")
                    } catch(_:IOException) {}
                    assertEquals(intent,out.intent(id))
                    assertEquals(SharedBookOutbox.State(1,1),out.state(id))
                    assertEquals(700L,LedgerStore.balance(ledger.entries(),"c1"))
                    try { out.enqueue(id,payload);fail("Upload during recovery") } catch(_:IllegalStateException) {}
                    // Edits made after the financial commit must survive finalization.
                    ledger.addClient("After commit","")
                }
            }
            LedgerStore(c,name).use { ledger ->
                SharedBookOutbox(c,queue).use { out ->
                    val dirty=ledger.exportJson()
                    val marker=out.intent(id)!!
                    val coordinator=SharedBookApplyCoordinator(ledger,out)
                    assertEquals(SharedBookApplyCoordinator.Recovery.FINISHED,coordinator.recover(id))
                    assertEquals(SharedBookApplyCoordinator.Recovery.IDLE,coordinator.recover(id))
                    assertEquals(marker.after,out.baseline(id))
                    assertEquals(SharedBookOutbox.State(1,2),out.state(id))
                    assertNull(out.intent(id))
                    assertEquals(dirty,ledger.exportJson())
                    assertNotEquals(marker.after.fingerprint,SharedBookGuardedApply.fingerprint(ledger))
                    assertEquals(700L,LedgerStore.balance(ledger.entries(),"c1"))
                    assertEquals(2,ledger.clients().size)
                }
            }
        } finally {
            key.fill(0);c.deleteDatabase(name)
            SQLiteDatabase.deleteDatabase(File(c.noBackupFilesDir,queue))
            root.deleteRecursively()
        }
    }

    @Test fun upgradesExistingV1OutboxWithoutDroppingPending() {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        val name="test-journal-upgrade-${UUID.randomUUID()}.db"
        val file=File(c.noBackupFilesDir,name)
        val id=SharedBookOutbox.Identity(UUID.randomUUID(),UUID.randomUUID())
        val key=SharedBookCipher.newBookKey()
        val binding=SharedBookCipher.Binding(id.book,1,UUID.randomUUID(),0)
        val payload=SharedBookCipher.seal(byteArrayOf(7),key,binding)
        try {
            SharedBookOutbox(c,name).use { out ->
                out.initialize(id,1,0);out.enqueue(id,payload)
                // Reconstruct the exact v1 schema by removing only the two added tables.
                out.writableDatabase.execSQL("DROP TABLE conflict_apply")
                out.writableDatabase.execSQL("DROP TABLE remote_apply")
                out.writableDatabase.execSQL("DROP TABLE baseline")
                out.writableDatabase.version=1
            }
            SharedBookOutbox(c,name).use { out ->
                assertEquals(3,out.writableDatabase.version)
                assertEquals(SharedBookOutbox.State(1,0),out.state(id))
                assertArrayEquals(payload,out.pending(id)!!.envelope)
                assertNull(out.baseline(id));assertNull(out.intent(id))
            }
        } finally { key.fill(0);SQLiteDatabase.deleteDatabase(file) }
    }
}
