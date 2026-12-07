package io.stablepg.merchant

import com.fasterxml.jackson.databind.ObjectMapper
import io.stablepg.common.error.ErrorCode
import io.stablepg.common.error.ErrorResponse
import io.stablepg.common.trace.TraceIdFilter
import jakarta.servlet.FilterChain
import jakarta.servlet.ReadListener
import jakarta.servlet.ServletInputStream
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletRequestWrapper
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.http.MediaType
import org.springframework.web.filter.OncePerRequestFilter
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 가맹점 API(/api/v1 아래 모든 경로)의 요청 서명 검증(설계 6.1, PAY-13).
 *
 * - X-Api-Key: 가맹점 API 키. SHA-256 해시로 가맹점을 찾는다.
 * - X-Timestamp: 요청 시각, Unix epoch 초. 서버 시각과 5분을 넘게 차이 나면 거부한다.
 * - X-Signature: HMAC-SHA256(timestamp + method + path + body)의 소문자 16진수.
 *   path는 요청 경로이며 쿼리 문자열이 있으면 "?"와 함께 그대로 붙인다. body는 요청 본문의 원래 바이트다.
 *
 * 실패는 이유와 관계없이 401 INVALID_SIGNATURE로 응답한다. DispatcherServlet 앞에서 동작하므로 6.1 오류 형식을 직접 쓴다.
 */
internal class ApiSignatureFilter(
    private val merchants: DefaultMerchantService,
    private val clock: Clock,
    private val objectMapper: ObjectMapper,
) : OncePerRequestFilter() {

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val body = request.inputStream.readAllBytes()
        val result = verify(request, body)
        if (result is Result.Rejected) {
            log.info("가맹점 API 인증 실패: {} {} reason={}", request.method, request.requestURI, result.reason)
            reject(response)
            return
        }
        val merchant = (result as Result.Accepted).merchant
        val wrapped = CachedBodyRequest(request, body).apply { setAttribute(AUTHENTICATED_MERCHANT, merchant) }
        chain.doFilter(wrapped, response)
    }

    private fun verify(request: HttpServletRequest, body: ByteArray): Result {
        val apiKey = request.getHeader(HEADER_API_KEY)?.takeIf { it.isNotBlank() } ?: return Result.Rejected("API 키 없음")
        val timestamp = request.getHeader(HEADER_TIMESTAMP)?.takeIf { it.isNotBlank() } ?: return Result.Rejected("시각 없음")
        val signature = request.getHeader(HEADER_SIGNATURE)?.takeIf { it.isNotBlank() } ?: return Result.Rejected("서명 없음")

        val requestedAt = timestamp.toLongOrNull()?.let { runCatching { Instant.ofEpochSecond(it) }.getOrNull() }
            ?: return Result.Rejected("시각 형식 오류")
        if (Duration.between(requestedAt, Instant.now(clock)).abs() > ALLOWED_SKEW) return Result.Rejected("시각 오차 초과")

        val provided = runCatching { HexFormat.of().parseHex(signature) }.getOrNull()
            ?.takeIf { it.size == SIGNATURE_BYTES } ?: return Result.Rejected("서명 형식 오류")

        val (merchant, signingKey) = merchants.findSigningKey(apiKey) ?: return Result.Rejected("등록되지 않은 API 키")
        val expected = sign(signingKey, timestamp, request.method, pathWithQuery(request), body)
        if (!MessageDigest.isEqual(expected, provided)) return Result.Rejected("서명 불일치 merchantId=${merchant.id}")
        return Result.Accepted(merchant)
    }

    private fun reject(response: HttpServletResponse) {
        val code = ErrorCode.INVALID_SIGNATURE
        response.status = code.status.value()
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        response.characterEncoding = Charsets.UTF_8.name()
        objectMapper.writeValue(response.outputStream, ErrorResponse(code.name, code.defaultMessage, TraceIdFilter.current()))
    }

    private sealed interface Result {
        data class Accepted(val merchant: MerchantView) : Result
        data class Rejected(val reason: String) : Result
    }

    /** 이미 읽은 본문을 컨트롤러가 다시 읽을 수 있게 돌려준다. */
    private class CachedBodyRequest(request: HttpServletRequest, private val body: ByteArray) : HttpServletRequestWrapper(request) {
        override fun getInputStream(): ServletInputStream {
            val source = ByteArrayInputStream(body)
            return object : ServletInputStream() {
                override fun read(): Int = source.read()
                override fun read(b: ByteArray, off: Int, len: Int): Int = source.read(b, off, len)
                override fun isFinished(): Boolean = source.available() == 0
                override fun isReady(): Boolean = true
                override fun setReadListener(listener: ReadListener) = throw UnsupportedOperationException()
            }
        }

        override fun getReader(): BufferedReader =
            BufferedReader(InputStreamReader(inputStream, characterEncoding ?: Charsets.UTF_8.name()))

        override fun getContentLength(): Int = body.size
        override fun getContentLengthLong(): Long = body.size.toLong()
    }

    companion object {
        const val HEADER_API_KEY = "X-Api-Key"
        const val HEADER_TIMESTAMP = "X-Timestamp"
        const val HEADER_SIGNATURE = "X-Signature"

        /** 인증된 가맹점([MerchantView])을 담는 요청 속성 이름. */
        const val AUTHENTICATED_MERCHANT = "io.stablepg.merchant.authenticated"

        val ALLOWED_SKEW: Duration = Duration.ofMinutes(5)
        private const val SIGNATURE_BYTES = 32
        private val log = LoggerFactory.getLogger(ApiSignatureFilter::class.java)

        fun pathWithQuery(request: HttpServletRequest): String =
            request.requestURI + (request.queryString?.let { "?$it" } ?: "")

        /** HMAC-SHA256(timestamp + method + path + body). */
        fun sign(key: ByteArray, timestamp: String, method: String, path: String, body: ByteArray): ByteArray =
            Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(key, "HmacSHA256"))
                update((timestamp + method.uppercase() + path).toByteArray(Charsets.UTF_8))
                doFinal(body)
            }
    }
}

@Configuration(proxyBeanMethods = false)
internal class ApiSignatureFilterConfig {
    @Bean
    fun apiSignatureFilter(
        merchants: DefaultMerchantService,
        clock: Clock,
        objectMapper: ObjectMapper,
    ): FilterRegistrationBean<ApiSignatureFilter> =
        FilterRegistrationBean(ApiSignatureFilter(merchants, clock, objectMapper)).apply {
            addUrlPatterns("/api/v1/*")
            // 추적 ID 필터(HIGHEST_PRECEDENCE) 다음에 실행해 오류 응답에 추적 ID를 싣는다.
            order = Ordered.HIGHEST_PRECEDENCE + 10
        }
}
