package io.stablepg.payment

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.stablepg.chain.address.DepositAddressService
import io.stablepg.common.Ulid
import io.stablepg.merchant.MerchantService
import io.stablepg.merchant.NewMerchant
import io.stablepg.support.IntegrationTestSupport
import io.stablepg.support.SignedApiClient
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import java.math.BigInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PaymentConcurrencyIntegrationTest : IntegrationTestSupport() {

    @Autowired
    lateinit var rest: TestRestTemplate

    @Autowired
    lateinit var merchants: MerchantService

    @Autowired
    internal lateinit var payments: PaymentService

    @Autowired
    lateinit var addresses: DepositAddressService

    @Autowired
    lateinit var jdbc: JdbcTemplate

    private val json = jacksonObjectMapper()

    @Test
    fun `TC-NFR-01 같은 멱등키로 결제 생성을 스레드 100개에서 동시에 요청하면 결제는 1건이고 응답은 모두 같은 결제 키다`() {
        val merchant = merchants.register(NewMerchant("동시성 가맹점", 100, "0x" + "d4".repeat(20)))
        val client = SignedApiClient(rest, merchant)
        val key = "idem-" + Ulid.next()
        val body = """{"orderNo":"ORD-${Ulid.next()}","amount":"777000"}"""

        val responses = concurrently(100) { client.post(PATH, body, mapOf("Idempotency-Key" to key)) }

        assertThat(responses.map { it.statusCode }).containsOnly(HttpStatus.CREATED)
        assertThat(responses.map { json.readTree(it.body)["paymentKey"].asText() }.toSet()).hasSize(1)
        assertThat(responses.map { json.readTree(it.body) }.toSet()).hasSize(1)
        val rows = jdbc.queryForList(
            "SELECT id FROM payment WHERE merchant_id = ? AND idempotency_key = ?",
            Long::class.java,
            merchant.merchant.id,
            key,
        )
        assertThat(rows).hasSize(1)
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payment_status_history WHERE payment_id = ?", Int::class.java, rows[0]))
            .isEqualTo(1)
    }

    @Test
    fun `TC-NFR-01 서로 다른 멱등키로 동시에 결제를 만들면 모두 성공하고 파생 번호와 주소가 모두 다르다`() {
        val merchant = merchants.register(NewMerchant("동시 생성 가맹점", 100, "0x" + "e5".repeat(20)))
        val client = SignedApiClient(rest, merchant)

        val responses = concurrently(50) {
            client.post(PATH, """{"orderNo":"ORD-${Ulid.next()}","amount":"1000"}""", mapOf("Idempotency-Key" to "idem-" + Ulid.next()))
        }

        assertThat(responses.map { it.statusCode }).containsOnly(HttpStatus.CREATED)
        val rows = jdbc.queryForList("SELECT derivation_index, deposit_address FROM payment WHERE merchant_id = ?", merchant.merchant.id)
        assertThat(rows).hasSize(50)
        assertThat(rows.map { it["derivation_index"] }.toSet()).hasSize(50)
        assertThat(rows.map { it["deposit_address"] }.toSet()).hasSize(50)
    }

    @Test
    fun `TC-CHN-08 결제 1,000건을 만들면 주소와 파생 번호가 모두 다르고 주소는 파생 번호로 다시 계산한 값과 같다`() {
        val merchant = merchants.register(NewMerchant("대량 생성 가맹점", 100, "0x" + "f6".repeat(20))).merchant

        repeat(1_000) { i ->
            payments.create(merchant, "bulk-$i-" + Ulid.next(), CreatePaymentCommand("BULK-$i-" + Ulid.next(), BigInteger.valueOf(1_000L + i)))
        }

        val rows = jdbc.queryForList("SELECT derivation_index, deposit_address FROM payment WHERE merchant_id = ?", merchant.id)
        assertThat(rows).hasSize(1_000)
        assertThat(rows.map { it["derivation_index"] }.toSet()).hasSize(1_000)
        assertThat(rows.map { it["deposit_address"] }.toSet()).hasSize(1_000)
        rows.forEach { assertThat(addresses.addressOf((it["derivation_index"] as Number).toLong())).isEqualTo(it["deposit_address"]) }
    }

    private fun <T> concurrently(threads: Int, task: () -> T): List<T> {
        val pool = Executors.newFixedThreadPool(threads)
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        try {
            val futures = (1..threads).map {
                pool.submit<T> {
                    ready.countDown()
                    start.await()
                    task()
                }
            }
            ready.await(30, TimeUnit.SECONDS)
            start.countDown()
            return futures.map { it.get(120, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    private companion object {
        const val PATH = "/api/v1/payments"
    }
}
