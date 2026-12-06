package io.stablepg.common.error

import io.stablepg.support.IntegrationTestSupport
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.context.annotation.Import
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController

@Import(ErrorResponseIntegrationTest.ErrorTestController::class)
class ErrorResponseIntegrationTest : IntegrationTestSupport() {

    @Autowired
    lateinit var rest: TestRestTemplate

    @Test
    fun `정해진 오류 코드로 던진 예외는 코드의 상태와 공통 형식으로 응답한다`() {
        val response = rest.getForEntity("/test/errors/payment-not-found", ErrorResponse::class.java)

        assertThat(response.statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(response.body!!.code).isEqualTo("PAYMENT_NOT_FOUND")
        assertThat(response.body!!.message).isEqualTo(ErrorCode.PAYMENT_NOT_FOUND.defaultMessage)
        assertThat(response.body!!.traceId).isNotBlank()
    }

    @Test
    fun `본문 JSON이 깨지면 400 INVALID_REQUEST로 응답한다`() {
        val response = rest.postForEntity("/test/errors/body", json("{\"name\":"), ErrorResponse::class.java)

        assertThat(response.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat(response.body!!.code).isEqualTo("INVALID_REQUEST")
    }

    @Test
    fun `필수 값이 빠지면 400 INVALID_REQUEST와 빠진 필드를 알린다`() {
        val response = rest.postForEntity("/test/errors/body", json("{\"name\":\"\"}"), ErrorResponse::class.java)

        assertThat(response.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat(response.body!!.code).isEqualTo("INVALID_REQUEST")
        assertThat(response.body!!.message).startsWith("name:")
    }

    @Test
    fun `없는 경로는 404 NOT_FOUND로 응답한다`() {
        val response = rest.getForEntity("/no-such-path", ErrorResponse::class.java)

        assertThat(response.statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(response.body!!.code).isEqualTo("NOT_FOUND")
    }

    @Test
    fun `예상하지 못한 예외는 500 INTERNAL_ERROR로 응답하고 내부 메시지를 드러내지 않는다`() {
        val response = rest.getForEntity("/test/errors/unexpected", ErrorResponse::class.java)

        assertThat(response.statusCode).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR)
        assertThat(response.body!!.code).isEqualTo("INTERNAL_ERROR")
        assertThat(response.body!!.message).doesNotContain("내부 상세")
    }

    private fun json(body: String) =
        HttpEntity(body, HttpHeaders().apply { contentType = MediaType.APPLICATION_JSON })

    data class TestBody(@field:NotBlank val name: String?)

    @TestConfiguration
    @RestController
    class ErrorTestController {
        @GetMapping("/test/errors/payment-not-found")
        fun paymentNotFound(): Nothing = throw StablePgException(ErrorCode.PAYMENT_NOT_FOUND)

        @PostMapping("/test/errors/body")
        fun body(@Valid @RequestBody body: TestBody): String = "ok"

        @GetMapping("/test/errors/unexpected")
        fun unexpected(): Nothing = throw IllegalStateException("내부 상세")
    }
}
