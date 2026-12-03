package dev.ventry.raschet.sync

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.DataInputStream
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Device-local wrapping only. Provisioning, active epoch selection and server revocation are external.
 * No backup, license, or recovery passphrase is reused. Never silently replace an enrolled epoch.
 */
internal class SharedBookSecretVault(context: Context, private val purpose:Purpose=Purpose.ACTIVE) {
    enum class Purpose(val namespace:String) { ACTIVE("shared-book-v1"), ENROLLMENT("shared-book-enrollment-v1"), ROTATION_OWNER("shared-book-rotation-owner-v1"), ROTATION_RECEIVED("shared-book-rotation-received-v1") }
    private val root = File(context.noBackupFilesDir, purpose.namespace)

    data class Identity(val book: UUID, val device: UUID, val epoch: Long) {
        init { require(book != UUID(0, 0) && device != UUID(0, 0) && epoch > 0) }
        internal val suffix: String get() = "$book-$device-$epoch"
    }

    class Secrets(val bookKey: ByteArray, val deviceToken: ByteArray) : AutoCloseable {
        init { require(bookKey.size == 32 && deviceToken.size == 32) }
        override fun close() { bookKey.fill(0); deviceToken.fill(0) }
        override fun toString() = "SharedBookSecrets(redacted)"
    }

    companion object {
        private val lock = Any()
        private const val SIZE = 12 + 64 + 16
    }

    private fun alias(id: Identity) = (when(purpose) {
        Purpose.ACTIVE -> "raschet.shared-book.v1."
        Purpose.ENROLLMENT -> "raschet.shared-book.enrollment.v1."
        Purpose.ROTATION_OWNER -> "raschet.shared-book.rotation.owner.v1."
        Purpose.ROTATION_RECEIVED -> "raschet.shared-book.rotation.received.v1."
    }) + id.suffix
    private fun file(id: Identity) = AtomicFile(File(root, id.suffix + ".bin"))
    private fun exists(file: AtomicFile) = file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()

    private fun key(id: Identity, create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val name = alias(id)
        (store.getKey(name, null) as? SecretKey)?.let { return it }
        check(create) { "Shared book wrapping key unavailable." }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()
    }

    /** Caller must have already authenticated provisioning; supplied arrays remain caller-owned. */
    fun enroll(id: Identity, secrets: Secrets) = synchronized(lock) {
        val file = file(id)
        check(!exists(file)) { "Shared book epoch already enrolled." }
        check(root.isDirectory || root.mkdirs()) { "Shared book vault unavailable." }
        val plain = secrets.bookKey + secrets.deviceToken
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val encrypted = try {
            cipher.init(Cipher.ENCRYPT_MODE, key(id, true))
            require(cipher.iv.size == 12)
            cipher.updateAAD(alias(id).toByteArray(Charsets.UTF_8))
            cipher.iv + cipher.doFinal(plain)
        } finally { plain.fill(0) }
        require(encrypted.size == SIZE)
        val output = file.startWrite()
        try { output.write(encrypted); file.finishWrite(output) }
        catch (e: Exception) { file.failWrite(output); throw e }
        finally { encrypted.fill(0) }
    }

    fun read(id: Identity): Secrets? = synchronized(lock) {
        val file = file(id)
        if (!exists(file)) return@synchronized null
        val encrypted = ByteArray(SIZE)
        try {
            DataInputStream(file.openRead()).use {
                it.readFully(encrypted)
                require(it.read() == -1) { "Invalid shared book vault size." }
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(id, false), GCMParameterSpec(128, encrypted.copyOfRange(0, 12)))
            cipher.updateAAD(alias(id).toByteArray(Charsets.UTF_8))
            val plain = cipher.doFinal(encrypted, 12, SIZE - 12)
            try {
                require(plain.size == 64)
                Secrets(plain.copyOfRange(0, 32), plain.copyOfRange(32, 64))
            } finally { plain.fill(0) }
        } finally { encrypted.fill(0) }
    }

    /** Explicitly forget only this local identity, never a book or a remote copy.
     * Caller must ensure a recoverable authorized key exists before using this in production.
     */
    fun forget(id: Identity) = synchronized(lock) {
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias(id)) }
        file(id).delete()
    }
}
