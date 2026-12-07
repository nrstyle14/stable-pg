package io.stablepg.merchant

import io.stablepg.support.IntegrationTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import java.security.MessageDigest
import java.util.HexFormat

class MerchantStorageIntegrationTest : IntegrationTestSupport() {

    @Autowired
    lateinit var merchants: MerchantService

    @Autowired
    internal lateinit var cipher: SigningSecretCipher

    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Test
    fun `TC-NFR-10 DB의 가맹점 행에는 API 키 해시와 서명 비밀키 암호문만 있다`() {
        val issued = merchants.register(NewMerchant("저장 검사 가맹점", 250, "0x" + "AB".repeat(20), "http://localhost:9000/hook"))
        val row = row(issued.merchant.id)

        assertThat(row["api_key_hash"]).isEqualTo(sha256Hex(issued.apiKey))
        assertThat(row["api_key_prefix"]).isEqualTo(issued.apiKey.take(8))
        assertThat(issued.apiKey).startsWith("spk_")
        assertThat(issued.signingSecret).startsWith("sps_")

        // 어느 컬럼에도 평문 API 키와 평문 서명 비밀키가 없다.
        row.forEach { (column, value) ->
            val text = when (value) {
                is ByteArray -> String(value, Charsets.ISO_8859_1)
                null -> ""
                else -> value.toString()
            }
            assertThat(text).describedAs(column).doesNotContain(issued.apiKey).doesNotContain(issued.signingSecret)
            assertThat(text).describedAs(column).doesNotContain(issued.signingSecret.removePrefix("sps_"))
        }

        // 서명 비밀키 컬럼은 암호문이고, KEK로 복호화하면 발급한 값이 나온다.
        val stored = row["signing_secret"] as ByteArray
        assertThat(stored).isNotEqualTo(issued.signingSecret.toByteArray())
        assertThat(String(cipher.decrypt(stored), Charsets.UTF_8)).isEqualTo(issued.signingSecret)
        assertThat(row["settlement_address"]).isEqualTo("0x" + "ab".repeat(20))
    }

    @Test
    fun `TC-NFR-10 같은 값을 암호화해도 매번 다른 암호문이 나온다`() {
        val plaintext = "sps_same-value".toByteArray()

        val first = cipher.encrypt(plaintext)
        val second = cipher.encrypt(plaintext)

        assertThat(first).isNotEqualTo(second)
        assertThat(cipher.decrypt(first)).isEqualTo(plaintext)
        assertThat(cipher.decrypt(second)).isEqualTo(plaintext)
    }

    @Test
    fun `TC-NFR-10 API 키를 재발급하면 새 키의 해시만 남고 평문은 응답에서만 보인다`() {
        val issued = merchants.register(NewMerchant("재발급 가맹점", 100, "0x" + "cd".repeat(20)))

        val rotated = merchants.rotateApiKey(issued.merchant.id)
        val row = row(issued.merchant.id)

        assertThat(rotated.apiKey).isNotEqualTo(issued.apiKey)
        assertThat(row["api_key_hash"]).isEqualTo(sha256Hex(rotated.apiKey))
        assertThat(row["api_key_prefix"]).isEqualTo(rotated.apiKeyPrefix)
        assertThat(rotated.toString()).doesNotContain(rotated.apiKey)
        assertThat(issued.toString()).doesNotContain(issued.apiKey).doesNotContain(issued.signingSecret)
        assertThat(merchants.findById(issued.merchant.id)!!.apiKeyPrefix).isEqualTo(rotated.apiKeyPrefix)
    }

    private fun row(id: Long): Map<String, Any?> = jdbc.queryForMap("SELECT * FROM merchant WHERE id = ?", id)

    private fun sha256Hex(value: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray()))
}
