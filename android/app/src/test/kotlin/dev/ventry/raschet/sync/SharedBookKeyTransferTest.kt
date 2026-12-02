package dev.ventry.raschet.sync

import java.security.KeyPair
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class SharedBookKeyTransferTest {
    @Test fun transferAuthenticatesContextAndTrustedKeys() {
        val sender = SharedBookKeyTransfer.newSigningKey()
        val recipient = SharedBookKeyTransfer.newRecipientKey()
        val other = SharedBookKeyTransfer.newRecipientKey()
        val attacker = SharedBookKeyTransfer.newSigningKey()
        val c = SharedBookKeyTransfer.Context(UUID(1,2), UUID(3,4), UUID(5,6), 1, UUID(7,8))
        val key = ByteArray(32) { it.toByte() }
        val packet = SharedBookKeyTransfer.seal(key,c,sender,recipient.public)
        assertArrayEquals(key,SharedBookKeyTransfer.open(packet,c,sender.public,recipient))
        assertFalse(packet.contentEquals(SharedBookKeyTransfer.seal(key,c,sender,recipient.public)))
        fun rejected(action: () -> Unit) {
            try { action(); fail("Untrusted transfer accepted") }
            catch (_: IllegalArgumentException) {}
            catch (_: java.security.GeneralSecurityException) {}
        }
        rejected { SharedBookKeyTransfer.open(packet,c,sender.public,other) }
        rejected { SharedBookKeyTransfer.open(packet,c,attacker.public,recipient) }
        rejected { SharedBookKeyTransfer.open(packet,c,sender.public,KeyPair(recipient.public,other.private)) }
        for (changed in listOf(c.copy(book=UUID(9,10)), c.copy(sender=UUID(11,12)),
            c.copy(recipient=UUID(13,14)), c.copy(epoch=2), c.copy(transfer=UUID(15,16)))) {
            rejected { SharedBookKeyTransfer.open(packet,changed,sender.public,recipient) }
        }
        for (position in listOf(0, 76, 108, 140, 523, packet.lastIndex)) {
            val corrupted = packet.copyOf()
            corrupted[position] = (corrupted[position].toInt() xor 1).toByte()
            rejected { SharedBookKeyTransfer.open(corrupted,c,sender.public,recipient) }
        }
        rejected { SharedBookKeyTransfer.open(packet.copyOf(packet.size-1),c,sender.public,recipient) }
        // A correctly signed packet from an untrusted sender is still not authorized.
        val forged = SharedBookKeyTransfer.seal(key,c,attacker,recipient.public)
        rejected { SharedBookKeyTransfer.open(forged,c,sender.public,recipient) }
    }
}
