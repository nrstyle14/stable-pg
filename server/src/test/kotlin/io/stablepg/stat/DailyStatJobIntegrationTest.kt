package io.stablepg.stat

import io.stablepg.batch.BatchExecutionQuery
import io.stablepg.batch.BatchJobLauncher
import io.stablepg.batch.BatchRunResult
import io.stablepg.batch.BatchTrigger
import io.stablepg.ledger.Journals
import io.stablepg.ledger.LedgerService
import io.stablepg.merchant.MerchantService
import io.stablepg.support.IntegrationTestSupport
import io.stablepg.support.SettlementFixtures
import io.stablepg.support.SettlementFixtures.Companion.freshDates
import io.stablepg.support.SettlementFixtures.Companion.kst
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.batch.core.BatchStatus
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneOffset

/**
 * dailyStatJob(설계 9.6). 테스트마다 다른 테스트와 겹치지 않는 지난 기준일과 새 가맹점을 쓴다.
 * 테스트 데이터의 분개는 지금 시각으로 기록되므로, 실제 흐름처럼 승인·완료 시각으로 옮긴다.
 */
class DailyStatJobIntegrationTest : IntegrationTestSupport() {

    @Autowired lateinit var launcher: BatchJobLauncher
    @Autowired internal lateinit var history: BatchExecutionQuery
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var ledger: LedgerService
    @Autowired lateinit var merchants: MerchantService
    @Autowired lateinit var transactionManager: PlatformTransactionManager

    private lateinit var fx: SettlementFixtures

    @BeforeEach
    fun setUp() {
        fx = SettlementFixtures(jdbc, ledger, merchants, transactionManager)
    }

    @Test
    fun `TC-BAT-07 집계를 틀리게 바꾼 뒤 Job을 실행하면 원장 기준 값으로 복구되고 검증 스텝을 통과한다`() {
        val (date) = freshDates()
        val a = fx.merchant(feeBps = 100)
        val b = fx.merchant(feeBps = 250)
        val idle = fx.merchant(feeBps = 100)
        val pays = approved(a, listOf(100 * T, 100 * T, 100 * T), kst(date))
        refunded(pays[0], 40 * T, kst(date, LocalTime.of(15, 0)))
        approved(b, listOf(200 * T), kst(date))
        // 값이 틀린 행, 거래가 없는데 생긴 행. b는 행이 빠져 있다.
        insertStat(date, a, 99, 12_345, 7, 1, -5)
        insertStat(date, idle, 1, 1, 1, 1, 1)

        val result = run(date)

        assertThat(result.status).isEqualTo(BatchStatus.COMPLETED)
        // 파티션 건수를 두 번 세지 않는다. 실행 결과와 백오피스 목록이 같다.
        assertThat(result.writeCount).isEqualTo(2)
        assertThat(history.list("dailyStatJob", null, 50).single { it.executionId == result.executionId }.writeCount).isEqualTo(2)
        assertThat(stats(date)).containsExactlyInAnyOrderEntriesOf(
            mapOf(
                a to Stat(3, 300 * T, 1, 40 * T, 3 * T - 400_000),
                b to Stat(1, 200 * T, 0, 0, 5 * T),
            ),
        )
        assertThat(stepStatus(result.executionId, "verifyStep")).isEqualTo("COMPLETED")
    }

    @Test
    fun `TC-BAT-07 다시 실행해도 결과가 같고 다른 날의 집계는 건드리지 않는다`() {
        val (date, next) = freshDates(2)
        val m = fx.merchant(feeBps = 100)
        approved(m, listOf(100 * T), kst(date))
        insertStat(next, m, 5, 5, 5, 5, 5)

        run(date)
        val first = stats(date)
        run(date, rerun = true)

        assertThat(stats(date)).isEqualTo(first).containsEntry(m, Stat(1, 100 * T, 0, 0, 1 * T))
        assertThat(stats(next)).containsEntry(m, Stat(5, 5, 5, 5, 5))
    }

    @Test
    fun `AGG-02 하루는 KST 자정부터 다음 자정 전까지이고, 전날 전송을 시작한 환불은 완료일에 들어간다`() {
        val (date, next) = freshDates(2)
        val m = fx.merchant(feeBps = 100)
        val first = approved(m, listOf(100 * T), kst(date, LocalTime.MIDNIGHT)).single()
        approved(m, listOf(10 * T), kst(next, LocalTime.MIDNIGHT).minusNanos(1_000))
        approved(m, listOf(1 * T), kst(next, LocalTime.MIDNIGHT))
        val refund = refunded(first, 50 * T, kst(next, LocalTime.of(0, 1)))
        moveJournals("REFUND", listOf(refund), kst(date, LocalTime.of(23, 59)), "REFUND_ACCEPTED")

        assertThat(run(date).status).isEqualTo(BatchStatus.COMPLETED)
        assertThat(run(next).status).isEqualTo(BatchStatus.COMPLETED)

        assertThat(stats(date)).containsEntry(m, Stat(2, 110 * T, 0, 0, 1_100_000))
        // 승인 수수료 0.01 − 환급 수수료 0.5
        assertThat(stats(next)).containsEntry(m, Stat(1, 1 * T, 1, 50 * T, 10_000 - 500_000))
    }

    @Test
    fun `AGG-02 나중에 리오그로 되돌려진 승인은 집계와 원장 합계에서 모두 빠진다`() {
        val (date) = freshDates()
        val m = fx.merchant(feeBps = 100)
        val (kept, reverted) = approved(m, listOf(100 * T, 30 * T), kst(date))
        ledger.record(Journals.paymentReverted(reverted.id, m, reverted.amount, reverted.fee))
        jdbc.update("UPDATE payment SET status = 'REQUESTED', fee_amount = 0, approved_at = NULL WHERE id = ?", reverted.id)

        assertThat(run(date).status).isEqualTo(BatchStatus.COMPLETED)

        assertThat(stats(date)).containsEntry(m, Stat(1, 100 * T, 0, 0, kept.fee.toLong()))
    }

    @Test
    fun `AGG-02 되돌려진 뒤 다른 날 다시 승인된 결제는 다시 승인된 날에만 들어가고 두 날 모두 검증을 통과한다`() {
        val (date, next) = freshDates(2)
        val m = fx.merchant(feeBps = 100)
        val p = approved(m, listOf(100 * T), kst(date)).single()
        ledger.record(Journals.paymentReverted(p.id, m, p.amount, p.fee))
        val again = ledger.record(Journals.paymentApproved(p.id, m, p.amount, p.fee, attempt = 1))
        val at = LocalDateTime.ofInstant(kst(next), ZoneOffset.UTC)
        jdbc.update("UPDATE ledger_entry SET created_at = ? WHERE txn_id = ?", at, again.txnId)
        jdbc.update("UPDATE payment SET approved_at = ? WHERE id = ?", at, p.id)

        assertThat(run(date).status).isEqualTo(BatchStatus.COMPLETED)
        assertThat(run(next).status).isEqualTo(BatchStatus.COMPLETED)

        assertThat(stats(date)).isEmpty()
        assertThat(stats(next)).containsEntry(m, Stat(1, 100 * T, 0, 0, 1 * T))
    }

    @Test
    fun `AGG-02 재산출 결과가 원장과 다르면 Job이 실패하고, 원인을 고쳐 재시작하면 다시 합산해 통과한다`() {
        val (date) = freshDates()
        val m = fx.merchant(feeBps = 100)
        val pay = approved(m, listOf(100 * T), kst(date)).single()
        jdbc.update("UPDATE payment SET amount = amount + 1 WHERE id = ?", pay.id)

        val failed = run(date)

        assertThat(failed.status).isEqualTo(BatchStatus.FAILED)
        assertThat(stepStatus(failed.executionId, "verifyStep")).isEqualTo("FAILED")
        assertThat(jdbc.queryForObject("SELECT EXIT_MESSAGE FROM BATCH_STEP_EXECUTION WHERE JOB_EXECUTION_ID = ? AND STEP_NAME = 'verifyStep'", String::class.java, failed.executionId))
            .contains("집계와 원장 합계가 다릅니다")

        jdbc.update("UPDATE payment SET amount = amount - 1 WHERE id = ?", pay.id)
        val restarted = launcher.restart(failed.executionId, BatchTrigger.MANUAL) as BatchRunResult.Executed

        assertThat(restarted.status).isEqualTo(BatchStatus.COMPLETED)
        assertThat(stats(date)).containsEntry(m, Stat(1, 100 * T, 0, 0, 1 * T))
    }

    @Test
    fun `AGG-02 원장에만 있거나 결제에만 있는 승인도 검증에서 걸린다`() {
        val (ledgerOnly, paymentOnly) = freshDates(2)
        val m = fx.merchant(feeBps = 100)
        val a = approved(m, listOf(100 * T), kst(ledgerOnly)).single()
        jdbc.update("UPDATE payment SET approved_at = NULL WHERE id = ?", a.id)
        val b = approved(m, listOf(100 * T), kst(paymentOnly)).single()
        moveJournals("PAYMENT", listOf(b.id), kst(paymentOnly.plusDays(400)))

        assertThat(run(ledgerOnly).status).isEqualTo(BatchStatus.FAILED)
        assertThat(run(paymentOnly).status).isEqualTo(BatchStatus.FAILED)
    }

    @Test
    fun `BAT-02 집계 행이 없는 날을 여러 파티션이 동시에 써도 교착 없이 끝난다`() {
        repeat(20) {
            val (date) = freshDates()
            val ids = (1..8).map { fx.merchant(feeBps = 100) }
            ids.forEach { approved(it, listOf(100 * T), kst(date)) }

            assertThat(run(date).status).describedAs("$date 첫 실행").isEqualTo(BatchStatus.COMPLETED)
            assertThat(run(date, rerun = true).status).describedAs("$date 재실행").isEqualTo(BatchStatus.COMPLETED)
            assertThat(stats(date).keys).containsExactlyInAnyOrderElementsOf(ids)
        }
    }

    @Test
    fun `AGG-02 거래가 없는 날은 빈 집계로 통과한다`() {
        val (date) = freshDates()

        assertThat(run(date).status).isEqualTo(BatchStatus.COMPLETED)
        assertThat(stats(date)).isEmpty()
    }

    // ---- 도우미 ----

    private data class Stat(val approvedCount: Long, val approved: Long, val refundedCount: Long, val refunded: Long, val fee: Long)

    private fun run(date: LocalDate, rerun: Boolean = false): BatchRunResult.Executed =
        launcher.launch("dailyStatJob", date.toString(), BatchTrigger.MANUAL, rerun) as BatchRunResult.Executed

    private fun approved(merchantId: Long, amounts: List<Long>, at: Instant): List<SettlementFixtures.Pay> =
        fx.approvedMany(merchantId, amounts, at).also { pays -> moveJournals("PAYMENT", pays.map { it.id }, at) }

    private fun refunded(pay: SettlementFixtures.Pay, amount: Long, at: Instant): Long =
        fx.refunded(pay, amount, at).also { moveJournals("REFUND", listOf(it), at) }

    private fun moveJournals(refType: String, refIds: List<Long>, at: Instant, type: String? = null) = refIds.forEach { id ->
        jdbc.update(
            "UPDATE ledger_txn t JOIN ledger_entry e ON e.txn_id = t.id SET t.created_at = ?, e.created_at = ? " +
                "WHERE t.ref_type = ? AND t.ref_id = ? AND t.txn_type = COALESCE(?, t.txn_type)",
            LocalDateTime.ofInstant(at, ZoneOffset.UTC), LocalDateTime.ofInstant(at, ZoneOffset.UTC), refType, id, type,
        )
    }

    private fun insertStat(date: LocalDate, merchantId: Long, vararg values: Long) {
        jdbc.update("INSERT INTO daily_merchant_stat VALUES (?, ?, ?, ?, ?, ?, ?)", date, merchantId, *values.toTypedArray())
    }

    private fun stats(date: LocalDate): Map<Long, Stat> = jdbc.query(
        "SELECT * FROM daily_merchant_stat WHERE stat_date = ?",
        { rs, _ ->
            fun dec(c: String) = (rs.getBigDecimal(c) as BigDecimal).longValueExact()
            rs.getLong("merchant_id") to
                Stat(rs.getLong("approved_count"), dec("approved_amount"), rs.getLong("refunded_count"), dec("refunded_amount"), dec("fee_amount"))
        },
        date,
    ).toMap()

    private fun stepStatus(executionId: Long, step: String): String? =
        jdbc.queryForObject("SELECT STATUS FROM BATCH_STEP_EXECUTION WHERE JOB_EXECUTION_ID = ? AND STEP_NAME = ?", String::class.java, executionId, step)

    companion object {
        private const val T = 1_000_000L
    }
}
