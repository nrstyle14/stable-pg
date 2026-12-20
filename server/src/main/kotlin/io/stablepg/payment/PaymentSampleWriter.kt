package io.stablepg.payment

import io.stablepg.common.insertRows
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.concurrent.ThreadLocalRandom

/** 합성 결제의 상태 이력 한 행. 첫 이력의 from은 null이다. */
data class SampleHistory(val from: PaymentStatus?, val to: PaymentStatus, val reason: String, val actor: String, val at: Instant)

data class SamplePayment(
    val paymentKey: String,
    val merchantId: Long,
    val amount: BigInteger,
    val fee: BigInteger,
    val refunded: BigInteger,
    val depositAddress: String,
    val status: PaymentStatus,
    val expiresAt: Instant,
    val approvedAt: Instant?,
    val createdAt: Instant,
    val history: List<SampleHistory>,
)

/** 합성 데이터(설계 9.7) 전용 결제 쓰기. 실제 결제 경로에서 부르지 않는다. */
interface PaymentSampleWriter {
    /** 결제와 상태 이력을 넣고 결제 ID를 순서대로 돌려준다. */
    fun insert(payments: List<SamplePayment>): List<Long>

    /**
     * 실제 API로 만든 결제가 있는지. 실제 결제의 파생 번호는 payment.id라 양수이고,
     * 합성 결제는 파생할 수 없는 주소를 쓰므로 음수를 넣는다.
     */
    fun hasRealPayments(): Boolean
}

@Service
internal class JdbcPaymentSampleWriter(private val jdbc: JdbcTemplate) : PaymentSampleWriter {

    @Transactional(propagation = Propagation.MANDATORY)
    override fun insert(payments: List<SamplePayment>): List<Long> {
        val ids = jdbc.insertRows(
            "payment",
            "payment_key, merchant_id, order_no, amount, fee_amount, refund_reserved, deposit_address, derivation_index, status, " +
                "idempotency_key, request_hash, expires_at, approved_at, created_at, updated_at",
            payments.map { p ->
                listOf(
                    p.paymentKey, p.merchantId, "SAMPLE-${p.paymentKey}", p.amount.toBigDecimal(), p.fee.toBigDecimal(), p.refunded.toBigDecimal(),
                    p.depositAddress, -ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE), p.status.name,
                    p.paymentKey, "0".repeat(64), utc(p.expiresAt), p.approvedAt?.let(::utc), utc(p.createdAt), utc(p.history.last().at),
                )
            },
        )
        jdbc.insertRows(
            "payment_status_history",
            "payment_id, from_status, to_status, reason, actor, created_at",
            payments.zip(ids).flatMap { (p, id) ->
                p.history.zipWithNext { a, b -> check(a.to == b.from && b.to in b.from!!.next()) { "전이 표에 없는 이력입니다: $a $b" } }
                p.history.map { listOf(id, it.from?.name, it.to.name, it.reason, it.actor, utc(it.at)) }
            },
        )
        return ids
    }

    private fun PaymentStatus.next() = PaymentStatus.entries.filter(::canTransitionTo)

    override fun hasRealPayments(): Boolean =
        jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM payment WHERE derivation_index > 0)", Int::class.java) == 1

    private fun utc(i: Instant) = LocalDateTime.ofInstant(i, ZoneOffset.UTC)
}
