package io.stablepg.admin

import com.fasterxml.jackson.databind.ObjectMapper
import io.stablepg.common.config.StablePgProperties
import org.springframework.stereotype.Component
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 백오피스 로그인 토큰. ADMIN_JWT_SECRET으로 서명한 HS256 JWT다.
 * 클레임은 sub(admin_user.id), login, role, iat, exp뿐이고 비밀번호나 해시는 담지 않는다.
 * 유효 시간은 8시간으로 고정한다. 개발지시서 3장에 설정이 없어 새 환경 변수를 만들지 않았다.
 */
@Component
class AdminTokenService internal constructor(
    properties: StablePgProperties,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) {
    private val key: ByteArray = properties.admin.jwtSecret.reveal().toByteArray(Charsets.UTF_8)

    init {
        require(key.size >= 32) { "ADMIN_JWT_SECRET은 32바이트 이상이어야 합니다" }
    }

    fun issue(principal: AdminPrincipal): Pair<String, Instant> {
        val now = Instant.now(clock)
        val exp = now.plus(TTL)
        val claims = mapOf(
            "sub" to principal.id.toString(),
            "login" to principal.loginId,
            "role" to principal.role.name,
            "iat" to now.epochSecond,
            "exp" to exp.epochSecond,
        )
        val signingInput = encode(mapper.writeValueAsBytes(HEADER)) + "." + encode(mapper.writeValueAsBytes(claims))
        return "$signingInput.${encode(sign(signingInput))}" to exp
    }

    /** 서명과 만료를 확인하고 사용자를 돌려준다. 형식이 틀리거나 만료됐으면 null이다. */
    fun verify(token: String): AdminPrincipal? {
        val parts = token.split('.')
        if (parts.size != 3) return null
        val signingInput = "${parts[0]}.${parts[1]}"
        val signature = runCatching { DECODER.decode(parts[2]) }.getOrNull() ?: return null
        if (!MessageDigest.isEqual(sign(signingInput), signature)) return null
        return runCatching {
            val header = mapper.readTree(DECODER.decode(parts[0]))
            if (header["alg"]?.asText() != "HS256") return null
            val claims = mapper.readTree(DECODER.decode(parts[1]))
            if (claims["exp"].asLong() <= Instant.now(clock).epochSecond) return null
            AdminPrincipal(claims["sub"].asText().toLong(), claims["login"].asText(), AdminRole.valueOf(claims["role"].asText()))
        }.getOrNull()
    }

    private fun sign(input: String): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(input.toByteArray(Charsets.US_ASCII))
    }

    private fun encode(bytes: ByteArray): String = ENCODER.encodeToString(bytes)

    companion object {
        val TTL: Duration = Duration.ofHours(8)
        private val HEADER = mapOf("alg" to "HS256", "typ" to "JWT")
        private val ENCODER = Base64.getUrlEncoder().withoutPadding()
        private val DECODER = Base64.getUrlDecoder()
    }
}
