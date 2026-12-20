package io.stablepg.refund

import io.stablepg.common.Ulid
import io.stablepg.common.insertRows
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

data class SampleRefund(
    val paymentId: Long,
    val merchantId: Long,
    val amount: BigInteger,
    val feeRefund: BigInteger,
    val toAddress: String,
    val createdAt: Instant,
    val completedAt: Instant,
)

/** 합성 데이터(설계 9.7) 전용 환불 쓰기. 완료된 환불만 만든다. 실제 환불 경로에서 부르지 않는다. */
interface RefundSampleWriter {
    fun insertCompleted(refunds: List<SampleRefund>): List<Long>
}

@Service
internal class JdbcRefundSampleWriter(private val jdbc: JdbcTemplate) : RefundSampleWriter {
    @Transactional(propagation = Propagation.MANDATORY)
    override fun insertCompleted(refunds: List<SampleRefund>): List<Long> = jdbc.insertRows(
        "refund",
        "refund_key, payment_id, merchant_id, amount, fee_refund, to_address, status, idempotency_key, requested_by, completed_at, created_at, updated_at",
        refunds.map { r ->
            val key = Ulid.next(r.createdAt.toEpochMilli())
            listOf(
                key, r.paymentId, r.merchantId, r.amount.toBigDecimal(), r.feeRefund.toBigDecimal(), r.toAddress, RefundStatus.COMPLETED.name,
                key, "MERCHANT", utc(r.completedAt), utc(r.createdAt), utc(r.completedAt),
            )
        },
    )

    private fun utc(i: Instant) = LocalDateTime.ofInstant(i, ZoneOffset.UTC)
}
