package io.stablepg.batch

import io.stablepg.common.Ulid
import io.stablepg.merchant.MerchantService
import io.stablepg.merchant.NewMerchant
import io.stablepg.support.IntegrationTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.batch.core.BatchStatus
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestPropertySource
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.concurrent.ThreadLocalRandom

/**
 * 만료 대기 건이 실행당 한도보다 많을 때. 한도를 700으로 낮춰 페이지(500) 경계를 넘기고, 남은 건을 다음 실행이 이어 처리하는지 본다.
 * DB를 다른 테스트와 공유하므로 다른 테스트가 남긴 만료 대상이 섞일 수 있다. 그래서 건수는 이 테스트의 결제로 한정해 검증한다.
 */
@TestPropertySource(properties = ["stablepg.batch.expire-max-per-run=700"])
class PaymentExpireLimitIntegrationTest : IntegrationTestSupport() {

    @Autowired lateinit var launcher: BatchJobLauncher
    @Autowired lateinit var merchants: MerchantService
    @Autowired lateinit var jdbc: JdbcTemplate

    @Test
    fun `만료 대기 건이 실행당 한도보다 많으면 한도만큼 페이지로 나눠 처리하고 남은 건은 다음 실행이 처리한다`() {
        val merchantId = merchants.register(NewMerchant("만료 한도 가맹점", 100, "0x" + "f7".repeat(20))).merchant.id
        drain()
        val ids = insertExpired(merchantId, 1_100)

        val first = launch()
        assertThat(first.status).isEqualTo(BatchStatus.COMPLETED)
        assertThat(first.readCount).isEqualTo(700) // 500 + 200, 페이지 경계를 넘는다
        val expiredAfterFirst = expiredCount(ids)
        assertThat(expiredAfterFirst).isBetween(1, 700)
        assertThat(expiredAfterFirst).isLessThan(ids.size)

        val second = launch()
        assertThat(second.status).isEqualTo(BatchStatus.COMPLETED)
        assertThat(second.readCount).isLessThan(700)
        assertThat(expiredCount(ids)).isEqualTo(ids.size)
        // 두 실행에 걸쳐도 결제마다 이력과 이벤트는 한 건이다.
        assertThat(countIn("SELECT COUNT(*) FROM payment_status_history WHERE to_status = 'EXPIRED' AND payment_id IN (%s)", ids)).isEqualTo(ids.size)
        assertThat(countIn("SELECT COUNT(*) FROM outbox_event WHERE event_type = 'payment.expired' AND aggregate_key IN (SELECT payment_key FROM payment WHERE id IN (%s))", ids))
            .isEqualTo(ids.size)
    }

    /** 다른 테스트가 남긴 만료 대상을 먼저 비운다. 한도보다 적게 읽으면 다 비운 것이다. */
    private fun drain() {
        repeat(20) {
            if (launch().readCount < 700) return
        }
        error("만료 대상을 비우지 못했습니다")
    }

    private fun launch(): BatchRunResult.Executed {
        Thread.sleep(2) // 기준 시각이 겹치지 않게 한다
        return launcher.launch(PaymentExpireJobConfig.JOB_NAME, Instant.now().toString(), BatchTrigger.MANUAL) as BatchRunResult.Executed
    }

    /** API를 1,100번 부르지 않으려고 만료된 REQUESTED 결제를 SQL로 넣는다. 파생 인덱스는 실제 할당(결제 ID)과 겹치지 않게 음수로 둔다. */
    private fun insertExpired(merchantId: Long, n: Int): List<Long> {
        val expiresAt = LocalDateTime.ofInstant(Instant.now().minus(1, ChronoUnit.MINUTES), ZoneOffset.UTC)
        val keys = (1..n).map { Ulid.next() }
        jdbc.batchUpdate(
            """
            INSERT INTO payment (payment_key, merchant_id, order_no, amount, deposit_address, derivation_index, status,
                                 idempotency_key, request_hash, expires_at, created_at, updated_at)
            VALUES (?, ?, ?, 1000000, ?, ?, 'REQUESTED', ?, ?, ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
            """.trimIndent(),
            keys.map { key ->
                arrayOf<Any>(
                    key, merchantId, "ORD-$key", "0x" + randomHex(20), -ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE),
                    key, randomHex(32), expiresAt,
                )
            },
        )
        return jdbc.queryForList(
            "SELECT id FROM payment WHERE merchant_id = ? ORDER BY id", Long::class.java, merchantId,
        )
    }

    private fun expiredCount(ids: List<Long>): Int = countIn("SELECT COUNT(*) FROM payment WHERE status = 'EXPIRED' AND id IN (%s)", ids)

    private fun countIn(sql: String, ids: List<Long>): Int =
        jdbc.queryForObject(sql.format(ids.joinToString(",")), Int::class.java)!!

    private fun randomHex(bytes: Int): String =
        ByteArray(bytes).also(ThreadLocalRandom.current()::nextBytes).joinToString("") { "%02x".format(it) }
}
