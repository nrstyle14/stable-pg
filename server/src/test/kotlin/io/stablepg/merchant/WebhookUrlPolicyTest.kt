package io.stablepg.merchant

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.InetAddress

class WebhookUrlPolicyTest {
    private val policy = WebhookUrlPolicy(allowInternal = false)

    @ParameterizedTest
    @ValueSource(
        strings = [
            "https://127.0.0.1/hook", "https://2130706433/hook", "https://0.0.0.0/", "https://10.0.0.5/", "https://172.16.0.1/",
            "https://192.168.0.1:8443/", "https://169.254.169.254/latest/meta-data", "https://100.64.0.1/", "https://198.18.0.1/", "https://224.0.0.1/",
            "https://255.255.255.255/", "https://[::1]/", "https://[::]/", "https://[fe80::1]/", "https://[fd00::1]/", "https://[::ffff:127.0.0.1]/",
            "https://[::ffff:10.0.0.1]/", "https://[64:ff9b::a00:1]/", "https://[2002:a00:1::]/", "https://localhost/", "https://LOCALHOST./", "https://a.localhost/",
        ],
    )
    fun `PAY-12 내부 주소는 등록도 전송도 막는다`(url: String) {
        assertThat(policy.problem(url)).isEqualTo("내부 주소는 쓸 수 없습니다")
        assertThatThrownBy { policy.checkDestination(url) }.isInstanceOf(BlockedWebhookUrlException::class.java)
    }

    @ParameterizedTest
    @ValueSource(strings = ["http://example.com/hook", "ftp://example.com/", "example.com/hook", "https:///hook", "https://exa mple.com/", "", "https://1.2.3.4.5/", "https://127.1/hook"])
    fun `PAY-12 https가 아니거나 형식이 틀린 주소는 막는다`(url: String) {
        assertThat(policy.problem(url)).isNotNull()
    }

    @Test
    fun `PAY-12 공인 https 주소는 허용한다`() {
        listOf("https://merchant.example.com/hook?token=a", "https://8.8.8.8/hook", "https://172.32.0.1/", "https://[2606:4700::1111]/").forEach {
            assertThat(policy.problem(it)).describedAs(it).isNull()
        }
        assertThatCode { policy.checkDestination("https://8.8.8.8/hook") }.doesNotThrowAnyException()
    }

    @Test
    fun `PAY-12 이름을 조회한 주소 중 하나라도 내부 주소면 전송을 막는다`() {
        val public = InetAddress.getByName("8.8.8.8")
        val private = InetAddress.getByName("10.0.0.5")
        val url = "https://merchant.example.com/hook"

        assertThatCode { WebhookUrlPolicy(false) { arrayOf(public) }.checkDestination(url) }.doesNotThrowAnyException()
        assertThatThrownBy { WebhookUrlPolicy(false) { arrayOf(public, private) }.checkDestination(url) }
            .isInstanceOf(BlockedWebhookUrlException::class.java)
    }

    @Test
    fun `PAY-12 허용 설정을 켜면 http와 내부 주소를 쓸 수 있다`() {
        val local = WebhookUrlPolicy(allowInternal = true)
        assertThatCode { local.checkDestination("http://127.0.0.1:9000/webhook") }.doesNotThrowAnyException()
        assertThat(local.problem("ftp://127.0.0.1/")).isNotNull()
    }
}
