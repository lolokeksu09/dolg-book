package dev.ventry.raschet.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SharedBookKeyTransferInstrumentedTest {
    @Test fun authenticatedTransferCanEnrollRecipientAndOpenVsb1() {
        val sender = SharedBookKeyTransfer.newSigningKey()
        val recipient = SharedBookKeyTransfer.newRecipientKey()
        val context = SharedBookKeyTransfer.Context(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),2,UUID.randomUUID())
        val key = SharedBookCipher.newBookKey()
        val token = ByteArray(32) { 7 }
        val id = SharedBookSecretVault.Identity(context.book,context.recipient,context.epoch)
        val vault = SharedBookSecretVault(InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            val transfer = SharedBookKeyTransfer.seal(key,context,sender,recipient.public)
            val received = SharedBookKeyTransfer.open(transfer,context,sender.public,recipient)
            SharedBookSecretVault.Secrets(received,token.copyOf()).use { vault.enroll(id,it) }
            val binding = SharedBookCipher.Binding(context.book,context.epoch,UUID.randomUUID(),0)
            val plain = "synthetic two-device transfer".toByteArray()
            val envelope = SharedBookCipher.seal(plain,key,binding)
            vault.read(id)!!.use { secrets ->
                assertArrayEquals(plain,SharedBookCipher.open(envelope,secrets.bookKey,binding))
            }
        } finally { vault.forget(id); key.fill(0); token.fill(0) }
    }
}
