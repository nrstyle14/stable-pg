package io.stablepg.chain.address

import org.bouncycastle.asn1.sec.SECNamedCurves
import org.bouncycastle.crypto.digests.KeccakDigest
import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.math.ec.ECPoint
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * BIP-32 확장 공개키(xpub, tpub). 공개키 파생만 한다. 개인키는 다루지 않는다(CHN-09).
 */
class ExtendedPublicKey private constructor(
    private val point: ECPoint,
    val chainCode: ByteArray,
) {
    /** 33바이트 압축 공개키. */
    val compressedKey: ByteArray get() = point.getEncoded(true)

    /** BIP-32 CKDpub. 강화 파생(index ≥ 2^31)은 공개키로 할 수 없으므로 거부한다. */
    fun deriveChild(index: Long): ExtendedPublicKey {
        require(index in 0 until HARDENED_OFFSET) { "공개키 파생 번호는 0 이상 2^31 미만이어야 합니다: $index" }
        val mac = HMac(SHA512Digest()).apply { init(KeyParameter(chainCode)) }
        val data = compressedKey + ByteBuffer.allocate(4).putInt(index.toInt()).array()
        mac.update(data, 0, data.size)
        val i = ByteArray(64).also { mac.doFinal(it, 0) }
        val il = BigInteger(1, i.copyOfRange(0, 32))
        // il ≥ n이거나 결과가 무한원점이면 BIP-32상 이 번호는 쓸 수 없다. 확률은 2^-127 정도다.
        require(il < CURVE.n) { "파생 번호 $index 는 BIP-32상 유효하지 않은 자식 키입니다" }
        val child = CURVE.g.multiply(il).add(point).normalize()
        require(!child.isInfinity) { "파생 번호 $index 는 BIP-32상 유효하지 않은 자식 키입니다" }
        return ExtendedPublicKey(child, i.copyOfRange(32, 64))
    }

    /** 이더리움 주소. Keccak-256(비압축 공개키 64바이트)의 마지막 20바이트를 소문자 16진수로 쓴다. */
    fun ethereumAddress(): String = ethereumAddress(point)

    override fun toString(): String = "ExtendedPublicKey(${compressedKey.toHex()})"

    companion object {
        const val HARDENED_OFFSET = 0x80000000L

        private val CURVE = SECNamedCurves.getByName("secp256k1")
        private const val XPUB_VERSION = 0x0488B21E
        private const val TPUB_VERSION = 0x043587CF

        /** Base58Check로 인코딩된 xpub 또는 tpub을 읽는다. 개인 확장키(xprv)는 거부한다. */
        fun parse(encoded: String): ExtendedPublicKey {
            val payload = Base58.decodeChecked(encoded.trim())
            require(payload.size == 78) { "확장 공개키 길이가 올바르지 않습니다" }
            val version = ByteBuffer.wrap(payload, 0, 4).int
            require(version == XPUB_VERSION || version == TPUB_VERSION) {
                "확장 공개키(xpub, tpub)만 받습니다. 개인 확장키는 쓸 수 없습니다"
            }
            val chainCode = payload.copyOfRange(13, 45)
            val key = payload.copyOfRange(45, 78)
            require(key[0] == 0x02.toByte() || key[0] == 0x03.toByte()) { "확장 공개키의 공개키 형식이 올바르지 않습니다" }
            val point = try {
                CURVE.curve.decodePoint(key).normalize()
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("확장 공개키의 공개키가 곡선 위의 점이 아닙니다")
            }
            return ExtendedPublicKey(point, chainCode)
        }

        /** 압축 또는 비압축 공개키로 이더리움 주소를 계산한다. */
        fun ethereumAddress(publicKey: ByteArray): String = ethereumAddress(CURVE.curve.decodePoint(publicKey).normalize())

        private fun ethereumAddress(point: ECPoint): String {
            val uncompressed = point.getEncoded(false) // 0x04 + X(32) + Y(32)
            val keccak = KeccakDigest(256)
            keccak.update(uncompressed, 1, 64)
            val hash = ByteArray(32).also { keccak.doFinal(it, 0) }
            return "0x" + hash.copyOfRange(12, 32).toHex()
        }

        private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
    }
}

/** Base58Check 디코딩. 비트코인 알파벳을 쓴다. */
internal object Base58 {
    private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private val BASE = BigInteger.valueOf(58)

    fun decodeChecked(input: String): ByteArray {
        val raw = decode(input)
        require(raw.size > 4) { "Base58Check 값이 너무 짧습니다" }
        val payload = raw.copyOfRange(0, raw.size - 4)
        val checksum = raw.copyOfRange(raw.size - 4, raw.size)
        val sha = MessageDigest.getInstance("SHA-256")
        val expected = sha.digest(sha.digest(payload)).copyOfRange(0, 4)
        require(MessageDigest.isEqual(checksum, expected)) { "Base58Check 체크섬이 맞지 않습니다" }
        return payload
    }

    private fun decode(input: String): ByteArray {
        require(input.isNotEmpty()) { "Base58 값이 비어 있습니다" }
        var value = BigInteger.ZERO
        for (c in input) {
            val digit = ALPHABET.indexOf(c)
            require(digit >= 0) { "Base58에 쓸 수 없는 문자가 있습니다" }
            value = value.multiply(BASE).add(BigInteger.valueOf(digit.toLong()))
        }
        val leadingZeros = input.takeWhile { it == '1' }.length
        val bytes = value.toByteArray().let { if (it.size > 1 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
        val body = if (value.signum() == 0) ByteArray(0) else bytes
        return ByteArray(leadingZeros) + body
    }
}
