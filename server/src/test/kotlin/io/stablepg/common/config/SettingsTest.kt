package io.stablepg.common.config

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.boot.SpringApplication
import org.springframework.mock.env.MockEnvironment

class SettingsTest {

    private val processor = SettingsEnvironmentPostProcessor()

    private fun fullEnvironment() = MockEnvironment().apply {
        Settings.REQUIRED.forEach { setProperty(it, "value") }
    }

    @Test
    fun `필수 설정이 비어 있으면 빠진 이름을 모두 담아 기동을 실패시킨다`() {
        val withoutDb = MockEnvironment().apply {
            Settings.REQUIRED.filterNot { it == "DB_URL" }.forEach { setProperty(it, "value") }
            setProperty("CHAIN_RPC_URL", "")
            setProperty("SIGNING_SECRET_KEK", "   ")
        }

        assertThatThrownBy { processor.postProcessEnvironment(withoutDb, SpringApplication()) }
            .isInstanceOf(MissingSettingsException::class.java)
            .hasMessage("필수 설정이 비어 있습니다: CHAIN_RPC_URL, SIGNING_SECRET_KEK, DB_URL")
    }

    @Test
    fun `아무 설정도 없으면 기본값이 없는 설정 16개를 모두 알린다`() {
        val ex = runCatching { processor.postProcessEnvironment(MockEnvironment(), SpringApplication()) }
            .exceptionOrNull() as MissingSettingsException

        assertThat(ex.names).containsExactlyElementsOf(Settings.REQUIRED).hasSize(16)
    }

    @Test
    fun `기본값이 있는 설정은 없거나 비어 있으면 3장의 기본값을 채운다`() {
        val env = fullEnvironment().apply { setProperty("CONFIRMATIONS", "") }

        processor.postProcessEnvironment(env, SpringApplication())

        assertThat(env.getProperty("CHAIN_ID")).isEqualTo("91342")
        assertThat(env.getProperty("CONFIRMATIONS")).isEqualTo("12")
        assertThat(env.getProperty("SCAN_BATCH_BLOCKS")).isEqualTo("200")
        assertThat(env.getProperty("TOKEN_ADDRESS")).isEqualTo("0x1E743C166FaeeEe5b840A471a6760535AE4076B0")
        assertThat(env.getProperty("PAYMENT_EXPIRE_MINUTES")).isEqualTo("15")
        assertThat(env.getProperty("REFUND_APPROVAL_COUNT")).isEqualTo("5")
        assertThat(env.getProperty("REFUND_APPROVAL_WINDOW_MINUTES")).isEqualTo("60")
        assertThat(env.getProperty("WEBHOOK_ALLOW_INTERNAL_URL")).isEqualTo("false")
        assertThat(env.getProperty("SETTLEMENT_AUTO_HOLD")).isEqualTo("false")
    }

    @Test
    fun `기본값이 있는 설정에 값을 주면 그 값을 쓴다`() {
        val env = fullEnvironment().apply { setProperty("CONFIRMATIONS", "3") }

        processor.postProcessEnvironment(env, SpringApplication())

        assertThat(env.getProperty("CONFIRMATIONS")).isEqualTo("3")
    }

    @Test
    fun `비밀 설정값은 문자열로 바꿔도 드러나지 않는다`() {
        val secret = Secret("super-secret")

        assertThat(secret.toString()).isEqualTo("****")
        assertThat(StablePgProperties.Signing(secret).toString()).doesNotContain("super-secret")
        assertThat(secret.reveal()).isEqualTo("super-secret")
    }
}
