package dev.ventry.raschet.sync

import java.nio.ByteBuffer
import java.security.AlgorithmParameters
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECKey
import java.security.interfaces.RSAKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.MGF1ParameterSpec
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

/** VKT1 isolated key-transfer primitive. Trusted public keys and expected context MUST come
 * from an independently authenticated enrollment, never from the packet or an untrusted relay.
 * No device registration, persistence, transport, or key-epoch activation is performed here.
 */
internal object SharedBookKeyTransfer {
    private val magic = byteArrayOf(86, 75, 84, 49)
    private val nil = UUID(0, 0)
    private const val RSA_BYTES = 384
    private const val HEADER = 140
    private const val SIGNED_BYTES = HEADER + RSA_BYTES
    private const val MAX_SIGNATURE = 80
    private val oaep = OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT)
    private val p256 by lazy {
        AlgorithmParameters.getInstance("EC").apply {
            init(ECGenParameterSpec("secp256r1"))
        }.getParameterSpec(ECParameterSpec::class.java)
    }

    data class Context(val book: UUID, val sender: UUID, val recipient: UUID, val epoch: Long, val transfer: UUID) {
        init {
            require(listOf(book, sender, recipient, transfer).none { it == nil } && sender != recipient && epoch > 0)
        }
    }

    // Software keys are deliberately used only in isolated acceptance. Production enrollment
    // must choose hardware/provider-compatible keys and verify identity before trusting pins.
    fun newRecipientKey(): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(3072) }.generateKeyPair()
    fun newSigningKey(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    fun fingerprint(key: PublicKey): ByteArray = MessageDigest.getInstance("SHA-256").digest(
        requireNotNull(key.encoded) { "Public key encoding required." }
    )

    private fun checkRsa(key: java.security.Key) {
        require(key is RSAKey && key.modulus.bitLength() == RSA_BYTES * 8) { "RSA-3072 required." }
    }

    private fun checkEc(key: java.security.Key) {
        require(key is ECKey)
        val p = key.params
        require(p.curve == p256.curve && p.generator == p256.generator &&
            p.order == p256.order && p.cofactor == p256.cofactor) { "P-256 required." }
    }

    private fun header(context: Context, sender: PublicKey, recipient: PublicKey): ByteArray {
        checkEc(sender)
        checkRsa(recipient)
        val buffer = ByteBuffer.allocate(HEADER).put(magic)
        fun uuid(value: UUID) { buffer.putLong(value.mostSignificantBits).putLong(value.leastSignificantBits) }
        uuid(context.book); uuid(context.sender); uuid(context.recipient); buffer.putLong(context.epoch); uuid(context.transfer)
        buffer.put(fingerprint(sender)).put(fingerprint(recipient))
        return buffer.array()
    }

    private fun rsa(mode: Int, key: java.security.Key) = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding").apply {
        init(mode, key, oaep)
    }

    /** The caller supplies a verified recipient pin and the authenticated sender's signing pair. */
    fun seal(bookKey: ByteArray, context: Context, sender: KeyPair, recipient: PublicKey): ByteArray {
        require(bookKey.size == 32)
        checkEc(sender.private)
        val head = header(context, sender.public, recipient)
        val encrypted = rsa(Cipher.ENCRYPT_MODE, recipient).doFinal(bookKey)
        require(encrypted.size == RSA_BYTES)
        val signed = head + encrypted
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(sender.private); update(signed); sign()
        }
        require(signature.size in 1..MAX_SIGNATURE)
        return signed + ByteBuffer.allocate(2).putShort(signature.size.toShort()).array() + signature
    }

    /** Reject untrusted context/pins and verify the sender's signature before any decryption. */
    fun open(packet: ByteArray, expected: Context, trustedSender: PublicKey, recipient: KeyPair): ByteArray {
        require(packet.size in SIGNED_BYTES + 3..SIGNED_BYTES + 2 + MAX_SIGNATURE)
        checkRsa(recipient.private)
        val expectedHeader = header(expected, trustedSender, recipient.public)
        require(MessageDigest.isEqual(expectedHeader, packet.copyOfRange(0, HEADER))) { "Transfer context or key pin mismatch." }
        require((recipient.private as RSAKey).modulus == (recipient.public as RSAKey).modulus)
        val length = ByteBuffer.wrap(packet, SIGNED_BYTES, 2).short.toInt() and 0xffff
        require(length in 1..MAX_SIGNATURE && packet.size == SIGNED_BYTES + 2 + length)
        val valid = Signature.getInstance("SHA256withECDSA").run {
            initVerify(trustedSender); update(packet, 0, SIGNED_BYTES)
            verify(packet, SIGNED_BYTES + 2, length)
        }
        require(valid) { "Invalid sender signature." }
        val plain = rsa(Cipher.DECRYPT_MODE, recipient.private).doFinal(packet, HEADER, RSA_BYTES)
        if (plain.size != 32) {
            plain.fill(0)
            throw IllegalArgumentException("Invalid book key size.")
        }
        return plain
    }

    private val proofDomain="VENTRY-ENROLLMENT-PROOF-V1\u0000".toByteArray(Charsets.US_ASCII)
    /** Independent random proof, signed together with exact VKT1 bytes.
     * Never disclose decrypted challenge unless the trusted sender signed it. */
    fun sealProof(proof:ByteArray,packet:ByteArray,sender:KeyPair,recipient:PublicKey):ByteArray {
        require(proof.size==32 && packet.size in 527..606)
        checkEc(sender.private);checkRsa(recipient)
        val ciphertext=rsa(Cipher.ENCRYPT_MODE,recipient).doFinal(proof)
        val signature=Signature.getInstance("SHA256withECDSA").run{
            initSign(sender.private);update(proofDomain);update(packet);update(ciphertext);sign()
        }
        require(ciphertext.size==RSA_BYTES && signature.size in 1..MAX_SIGNATURE)
        return ciphertext+ByteBuffer.allocate(2).putShort(signature.size.toShort()).array()+signature
    }
    fun openProof(challenge:ByteArray,packet:ByteArray,trustedSender:PublicKey,recipient:KeyPair):ByteArray {
        require(challenge.size in 387..466 && packet.size in 527..606)
        checkEc(trustedSender);checkRsa(recipient.private)
        val length=ByteBuffer.wrap(challenge,RSA_BYTES,2).short.toInt() and 65535
        require(length in 1..MAX_SIGNATURE && challenge.size==RSA_BYTES+2+length)
        val valid=Signature.getInstance("SHA256withECDSA").run{
            initVerify(trustedSender);update(proofDomain);update(packet);update(challenge,0,RSA_BYTES)
            verify(challenge,RSA_BYTES+2,length)
        }
        require(valid){"Invalid enrollment challenge signature."}
        val plain=rsa(Cipher.DECRYPT_MODE,recipient.private).doFinal(challenge,0,RSA_BYTES)
        if(plain.size!=32){plain.fill(0);error("Invalid proof size.")}
        return plain
    }
}
