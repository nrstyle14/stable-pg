package io.stablepg.refund

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/** 정산 명세에 넣을 완료된 환불. amount는 환불액, feeRefund는 환급 수수료다. */
data class SettlementRefund(val id: Long, val merchantId: Long, val amount: BigInteger, val feeRefund: BigInteger)

/**
 * 정산(설계 9.4)이 쓰는 환불 조회 공개 서비스. 기준 구간은 [from, to)이고 UTC 순간으로 받는다.
 * 완료된 환불은 status가 COMPLETED이고 completed_at이 구간 안인 환불이다. 실패한 환불도 completed_at이 있으므로 상태로 거른다.
 */
interface RefundSettlementService {
    /** 구간 안에 완료된 환불이 있는 가맹점 ID. */
    fun merchantsWithCompletedRefunds(from: Instant, to: Instant): List<Long>

    /** 가맹점 ID [merchantFrom, merchantTo] 범위에서 구간 안에 완료된 환불을 기본키 순서로 afterId 다음부터 limit건. */
    fun findCompleted(merchantFrom: Long, merchantTo: Long, from: Instant, to: Instant, afterId: Long, limit: Int): List<SettlementRefund>

    /** 환불 ID별 원 결제의 ID. 없는 환불은 빠진다. */
    fun findPaymentIds(refundIds: Collection<Long>): Map<Long, Long>
}

@Service
internal class DefaultRefundSettlementService(private val jdbc: JdbcTemplate) : RefundSettlementService {

    override fun merchantsWithCompletedRefunds(from: Instant, to: Instant): List<Long> = jdbc.queryForList(
        """
        SELECT merchant_id FROM refund FORCE INDEX (ix_refund_settle)
         WHERE completed_at >= ? AND completed_at < ? AND status = 'COMPLETED'
         GROUP BY merchant_id
        """.trimIndent(),
        Long::class.java, utc(from), utc(to),
    )

    override fun findCompleted(merchantFrom: Long, merchantTo: Long, from: Instant, to: Instant, afterId: Long, limit: Int): List<SettlementRefund> =
        jdbc.query(
            """
            SELECT id, merchant_id, amount, fee_refund
              FROM refund FORCE INDEX (ix_refund_settle)
             WHERE merchant_id BETWEEN ? AND ? AND completed_at >= ? AND completed_at < ? AND status = 'COMPLETED' AND id > ?
             ORDER BY id
             LIMIT ?
            """.trimIndent(),
            { rs, _ ->
                SettlementRefund(
                    rs.getLong("id"), rs.getLong("merchant_id"),
                    rs.getBigDecimal("amount").toBigIntegerExact(), rs.getBigDecimal("fee_refund").toBigIntegerExact(),
                )
            },
            merchantFrom, merchantTo, utc(from), utc(to), afterId, limit,
        )

    override fun findPaymentIds(refundIds: Collection<Long>): Map<Long, Long> {
        if (refundIds.isEmpty()) return emptyMap()
        val ids = refundIds.distinct()
        return jdbc.query(
            "SELECT id, payment_id FROM refund WHERE id IN (${ids.joinToString(",") { "?" }})",
            { rs, _ -> rs.getLong("id") to rs.getLong("payment_id") },
            *ids.toTypedArray(),
        ).toMap()
    }

    private fun utc(instant: Instant) = LocalDateTime.ofInstant(instant, ZoneOffset.UTC)
}
