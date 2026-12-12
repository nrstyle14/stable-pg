package io.stablepg.payment

import io.stablepg.event.EventRecorder
import io.stablepg.event.EventType
import io.stablepg.ledger.JournalType
import io.stablepg.ledger.Journals
import io.stablepg.ledger.LedgerService
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigInteger
import java.sql.ResultSet
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/** 대사가 보는 결제 값. 주소는 소문자다. */
data class ReconPayment(
    val id: Long,
    val paymentKey: String,
    val merchantId: Long,
    val orderNo: String,
    val amount: BigInteger,
    val feeAmount: BigInteger,
    val status: PaymentStatus,
    val depositAddress: String,
    val expiresAt: Instant,
    val createdAt: Instant,
)

/** 대사(설계 9.5)와 불일치 조치가 결제를 다루는 공개 서비스. */
interface PaymentReconService {
    fun findById(paymentId: Long): ReconPayment?

    /** 입금 주소별 결제. 결제가 없는 주소는 빠진다. uk_payment_address를 탄다. */
    fun findByDepositAddresses(addresses: Collection<String>): Map<String, ReconPayment>

    /**
     * 생성 시각이 [from, to)인 결제를 기본키 순서로 afterId 다음부터 limit건. "최근 사용한 입금 주소"를 고를 때 쓴다.
     * 생성 시각만으로 거르는 인덱스가 없어 기본키 순서로 읽으며 거른다.
     */
    fun findCreated(from: Instant, to: Instant, afterId: Long, limit: Int): List<ReconPayment>

    /**
     * 승인을 되돌린다(소실 트랜잭션의 역분개 조치). 호출자의 트랜잭션 안에서 부른다.
     * APPROVED면 실시간 리오그 처리(설계 8.2의 4번)와 같이 REQUESTED 복구, PAYMENT_REVERTED 분개, 수수료·승인 시각 초기화,
     * payment.reverted를 기록하고 true를 돌려준다. 이미 PAYMENT_REVERTED가 있으면 아무것도 하지 않고 false다.
     * 그 밖의 상태(환불이 진행된 결제 등)는 되돌릴 수 없어 예외를 던진다.
     */
    fun revertApproval(paymentId: Long, txHash: String?, reason: String): Boolean
}

@Service
internal class DefaultPaymentReconService(
    private val jdbc: NamedParameterJdbcTemplate,
    private val locks: PaymentLockRepository,
    private val reverter: PaymentReverter,
    private val ledger: LedgerService,
) : PaymentReconService {

    override fun findById(paymentId: Long): ReconPayment? =
        jdbc.query("$SELECT WHERE id = :id", mapOf("id" to paymentId)) { rs, _ -> map(rs) }.firstOrNull()

    override fun findByDepositAddresses(addresses: Collection<String>): Map<String, ReconPayment> {
        if (addresses.isEmpty()) return emptyMap()
        return jdbc.query("$SELECT WHERE deposit_address IN (:addresses)", mapOf("addresses" to addresses.map { it.lowercase() })) { rs, _ -> map(rs) }
            .associateBy { it.depositAddress }
    }

    override fun findCreated(from: Instant, to: Instant, afterId: Long, limit: Int): List<ReconPayment> = jdbc.query(
        "$SELECT WHERE id > :afterId AND created_at >= :from AND created_at < :to ORDER BY id LIMIT :limit",
        mapOf("afterId" to afterId, "from" to utc(from), "to" to utc(to), "limit" to limit),
    ) { rs, _ -> map(rs) }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun revertApproval(paymentId: Long, txHash: String?, reason: String): Boolean {
        val p = locks.lockById(paymentId) ?: throw IllegalArgumentException("결제가 없습니다: $paymentId")
        if (ledger.count(JournalType.PAYMENT_REVERTED, paymentId) > 0) return false
        check(p.status == PaymentStatus.APPROVED) { "승인 상태가 아닌 결제는 되돌릴 수 없습니다: paymentId=$paymentId status=${p.status}" }
        check(reverter.revert(p.id!!, p.paymentKey, p.merchantId, p.orderNo, p.amount, p.feeAmount, txHash, reason)) {
            "결제 상태가 바뀌어 되돌리지 못했습니다: paymentId=$paymentId"
        }
        return true
    }

    private fun map(rs: ResultSet) = ReconPayment(
        id = rs.getLong("id"),
        paymentKey = rs.getString("payment_key"),
        merchantId = rs.getLong("merchant_id"),
        orderNo = rs.getString("order_no"),
        amount = rs.getBigDecimal("amount").toBigIntegerExact(),
        feeAmount = rs.getBigDecimal("fee_amount").toBigIntegerExact(),
        status = PaymentStatus.valueOf(rs.getString("status")),
        depositAddress = rs.getString("deposit_address").lowercase(),
        expiresAt = rs.getTimestamp("expires_at").toLocalDateTime().toInstant(ZoneOffset.UTC),
        createdAt = rs.getTimestamp("created_at").toLocalDateTime().toInstant(ZoneOffset.UTC),
    )

    private fun utc(instant: Instant) = LocalDateTime.ofInstant(instant, ZoneOffset.UTC)

    companion object {
        private const val SELECT =
            "SELECT id, payment_key, merchant_id, order_no, amount, fee_amount, status, deposit_address, expires_at, created_at FROM payment"
    }
}

/**
 * 승인된 결제를 요청 상태로 되돌린다(설계 8.2의 4번). 실시간 리오그 처리와 소실 트랜잭션의 역분개 조치가 함께 쓴다.
 * 결제 행은 호출자가 잠근다. 상태 변경, PAYMENT_REVERTED 분개, 수수료·승인 시각 초기화, payment.reverted를 한 트랜잭션에 기록한다.
 */
@Component
internal class PaymentReverter(
    private val status: PaymentStatusService,
    private val ledger: LedgerService,
    private val events: EventRecorder,
    private val jdbc: NamedParameterJdbcTemplate,
    private val clock: Clock,
) {
    @Transactional(propagation = Propagation.MANDATORY)
    fun revert(
        paymentId: Long, paymentKey: String, merchantId: Long, orderNo: String,
        amount: BigInteger, fee: BigInteger, txHash: String?, reason: String,
    ): Boolean {
        if (!status.changeStatus(paymentId, PaymentStatus.APPROVED, PaymentStatus.REQUESTED, reason, Actor.System)) return false
        ledger.record(Journals.paymentReverted(paymentId, merchantId, amount, fee))
        jdbc.update(
            "UPDATE payment SET fee_amount = 0, approved_at = NULL, updated_at = :now WHERE id = :id",
            mapOf("now" to LocalDateTime.ofInstant(Instant.now(clock).truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC), "id" to paymentId),
        )
        events.record(
            EventType.PAYMENT_REVERTED,
            paymentKey,
            mapOf("merchantId" to merchantId, "paymentKey" to paymentKey, "orderNo" to orderNo, "amount" to amount.toString(), "txHash" to txHash),
        )
        return true
    }
}
