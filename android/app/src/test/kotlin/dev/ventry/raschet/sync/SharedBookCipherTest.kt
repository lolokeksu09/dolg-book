package dev.ventry.raschet.sync

import java.util.UUID
import javax.crypto.AEADBadTagException
import org.junit.Assert.*
import org.junit.Test

class SharedBookCipherTest {
    private val binding = SharedBookCipher.Binding(UUID(1, 2), 1, UUID(3, 4), 0)
    private val key = ByteArray(32) { it.toByte() }

    @Test fun independentNonceAndRoundTrip() {
        val plain = "synthetic debt ledger".toByteArray()
        val first = SharedBookCipher.seal(plain, key, binding)
        val second = SharedBookCipher.seal(plain, key, binding)
        assertEquals(binding, SharedBookCipher.inspect(first))
        assertEquals(1L, binding.acceptedRevision)
        assertEquals(plain.size + SharedBookCipher.OVERHEAD, first.size)
        assertFalse(first.contentEquals(second))
        assertArrayEquals(plain, SharedBookCipher.open(first, key, binding))
        assertArrayEquals(plain, SharedBookCipher.open(second, key, binding))
    }

    @Test fun rejectsChangedContextEvenIfHeaderIsEditedToMatch() {
        val original = SharedBookCipher.seal(byteArrayOf(1,2,3), key, binding)
        for (other in listOf(binding.copy(book = UUID(7,8)), binding.copy(epoch = 2),
            binding.copy(operation = UUID(9,10)), binding.copy(baseRevision = 1))) {
            try { SharedBookCipher.open(original, key, other); fail("Context mismatch accepted") }
            catch (_: IllegalArgumentException) {}
            val modified = original.copyOf()
            // Copy an otherwise valid public header from an envelope sealed under the other context.
            val replacement = SharedBookCipher.seal(byteArrayOf(1,2,3), key, other)
            replacement.copyInto(modified, 0, 0, 52)
            assertEquals(other, SharedBookCipher.inspect(modified))
            try { SharedBookCipher.open(modified, key, other); fail("Forged context authenticated") }
            catch (_: AEADBadTagException) {}
        }
    }

    @Test fun rejectsWrongKeyCiphertextNonceAndFormat() {
        val original = SharedBookCipher.seal(byteArrayOf(42), key, binding)
        for (i in listOf(52, SharedBookCipher.HEADER, original.lastIndex)) {
            val modified = original.copyOf()
            modified[i] = (modified[i].toInt() xor 1).toByte()
            try { SharedBookCipher.open(modified, key, binding); fail("Tamper accepted") }
            catch (_: AEADBadTagException) {}
        }
        try { SharedBookCipher.open(original, ByteArray(32), binding); fail("Wrong key accepted") }
        catch (_: AEADBadTagException) {}
        for (bad in listOf(original.copyOf(SharedBookCipher.OVERHEAD), original.copyOf().apply { this[0] = 0 })) {
            try { SharedBookCipher.open(bad, key, binding); fail("Invalid envelope accepted") }
            catch (_: IllegalArgumentException) {}
        }
        try { SharedBookCipher.seal(ByteArray(SharedBookCipher.MAX_PLAIN + 1), key, binding); fail("Oversize accepted") }
        catch (_: IllegalArgumentException) {}
    }
}
