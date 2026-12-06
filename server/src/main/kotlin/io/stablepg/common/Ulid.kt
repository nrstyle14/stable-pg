package io.stablepg.common

import java.security.SecureRandom

/** 26자 ULID(Crockford Base32). 앞 10자는 밀리초 시각, 뒤 16자는 80비트 난수다. */
object Ulid {
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    private val random = SecureRandom()

    fun next(epochMillis: Long = System.currentTimeMillis()): String {
        val chars = CharArray(26)
        var time = epochMillis
        for (i in 9 downTo 0) {
            chars[i] = ALPHABET[(time and 31).toInt()]
            time = time ushr 5
        }
        val bytes = ByteArray(10).also(random::nextBytes)
        var acc = 0
        var bits = 0
        var index = 10
        for (b in bytes) {
            acc = (acc shl 8) or (b.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                chars[index++] = ALPHABET[(acc ushr bits) and 31]
            }
            acc = acc and ((1 shl bits) - 1)
        }
        return String(chars)
    }
}
