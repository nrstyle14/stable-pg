package io.stablepg.merchant

import io.stablepg.common.error.ErrorResponse
import io.stablepg.common.trace.TraceIdFilter
import io.stablepg.support.IntegrationTestSupport
import jakarta.servlet.http.HttpServletRequest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.RequestEntity
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.net.URI
import java.time.Instant
import java.util.HexFormat

@Import(ApiSignatureIntegrationTest.EchoController::class)
class ApiSignatureIntegrationTest : IntegrationTestSupport() {

    @Autowired
    lateinit var rest: TestRestTemplate

    @Autowired
    lateinit var merchants: MerchantService

    private lateinit var issued: IssuedCredentials

    @BeforeEach
    fun setUp() {
        issued = merchants.register(NewMerchant("서명 테스트 가맹점", 100, "0x" + "ab".repeat(20)))
    }

    @Test
    fun `TC-PAY-18 올바르게 서명한 요청은 통과하고 컨트롤러는 원래 본문과 인증된 가맹점을 받는다`() {
        val body = """{"orderNo":"ORD-1","amount":"25000000","memo":"한글 본문"}"""

        val response = send(HttpMethod.POST, PATH, body)

        assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(response.body).isEqualTo("merchant=${issued.merchant.id};body=$body")
    }

    @Test
    fun `TC-PAY-18 쿼리 문자열이 있는 GET 요청도 서명을 검증해 통과시킨다`() {
        val response = send(HttpMethod.GET, "$PATH?orderNo=ORD-20261204-0001", null)

        assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(response.body).isEqualTo("merchant=${issued.merchant.id};orderNo=ORD-20261204-0001")
    }

    @Test
    fun `TC-PAY-18 서명이 일치하지 않으면 401 INVALID_SIGNATURE`() {
        val other = merchants.register(NewMerchant("다른 가맹점", 100, "0x" + "cd".repeat(20)))

        assertRejected(send(HttpMethod.POST, PATH, """{"a":1}""", signingSecret = other.signingSecret))
        assertRejected(send(HttpMethod.POST, PATH, """{"a":1}""", signedBody = """{"a":2}"""))
        assertRejected(send(HttpMethod.GET, "$PATH?orderNo=ORD-2", null, signedPath = "$PATH?orderNo=ORD-1"))
        assertRejected(send(HttpMethod.POST, PATH, """{"a":1}""", signedMethod = "PUT"))
        assertRejected(send(HttpMethod.POST, PATH, """{"a":1}""", signatureOverride = "not-hex"))
    }

    @Test
    fun `TC-PAY-18 API 키가 없거나 등록되지 않았으면 401 INVALID_SIGNATURE`() {
        assertRejected(send(HttpMethod.POST, PATH, """{"a":1}""", apiKey = null))
        assertRejected(send(HttpMethod.POST, PATH, """{"a":1}""", apiKey = ApiCredentials.newApiKey()))
        assertRejected(send(HttpMethod.POST, PATH, """{"a":1}""", omitTimestamp = true))
        assertRejected(send(HttpMethod.POST, PATH, """{"a":1}""", omitSignature = true))
    }

    @Test
    fun `TC-PAY-18 재발급으로 바뀐 이전 API 키는 401 INVALID_SIGNATURE`() {
        val rotated = merchants.rotateApiKey(issued.merchant.id)

        assertRejected(send(HttpMethod.POST, PATH, """{"a":1}""", apiKey = issued.apiKey))
        assertThat(send(HttpMethod.POST, PATH, """{"a":1}""", apiKey = rotated.apiKey).statusCode).isEqualTo(HttpStatus.OK)
    }

    @Test
    fun `TC-PAY-18 시각 오차가 5분을 넘으면 401 INVALID_SIGNATURE`() {
        val now = Instant.now().epochSecond

        assertRejected(send(HttpMethod.POST, PATH, "{}", timestamp = (now - 301).toString()))
        assertRejected(send(HttpMethod.POST, PATH, "{}", timestamp = (now + 301).toString()))
        assertRejected(send(HttpMethod.POST, PATH, "{}", timestamp = "2026-12-04T00:00:00Z"))
        assertThat(send(HttpMethod.POST, PATH, "{}", timestamp = (now - 280).toString()).statusCode).isEqualTo(HttpStatus.OK)
        assertThat(send(HttpMethod.POST, PATH, "{}", timestamp = (now + 280).toString()).statusCode).isEqualTo(HttpStatus.OK)
    }

    @Test
    fun `TC-PAY-18 시각에 숫자 외 문자가 있으면 서명이 맞아도 401 INVALID_SIGNATURE`() {
        val now = Instant.now().epochSecond

        assertRejected(send(HttpMethod.POST, PATH, "{}", timestamp = "+$now"))
        assertRejected(send(HttpMethod.POST, PATH, "{}", timestamp = "0$now POST"))
    }

    @Test
    fun `TC-PAY-18 인증된 요청이라도 본문이 1MiB를 넘으면 400 INVALID_REQUEST`() {
        val body = "\"" + "a".repeat(ApiSignatureFilter.MAX_BODY_BYTES) + "\""

        val response = send(HttpMethod.POST, PATH, body)

        assertThat(response.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat(response.body).contains("INVALID_REQUEST")
    }

    @Test
    fun `TC-PAY-18 가맹점 API 밖의 경로에는 서명 검증을 적용하지 않는다`() {
        // 없는 경로다. 서명 검증이 적용됐다면 401이 난다.
        assertThat(rest.getForEntity("/no-such-path", String::class.java).statusCode).isEqualTo(HttpStatus.NOT_FOUND)
    }

    private fun assertRejected(response: ResponseEntity<String>) {
        assertThat(response.statusCode).isEqualTo(HttpStatus.UNAUTHORIZED)
        val error = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper().readValue(response.body, ErrorResponse::class.java)
        assertThat(error.code).isEqualTo("INVALID_SIGNATURE")
        assertThat(error.traceId).isNotBlank().isEqualTo(response.headers.getFirst(TraceIdFilter.HEADER))
    }

    private fun send(
        method: HttpMethod,
        pathWithQuery: String,
        body: String?,
        apiKey: String? = issued.apiKey,
        signingSecret: String = issued.signingSecret,
        timestamp: String = Instant.now().epochSecond.toString(),
        signedBody: String? = body,
        signedPath: String = pathWithQuery,
        signedMethod: String = method.name(),
        signatureOverride: String? = null,
        omitTimestamp: Boolean = false,
        omitSignature: Boolean = false,
    ): ResponseEntity<String> {
        val signature = signatureOverride ?: HexFormat.of().formatHex(
            ApiSignatureFilter.sign(
                signingSecret.toByteArray(),
                timestamp,
                signedMethod,
                signedPath,
                (signedBody ?: "").toByteArray(),
            ),
        )
        val headers = HttpHeaders().apply {
            apiKey?.let { set(ApiSignatureFilter.HEADER_API_KEY, it) }
            if (!omitTimestamp) set(ApiSignatureFilter.HEADER_TIMESTAMP, timestamp)
            if (!omitSignature) set(ApiSignatureFilter.HEADER_SIGNATURE, signature)
            if (body != null) contentType = MediaType.APPLICATION_JSON
        }
        val uri = URI.create(rest.rootUri + pathWithQuery)
        val request = if (body == null) {
            RequestEntity<Void>(headers, method, uri)
        } else {
            RequestEntity(body.toByteArray(), headers, method, uri)
        }
        return rest.exchange(request, String::class.java)
    }

    @RestController
    class EchoController {
        @PostMapping(PATH)
        fun post(@RequestBody body: String, request: HttpServletRequest): String =
            "merchant=${merchantId(request)};body=$body"

        @GetMapping(PATH)
        fun get(@RequestParam orderNo: String, request: HttpServletRequest): String =
            "merchant=${merchantId(request)};orderNo=$orderNo"

        private fun merchantId(request: HttpServletRequest): Long =
            (request.getAttribute(ApiSignatureFilter.AUTHENTICATED_MERCHANT) as MerchantView).id
    }

    companion object {
        const val PATH = "/api/v1/test/echo"
    }
}
