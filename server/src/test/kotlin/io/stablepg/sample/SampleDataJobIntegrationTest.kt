package io.stablepg.sample

import io.stablepg.batch.BatchJobLauncher
import io.stablepg.batch.BatchRunResult
import io.stablepg.batch.BatchTrigger
import io.stablepg.batch.SampleDataLauncher
import io.stablepg.ledger.LedgerService
import io.stablepg.support.IntegrationTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.batch.core.BatchStatus
import org.springframework.batch.core.JobParametersBuilder
import org.springframework.batch.core.repository.JobInstanceAlreadyCompleteException
import org.springframework.batch.core.repository.JobRepository
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import java.time.LocalDate

/** sampleDataJob(설계 9.7). 다른 테스트가 쓰지 않는 기준일에 만든다. */
class SampleDataJobIntegrationTest : IntegrationTestSupport() {

    @Autowired internal lateinit var samples: SampleDataLauncher
    @Autowired lateinit var jobRepository: JobRepository
    @Autowired lateinit var launcher: BatchJobLauncher
    @Autowired lateinit var ledger: LedgerService
    @Autowired lateinit var jdbc: JdbcTemplate

    @Test
    fun `TC-BAT-06 합성 데이터 10만 건의 차대 합계가 맞고 결제, 전송, 분개 건수가 서로 맞는다`() {
        val spec = SampleSpec(count = 100_000, merchantCount = 20, fromDate = LocalDate.of(2015, 3, 1), toDate = LocalDate.of(2015, 3, 2))

        val execution = samples.launch(spec)

        assertThat(execution.status).describedAs(execution.allFailureExceptions.toString()).isEqualTo(BatchStatus.COMPLETED)
        val ids = execution.executionContext.getString("sampleMerchantIds")
        val payments = "SELECT id FROM payment WHERE merchant_id IN ($ids)"
        val refunds = "SELECT id FROM refund WHERE merchant_id IN ($ids)"

        // 공통 검증 3종(QA 2.3)
        assertThat(count("SELECT COUNT(*) FROM (SELECT txn_id FROM ledger_entry GROUP BY txn_id HAVING SUM(IF(side = 'DR', amount, -amount)) <> 0) x")).isZero()
        assertThat(ledger.trialBalance().balanced).isTrue()
        assertThat(count("SELECT COUNT(*) FROM (SELECT 1 FROM ledger_txn GROUP BY txn_type, ref_type, ref_id, attempt HAVING COUNT(*) > 1) x")).isZero()

        // 상태별 건수와 결제 1건마다 있어야 할 행
        assertThat(
            jdbc.query("SELECT status, COUNT(*) FROM payment WHERE merchant_id IN ($ids) GROUP BY status") { rs, _ -> rs.getString(1) to rs.getLong(2) }.toMap(),
        ).isEqualTo(mapOf("CANCELED" to 2_000L, "EXPIRED" to 3_000L, "REFUNDED" to 2_000L, "PARTIAL_REFUNDED" to 3_000L, "APPROVED" to 90_000L))
        // 어느 가맹점이나 승인, 환불, 취소, 만료가 섞여 있다.
        assertThat(count("SELECT COUNT(*) FROM (SELECT merchant_id FROM payment WHERE merchant_id IN ($ids) GROUP BY merchant_id HAVING COUNT(DISTINCT status) = 5) x")).isEqualTo(20)
        assertThat(count("SELECT COUNT(*) FROM chain_transfer WHERE direction = 'DEPOSIT' AND payment_id IN ($payments)")).isEqualTo(95_000)
        assertThat(count("SELECT COUNT(*) FROM ledger_txn WHERE txn_type = 'PAYMENT_APPROVED' AND ref_type = 'PAYMENT' AND ref_id IN ($payments)")).isEqualTo(95_000)
        listOf("REFUND_ACCEPTED", "REFUND_COMPLETED").forEach {
            assertThat(count("SELECT COUNT(*) FROM ledger_txn WHERE txn_type = '$it' AND ref_type = 'REFUND' AND ref_id IN ($refunds)")).isEqualTo(5_000)
        }
        assertThat(
            count(
                "SELECT COUNT(*) FROM withdrawal w JOIN chain_transfer t ON t.tx_hash = w.tx_hash AND t.direction = 'WITHDRAWAL' AND t.amount = w.amount " +
                    "WHERE w.source_type = 'REFUND' AND w.source_id IN ($refunds)",
            ),
        ).isEqualTo(5_000)

        // 같은 결제의 결제·전송·분개가 금액과 시각까지 같다.
        assertThat(
            count(
                """
                SELECT COUNT(*) FROM payment p
                  JOIN chain_transfer c ON c.payment_id = p.id AND c.to_address = p.deposit_address AND c.amount = p.amount AND c.status = 'CONFIRMED'
                  JOIN ledger_txn t ON t.ref_type = 'PAYMENT' AND t.ref_id = p.id AND t.created_at = p.approved_at
                  JOIN ledger_entry e ON e.txn_id = t.id AND e.account_code = 'CUSTODY_DEPOSIT' AND e.amount = p.amount
                 WHERE p.merchant_id IN ($ids)
                """,
            ),
        ).isEqualTo(95_000)

        // 원장과 결제를 날짜별로 맞춰 보는 집계 Job이 그대로 통과한다.
        listOf(spec.fromDate, spec.toDate).forEach { date ->
            val stat = launcher.launch("dailyStatJob", date.toString(), BatchTrigger.MANUAL) as BatchRunResult.Executed
            assertThat(stat.status).isEqualTo(BatchStatus.COMPLETED)
        }
        assertThat(count("SELECT SUM(approved_count) FROM daily_merchant_stat WHERE merchant_id IN ($ids)")).isEqualTo(95_000)

        // 같은 파라미터로 다시 만들지 않는다.
        assertThatThrownBy { samples.launch(spec) }.isInstanceOf(JobInstanceAlreadyCompleteException::class.java)
    }

    @Test
    fun `BAT-06 프로세스가 죽어 진행 중으로 남은 합성 데이터 실행은 같은 파라미터로 다시 실행하면 이어서 끝난다`() {
        val spec = SampleSpec(count = 1_000, merchantCount = 3, fromDate = LocalDate.of(2015, 4, 1), toDate = LocalDate.of(2015, 4, 1))
        val parameters = JobParametersBuilder().addLong("count", 1_000).addLong("merchantCount", 3)
            .addString("fromDate", "2015-04-01").addString("toDate", "2015-04-01").toJobParameters()
        val stale = jobRepository.createJobExecution("sampleDataJob", parameters)
        stale.status = BatchStatus.STARTED
        jobRepository.update(stale)

        val execution = samples.launch(spec)

        assertThat(execution.status).isEqualTo(BatchStatus.COMPLETED)
        assertThat(execution.jobInstance.id).isEqualTo(stale.jobInstance.id)
        assertThat(jdbc.queryForObject("SELECT STATUS FROM BATCH_JOB_EXECUTION WHERE JOB_EXECUTION_ID = ?", String::class.java, stale.id)).isEqualTo("FAILED")
        assertThat(count("SELECT COUNT(*) FROM payment WHERE merchant_id IN (${execution.executionContext.getString("sampleMerchantIds")})")).isEqualTo(1_000)
    }

    @Test
    fun `BAT-06 합성 데이터 Job은 백오피스 수동 실행 대상이 아니다`() {
        assertThat(launcher.jobNames).doesNotContain("sampleDataJob")
    }

    private fun count(sql: String): Long = jdbc.queryForObject(sql, Long::class.java)!!
}
