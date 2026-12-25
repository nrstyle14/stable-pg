package io.stablepg.settlement

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.BigInteger
import java.sql.ResultSet
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/** settlement 한 행. */
data class SettlementView(
    val id: Long,
    val merchantId: Long,
    val settleDate: LocalDate,
    val approvedAmount: BigInteger,
    val refundedAmount: BigInteger,
    val feeAmount: BigInteger,
    val carryInAmount: BigInteger,
    val payoutAmount: BigInteger,
    val status: SettlementStatus,
)

/** settlement_item 한 행. */
data class SettlementItemView(
    val id: Long,
    val settlementId: Long,
    val itemType: SettlementItemType,
    val itemId: Long,
    val amount: BigInteger,
    val feeAmount: BigInteger,
)

/** 명세에 넣을 건. */
internal data class NewSettlementItem(val merchantId: Long, val itemType: SettlementItemType, val itemId: Long, val amount: BigInteger, val fee: BigInteger)

@Component
internal class SettlementStore(private val jdbc: JdbcTemplate, private val clock: Clock) {

    /**
     * 기준일의 정산 행을 CALCULATED로 만든다. 이미 있으면 건너뛴다(uk_settlement).
     * 영향 행 수는 드라이버 설정에 따라 중복도 1로 셀 수 있어 돌려주지 않는다.
     */
    fun insertCalculated(settleDate: LocalDate, carryIns: Map<Long, BigInteger>) {
        if (carryIns.isEmpty()) return
        val now = now()
        jdbc.batchUpdate(
            """
            INSERT INTO settlement (merchant_id, settle_date, approved_amount, refunded_amount, fee_amount, carry_in_amount,
                                    payout_amount, status, created_at, updated_at)
            VALUES (?, ?, 0, 0, 0, ?, ?, 'CALCULATED', ?, ?)
            ON DUPLICATE KEY UPDATE id = id
            """.trimIndent(),
            carryIns.entries.sortedBy { it.key }.map { (merchantId, carry) ->
                arrayOf<Any>(merchantId, settleDate, carry.toBigDecimal(), carry.toBigDecimal(), now, now)
            },
        )
    }

    /**
     * 기준일 이전의 가장 최근 정산이 음수로 이월된 가맹점과 그 이월액. 이월은 바로 다음 정산 하나가 받으므로
     * 가장 최근 정산만 보면 된다(설계 9.4). 0으로 이월된 건은 받을 것이 없어 빠진다.
     */
    fun carryOvers(settleDate: LocalDate): Map<Long, BigInteger> = jdbc.query(
        """
        SELECT s.merchant_id, s.payout_amount
          FROM settlement s
          JOIN (SELECT merchant_id, MAX(settle_date) AS last_date FROM settlement WHERE settle_date < ? GROUP BY merchant_id) l
            ON l.merchant_id = s.merchant_id AND l.last_date = s.settle_date
         WHERE s.status = 'CARRIED_OVER' AND s.payout_amount < 0
        """.trimIndent(),
        { rs, _ -> rs.getLong(1) to rs.getBigDecimal(2).toBigIntegerExact() },
        settleDate,
    ).toMap()

    /** 기준일 정산의 가맹점 ID 범위. 정산이 없으면 null. */
    fun merchantRange(settleDate: LocalDate): Pair<Long, Long>? = jdbc.query(
        "SELECT MIN(merchant_id), MAX(merchant_id) FROM settlement WHERE settle_date = ?",
        { rs, _ -> rs.getLong(1).takeUnless { rs.wasNull() }?.let { it to rs.getLong(2) } },
        settleDate,
    ).firstOrNull()

    /** 가맹점별 기준일 정산 ID. */
    fun idsByMerchant(settleDate: LocalDate, merchantIds: Collection<Long>): Map<Long, Long> {
        if (merchantIds.isEmpty()) return emptyMap()
        return jdbc.query(
            "SELECT merchant_id, id FROM settlement WHERE settle_date = ? AND merchant_id IN (${merchantIds.joinToString(",") { "?" }})",
            { rs, _ -> rs.getLong(1) to rs.getLong(2) },
            settleDate, *merchantIds.toTypedArray(),
        ).toMap()
    }

    /**
     * 명세를 넣는다. 같은 (item_type, item_id)가 이미 있으면 무시한다(uk_item).
     * 한 행씩 보내면 100만 건 정산에서 왕복이 시간을 차지하므로 다중 행으로 넣는다(docs/performance.md).
     */
    fun insertItems(items: List<Pair<Long, NewSettlementItem>>) {
        items.chunked(ITEMS_PER_INSERT).forEach { part ->
            jdbc.update(
                "INSERT INTO settlement_item (settlement_id, item_type, item_id, amount, fee_amount) VALUES " +
                    part.joinToString(",") { "(?, ?, ?, ?, ?)" } + " ON DUPLICATE KEY UPDATE id = settlement_item.id",
                *part.flatMap { (settlementId, item) ->
                    listOf(settlementId, item.itemType.name, item.itemId, item.amount.toBigDecimal(), item.fee.toBigDecimal())
                }.toTypedArray(),
            )
        }
    }

    /**
     * 기준일·가맹점 범위의 CALCULATED 정산을 명세 합계로 채운다(설계 9.4 4번).
     * 수수료는 승인 수수료 − 환급 수수료, 지급액은 승인 합계 − 환불 합계 − 수수료 + 이월액이다. 이미 확정된 정산은 건드리지 않는다.
     */
    fun calculate(settleDate: LocalDate, merchantFrom: Long, merchantTo: Long): Int = jdbc.update(
        """
        UPDATE settlement s
          LEFT JOIN (SELECT i.settlement_id,
                            SUM(CASE i.item_type WHEN 'PAYMENT' THEN i.amount ELSE 0 END) AS approved,
                            SUM(CASE i.item_type WHEN 'REFUND' THEN i.amount ELSE 0 END) AS refunded,
                            SUM(CASE i.item_type WHEN 'PAYMENT' THEN i.fee_amount ELSE -i.fee_amount END) AS fee
                       FROM settlement_item i
                       JOIN settlement t ON t.id = i.settlement_id
                      WHERE t.settle_date = ? AND t.merchant_id BETWEEN ? AND ?
                      GROUP BY i.settlement_id) a ON a.settlement_id = s.id
           SET s.approved_amount = COALESCE(a.approved, 0),
               s.refunded_amount = COALESCE(a.refunded, 0),
               s.fee_amount = COALESCE(a.fee, 0),
               s.payout_amount = COALESCE(a.approved, 0) - COALESCE(a.refunded, 0) - COALESCE(a.fee, 0) + s.carry_in_amount,
               s.updated_at = ?
         WHERE s.settle_date = ? AND s.merchant_id BETWEEN ? AND ? AND s.status = 'CALCULATED'
        """.trimIndent(),
        settleDate, merchantFrom, merchantTo, now(), settleDate, merchantFrom, merchantTo,
    )

    /** 기준일의 정산을 기본키 순서로 afterId 다음부터 limit건. status를 주면 그 상태만. */
    fun findByDate(settleDate: LocalDate, status: SettlementStatus?, afterId: Long, limit: Int): List<SettlementView> =
        if (status == null) {
            jdbc.query("$SELECT WHERE settle_date = ? AND id > ? ORDER BY id LIMIT ?", ::map, settleDate, afterId, limit)
        } else {
            jdbc.query("$SELECT WHERE settle_date = ? AND status = ? AND id > ? ORDER BY id LIMIT ?", ::map, settleDate, status.name, afterId, limit)
        }

    fun find(id: Long): SettlementView? = jdbc.query("$SELECT WHERE id = ?", ::map, id).firstOrNull()

    /** 백오피스 정산 목록. 기준일이 있으면 ix_settlement_date, 가맹점만 있으면 uk_settlement의 가맹점 구간을 탄다. */
    fun search(settleDate: LocalDate?, merchantId: Long?, status: SettlementStatus?, afterId: Long, limit: Int): List<SettlementView> {
        val where = mutableListOf("id > ?")
        val args = mutableListOf<Any>(afterId)
        settleDate?.let { where += "settle_date = ?"; args += it }
        merchantId?.let { where += "merchant_id = ?"; args += it }
        status?.let { where += "status = ?"; args += it.name }
        return jdbc.query("$SELECT WHERE ${where.joinToString(" AND ")} ORDER BY id LIMIT ?", ::map, *(args + limit).toTypedArray())
    }

    /** ix_settlement_status를 탄다. */
    fun pendingPayout(): PendingPayout = jdbc.queryForObject(
        "SELECT COUNT(*), COALESCE(SUM(payout_amount), 0) FROM settlement WHERE status IN ('CONFIRMED', 'PAYOUT_REQUESTED', 'PAYOUT_FAILED', 'HELD')",
        { rs, _ -> PendingPayout(rs.getLong(1), rs.getBigDecimal(2).toBigIntegerExact()) },
    )!!

    /** 가맹점의 HELD 정산 ID. uk_settlement의 가맹점 구간을 탄다. */
    fun heldIds(merchantId: Long): List<Long> =
        jdbc.queryForList("SELECT id FROM settlement WHERE merchant_id = ? AND status = 'HELD' ORDER BY id", Long::class.java, merchantId)

    fun lock(id: Long): SettlementView? = jdbc.query("$SELECT WHERE id = ? FOR UPDATE", ::map, id).firstOrNull()

    /** 명세를 기본키 순서로 afterId 다음부터 limit건. ix_item_settlement를 탄다. */
    fun itemizedPayments(paymentIds: Collection<Long>): Set<Long> {
        if (paymentIds.isEmpty()) return emptySet()
        return jdbc.queryForList(
            "SELECT item_id FROM settlement_item WHERE item_type = 'PAYMENT' AND item_id IN (${paymentIds.joinToString(",") { "?" }})",
            Long::class.java, *paymentIds.toTypedArray(),
        ).toSet()
    }

    fun items(settlementId: Long, afterId: Long, limit: Int): List<SettlementItemView> = jdbc.query(
        "SELECT id, settlement_id, item_type, item_id, amount, fee_amount FROM settlement_item WHERE settlement_id = ? AND id > ? ORDER BY id LIMIT ?",
        { rs, _ ->
            SettlementItemView(
                rs.getLong("id"), rs.getLong("settlement_id"), SettlementItemType.valueOf(rs.getString("item_type")),
                rs.getLong("item_id"), rs.getBigDecimal("amount").toBigIntegerExact(), rs.getBigDecimal("fee_amount").toBigIntegerExact(),
            )
        },
        settlementId, afterId, limit,
    )

    /** 조건부 상태 변경. 영향 행이 0이면 다른 처리가 먼저 바꾼 것이다. */
    fun changeStatus(id: Long, from: SettlementStatus, to: SettlementStatus): Boolean {
        check(from.canTransitionTo(to)) { "정산 상태를 $from 에서 $to (으)로 바꿀 수 없습니다" }
        return jdbc.update("UPDATE settlement SET status = ?, updated_at = ? WHERE id = ? AND status = ?", to.name, now(), id, from.name) == 1
    }

    private fun map(rs: ResultSet, @Suppress("UNUSED_PARAMETER") row: Int) = SettlementView(
        id = rs.getLong("id"),
        merchantId = rs.getLong("merchant_id"),
        settleDate = rs.getObject("settle_date", LocalDate::class.java),
        approvedAmount = big(rs, "approved_amount"),
        refundedAmount = big(rs, "refunded_amount"),
        feeAmount = big(rs, "fee_amount"),
        carryInAmount = big(rs, "carry_in_amount"),
        payoutAmount = big(rs, "payout_amount"),
        status = SettlementStatus.valueOf(rs.getString("status")),
    )

    private fun big(rs: ResultSet, column: String): BigInteger = rs.getBigDecimal(column).toBigIntegerExact()

    private fun BigInteger.toBigDecimal() = BigDecimal(this)

    private fun now(): LocalDateTime = LocalDateTime.ofInstant(Instant.now(clock).truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC)

    companion object {
        private const val ITEMS_PER_INSERT = 1000
        private const val SELECT =
            "SELECT id, merchant_id, settle_date, approved_amount, refunded_amount, fee_amount, carry_in_amount, payout_amount, status FROM settlement"
    }
}
