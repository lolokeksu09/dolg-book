package dev.ventry.raschet

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ventry.raschet.sync.SharedBookCipher
import dev.ventry.raschet.sync.SharedBookOutbox
import dev.ventry.raschet.sync.SharedBookPull
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SharedBookGuardedApplyInstrumentedTest {
    private fun book(debt:Long=1000,payment:Boolean=false):String {
        val pay=if(payment) """,{"id":"p1","clientId":"c1","type":"payment","amount":300,"date":"2026-01-02T12:00:00Z","due":"","note":""}""" else ""
        return """{"version":2,"clients":[{"id":"c1","name":"Тестовый клиент","phone":""}],"entries":[{"id":"d1","clientId":"c1","type":"debt","amount":$debt,"date":"2026-01-01T12:00:00Z","due":"","note":""}$pay]}"""
    }
    @Test fun conditionalRestorePreservesHistoryAndRecoveryPoint() {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        val name="test-sync-apply-${UUID.randomUUID()}.db"
        val root=File(c.cacheDir,"test-sync-recovery-${UUID.randomUUID()}")
        val key=SharedBookCipher.newBookKey()
        val id=UUID.randomUUID()
        val device=UUID.randomUUID()
        fun candidate(json:String):SharedBookPull.Result.Candidate {
            val binding=SharedBookCipher.Binding(id,1,UUID.randomUUID(),1)
            return SharedBookPull.Result.Candidate(SharedBookOutbox.State(1,1),binding,
                SharedBookCipher.seal(json.toByteArray(),key,binding))
        }
        fun rejected(block:()->Unit) {
            try { block();fail("Unsafe restore accepted") }
            catch(_:IllegalArgumentException) {}
            catch(_:IllegalStateException) {}
        }
        try {
            LedgerStore(c,name).use { ledger ->
                ledger.importJson(book())
                val original=ledger.exportJson()
                val baseline=SharedBookGuardedApply.Baseline(id,device,1,1,SharedBookGuardedApply.fingerprint(ledger))
                rejected { SharedBookGuardedApply.review(ledger,baseline,candidate(book(900)),key) }
                rejected { SharedBookGuardedApply.review(ledger,baseline,candidate(book(100,true)),key) }
                rejected { SharedBookGuardedApply.review(ledger,baseline,candidate("""{"version":2,"clients":[],"entries":[]}"""),key) }
                assertEquals(original,ledger.exportJson())
                val review=SharedBookGuardedApply.review(ledger,baseline,candidate(book(payment=true)),key)
                assertEquals(1,review.clients)
                assertEquals(2,review.operations)
                assertEquals(original,ledger.exportJson())

                // A failed recovery point must never mutate the financial book.
                val blocked=File(c.cacheDir,"test-sync-blocked-${UUID.randomUUID()}")
                blocked.writeText("not a directory")
                try {
                    try { SharedBookGuardedApply.apply(ledger,review,key,RecoveryVault(blocked));fail("Missing recovery guard") }
                    catch(_:java.io.IOException) {}
                    assertEquals(original,ledger.exportJson())
                } finally { blocked.delete() }

                // An edit after review invalidates the baseline instead of replacing local work.
                ledger.addClient("Новый локальный клиент","")
                val dirty=ledger.exportJson()
                rejected { SharedBookGuardedApply.apply(ledger,review,key,RecoveryVault(root)) }
                assertEquals(dirty,ledger.exportJson())
                assertFalse(root.exists())

                ledger.importJson(original)
                val vault=RecoveryVault(root)
                assertArrayEquals(intArrayOf(1,2),SharedBookGuardedApply.apply(ledger,review,key,vault))
                assertEquals(original,vault.readLatest())
                assertEquals(700L,LedgerStore.balance(ledger.entries(),"c1"))
                assertEquals(listOf("d1","p1"),ledger.entries().map { it.id })
                rejected { SharedBookGuardedApply.apply(ledger,review,key,vault) }
                assertEquals(700L,LedgerStore.balance(ledger.entries(),"c1"))
            }
        } finally {
            key.fill(0)
            c.deleteDatabase(name)
            root.deleteRecursively()
        }
    }
}
