package io.stablepg.payment

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigInteger

/** 환불에 필요한 결제 값. */
data class RefundablePayment(
    val id: Long,
    val paymentKey: String,
    val merchantId: Long,
    val amount: BigInteger,
    val feeAmount: BigInteger,
    val status: PaymentStatus,
)

/**
 * 환불 패키지가 결제를 다루는 공개 서비스(PAY-08, NFR-03). 모든 메서드는 호출자의 트랜잭션 안에서 부른다.
 * 환불 한도(refund_reserved)는 설계 10장의 조건부 갱신 한 문장으로만 예약하고 되돌린다.
 */
interface PaymentRefundService {
    /** 가맹점의 결제. 다른 가맹점의 결제면 null이다. */
    fun find(merchantId: Long, paymentKey: String): RefundablePayment?

    /** 결제 ID로 찾는다. 환불 처리기가 쓴다. */
    fun findById(paymentId: Long): RefundablePayment?

    /** 결제 키로 가맹점 ID를 찾는다. 백오피스 환불 요청이 쓴다. uk_payment_key를 탄다. */
    fun merchantOf(paymentKey: String): Long?

    /** 상태를 최신 값으로 잠가 읽는다. 예약이 실패한 원인(상태인지 한도인지)을 가릴 때 쓴다. */
    fun lockStatus(paymentId: Long): PaymentStatus

    /**
     * 환불 한도를 예약한다. 결제가 APPROVED·PARTIAL_REFUNDED이고 누적 예약액이 승인액을 넘지 않을 때만 갱신한다.
     * 예약했으면 결제 행 잠금은 트랜잭션 끝까지 유지되므로, 같은 결제의 다른 환불은 이 트랜잭션이 끝날 때까지 기다린다.
     */
    fun reserve(paymentId: Long, amount: BigInteger): Boolean

    /** 이번 트랜잭션의 예약을 반영한 누적 예약액. 잠금 읽기로 최신 값을 본다. */
    fun reservedAmount(paymentId: Long): BigInteger

    /** 예약을 되돌린다. 환불 전송 실패와 반려에 쓴다. */
    fun release(paymentId: Long, amount: BigInteger): Boolean

    /**
     * 환불 전송이 확정된 뒤 결제 상태를 바꾼다. 완료된 환불 합계가 승인액이면 REFUNDED, 아니면 PARTIAL_REFUNDED다.
     * 현재 상태에서 갈 수 없는 전이(예: 리오그로 REQUESTED로 돌아간 결제)면 바꾸지 않고 false를 돌려준다.
     */
    fun markRefunded(paymentId: Long, fullyRefunded: Boolean, reason: String): Boolean
}

@Service
internal class JdbcPaymentRefundService(
    private val jdbc: JdbcTemplate,
    private val statusService: PaymentStatusService,
) : PaymentRefundService {

    override fun find(merchantId: Long, paymentKey: String): RefundablePayment? =
        jdbc.query("$SELECT WHERE merchant_id = ? AND payment_key = ?", ::map, merchantId, paymentKey).firstOrNull()

    override fun merchantOf(paymentKey: String): Long? =
        jdbc.queryForList("SELECT merchant_id FROM payment WHERE payment_key = ?", Long::class.java, paymentKey).firstOrNull()

    override fun findById(paymentId: Long): RefundablePayment? =
        jdbc.query("$SELECT WHERE id = ?", ::map, paymentId).firstOrNull()

    @Transactional(propagation = Propagation.MANDATORY)
    override fun lockStatus(paymentId: Long): PaymentStatus =
        PaymentStatus.valueOf(jdbc.queryForObject("SELECT status FROM payment WHERE id = ? FOR UPDATE", String::class.java, paymentId)!!)

    /** 설계 10장의 문장 그대로다. 조회한 뒤 비교하지 않는다. */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun reserve(paymentId: Long, amount: BigInteger): Boolean {
        require(amount.signum() > 0) { "환불액은 0보다 커야 합니다" }
        return jdbc.update(
            """
            UPDATE payment
               SET refund_reserved = refund_reserved + ?
             WHERE id = ?
               AND status IN ('APPROVED', 'PARTIAL_REFUNDED')
               AND refund_reserved + ? <= amount
            """.trimIndent(),
            amount.toBigDecimal(), paymentId, amount.toBigDecimal(),
        ) == 1
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun reservedAmount(paymentId: Long): BigInteger =
        jdbc.queryForObject("SELECT refund_reserved FROM payment WHERE id = ? FOR UPDATE", java.math.BigDecimal::class.java, paymentId)!!
            .toBigIntegerExact()

    @Transactional(propagation = Propagation.MANDATORY)
    override fun release(paymentId: Long, amount: BigInteger): Boolean {
        require(amount.signum() > 0) { "되돌릴 환불액은 0보다 커야 합니다" }
        return jdbc.update(
            "UPDATE payment SET refund_reserved = refund_reserved - ? WHERE id = ? AND refund_reserved - ? >= 0",
            amount.toBigDecimal(), paymentId, amount.toBigDecimal(),
        ) == 1
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun markRefunded(paymentId: Long, fullyRefunded: Boolean, reason: String): Boolean {
        val current = lockStatus(paymentId)
        val target = if (fullyRefunded) PaymentStatus.REFUNDED else PaymentStatus.PARTIAL_REFUNDED
        if (current == target) return true
        if (!current.canTransitionTo(target)) return false
        return statusService.changeStatus(paymentId, current, target, reason, Actor.System)
    }

    private fun map(rs: java.sql.ResultSet, @Suppress("UNUSED_PARAMETER") row: Int) = RefundablePayment(
        id = rs.getLong("id"),
        paymentKey = rs.getString("payment_key"),
        merchantId = rs.getLong("merchant_id"),
        amount = rs.getBigDecimal("amount").toBigIntegerExact(),
        feeAmount = rs.getBigDecimal("fee_amount").toBigIntegerExact(),
        status = PaymentStatus.valueOf(rs.getString("status")),
    )

    companion object {
        private const val SELECT = "SELECT id, payment_key, merchant_id, amount, fee_amount, status FROM payment"
    }
}
