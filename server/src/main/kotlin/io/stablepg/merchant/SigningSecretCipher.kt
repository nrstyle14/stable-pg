package io.stablepg.merchant

import io.stablepg.common.config.StablePgProperties
import org.springframework.stereotype.Component
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 가맹점 서명 비밀키를 SIGNING_SECRET_KEK로 암호화·복호화한다.
 *
 * - KEK는 32바이트 키를 Base64로 적은 값이다. 형식이 맞지 않으면 기동을 실패시키고, 값은 메시지에 넣지 않는다.
 * - AES-256-GCM을 쓰고, 암호화할 때마다 새 nonce(12바이트)를 만든다.
 * - 저장 형식은 [버전 1바이트][nonce 12바이트][암호문+인증 태그]이다. merchant.signing_secret(VARBINARY(255))에 들어간다.
 */
@Component
internal class SigningSecretCipher(properties: StablePgProperties) {

    private val key: SecretKeySpec = SecretKeySpec(decodeKek(properties.signing.secretKek.reveal()), "AES")
    private val random = SecureRandom()

    fun encrypt(plaintext: ByteArray): ByteArray {
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce))
            updateAAD(AAD)
        }
        return byteArrayOf(VERSION) + nonce + cipher.doFinal(plaintext)
    }

    fun decrypt(stored: ByteArray): ByteArray {
        require(stored.size > 1 + NONCE_BYTES && stored[0] == VERSION) { "알 수 없는 서명 비밀키 저장 형식입니다" }
        val nonce = stored.copyOfRange(1, 1 + NONCE_BYTES)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce))
            updateAAD(AAD)
        }
        return cipher.doFinal(stored, 1 + NONCE_BYTES, stored.size - 1 - NONCE_BYTES)
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val VERSION: Byte = 1
        const val NONCE_BYTES = 12
        const val TAG_BITS = 128
        const val KEY_BYTES = 32
        val AAD = "stablepg:merchant.signing_secret:v1".toByteArray()

        fun decodeKek(value: String): ByteArray {
            val bytes = try {
                Base64.getDecoder().decode(value.trim())
            } catch (e: IllegalArgumentException) {
                throw IllegalStateException("SIGNING_SECRET_KEK는 32바이트 키를 Base64로 적은 값이어야 합니다")
            }
            check(bytes.size == KEY_BYTES) { "SIGNING_SECRET_KEK는 32바이트 키를 Base64로 적은 값이어야 합니다" }
            return bytes
        }
    }
}
