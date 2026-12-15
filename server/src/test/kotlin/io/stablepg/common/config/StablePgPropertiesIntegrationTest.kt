package io.stablepg.common.config

import io.stablepg.support.IntegrationTestSupport
import io.stablepg.support.TestKeys
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.math.BigInteger

class StablePgPropertiesIntegrationTest : IntegrationTestSupport() {

    @Autowired
    lateinit var properties: StablePgProperties

    @Test
    fun `3장의 환경 변수가 타입이 있는 설정 클래스로 묶인다`() {
        assertThat(properties.chain.id).isEqualTo(91342L)
        assertThat(properties.chain.confirmations).isEqualTo(12)
        assertThat(properties.chain.scanBatchBlocks).isEqualTo(200)
        assertThat(properties.token.decimals).isEqualTo(6)
        assertThat(properties.payment.expireMinutes).isEqualTo(15L)
        assertThat(properties.refundApproval.amount).isEqualTo(BigInteger("1000000000"))
        assertThat(properties.refundApproval.count).isEqualTo(5)
        assertThat(properties.refundApproval.windowMinutes).isEqualTo(60L)
    }

    @Test
    fun `주소는 소문자로 정규화해 쓴다`() {
        assertThat(properties.token.normalizedAddress).isEqualTo("0x1e743c166faeeee5b840a471a6760535ae4076b0")
        assertThat(System.getProperty("VAULT_ADDRESS")).isNotEqualTo(TestKeys.vaultAddress) // 대소문자가 섞여 있다
        assertThat(properties.vault.normalizedAddress).isEqualTo(TestKeys.vaultAddress)
        assertThat(properties.sweep.normalizedDelegateAddress).isEqualTo("0x00000000000000000000000000000000000000bb")
    }

    @Test
    fun `설정 객체를 문자열로 바꿔도 비밀값이 드러나지 않는다`() {
        val kek = System.getProperty("SIGNING_SECRET_KEK")
        assertThat(properties.toString()).doesNotContain("placeholder-not-a-real-value").doesNotContain(kek)
        assertThat(properties.signing.secretKek.reveal()).isEqualTo(kek)
        assertThat(properties.toString()).doesNotContain(System.getProperty("ADMIN_JWT_SECRET"))
        assertThat(properties.admin.jwtSecret.reveal()).isEqualTo(System.getProperty("ADMIN_JWT_SECRET"))
    }
}
