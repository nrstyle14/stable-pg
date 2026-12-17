package io.stablepg.payment

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/** 가맹점 하나의 승인 합계. fee는 승인 시 확정한 수수료 합이다. */
data class ApprovedTotal(val merchantId: Long, val count: Long, val amount: BigInteger, val fee: BigInteger)

/** 집계(설계 9.6)가 쓰는 결제 합계 공개 서비스. 구간은 [from, to)이고 UTC 순간이다. */
interface PaymentStatService {
    /** 구간 안에 승인된 결제의 가맹점별 합계. 리오그로 되돌려진 결제는 approved_at이 지워져 빠진다. */
    fun sumApproved(merchantFrom: Long, merchantTo: Long, from: Instant, to: Instant): List<ApprovedTotal>
}

@Service
internal class DefaultPaymentStatService(private val jdbc: JdbcTemplate) : PaymentStatService {
    override fun sumApproved(merchantFrom: Long, merchantTo: Long, from: Instant, to: Instant): List<ApprovedTotal> = jdbc.query(
        """
        SELECT merchant_id, COUNT(*) AS cnt, SUM(amount) AS amount, SUM(fee_amount) AS fee
          FROM payment FORCE INDEX (ix_payment_settle)
         WHERE merchant_id BETWEEN ? AND ? AND approved_at >= ? AND approved_at < ?
         GROUP BY merchant_id
        """.trimIndent(),
        { rs, _ ->
            ApprovedTotal(
                rs.getLong("merchant_id"), rs.getLong("cnt"),
                rs.getBigDecimal("amount").toBigIntegerExact(), rs.getBigDecimal("fee").toBigIntegerExact(),
            )
        },
        merchantFrom, merchantTo, utc(from), utc(to),
    )

    private fun utc(instant: Instant) = LocalDateTime.ofInstant(instant, ZoneOffset.UTC)
}
