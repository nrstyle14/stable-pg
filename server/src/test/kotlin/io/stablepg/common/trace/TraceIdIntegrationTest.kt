package io.stablepg.common.trace

import io.stablepg.common.error.ErrorResponse
import io.stablepg.support.IntegrationTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.http.HttpStatus

@ExtendWith(OutputCaptureExtension::class)
class TraceIdIntegrationTest : IntegrationTestSupport() {

    @Autowired
    lateinit var rest: TestRestTemplate

    private val ulid = Regex("^[0-9A-HJKMNP-TV-Z]{26}$")

    @Test
    fun `TC-NFR-12 모든 응답에 추적 ID 헤더가 붙고 요청 로그에 같은 추적 ID가 남는다`(output: CapturedOutput) {
        val response = rest.getForEntity("/actuator/health", String::class.java)

        val traceId = response.headers.getFirst(TraceIdFilter.HEADER)
        assertThat(traceId).matches(ulid.toPattern())
        assertThat(output.out.lines())
            .anyMatch { it.contains("[$traceId]") && it.contains("GET /actuator/health 200") }
    }

    @Test
    fun `TC-NFR-12 요청마다 다른 추적 ID를 부여한다`() {
        val ids = (1..20).map {
            rest.getForEntity("/actuator/health", String::class.java).headers.getFirst(TraceIdFilter.HEADER)
        }

        assertThat(ids).doesNotContainNull().doesNotHaveDuplicates()
    }

    @Test
    fun `TC-NFR-12 오류 응답 본문의 traceId는 응답 헤더의 추적 ID와 같다`() {
        val response = rest.getForEntity("/no-such-path", ErrorResponse::class.java)

        assertThat(response.statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(response.body!!.traceId).isEqualTo(response.headers.getFirst(TraceIdFilter.HEADER))
    }
}
