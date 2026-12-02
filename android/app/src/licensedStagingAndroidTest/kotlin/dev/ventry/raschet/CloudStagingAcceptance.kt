package dev.ventry.raschet

import android.content.Context
import dev.ventry.raschet.cloud.AutoBackupPolicy
import dev.ventry.raschet.cloud.AutoBackupVault
import dev.ventry.raschet.cloud.CloudBackupClient
import dev.ventry.raschet.cloud.CloudBackupProtocol
import dev.ventry.raschet.cloud.CloudBookService
import dev.ventry.raschet.cloud.CloudCipher
import dev.ventry.raschet.cloud.CloudSlot
import dev.ventry.raschet.license.LicenseManager.CloudCredential
import org.junit.Assert.*
import java.net.URL
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/** Only compiled into the isolated licensed-staging instrumentation APK. */
internal object CloudStagingAcceptance {
    internal fun protocol():CloudBackupProtocol {
        check(BuildConfig.APPLICATION_ID=="dev.ventry.raschet.licensedstaging")
        check(BuildConfig.LICENSE_REQUIRED && !BuildConfig.LICENSE_PUBLIC_PROFILE)
        check(BuildConfig.LICENSE_ORIGIN=="https://127.0.0.1:18444")
        val raw=android.util.Base64.decode(BuildConfig.LICENSE_CA_DER,android.util.Base64.NO_WRAP)
        val ca=CertificateFactory.getInstance("X.509").generateCertificate(raw.inputStream())
        val trust=KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null,null);setCertificateEntry("ci-ca",ca)
        }
        val tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(trust)
        }
        val tls=SSLContext.getInstance("TLS").apply { init(null,tm.trustManagers,null) }.socketFactory
        return CloudBackupProtocol { path ->
            (URL(BuildConfig.LICENSE_ORIGIN+"/api/v1/backups/"+path).openConnection() as HttpsURLConnection)
                .apply { sslSocketFactory=tls } // platform hostname verification is retained
        }
    }

    private fun rejected(message:String, action:()->Unit) {
        try { action();fail("Expected cloud rejection") }
        catch(e:IllegalArgumentException) { assertTrue(e.message.orEmpty().contains(message)) }
    }

    private fun badTag(action:()->Unit) {
        try { action();fail("Unauthenticated ciphertext accepted") }
        catch(_:AEADBadTagException) {}
    }

    fun verify(context:Context,book:LedgerStore,installation:String,refresh:String) {
        val cloud=protocol()
        val credential=CloudCredential(installation,refresh)
        val database="cloud-acceptance-isolated.db"
        val password="CI only recovery phrase 2026".toCharArray()
        val wrongPassword="CI only incorrect phrase 2026".toCharArray()
        val plain=CloudBookService.snapshot(book)
        val sealed=CloudCipher.encrypt(plain,password)
        val expectedJson=plain.toString(Charsets.UTF_8)
        val vault=AutoBackupVault(context)
        context.deleteDatabase(database)
        vault.clear()
        try {
            // The real application entry point remains closed in staging.
            rejected("Облако недоступно"){CloudBackupClient.list(context)}
            assertTrue(cloud.list(credential).isEmpty())
            rejected("доступ пока недоступны"){
                cloud.list(CloudCredential(UUID.randomUUID().toString(),refresh))
            }
            val first=cloud.put(1,null,sealed,credential)
            val second=cloud.put(2,null,sealed,credential)
            val auto=cloud.put(3,null,sealed,credential)
            assertEquals(listOf(first,second,auto),cloud.list(credential))
            rejected("Копия изменилась"){cloud.put(1,null,sealed,credential)}
            assertEquals(listOf(first,second,auto),cloud.list(credential))

            fun download(slot:CloudSlot)=cloud.read(slot.slot,slot.version,slot.size,slot.sha256,credential)
            val downloaded=download(first)
            try {
                assertArrayEquals(sealed,downloaded)
                LedgerStore(context,database).use { restored ->
                    restored.addClient("Изолированная исходная книга","")
                    val before=restored.exportJson()
                    badTag { CloudCipher.decrypt(downloaded,wrongPassword).fill(0) }
                    val damaged=downloaded.copyOf()
                    damaged[damaged.lastIndex]=(damaged.last().toInt() xor 1).toByte()
                    try { badTag { CloudCipher.decrypt(damaged,password).fill(0) } }
                    finally { damaged.fill(0) }
                    assertEquals(before,restored.exportJson())
                    val decrypted=CloudCipher.decrypt(downloaded,password)
                    try {
                        assertArrayEquals(plain,decrypted)
                        restored.importJson(decrypted.toString(Charsets.UTF_8))
                        assertEquals(expectedJson,restored.exportJson())
                        val id=restored.clients().single().id
                        assertTrue(ClientDirectory(restored).favorite(id))
                        assertEquals(25000L,ClientDirectory(restored).debtLimit(id))
                        assertEquals(10000L,LedgerStore.balance(restored.entriesForClient(id),id))
                    } finally { decrypted.fill(0) }
                }
                LedgerStore(context,database).use { reopened ->
                    assertEquals(expectedJson,reopened.exportJson())
                }
                rejected("Целостность"){cloud.read(1,first.version,first.size,"0".repeat(64),credential)}
            } finally { downloaded.fill(0) }

            // Slot 3 version is pinned by the real Android Keystore record.
            val cfg=AutoBackupVault.Config("ci-binding",auto.version,"ci-hash",password.copyOf())
            try { vault.write(cfg) } finally { cfg.clear() }
            val reopened=checkNotNull(AutoBackupVault(context).read())
            try {
                assertEquals(auto.version,reopened.version)
                assertArrayEquals(password,reopened.password)
                assertEquals(AutoBackupPolicy.Action.SKIP,AutoBackupPolicy.decide(
                    reopened.binding,"ci-binding",reopened.version,auto.version,reopened.hash,"ci-hash"))
                val updated=cloud.put(3,auto.version,sealed,credential)
                assertEquals(AutoBackupPolicy.Action.STOP,AutoBackupPolicy.decide(
                    reopened.binding,"ci-binding",reopened.version,updated.version,reopened.hash,"new-hash"))
                rejected("Копия изменилась"){cloud.put(3,auto.version,sealed,credential)}
                assertEquals(listOf(first,second,updated),cloud.list(credential))
                val third=download(updated)
                try { assertArrayEquals(sealed,third) } finally { third.fill(0) }
            } finally { reopened.clear() }
            vault.clear()
            assertFalse(AutoBackupVault(context).exists())
            assertNull(AutoBackupVault(context).read())
            val keys=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            assertFalse(keys.containsAlias("raschet.cloud.auto.v1"))
            assertEquals(3,cloud.list(credential).size) // disabling local storage never removes slots
        } finally {
            vault.clear();context.deleteDatabase(database)
            password.fill('\u0000');wrongPassword.fill('\u0000');plain.fill(0);sealed.fill(0)
        }
    }
}
