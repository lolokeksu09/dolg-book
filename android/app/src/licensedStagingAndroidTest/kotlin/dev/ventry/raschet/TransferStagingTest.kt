package dev.ventry.raschet

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ventry.raschet.cloud.CloudBookService
import dev.ventry.raschet.cloud.CloudCipher
import dev.ventry.raschet.license.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Three explicitly ordered instrumentation invocations on isolated staging.
 * A fresh installation ID and separate SQLite books simulate a second installation,
 * not a second physical phone. Only the normal encrypted vault crosses processes.
 */
@RunWith(AndroidJUnit4::class)
class TransferStagingTest {
    private val context=InstrumentationRegistry.getInstrumentation().targetContext
    private val arguments=InstrumentationRegistry.getArguments()
    private val vault=LicenseVault(context)
    private val cloud by lazy { CloudStagingAcceptance.protocol() }
    private val verifier by lazy { EntitlementVerifier(BuildConfig.LICENSE_PUBLIC_KEY.unhex(32)) }
    private val oldDb="ce02-old-installation.db"
    private val newDb="ce02-new-installation.db"

    private fun guard() {
        check(BuildConfig.APPLICATION_ID=="dev.ventry.raschet.licensedstaging")
        check(BuildConfig.LICENSE_REQUIRED && !BuildConfig.LICENSE_PUBLIC_PROFILE)
        check(BuildConfig.LICENSE_ORIGIN=="https://127.0.0.1:18444")
    }
    private fun claims(record:Record)=verifier.verify(checkNotNull(record.envelope),record.installation)
    private fun credential(record:Record)=LicenseManager.CloudCredential(record.installation,record.refresh)
    private fun subscription()=checkNotNull(arguments.getString("subscription")).uuid()
    private fun activation()=checkNotNull(arguments.getString("activation")).also { require(it.token()) }
    private fun denied(message:String,action:()->Unit) {
        try { action();fail("Expected rejection") }
        catch(e:IllegalArgumentException) { assertTrue(e.message.orEmpty().contains(message)) }
    }
    private fun <T> passphrase(action:(CharArray)->T):T {
        val password="CE02 synthetic recovery phrase".toCharArray()
        try { return action(password) } finally { password.fill('\u0000') }
    }
    private fun assertBook(book:LedgerStore) {
        val id=book.clients().single().id
        assertEquals(2,book.entriesForClient(id).size)
        assertEquals(25000L,LedgerStore.balance(book.entriesForClient(id),id))
    }

    @Test fun prepareOldInstallation() {
        guard()
        vault.delete()
        context.deleteDatabase(oldDb)
        context.deleteDatabase(newDb)
        runBlocking { LicenseManager.activate(context,activation()) }
        val record=checkNotNull(vault.read())
        assertEquals(subscription(),claims(record).subscription)
        assertTrue(LicenseManager.permits(context))
        val access=credential(record)
        assertTrue(cloud.list(access).isEmpty())
        LedgerStore(context,oldDb).use { book ->
            book.addClient("CE02 synthetic customer","")
            val id=book.clients().single().id
            book.addEntry(id,"debt",35000L,"","")
            book.addEntry(id,"payment",10000L,"","")
            ClientDirectory(book).favorite(id,true)
            ClientDirectory(book).setDebtLimit(id,40000L)
            assertBook(book)
            val snapshot=CloudBookService.snapshot(book)
            try {
                passphrase { password ->
                    for(slot in 1..3) {
                        val envelope=CloudCipher.encrypt(snapshot,password)
                        try { cloud.put(slot,null,envelope,access) }
                        finally { envelope.fill(0) }
                    }
                }
            } finally { snapshot.fill(0) }
        }
        assertEquals(listOf(1,2,3),cloud.list(access).map { it.slot })
        // Leave only test books and the normal encrypted vault for the next invocation.
    }

    @Test fun transferToNewInstallation() {
        guard()
        val old=checkNotNull(vault.read())
        val oldClaims=claims(old)
        val oldAccess=credential(old)
        val slots=cloud.list(oldAccess)
        assertEquals(listOf(1,2,3),slots.map { it.slot })
        val original=LedgerStore(context,oldDb).use { book -> assertBook(book);book.exportJson() }
        vault.delete() // simulate fresh installation identity; not a device wipe
        assertFalse(LicenseManager.permits(context))
        runBlocking { LicenseManager.activate(context,activation()) }
        val current=checkNotNull(vault.read())
        val currentClaims=claims(current)
        assertTrue(old.installation!=current.installation)
        assertTrue(old.refresh!=current.refresh)
        assertEquals(subscription(),currentClaims.subscription)
        assertEquals(oldClaims.subscription,currentClaims.subscription)
        assertEquals(oldClaims.validUntil,currentClaims.validUntil)
        assertTrue(LicenseManager.permits(context))
        val newAccess=credential(current)
        assertEquals(slots,cloud.list(newAccess))
        denied("доступ пока недоступны"){cloud.list(oldAccess)}
        val first=slots.first()
        denied("доступ пока недоступны"){cloud.read(first.slot,first.version,first.size,first.sha256,oldAccess)}
        val encrypted=cloud.read(first.slot,first.version,first.size,first.sha256,newAccess)
        try {
            denied("доступ пока недоступны"){cloud.put(1,first.version,encrypted,oldAccess)}
            passphrase { password ->
                val decoded=CloudCipher.decrypt(encrypted,password)
                try {
                    assertEquals(original,decoded.toString(Charsets.UTF_8))
                    LedgerStore(context,newDb).use { book ->
                        assertTrue(book.clients().isEmpty())
                        book.importJson(decoded.toString(Charsets.UTF_8))
                        assertBook(book)
                        val id=book.clients().single().id
                        assertTrue(ClientDirectory(book).favorite(id))
                        assertEquals(40000L,ClientDirectory(book).debtLimit(id))
                        assertEquals(original,book.exportJson())
                    }
                } finally { decoded.fill(0) }
            }
        } finally { encrypted.fill(0) }
        // An already-issued offline lease can remain valid until its bounded deadline.
        // On the next online refresh, explicit revocation must invalidate local debt access.
        vault.write(old)
        try {
            assertTrue(LicenseManager.permits(context))
            try { runBlocking { LicenseManager.refresh(context) };fail("Old binding refreshed") }
            catch(_:LicenseManager.Denied) {}
            assertFalse(LicenseManager.permits(context))
            LedgerStore(context,oldDb).use { book ->
                denied("подписка"){book.addEntry(book.clients().single().id,"debt",100L,"","")}
                assertEquals(original,book.exportJson())
            }
        } finally { vault.write(current) }
        assertTrue(LicenseManager.permits(context))
        LedgerStore(context,newDb).use { book -> assertBook(book);assertEquals(original,book.exportJson()) }
        assertEquals(slots,cloud.list(newAccess))
    }

    @Test fun expiredNewInstallation() {
        guard()
        try {
            val current=checkNotNull(vault.read())
            assertEquals(subscription(),claims(current).subscription)
            runBlocking { LicenseManager.refresh(context) }
            val expired=checkNotNull(vault.read())
            assertFalse(claims(expired).allowed)
            assertFalse(LicenseManager.permits(context))
            val access=credential(expired)
            val slots=cloud.list(access)
            assertEquals(listOf(1,2,3),slots.map { it.slot })
            val first=slots.first()
            val encrypted=cloud.read(first.slot,first.version,first.size,first.sha256,access)
            try {
                denied("Срок подписки закончился"){cloud.put(1,first.version,encrypted,access)}
                passphrase { password ->
                    val decoded=CloudCipher.decrypt(encrypted,password)
                    try {
                        LedgerStore(context,newDb).use { book ->
                            assertBook(book)
                            val before=book.exportJson()
                            assertEquals(before,decoded.toString(Charsets.UTF_8))
                            val id=book.clients().single().id
                            denied("подписка"){book.addEntry(id,"debt",100L,"","")}
                            assertEquals(before,book.exportJson())
                            book.addEntry(id,"payment",5000L,"","")
                            assertEquals(20000L,LedgerStore.balance(book.entriesForClient(id),id))
                            assertEquals(3,book.entriesForClient(id).size)
                            assertTrue(book.exportJson().isNotBlank())
                        }
                    } finally { decoded.fill(0) }
                }
            } finally { encrypted.fill(0) }
            assertEquals(slots,cloud.list(access))
            LedgerStore(context,oldDb).use { assertBook(it) }
        } finally {
            vault.delete()
            context.deleteDatabase(oldDb)
            context.deleteDatabase(newDb)
        }
    }
}
