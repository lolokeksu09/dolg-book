package dev.ventry.raschet.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SharedBookSecretVaultInstrumentedTest {
    @Test fun independentEpochsPersistAndCorruptionFailsClosed() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val first = SharedBookSecretVault.Identity(UUID.randomUUID(), UUID.randomUUID(), 1)
        val next = first.copy(epoch = 2)
        val vault = SharedBookSecretVault(context)
        val a = SharedBookCipher.newBookKey()
        val b = SharedBookCipher.newBookKey()
        val token = ByteArray(32) { 0x6a }
        try {
            assertNull(vault.read(first))
            SharedBookSecretVault.Secrets(a.copyOf(), token.copyOf()).use { vault.enroll(first, it) }
            SharedBookSecretVault.Secrets(b.copyOf(), token.copyOf()).use { vault.enroll(next, it) }
            SharedBookSecretVault(context).read(first)!!.use {
                assertArrayEquals(a, it.bookKey)
                assertArrayEquals(token, it.deviceToken)
            }
            SharedBookSecretVault(context).read(next)!!.use { assertArrayEquals(b, it.bookKey) }
            SharedBookSecretVault.Secrets(b.copyOf(), token.copyOf()).use {
                try { vault.enroll(first, it); fail("Epoch replaced") }
                catch (_: IllegalStateException) {}
            }
            val file = File(context.noBackupFilesDir, "shared-book-v1/" + first.suffix + ".bin")
            assertEquals(92L, file.length())
            val original = file.readBytes()
            assertFalse(original.copyOfRange(12, 44).contentEquals(a))
            // Corruption must not create a fresh key or expose unauthenticated material.
            val damaged = original.copyOf()
            damaged[damaged.lastIndex] = (damaged.last().toInt() xor 1).toByte()
            file.writeBytes(damaged)
            try { vault.read(first)?.close(); fail("Corrupt vault accepted") }
            catch (_: javax.crypto.AEADBadTagException) {}
            file.writeBytes(original)
            vault.read(first)!!.use { assertArrayEquals(a, it.bookKey) }
            vault.forget(next)
            assertNull(vault.read(next))
            vault.read(first)!!.use { assertArrayEquals(a, it.bookKey) }
        } finally { vault.forget(first); vault.forget(next); a.fill(0); b.fill(0); token.fill(0) }
    }
}
