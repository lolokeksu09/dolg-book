package dev.ventry.raschet.sync

import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** VSB1 is distinct from VRB1 backup encryption. Only authenticated plaintext may reach an importer. */
internal object SharedBookCipher {
    const val MAX = 16 * 1024 * 1024
    const val HEADER = 64
    const val OVERHEAD = HEADER + 16
    const val MAX_PLAIN = MAX - OVERHEAD
    private val magic = byteArrayOf(86, 83, 66, 49)
    private val random = SecureRandom()
    private val nil = UUID(0L, 0L)

    data class Binding(val book: UUID, val epoch: Long, val operation: UUID, val baseRevision: Long) {
        init {
            require(book != nil && operation != nil && epoch > 0 && baseRevision in 0 until Long.MAX_VALUE)
        }
        val acceptedRevision: Long get() = baseRevision + 1
    }

    fun newBookKey(): ByteArray = ByteArray(32).also(random::nextBytes)

    private fun header(binding: Binding, nonce: ByteArray): ByteArray {
        require(nonce.size == 12)
        return ByteBuffer.allocate(HEADER).put(magic)
            .putLong(binding.book.mostSignificantBits).putLong(binding.book.leastSignificantBits)
            .putLong(binding.epoch)
            .putLong(binding.operation.mostSignificantBits).putLong(binding.operation.leastSignificantBits)
            .putLong(binding.baseRevision).put(nonce).array()
    }

    /** Untrusted routing metadata, not proof of authenticity or permission to change epochs. */
    fun inspect(envelope: ByteArray): Binding {
        require(envelope.size in OVERHEAD + 1..MAX && envelope.copyOfRange(0, 4).contentEquals(magic))
        val input = ByteBuffer.wrap(envelope)
        input.position(4)
        return Binding(UUID(input.long, input.long), input.long, UUID(input.long, input.long), input.long)
    }

    private fun cipher(mode: Int, key: ByteArray, header: ByteArray): Cipher {
        require(key.size == 32)
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, header.copyOfRange(52, HEADER)))
            updateAAD(header)
        }
    }

    /** Create once per outbox operation; retries must reuse the identical resulting bytes. */
    fun seal(plain: ByteArray, key: ByteArray, binding: Binding): ByteArray {
        require(plain.size in 1..MAX_PLAIN)
        val header = header(binding, ByteArray(12).also(random::nextBytes))
        return header + cipher(Cipher.ENCRYPT_MODE, key, header).doFinal(plain)
    }

    /** Caller supplies trusted book, epoch, operation and revision binding. */
    fun open(envelope: ByteArray, key: ByteArray, expected: Binding): ByteArray {
        require(inspect(envelope) == expected) { "Snapshot binding mismatch." }
        val header = envelope.copyOfRange(0, HEADER)
        return cipher(Cipher.DECRYPT_MODE, key, header).doFinal(envelope, HEADER, envelope.size - HEADER)
    }
}
