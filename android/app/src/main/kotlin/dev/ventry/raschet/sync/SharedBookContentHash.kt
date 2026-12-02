package dev.ventry.raschet.sync

import java.security.MessageDigest

/** Hash of exact canonical portable JSON bytes, not a server receipt or authentication proof. */
internal object SharedBookContentHash {
    private const val HEX="0123456789abcdef"
    fun of(bytes:ByteArray):String=buildString(64) {
        for(byte in MessageDigest.getInstance("SHA-256").digest(bytes)) {
            val n=byte.toInt() and 255
            append(HEX[n ushr 4]);append(HEX[n and 15])
        }
    }
}
