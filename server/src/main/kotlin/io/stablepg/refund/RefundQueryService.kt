package io.stablepg.refund

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/** 결제 조회 응답에 넣는 환불 내역 한 건(PAY-03). */
data class RefundSummary(
    val refundKey: String,
    val amount: BigInteger,
    val status: String,
    val createdAt: Instant,
    val completedAt: Instant?,
)

/**
 * 환불 패키지의 조회용 공개 서비스. 환불 생성과 상태 변경은 WP-11에서 만든다.
 * 지금은 결제 조회가 환불 내역을 담을 수 있도록 refund 테이블을 읽기만 한다.
 */
interface RefundQueryService {
    /** 결제의 환불 내역. 오래된 것부터 돌려준다. */
    fun findByPayment(paymentId: Long): List<RefundSummary>
}

@Service
internal class JdbcRefundQueryService(private val jdbc: JdbcTemplate) : RefundQueryService {

    @Transactional(readOnly = true)
    override fun findByPayment(paymentId: Long): List<RefundSummary> =
        jdbc.query(
            "SELECT refund_key, amount, status, created_at, completed_at FROM refund WHERE payment_id = ? ORDER BY id",
            { rs, _ ->
                RefundSummary(
                    refundKey = rs.getString("refund_key"),
                    amount = rs.getBigDecimal("amount").toBigIntegerExact(),
                    status = rs.getString("status"),
                    createdAt = rs.getObject("created_at", LocalDateTime::class.java).toInstant(ZoneOffset.UTC),
                    completedAt = rs.getObject("completed_at", LocalDateTime::class.java)?.toInstant(ZoneOffset.UTC),
                )
            },
            paymentId,
        )
}
