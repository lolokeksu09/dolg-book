package dev.ventry.raschet.sync

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ventry.raschet.LedgerStore
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SharedBookFinancialReviewInstrumentedTest {
    @Test fun validatesFinancialHistoryWithoutMutatingRealLedgerOrRevision() {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        val suffix=UUID.randomUUID().toString()
        val name="test-review-$suffix.db"
        val ledgerName="test-review-ledger-$suffix.db"
        val id=SharedBookOutbox.Identity(UUID.randomUUID(),UUID.randomUUID())
        val identity=SharedBookSecretVault.Identity(id.book,id.device,1)
        val vault=SharedBookSecretVault(c)
        val key=SharedBookCipher.newBookKey()
        val token=ByteArray(32){7}
        val binding=SharedBookCipher.Binding(id.book,1,UUID.randomUUID(),1)
        val clients="""{"id":"c","name":"Тест","phone":""}"""
        val debt="""{"id":"d","clientId":"c","type":"debt","amount":10000,"date":"2026-12-01T12:00:00Z","due":"","note":""}"""
        val payment="""{"id":"p","clientId":"c","type":"payment","amount":5000,"date":"2026-12-02T12:00:00Z","due":"","note":""}"""
        fun json(entries:String)="""{"version":2,"clients":[$clients],"entries":[$entries]}"""
        try {
            SharedBookSecretVault.Secrets(key.copyOf(),token.copyOf()).use{vault.enroll(identity,it)}
            LedgerStore(c,ledgerName).use { ledger ->
                ledger.importJson(json(debt))
                val before=ledger.exportJson()
                SharedBookOutbox(c,name).use { box ->
                    box.initialize(id,1,1)
                    val review=SharedBookFinancialReview(box,vault)
                    fun candidate(source:String):SharedBookPull.Result.Candidate=
                        SharedBookPull.Result.Candidate(SharedBookOutbox.State(1,1),binding,
                            SharedBookCipher.seal(source.toByteArray(),key,binding))
                    val appended=review.review(id,candidate(json("$debt,$payment")),ledger) as SharedBookFinancialReview.Result.Preview
                    assertEquals(SharedBookFinancialReview.History.APPEND_ONLY,appended.history)
                    assertEquals(1,appended.localOperations)
                    assertEquals(2,appended.remoteOperations)
                    assertTrue(appended.portableContentChanged)
                    val same=review.review(id,candidate(json(debt)),ledger) as SharedBookFinancialReview.Result.Preview
                    assertEquals(SharedBookFinancialReview.History.IDENTICAL,same.history)
                    assertFalse(same.portableContentChanged)
                    assertArrayEquals(same.localFingerprint(),same.remoteFingerprint())
                    val replaced=review.review(id,candidate(json(debt.replace("10000","9000"))),ledger) as SharedBookFinancialReview.Result.Preview
                    assertEquals(SharedBookFinancialReview.History.DIVERGENT,replaced.history)
                    assertEquals(SharedBookFinancialReview.Result.InvalidSnapshot,
                        review.review(id,candidate(json("$debt,${payment.replace("5000","15000")}")),ledger))
                    assertEquals(SharedBookFinancialReview.Result.InvalidSnapshot,
                        review.review(id,candidate(json("$debt,$debt")),ledger))
                    assertEquals(before,ledger.exportJson())
                    assertEquals(SharedBookOutbox.State(1,1),box.state(id))
                    val pending=SharedBookCipher.seal(before.toByteArray(),key,binding.copy(operation=UUID.randomUUID()))
                    box.enqueue(id,pending)
                    assertEquals(SharedBookFinancialReview.Result.StateChanged,
                        review.review(id,candidate(json("$debt,$payment")),ledger))
                    assertArrayEquals(pending,box.pending(id)!!.envelope)
                    assertEquals(before,ledger.exportJson())
                }
            }
        } finally {
            key.fill(0);token.fill(0);vault.forget(identity)
            SQLiteDatabase.deleteDatabase(File(c.noBackupFilesDir,name))
            c.deleteDatabase(ledgerName)
        }
    }
}
