package io.stablepg.stat

import io.stablepg.ledger.LedgerQueryService
import io.stablepg.payment.PaymentSettlementService
import io.stablepg.payment.PaymentStatService
import io.stablepg.refund.RefundSettlementService
import io.stablepg.refund.RefundStatService
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * 집계 값 또는 증분. 승인은 승인된 날, 환불은 전송이 확정된 날에 넣는다.
 * fee는 정산(설계 9.4)과 같이 승인 수수료 − 환급 수수료다. 환불만 있는 날은 음수가 된다.
 */
internal data class StatTotals(
    val approvedCount: Long = 0,
    val approvedAmount: BigInteger = BigInteger.ZERO,
    val refundedCount: Long = 0,
    val refundedAmount: BigInteger = BigInteger.ZERO,
    val fee: BigInteger = BigInteger.ZERO,
)

@Repository
internal class DailyStatStore(private val jdbc: JdbcTemplate) {

    /** 행이 없으면 만들고, 있으면 더한다. */
    fun add(date: LocalDate, merchantId: Long, delta: StatTotals) {
        jdbc.update(
            """
            INSERT INTO daily_merchant_stat (stat_date, merchant_id, approved_count, approved_amount, refunded_count, refunded_amount, fee_amount)
            VALUES (?, ?, ?, ?, ?, ?, ?) AS d
            ON DUPLICATE KEY UPDATE
              approved_count = daily_merchant_stat.approved_count + d.approved_count,
              approved_amount = daily_merchant_stat.approved_amount + d.approved_amount,
              refunded_count = daily_merchant_stat.refunded_count + d.refunded_count,
              refunded_amount = daily_merchant_stat.refunded_amount + d.refunded_amount,
              fee_amount = daily_merchant_stat.fee_amount + d.fee_amount
            """.trimIndent(),
            *row(date, merchantId, delta),
        )
    }

    /**
     * 가맹점 범위의 그날 행을 [totals]로 바꾼다. 거래가 없는 가맹점의 행은 지운다.
     * 범위로 지우지 않고 기본키로만 쓴다. 파티션 여럿이 빈 구간을 범위로 지우면 같은 갭을 잠근 채 서로의 삽입을 막아 교착이 난다.
     */
    fun replace(date: LocalDate, merchantFrom: Long, merchantTo: Long, totals: Map<Long, StatTotals>) {
        val existing = jdbc.queryForList(
            "SELECT merchant_id FROM daily_merchant_stat WHERE stat_date = ? AND merchant_id BETWEEN ? AND ?", Long::class.java, date, merchantFrom, merchantTo,
        )
        jdbc.batchUpdate(
            "DELETE FROM daily_merchant_stat WHERE stat_date = ? AND merchant_id = ?",
            (existing - totals.keys).map { arrayOf<Any>(date, it) },
        )
        jdbc.batchUpdate(
            """
            INSERT INTO daily_merchant_stat (stat_date, merchant_id, approved_count, approved_amount, refunded_count, refunded_amount, fee_amount)
            VALUES (?, ?, ?, ?, ?, ?, ?) AS d
            ON DUPLICATE KEY UPDATE
              approved_count = d.approved_count, approved_amount = d.approved_amount,
              refunded_count = d.refunded_count, refunded_amount = d.refunded_amount, fee_amount = d.fee_amount
            """.trimIndent(),
            totals.toSortedMap().map { (merchantId, t) -> row(date, merchantId, t) },
        )
    }

    fun merchantIds(date: LocalDate): List<Long> =
        jdbc.queryForList("SELECT merchant_id FROM daily_merchant_stat WHERE stat_date = ?", Long::class.java, date)

    fun sum(date: LocalDate): StatTotals = jdbc.queryForObject(
        """
        SELECT COALESCE(SUM(approved_count), 0) AS ac, COALESCE(SUM(approved_amount), 0) AS aa,
               COALESCE(SUM(refunded_count), 0) AS rc, COALESCE(SUM(refunded_amount), 0) AS ra, COALESCE(SUM(fee_amount), 0) AS fee
          FROM daily_merchant_stat WHERE stat_date = ?
        """.trimIndent(),
        { rs, _ ->
            StatTotals(
                rs.getLong("ac"), rs.getBigDecimal("aa").toBigIntegerExact(),
                rs.getLong("rc"), rs.getBigDecimal("ra").toBigIntegerExact(), rs.getBigDecimal("fee").toBigIntegerExact(),
            )
        },
        date,
    )!!

    private fun row(date: LocalDate, merchantId: Long, t: StatTotals): Array<Any> = arrayOf(
        date, merchantId, t.approvedCount, t.approvedAmount.toBigDecimal(), t.refundedCount, t.refundedAmount.toBigDecimal(), t.fee.toBigDecimal(),
    )
}

/** 집계와 원장이 맞지 않는다. Job을 실패시킨다. */
class StatVerificationException(message: String) : IllegalStateException(message)

/** dailyStatJob(설계 9.6)의 스텝이 부르는 집계 처리. 배치 패키지는 이 인터페이스로만 집계 테이블을 쓴다. */
interface DailyStatProcessing {
    /** 기준일에 승인·환불 완료 건이나 집계 행이 있는 가맹점 ID의 범위. 파티션을 나눌 때 쓴다. 없으면 null. */
    fun merchantRange(statDate: LocalDate): Pair<Long, Long>?

    /** 1. rebuildStep. 가맹점 범위의 집계를 결제와 환불에서 다시 합산해 덮어쓴다. 쓴 행 수를 돌려준다. */
    fun rebuild(statDate: LocalDate, merchantFrom: Long, merchantTo: Long): Int

    /** 2. verifyStep. 그날 집계 합계가 원장의 그날 분개 합계와 다르면 [StatVerificationException]을 던진다. */
    fun verify(statDate: LocalDate)
}

@Service
internal class DefaultDailyStatService(
    private val store: DailyStatStore,
    private val paymentDays: PaymentSettlementService,
    private val refundDays: RefundSettlementService,
    private val payments: PaymentStatService,
    private val refunds: RefundStatService,
    private val ledger: LedgerQueryService,
) : DailyStatProcessing {
    private val log = LoggerFactory.getLogger(javaClass)

    @Transactional(readOnly = true)
    override fun merchantRange(statDate: LocalDate): Pair<Long, Long>? {
        val (from, to) = day(statDate)
        val ids = paymentDays.merchantsWithApprovals(from, to) + refundDays.merchantsWithCompletedRefunds(from, to) + store.merchantIds(statDate)
        return if (ids.isEmpty()) null else ids.min() to ids.max()
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun rebuild(statDate: LocalDate, merchantFrom: Long, merchantTo: Long): Int {
        val (from, to) = day(statDate)
        val totals = payments.sumApproved(merchantFrom, merchantTo, from, to)
            .associateTo(mutableMapOf()) { it.merchantId to StatTotals(approvedCount = it.count, approvedAmount = it.amount, fee = it.fee) }
        refunds.sumCompleted(merchantFrom, merchantTo, from, to).forEach {
            val t = totals[it.merchantId] ?: StatTotals()
            totals[it.merchantId] = t.copy(refundedCount = it.count, refundedAmount = it.amount, fee = t.fee - it.feeRefund)
        }
        store.replace(statDate, merchantFrom, merchantTo, totals)
        return totals.size
    }

    @Transactional(readOnly = true)
    override fun verify(statDate: LocalDate) {
        val (from, to) = day(statDate)
        val stat = store.sum(statDate)
        val l = ledger.dailyTotals(from, to)
        val expected = StatTotals(l.approvedCount, l.approvedAmount, l.refundedCount, l.refundedAmount, l.approvedFee - l.feeRefund)
        if (stat != expected) throw StatVerificationException("집계와 원장 합계가 다릅니다: statDate=$statDate 집계=$stat 원장=$expected")
        log.info("집계 검증 완료: statDate={} {}", statDate, stat)
    }

    companion object {
        val KST: ZoneId = ZoneId.of("Asia/Seoul")

        /** 기준일의 하루. KST 00:00 이상, 다음 날 00:00 미만(설계 9.2). */
        private fun day(date: LocalDate): Pair<Instant, Instant> =
            date.atStartOfDay(KST).toInstant() to date.plusDays(1).atStartOfDay(KST).toInstant()
    }
}
