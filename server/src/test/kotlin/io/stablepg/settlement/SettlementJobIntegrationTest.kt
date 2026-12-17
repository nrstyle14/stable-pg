package io.stablepg.settlement

import io.stablepg.batch.BatchJobLauncher
import io.stablepg.batch.BatchRunResult
import io.stablepg.batch.BatchTrigger
import io.stablepg.ledger.LedgerService
import io.stablepg.merchant.MerchantService
import io.stablepg.support.IntegrationTestSupport
import io.stablepg.support.SettlementFaults
import io.stablepg.support.SettlementFixtures
import io.stablepg.support.SettlementFixtures.Companion.freshDates
import io.stablepg.support.SettlementFixtures.Companion.kst
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.batch.core.BatchStatus
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import java.math.BigInteger
import java.time.LocalDate
import java.time.LocalTime

/**
 * settlementJob(설계 9.4). 테스트마다 다른 테스트와 겹치지 않는 지난 기준일과 새 가맹점을 쓴다.
 * 금액은 토큰 최소 단위(소수 6자리)다. 100 토큰 = 100_000_000.
 */
@Import(SettlementFaults::class)
class SettlementJobIntegrationTest : IntegrationTestSupport() {

    @Autowired lateinit var launcher: BatchJobLauncher
    @Autowired lateinit var settlements: SettlementService
    @Autowired lateinit var faults: SettlementFaults
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var ledger: LedgerService
    @Autowired lateinit var merchants: MerchantService
    @Autowired lateinit var transactionManager: PlatformTransactionManager

    private lateinit var fx: SettlementFixtures

    @BeforeEach
    fun setUp() {
        fx = SettlementFixtures(jdbc, ledger, merchants, transactionManager)
        faults.reset()
    }

    @AfterEach
    fun tearDown() = faults.reset()

    @Test
    fun `TC-STL-01 승인 100 세 건과 환불 40 한 건을 정산하면 지급액은 승인 합계 − 환불 합계 − 수수료`() {
        val (date) = freshDates()
        val a = fx.merchant(feeBps = 100)
        val pays = fx.approvedMany(a, listOf(100 * T, 100 * T, 100 * T), kst(date))
        fx.refunded(pays[0], 40 * T, kst(date, LocalTime.of(15, 0)))

        assertThat(run(date).status).isEqualTo(BatchStatus.COMPLETED)

        val s = settlementOf(a, date)!!
        assertThat(s.approvedAmount).isEqualTo(big(300 * T))
        assertThat(s.refundedAmount).isEqualTo(big(40 * T))
        // 승인 수수료 3 − 환급 수수료 0.4
        assertThat(s.feeAmount).isEqualTo(big(3 * T - 400_000))
        assertThat(s.payoutAmount).isEqualTo(big(300 * T - 40 * T - (3 * T - 400_000)))
        assertThat(s.status).isEqualTo(SettlementStatus.CONFIRMED)

        // 확정: 분개, 출금, Outbox가 함께 기록된다.
        assertThat(journals("SETTLEMENT_CONFIRMED", s.id)).isEqualTo(1)
        assertThat(withdrawal(s.id)).isEqualTo(s.payoutAmount to "REQUESTED")
        assertThat(outbox("settlement.confirmed", s.id)).isEqualTo(1)
        assertThat(merchantPayableDebit(s.id)).isEqualTo(s.payoutAmount)
    }

    @Test
    fun `TC-STL-02 수수료율이 다른 가맹점에 같은 거래를 만들면 수수료가 각 수수료율대로 계산된다`() {
        val (date) = freshDates()
        val a = fx.merchant(feeBps = 100)
        val b = fx.merchant(feeBps = 250)
        listOf(a, b).forEach { m ->
            val pays = fx.approvedMany(m, listOf(100 * T, 37 * T + 123_457), kst(date))
            fx.refunded(pays[1], 10 * T, kst(date, LocalTime.of(20, 0)))
        }

        run(date)

        val sa = settlementOf(a, date)!!
        val sb = settlementOf(b, date)!!
        assertThat(sa.feeAmount).isEqualTo(expectedFee(listOf(100 * T, 37 * T + 123_457), 100, refundOf = 37 * T + 123_457, refund = 10 * T))
        assertThat(sb.feeAmount).isEqualTo(expectedFee(listOf(100 * T, 37 * T + 123_457), 250, refundOf = 37 * T + 123_457, refund = 10 * T))
        assertThat(sa.approvedAmount).isEqualTo(sb.approvedAmount)
        assertThat(sa.payoutAmount - sb.payoutAmount).isEqualTo(sb.feeAmount - sa.feeAmount)
    }

    @Test
    fun `TC-STL-03 전일 승인분을 기준일에 전액 환불해 지급액이 음수면 CARRIED_OVER, 출금 없이 다음 기준일 이월액에 반영`() {
        val (day1, day2, day3) = freshDates(3)
        val m = fx.merchant(feeBps = 100)
        val pay = fx.approved(m, 100 * T, kst(day1))
        run(day1)
        assertThat(settlementOf(m, day1)!!.status).isEqualTo(SettlementStatus.CONFIRMED)

        fx.refunded(pay, 100 * T, kst(day2))
        run(day2)
        val s2 = settlementOf(m, day2)!!
        // 환불 100, 환급 수수료 1 → 수수료 −1, 지급액 −100 + 1 = −99
        assertThat(s2.feeAmount).isEqualTo(big(-1 * T))
        assertThat(s2.payoutAmount).isEqualTo(big(-99 * T))
        assertThat(s2.status).isEqualTo(SettlementStatus.CARRIED_OVER)
        assertThat(withdrawalCount(s2.id)).isZero()
        assertThat(journals("SETTLEMENT_CONFIRMED", s2.id)).isZero()

        fx.approved(m, 300 * T, kst(day3))
        run(day3)
        val s3 = settlementOf(m, day3)!!
        assertThat(s3.carryInAmount).isEqualTo(big(-99 * T))
        assertThat(s3.payoutAmount).isEqualTo(big(300 * T - 3 * T - 99 * T))
        assertThat(s3.status).isEqualTo(SettlementStatus.CONFIRMED)
    }

    @Test
    fun `이월만 있고 거래가 없는 날에도 이월액으로 정산 행을 만들어 다시 이월한다`() {
        val (day1, day2) = freshDates(2)
        val m = fx.merchant(feeBps = 100)
        jdbc.update(
            "INSERT INTO settlement (merchant_id, settle_date, approved_amount, refunded_amount, fee_amount, carry_in_amount, payout_amount, status, created_at, updated_at) " +
                "VALUES (?, ?, 0, 0, 0, 0, ?, 'CARRIED_OVER', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))",
            m, day1, -5 * T,
        )
        run(day2)
        val s = settlementOf(m, day2)!!
        assertThat(s.carryInAmount).isEqualTo(big(-5 * T))
        assertThat(s.payoutAmount).isEqualTo(big(-5 * T))
        assertThat(s.status).isEqualTo(SettlementStatus.CARRIED_OVER)
    }

    @Test
    fun `TC-STL-06 같은 기준일로 정산을 두 번 실행해도 정산, 명세, 분개, 출금 행 수가 그대로다`() {
        val (date) = freshDates()
        val m = fx.merchant(feeBps = 100)
        val pays = fx.approvedMany(m, listOf(10 * T, 20 * T), kst(date))
        fx.refunded(pays[0], 5 * T, kst(date))
        run(date)
        val before = counts(m, date)

        // 같은 기준일은 완료 후 다시 실행되지 않는다.
        assertThat(launcher.launch(JOB, date.toString(), BatchTrigger.MANUAL)).isInstanceOf(BatchRunResult.Rejected::class.java)
        // rerun으로 새 JobInstance를 만들어도 결과는 같다(BAT-04).
        val rerun = launcher.launch(JOB, date.toString(), BatchTrigger.MANUAL, rerun = true) as BatchRunResult.Executed
        assertThat(rerun.status).isEqualTo(BatchStatus.COMPLETED)
        assertThat(counts(m, date)).isEqualTo(before)
        assertThat(before).isEqualTo(Counts(settlements = 1, items = 3, journals = 1, withdrawals = 1))
    }

    @Test
    fun `TC-STL-07 정산 1건의 명세를 합산하면 정산의 승인, 환불, 수수료 금액과 같다`() {
        val (date) = freshDates()
        val m = fx.merchant(feeBps = 175)
        val pays = fx.approvedMany(m, (1..1203).map { 1_000_000L + it * 7_919 }, kst(date))
        pays.take(17).forEach { fx.refunded(it, it.amount.toLong() / 3, kst(date, LocalTime.of(23, 0))) }
        run(date)
        val s = settlementOf(m, date)!!

        val items = generateSequence(settlements.items(s.id)) { page -> if (page.size < 1000) null else settlements.items(s.id, page.last().id) }.flatten().toList()
        assertThat(items).hasSize(1203 + 17)
        val payments = items.filter { it.itemType == SettlementItemType.PAYMENT }
        val refunds = items.filter { it.itemType == SettlementItemType.REFUND }
        assertThat(payments.sumOf { it.amount }).isEqualTo(s.approvedAmount)
        assertThat(refunds.sumOf { it.amount }).isEqualTo(s.refundedAmount)
        assertThat(payments.sumOf { it.feeAmount } - refunds.sumOf { it.feeAmount }).isEqualTo(s.feeAmount)
        assertThat(s.approvedAmount - s.refundedAmount - s.feeAmount + s.carryInAmount).isEqualTo(s.payoutAmount)
    }

    @Test
    fun `TC-STL-10 승인 시각이 KST 23시 59분 59초 999999인 결제만 기준일에 들고 다음 날 0시 결제는 다음 기준일에 든다`() {
        val (date, next) = freshDates(2)
        val m = fx.merchant(feeBps = 100)
        val last = fx.approved(m, 11 * T, kst(date, LocalTime.of(23, 59, 59, 999_999_000)))
        val first = fx.approved(m, 22 * T, kst(next, LocalTime.MIDNIGHT))

        run(date)
        val s = settlementOf(m, date)!!
        assertThat(itemIds(s.id)).containsExactly(last.id)
        assertThat(s.approvedAmount).isEqualTo(big(11 * T))

        run(next)
        assertThat(itemIds(settlementOf(m, next)!!.id)).containsExactly(first.id)
    }

    @Test
    fun `TC-STL-11 기준일에 거래가 없는 가맹점은 정산 행이 없다`() {
        val (date, other) = freshDates(2)
        val active = fx.merchant(feeBps = 100)
        val idle = fx.merchant(feeBps = 100)
        fx.approved(active, 5 * T, kst(date))
        fx.approved(idle, 5 * T, kst(other))

        run(date)

        assertThat(settlementOf(active, date)).isNotNull()
        assertThat(settlementOf(idle, date)).isNull()
    }

    @Test
    fun `보류 가맹점의 정산은 HELD로 두고 분개와 출금을 만들지 않는다`() {
        val (date) = freshDates()
        val m = fx.merchant(feeBps = 100, hold = true)
        fx.approved(m, 50 * T, kst(date))
        run(date)
        val s = settlementOf(m, date)!!
        assertThat(s.status).isEqualTo(SettlementStatus.HELD)
        assertThat(withdrawalCount(s.id)).isZero()
        assertThat(journals("SETTLEMENT_CONFIRMED", s.id)).isZero()
    }

    @Test
    fun `명세와 원장의 MERCHANT_PAYABLE 증감이 다르면 Job을 실패시키고 확정하지 않는다`() {
        val (date) = freshDates()
        val m = fx.merchant(feeBps = 100)
        fx.approved(m, 50 * T, kst(date))
        // 원장에 승인 분개가 없는 승인 결제
        fx.approved(m, 10 * T, kst(date)).also { jdbc.update("DELETE e, t FROM ledger_txn t JOIN ledger_entry e ON e.txn_id = t.id WHERE t.ref_type = 'PAYMENT' AND t.ref_id = ?", it.id) }

        val result = run(date)

        assertThat(result.status).isEqualTo(BatchStatus.FAILED)
        assertThat(stepStatus(result.executionId, "verifyStep")).isEqualTo("FAILED")
        val s = settlementOf(m, date)!!
        assertThat(s.status).isEqualTo(SettlementStatus.CALCULATED)
        assertThat(withdrawalCount(s.id)).isZero()
    }

    @Test
    fun `리오그로 되돌렸다가 다시 승인된 결제는 마지막 승인만 세어 검증을 통과하고 한 번만 지급한다`() {
        val (date) = freshDates()
        val m = fx.merchant(feeBps = 100)
        val p = fx.approved(m, 100_000_000, kst(date))
        ledger.record(io.stablepg.ledger.Journals.paymentReverted(p.id, m, p.amount, p.fee))
        ledger.record(io.stablepg.ledger.Journals.paymentApproved(p.id, m, p.amount, p.fee, attempt = 1))

        assertThat(run(date).status).isEqualTo(BatchStatus.COMPLETED)

        assertThat(settlementOf(m, date)!!.payoutAmount).isEqualTo(big(99_000_000))
    }

    @Test
    fun `기준일은 오늘(KST)보다 이전이어야 한다`() {
        val today = LocalDate.now(java.time.ZoneId.of("Asia/Seoul"))
        assertThatThrownBy { launcher.launch(JOB, today.toString(), BatchTrigger.MANUAL) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `TC-BAT-01 정산 수집 스텝의 세 번째 청크에서 예외를 낸 뒤 재시작하면 실패 지점부터 이어서 처리하고 결과는 정상 실행과 같다`() {
        val (date, control) = freshDates(2)
        val amounts = (1..2_500).map { 1_000_000L + it }
        val m = fx.merchant(feeBps = 120)
        fx.approvedMany(m, amounts, kst(date))
        val c = fx.merchant(feeBps = 120)
        fx.approvedMany(c, amounts, kst(control))

        faults.failWhen = { n, _ -> n == 3 }
        val failed = run(date)
        assertThat(failed.status).isEqualTo(BatchStatus.FAILED)
        // 앞 두 청크(2,000건)는 커밋됐다.
        assertThat(itemCount(settlementOf(m, date)!!.id)).isEqualTo(2_000)

        val restarted = run(date)
        assertThat(restarted.status).isEqualTo(BatchStatus.COMPLETED)
        // 재시작은 같은 JobInstance에서 실패한 청크부터 읽는다.
        assertThat(stepRead(restarted.executionId, "collectPaymentWorker%")).isEqualTo(500)

        run(control)
        val s = settlementOf(m, date)!!
        val expected = settlementOf(c, control)!!
        assertThat(itemCount(s.id)).isEqualTo(2_500)
        assertThat(listOf(s.approvedAmount, s.feeAmount, s.payoutAmount, s.status))
            .isEqualTo(listOf(expected.approvedAmount, expected.feeAmount, expected.payoutAmount, expected.status))
    }

    @Test
    fun `TC-BAT-02 파티션 4개 중 하나만 실패시키고 재시작하면 실패한 파티션만 다시 실행한다`() {
        val (date) = freshDates()
        val ms = (1..4).map { fx.merchant(feeBps = 100) }
        ms.forEach { fx.approvedMany(it, listOf(3 * T, 4 * T), kst(date)) }
        val target = ms[2]
        faults.failWhen = { _, chunk -> chunk.items.any { it.merchantId == target } }

        val failed = run(date)
        assertThat(failed.status).isEqualTo(BatchStatus.FAILED)
        val failedPartitions = partitions(failed.executionId, "collectPaymentWorker%")
        assertThat(failedPartitions.values.count { it == "COMPLETED" }).isEqualTo(3)
        assertThat(failedPartitions.values.count { it == "FAILED" }).isEqualTo(1)

        val restarted = run(date)
        assertThat(restarted.status).isEqualTo(BatchStatus.COMPLETED)
        val rerunPartitions = partitions(restarted.executionId, "collectPaymentWorker%")
        assertThat(rerunPartitions.keys).containsExactlyElementsOf(failedPartitions.filterValues { it == "FAILED" }.keys)

        ms.forEach { m ->
            val s = settlementOf(m, date)!!
            assertThat(itemCount(s.id)).isEqualTo(2)
            assertThat(s.status).isEqualTo(SettlementStatus.CONFIRMED)
        }
    }

    // ---- 도우미 ----

    data class Counts(val settlements: Int, val items: Int, val journals: Int, val withdrawals: Int)

    private fun counts(merchantId: Long, date: LocalDate): Counts {
        val ids = jdbc.queryForList("SELECT id FROM settlement WHERE merchant_id = ? AND settle_date = ?", Long::class.java, merchantId, date)
        val id = ids.single()
        return Counts(ids.size, itemCount(id), journals("SETTLEMENT_CONFIRMED", id), withdrawalCount(id))
    }

    private fun run(date: LocalDate): BatchRunResult.Executed =
        launcher.launch(JOB, date.toString(), BatchTrigger.MANUAL) as BatchRunResult.Executed

    private fun settlementOf(merchantId: Long, date: LocalDate): SettlementView? =
        settlements.findByDate(date, 0, 10_000).firstOrNull { it.merchantId == merchantId }

    private fun itemIds(settlementId: Long): List<Long> = settlements.items(settlementId).map { it.itemId }

    private fun itemCount(settlementId: Long): Int =
        jdbc.queryForObject("SELECT COUNT(*) FROM settlement_item WHERE settlement_id = ?", Int::class.java, settlementId)!!

    private fun journals(type: String, settlementId: Long): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM ledger_txn WHERE txn_type = ? AND ref_type = 'SETTLEMENT' AND ref_id = ?", Int::class.java, type, settlementId,
    )!!

    private fun merchantPayableDebit(settlementId: Long): BigInteger = jdbc.queryForObject(
        "SELECT e.amount FROM ledger_txn t JOIN ledger_entry e ON e.txn_id = t.id WHERE t.txn_type = 'SETTLEMENT_CONFIRMED' AND t.ref_id = ? AND e.account_code = 'MERCHANT_PAYABLE' AND e.side = 'DR'",
        java.math.BigDecimal::class.java, settlementId,
    )!!.toBigIntegerExact()

    private fun withdrawal(settlementId: Long): Pair<BigInteger, String> = jdbc.queryForObject(
        "SELECT amount, status FROM withdrawal WHERE source_type = 'SETTLEMENT' AND source_id = ?",
        { rs, _ -> rs.getBigDecimal(1).toBigIntegerExact() to rs.getString(2) }, settlementId,
    )!!

    private fun withdrawalCount(settlementId: Long): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM withdrawal WHERE source_type = 'SETTLEMENT' AND source_id = ?", Int::class.java, settlementId,
    )!!

    private fun outbox(type: String, settlementId: Long): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM outbox_event WHERE event_type = ? AND JSON_EXTRACT(payload, '$.settlementId') = ?", Int::class.java, type, settlementId,
    )!!

    private fun stepStatus(executionId: Long, step: String): String = jdbc.queryForObject(
        "SELECT STATUS FROM BATCH_STEP_EXECUTION WHERE JOB_EXECUTION_ID = ? AND STEP_NAME = ?", String::class.java, executionId, step,
    )!!

    private fun stepRead(executionId: Long, stepPattern: String): Long = jdbc.queryForObject(
        "SELECT COALESCE(SUM(READ_COUNT), 0) FROM BATCH_STEP_EXECUTION WHERE JOB_EXECUTION_ID = ? AND STEP_NAME LIKE ?", Long::class.java, executionId, stepPattern,
    )!!

    private fun partitions(executionId: Long, stepPattern: String): Map<String, String> = jdbc.query(
        "SELECT STEP_NAME, STATUS FROM BATCH_STEP_EXECUTION WHERE JOB_EXECUTION_ID = ? AND STEP_NAME LIKE ? ORDER BY STEP_NAME",
        { rs, _ -> rs.getString(1) to rs.getString(2) }, executionId, stepPattern,
    ).toMap()

    private fun expectedFee(amounts: List<Long>, bps: Int, refundOf: Long, refund: Long): BigInteger {
        val fees = amounts.map { SettlementFixtures.fee(big(it), bps) }
        val payFee = SettlementFixtures.fee(big(refundOf), bps)
        return fees.fold(BigInteger.ZERO, BigInteger::add) - payFee * big(refund) / big(refundOf)
    }

    private fun big(v: Long): BigInteger = BigInteger.valueOf(v)

    companion object {
        private const val T = 1_000_000L
        private const val JOB = "settlementJob"
    }
}
