package dev.ventry.raschet

import android.app.Application
import android.app.job.JobScheduler
import android.content.Context
import android.net.NetworkCapabilities
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ventry.raschet.cloud.*
import dev.ventry.raschet.license.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Isolated staging only. Same worker code, real TLS, Keystore, SQLite and JobScheduler. */
@RunWith(AndroidJUnit4::class)
class AutoBackupStagingTest {
    private val context=InstrumentationRegistry.getInstrumentation().targetContext
    private val app=context.applicationContext as Application
    private val database="ce03-auto-isolated.db"
    private val vault=AutoBackupVault(context)
    private val license=LicenseVault(context)
    private val scheduler=checkNotNull(context.getSystemService(JobScheduler::class.java))
    private val cloud by lazy { CloudStagingAcceptance.protocol() }
    private var loseReply=false

    private fun guard(){
        check(BuildConfig.APPLICATION_ID=="dev.ventry.raschet.licensedstaging")
        check(BuildConfig.LICENSE_REQUIRED && !BuildConfig.LICENSE_PUBLIC_PROFILE)
        check(BuildConfig.LICENSE_ORIGIN=="https://127.0.0.1:18444")
    }
    private fun access():LicenseManager.CloudCredential{
        val record=checkNotNull(license.read())
        check(record.pendingCode==null)
        EntitlementVerifier(BuildConfig.LICENSE_PUBLIC_KEY.unhex(32))
            .verify(checkNotNull(record.envelope),record.installation)
        return LicenseManager.CloudCredential(record.installation,record.refresh)
    }
    private fun engine()=AutoBackupEngine(
        credential={access()},
        list={_,credential->cloud.list(credential)},
        put={_,slot,version,bytes,credential->
            val result=cloud.put(slot,version,bytes,credential)
            if(loseReply)throw IOException("Synthetic lost acknowledgment after commit")
            result
        },
        snapshot={LedgerStore(context,database).use{CloudBookService.snapshot(it)}}
    )
    private fun assertJob(){
        val job=checkNotNull(scheduler.getPendingJob(AutoBackup.JOB))
        assertEquals(CloudBackupJob::class.java.name,job.service.className)
        assertTrue(job.isPersisted)
        assertTrue(job.isPeriodic)
        assertEquals(TimeUnit.HOURS.toMillis(24),job.intervalMillis)
        assertTrue(job.isRequireBatteryNotLow)
        assertTrue(checkNotNull(job.requiredNetwork).hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
    }
    private fun <T> password(action:(CharArray)->T):T{
        val value="CE03 synthetic recovery phrase".toCharArray()
        try{return action(value)}finally{value.fill('\u0000')}
    }
    private fun cleanup(){
        scheduler.cancel(AutoBackup.JOB);vault.clear();license.delete();context.deleteDatabase(database)
    }

    @Test fun prepareBeforeReboot(){
        guard()
        cleanup()
        val code=checkNotNull(InstrumentationRegistry.getArguments().getString("activation"))
        runBlocking{LicenseManager.activate(context,code)}
        val worker=engine()
        assertFalse(worker.status(context).enabled)
        assertNull(scheduler.getPendingJob(AutoBackup.JOB))
        LedgerStore(context,database).use{book->
            book.addClient("CE03 synthetic customer","")
            book.addEntry(book.clients().single().id,"debt",35000L,"","")
            val plain=CloudBookService.snapshot(book)
            try{
                password{pass->
                    val encrypted=CloudCipher.encrypt(plain,pass)
                    try{
                        cloud.put(1,null,encrypted,access())
                        cloud.put(2,null,encrypted,access())
                    }finally{encrypted.fill(0)}
                    worker.enable(app,book,null,pass)
                }
            }finally{plain.fill(0)}
        }
        assertJob()
        val before=cloud.list(access())
        assertEquals(listOf(1,2,3),before.map{it.slot})
        scheduler.cancel(AutoBackup.JOB)
        assertNull(scheduler.getPendingJob(AutoBackup.JOB))
        assertTrue(worker.status(context).enabled)
        assertJob()
        assertEquals(before,cloud.list(access()))
        // Leave the actual opt-in, job and SQLite state for the next process and boot.
    }

    @Test fun recoverAfterReboot(){
        guard()
        val worker=engine()
        try{
            runBlocking{LicenseManager.refresh(context)}
            assertTrue(LicenseManager.permits(context))
            assertTrue(worker.status(context).enabled)
            assertJob()
            val before=cloud.list(access())
            val cfg=checkNotNull(vault.read())
            try{
                assertEquals(before.last().version,cfg.version)
                password{assertArrayEquals(it,cfg.password)}
            }finally{cfg.clear()}
            worker.run(app){false}
            assertEquals(before,cloud.list(access()))
            LedgerStore(context,database).use{book->
                book.addEntry(book.clients().single().id,"payment",10000L,"","")
            }
            worker.run(app){true}
            assertEquals(before,cloud.list(access()))
            worker.run(app){false}
            val changed=cloud.list(access())
            assertEquals(before.take(2),changed.take(2))
            assertNotEquals(before.last().version,changed.last().version)
            val slot=changed.last()
            val sealed=cloud.read(3,slot.version,slot.size,slot.sha256,access())
            try{
                password{pass->
                    val decoded=CloudCipher.decrypt(sealed,pass)
                    try{
                        LedgerStore(context,database).use{book->
                            assertEquals(book.exportJson(),decoded.toString(Charsets.UTF_8))
                            assertEquals(25000L,LedgerStore.balance(book.entries(),book.clients().single().id))
                        }
                    }finally{decoded.fill(0)}
                }
            }finally{sealed.fill(0)}
            // Delivery commits, but the client never receives the acknowledgment.
            LedgerStore(context,database).use{book->
                book.addEntry(book.clients().single().id,"payment",5000L,"","")
            }
            loseReply=true
            worker.run(app){false}
            loseReply=false
            val uncertain=cloud.list(access())
            assertEquals(before.take(2),uncertain.take(2))
            assertNotEquals(changed.last().version,uncertain.last().version)
            val stale=checkNotNull(vault.read())
            try{assertEquals(changed.last().version,stale.version)}finally{stale.clear()}
            worker.run(app){false}
            assertFalse(worker.status(context).enabled)
            assertNull(scheduler.getPendingJob(AutoBackup.JOB))
            assertEquals(uncertain,cloud.list(access()))
            LedgerStore(context,database).use{book->
                assertEquals(20000L,LedgerStore.balance(book.entries(),book.clients().single().id))
                assertEquals(3,book.entries().size)
            }
        }finally{cleanup()}
    }
}
