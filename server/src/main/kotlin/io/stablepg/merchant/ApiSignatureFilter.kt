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
 * 본문은 헤더와 API 키를 확인한 뒤에만 읽고, 1MiB를 넘으면 400 INVALID_REQUEST로 거부한다.
 * 인증 실패는 이유와 관계없이 401 INVALID_SIGNATURE로 응답한다. DispatcherServlet 앞에서 동작하므로 6.1 오류 형식을 직접 쓴다.
 */
internal class ApiSignatureFilter(
    private val merchants: DefaultMerchantService,
    private val clock: Clock,
    private val objectMapper: ObjectMapper,
) : OncePerRequestFilter() {

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        // 본문을 읽기 전에 헤더, 시각, API 키부터 확인한다. 인증되지 않은 요청의 본문은 읽지 않는다.
        val header = verifyHeaders(request)
        if (header is HeaderCheck.Rejected) return reject(request, response, header.reason)
        val (merchant, signingKey, timestamp, provided) = header as HeaderCheck.Passed

        val body = readBounded(request) ?: return tooLarge(request, response)
        val expected = sign(signingKey, timestamp, request.method, pathWithQuery(request), body)
        if (!MessageDigest.isEqual(expected, provided)) return reject(request, response, "서명 불일치 merchantId=${merchant.id}")

        val wrapped = CachedBodyRequest(request, body).apply { setAttribute(AUTHENTICATED_MERCHANT, merchant) }
        chain.doFilter(wrapped, response)
    }

    private fun verifyHeaders(request: HttpServletRequest): HeaderCheck {
        val apiKey = request.getHeader(HEADER_API_KEY)?.takeIf { it.isNotBlank() } ?: return HeaderCheck.Rejected("API 키 없음")
        val timestamp = request.getHeader(HEADER_TIMESTAMP)?.takeIf { it.isNotBlank() } ?: return HeaderCheck.Rejected("시각 없음")
        val signature = request.getHeader(HEADER_SIGNATURE)?.takeIf { it.isNotBlank() } ?: return HeaderCheck.Rejected("서명 없음")

        // 시각은 숫자만 받는다. 부호나 공백이 섞인 값은 서명 문자열의 경계를 흐리므로 거부한다.
        if (!TIMESTAMP.matches(timestamp)) return HeaderCheck.Rejected("시각 형식 오류")
        val requestedAt = Instant.ofEpochSecond(timestamp.toLong())
        if (Duration.between(requestedAt, Instant.now(clock)).abs() > ALLOWED_SKEW) return HeaderCheck.Rejected("시각 오차 초과")

        val provided = runCatching { HexFormat.of().parseHex(signature) }.getOrNull()
            ?.takeIf { it.size == SIGNATURE_BYTES } ?: return HeaderCheck.Rejected("서명 형식 오류")

        val (merchant, signingKey) = merchants.findSigningKey(apiKey) ?: return HeaderCheck.Rejected("등록되지 않은 API 키")
        return HeaderCheck.Passed(merchant, signingKey, timestamp, provided)
    }

    /** 본문을 최대 [MAX_BODY_BYTES]까지만 읽는다. 넘으면 null. Content-Length가 없는 chunked 요청에도 적용된다. */
    private fun readBounded(request: HttpServletRequest): ByteArray? {
        if (request.contentLengthLong > MAX_BODY_BYTES) return null
        val bytes = request.inputStream.readNBytes(MAX_BODY_BYTES + 1)
        return bytes.takeIf { it.size <= MAX_BODY_BYTES }
    }

    private fun reject(request: HttpServletRequest, response: HttpServletResponse, reason: String) {
        log.info("가맹점 API 인증 실패: {} {} reason={}", request.method, request.requestURI, reason)
        writeError(response, ErrorCode.INVALID_SIGNATURE, ErrorCode.INVALID_SIGNATURE.defaultMessage)
    }

    private fun tooLarge(request: HttpServletRequest, response: HttpServletResponse) {
        log.info("가맹점 API 본문 크기 초과: {} {}", request.method, request.requestURI)
        writeError(response, ErrorCode.INVALID_REQUEST, "요청 본문은 ${MAX_BODY_BYTES}바이트를 넘을 수 없습니다.")
    }

    private fun writeError(response: HttpServletResponse, code: ErrorCode, message: String) {
        response.status = code.status.value()
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        response.characterEncoding = Charsets.UTF_8.name()
        objectMapper.writeValue(response.outputStream, ErrorResponse(code.name, message, TraceIdFilter.current()))
    }

    private sealed interface HeaderCheck {
        class Passed(val merchant: MerchantView, val signingKey: ByteArray, val timestamp: String, val provided: ByteArray) : HeaderCheck {
            operator fun component1() = merchant
            operator fun component2() = signingKey
            operator fun component3() = timestamp
            operator fun component4() = provided
        }

        data class Rejected(val reason: String) : HeaderCheck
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

        /** 가맹점 API 요청 본문의 최대 크기. 인증 전 메모리 사용을 제한한다. */
        const val MAX_BODY_BYTES = 1024 * 1024
        private val TIMESTAMP = Regex("^[0-9]{1,12}$")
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
