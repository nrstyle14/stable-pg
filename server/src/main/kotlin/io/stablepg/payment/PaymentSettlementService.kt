package io.stablepg.payment

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/** 정산 명세에 넣을 승인 결제. amount는 승인액, fee는 승인 시 확정한 수수료다. */
data class SettlementPayment(val id: Long, val merchantId: Long, val amount: BigInteger, val fee: BigInteger)

/**
 * 정산(설계 9.4)이 쓰는 결제 조회 공개 서비스. 기준 구간은 [from, to)이고 UTC 순간으로 받는다.
 * 승인된 결제는 approved_at이 있는 결제다. 리오그로 되돌려진 결제는 approved_at이 지워져 빠진다.
 */
interface PaymentSettlementService {
    /** 구간 안에 승인된 결제가 있는 가맹점 ID. */
    fun merchantsWithApprovals(from: Instant, to: Instant): List<Long>

    /**
     * 가맹점 ID [merchantFrom, merchantTo] 범위에서 구간 안에 승인된 결제를 기본키 순서로 afterId 다음부터 limit건.
     * ix_payment_settle만 읽어 페이지의 ID를 고른 뒤 그 행만 다시 읽는다. OFFSET을 쓰지 않는다.
     * 가맹점을 범위로 조회하면 누적된 전체 기간을 읽으므로, 범위 안의 가맹점 ID를 먼저 뽑아 목록으로 준다(docs/performance.md 3장).
     */
    fun findApproved(merchantFrom: Long, merchantTo: Long, from: Instant, to: Instant, afterId: Long, limit: Int): List<SettlementPayment>
}

@Service
internal class DefaultPaymentSettlementService(private val jdbc: JdbcTemplate) : PaymentSettlementService {

    // MIN(approved_at)은 결과로 쓰지 않는다. 있어야 MySQL이 가맹점마다 기간의 첫 행만 읽고 다음 가맹점으로 건너뛴다.
    override fun merchantsWithApprovals(from: Instant, to: Instant): List<Long> = jdbc.query(
        """
        SELECT merchant_id, MIN(approved_at) FROM payment FORCE INDEX (ix_payment_settle)
         WHERE approved_at >= ? AND approved_at < ?
         GROUP BY merchant_id
        """.trimIndent(),
        { rs, _ -> rs.getLong("merchant_id") },
        utc(from), utc(to),
    )

    override fun findApproved(merchantFrom: Long, merchantTo: Long, from: Instant, to: Instant, afterId: Long, limit: Int): List<SettlementPayment> {
        val merchantIds = merchantsInRange(merchantFrom, merchantTo)
        if (merchantIds.isEmpty()) return emptyList()
        return jdbc.query(
            """
            SELECT p.id, p.merchant_id, p.amount, p.fee_amount
              FROM (SELECT id FROM payment FORCE INDEX (ix_payment_settle)
                     WHERE merchant_id IN (${merchantIds.joinToString(",") { "?" }}) AND approved_at >= ? AND approved_at < ? AND id > ?
                     ORDER BY id
                     LIMIT ?) page
              JOIN payment p ON p.id = page.id
             ORDER BY p.id
            """.trimIndent(),
            { rs, _ ->
                SettlementPayment(
                    rs.getLong("id"), rs.getLong("merchant_id"),
                    rs.getBigDecimal("amount").toBigIntegerExact(), rs.getBigDecimal("fee_amount").toBigIntegerExact(),
                )
            },
            *merchantIds.toTypedArray(), utc(from), utc(to), afterId, limit,
        )
    }

    /** 결제가 있는 가맹점 ID. 인덱스에서 가맹점마다 한 번씩만 건너뛰며 읽는다. */
    private fun merchantsInRange(merchantFrom: Long, merchantTo: Long): List<Long> = jdbc.queryForList(
        "SELECT DISTINCT merchant_id FROM payment FORCE INDEX (ix_payment_settle) WHERE merchant_id BETWEEN ? AND ?",
        Long::class.java, merchantFrom, merchantTo,
    )

    private fun utc(instant: Instant) = LocalDateTime.ofInstant(instant, ZoneOffset.UTC)
}
