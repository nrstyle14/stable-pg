package io.stablepg.refund

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/** 가맹점 하나의 완료된 환불 합계. feeRefund는 환급 수수료 합이다. */
data class RefundedTotal(val merchantId: Long, val count: Long, val amount: BigInteger, val feeRefund: BigInteger)

/** 집계(설계 9.6)가 쓰는 환불 합계 공개 서비스. 구간은 [from, to)이고 UTC 순간이다. */
interface RefundStatService {
    /** 구간 안에 완료된 환불의 가맹점별 합계. */
    fun sumCompleted(merchantFrom: Long, merchantTo: Long, from: Instant, to: Instant): List<RefundedTotal>
}

@Service
internal class DefaultRefundStatService(private val jdbc: JdbcTemplate) : RefundStatService {
    override fun sumCompleted(merchantFrom: Long, merchantTo: Long, from: Instant, to: Instant): List<RefundedTotal> = jdbc.query(
        """
        SELECT merchant_id, COUNT(*) AS cnt, SUM(amount) AS amount, SUM(fee_refund) AS fee
          FROM refund FORCE INDEX (ix_refund_settle)
         WHERE merchant_id BETWEEN ? AND ? AND completed_at >= ? AND completed_at < ? AND status = 'COMPLETED'
         GROUP BY merchant_id
        """.trimIndent(),
        { rs, _ ->
            RefundedTotal(
                rs.getLong("merchant_id"), rs.getLong("cnt"),
                rs.getBigDecimal("amount").toBigIntegerExact(), rs.getBigDecimal("fee").toBigIntegerExact(),
            )
        },
        merchantFrom, merchantTo, utc(from), utc(to),
    )

    private fun utc(instant: Instant) = LocalDateTime.ofInstant(instant, ZoneOffset.UTC)
}
