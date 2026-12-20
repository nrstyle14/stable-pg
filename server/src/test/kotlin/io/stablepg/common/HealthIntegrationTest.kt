package io.stablepg.common

import io.stablepg.support.IntegrationTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.http.HttpStatus

class HealthIntegrationTest : IntegrationTestSupport() {

    @Autowired
    lateinit var rest: TestRestTemplate

    @Test
    fun `TC-NFR-13 상태 확인 엔드포인트가 DB 연결을 포함해 UP을 반환한다`() {
        val response = rest.getForEntity(management("/actuator/health"), Map::class.java)

        assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(response.body!!["status"]).isEqualTo("UP")
    }
}
