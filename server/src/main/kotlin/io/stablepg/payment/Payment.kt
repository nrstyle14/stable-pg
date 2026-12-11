package io.stablepg.payment

import jakarta.persistence.Column
import jakarta.persistence.Convert
import jakarta.persistence.Converter
import jakarta.persistence.AttributeConverter
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant

/**
 * payment 테이블. 상태는 이 객체로 바꾸지 않는다.
 * 상태 변경은 [PaymentStatusService]가 전이 표를 확인한 뒤 "현재 상태가 기대한 상태일 때만" 조건부 갱신으로 한다.
 */
@Entity
@Table(name = "payment")
internal class Payment(
    @Column(name = "payment_key", nullable = false, length = 26)
    var paymentKey: String,

    @Column(name = "merchant_id", nullable = false)
    var merchantId: Long,

    @Column(name = "order_no", nullable = false, length = 64)
    var orderNo: String,

    @Convert(converter = BigIntegerConverter::class)
    @Column(name = "amount", nullable = false)
    var amount: BigInteger,

    @Column(name = "deposit_address", nullable = false, length = 42)
    var depositAddress: String,

    @Column(name = "derivation_index", nullable = false)
    var derivationIndex: Long,

    @Column(name = "idempotency_key", nullable = false, length = 64)
    var idempotencyKey: String,

    @Column(name = "request_hash", nullable = false, length = 64)
    var requestHash: String,

    @Column(name = "expires_at", nullable = false)
    var expiresAt: Instant,

    @Column(name = "created_at", nullable = false)
    var createdAt: Instant,

    @Column(name = "updated_at", nullable = false)
    var updatedAt: Instant,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    var status: PaymentStatus = PaymentStatus.REQUESTED

    @Convert(converter = BigIntegerConverter::class)
    @Column(name = "fee_amount", nullable = false)
    var feeAmount: BigInteger = BigInteger.ZERO

    @Convert(converter = BigIntegerConverter::class)
    // 환불 한도는 조건부 갱신 한 문장으로만 바꾼다(설계 10장). 엔티티 저장이 예약액을 덮어쓰지 않게 갱신에서 뺀다.
    @Column(name = "refund_reserved", nullable = false, updatable = false)
    var refundReserved: BigInteger = BigInteger.ZERO

    @Column(name = "approved_at")
    var approvedAt: Instant? = null

    override fun toString(): String = "Payment(id=$id, paymentKey=$paymentKey, merchantId=$merchantId, status=$status)"
}

/** payment_status_history 테이블. 삽입만 한다. */
@Entity
@Table(name = "payment_status_history")
internal class PaymentStatusHistory(
    @Column(name = "payment_id", nullable = false)
    var paymentId: Long,

    @Enumerated(EnumType.STRING)
    @Column(name = "from_status", length = 20)
    var fromStatus: PaymentStatus?,

    @Enumerated(EnumType.STRING)
    @Column(name = "to_status", nullable = false, length = 20)
    var toStatus: PaymentStatus,

    @Column(name = "reason", length = 200)
    var reason: String,

    @Column(name = "actor", nullable = false, length = 50)
    var actor: String,

    @Column(name = "created_at", nullable = false)
    var createdAt: Instant,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null
}

/** DECIMAL(38,0) ↔ BigInteger. 금액은 BigInteger로만 다룬다. */
@Converter
internal class BigIntegerConverter : AttributeConverter<BigInteger, BigDecimal> {
    override fun convertToDatabaseColumn(attribute: BigInteger?): BigDecimal? = attribute?.let(::BigDecimal)
    override fun convertToEntityAttribute(dbData: BigDecimal?): BigInteger? = dbData?.toBigIntegerExact()
}
