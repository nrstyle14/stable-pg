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
 * 환불 패키지의 조회용 공개 서비스. 결제 조회가 환불 내역을 담을 때 쓴다.
 * 환불 접수와 상태 변경은 [RefundService]와 [RefundWithdrawalHandler]가 한다.
 */
interface RefundQueryService {
    /** 결제의 환불 내역. 오래된 것부터 돌려준다. */
    fun findByPayment(paymentId: Long): List<RefundSummary>

    /** 백오피스 결제 상세(ADM-03)의 환불 내역. 내부 ID와 요청·승인자를 함께 담는다. 오래된 것부터. */
    fun detailsByPayment(paymentId: Long): List<RefundDetail>
}

/** 백오피스용 환불 한 건. */
data class RefundDetail(
    val id: Long,
    val refundKey: String,
    val amount: BigInteger,
    val feeRefund: BigInteger,
    val toAddress: String,
    val reason: String?,
    val status: String,
    val requestedBy: String,
    val approvedBy: String?,
    val createdAt: Instant,
    val completedAt: Instant?,
)

@Service
internal class JdbcRefundQueryService(private val jdbc: JdbcTemplate) : RefundQueryService {

    @Transactional(readOnly = true)
    override fun detailsByPayment(paymentId: Long): List<RefundDetail> = jdbc.query(
        "SELECT id, refund_key, amount, fee_refund, to_address, reason, status, requested_by, approved_by, created_at, completed_at " +
            "FROM refund WHERE payment_id = ? ORDER BY id",
        { rs, _ ->
            RefundDetail(
                id = rs.getLong("id"),
                refundKey = rs.getString("refund_key"),
                amount = rs.getBigDecimal("amount").toBigIntegerExact(),
                feeRefund = rs.getBigDecimal("fee_refund").toBigIntegerExact(),
                toAddress = rs.getString("to_address"),
                reason = rs.getString("reason"),
                status = rs.getString("status"),
                requestedBy = rs.getString("requested_by"),
                approvedBy = rs.getString("approved_by"),
                createdAt = rs.getObject("created_at", LocalDateTime::class.java).toInstant(ZoneOffset.UTC),
                completedAt = rs.getObject("completed_at", LocalDateTime::class.java)?.toInstant(ZoneOffset.UTC),
            )
        },
        paymentId,
    )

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
