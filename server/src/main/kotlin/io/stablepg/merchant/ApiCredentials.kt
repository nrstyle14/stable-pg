package io.stablepg.merchant

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.HexFormat

/**
 * API 키와 서명 비밀키의 생성 규칙.
 *
 * - API 키: "spk_" + 무작위 32바이트의 Base64url. 앞 8자를 api_key_prefix로 저장해 화면에서 키를 구분하고,
 *   전체 키의 SHA-256(소문자 16진수 64자)을 api_key_hash로 저장한다.
 * - 서명 비밀키: "sps_" + 무작위 32바이트의 Base64url. HMAC 키는 이 문자열의 UTF-8 바이트다.
 * - 접두어를 두어 저장소·로그 검사(TC-NFR-11)에서 키 형식의 문자열을 찾기 쉽게 한다.
 */
internal object ApiCredentials {
    const val API_KEY_PREFIX = "spk_"
    const val SIGNING_SECRET_PREFIX = "sps_"
    const val DISPLAY_PREFIX_LENGTH = 8

    private val random = SecureRandom()
    private val encoder = Base64.getUrlEncoder().withoutPadding()

    fun newApiKey(): String = API_KEY_PREFIX + randomToken()

    fun newSigningSecret(): String = SIGNING_SECRET_PREFIX + randomToken()

    fun displayPrefix(apiKey: String): String = apiKey.take(DISPLAY_PREFIX_LENGTH)

    fun hash(apiKey: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(apiKey.toByteArray(Charsets.UTF_8)))

    private fun randomToken(): String = encoder.encodeToString(ByteArray(32).also(random::nextBytes))
}
