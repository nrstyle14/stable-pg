package io.stablepg.refund

import io.stablepg.chain.withdrawal.InvalidWithdrawalAddressException
import io.stablepg.chain.withdrawal.WithdrawalService
import io.stablepg.chain.withdrawal.WithdrawalSource
import io.stablepg.common.Ulid
import io.stablepg.common.error.ErrorCode
import io.stablepg.common.error.StablePgException
import io.stablepg.event.EventRecorder
import io.stablepg.event.EventType
import io.stablepg.ledger.FeeCalculator
import io.stablepg.ledger.Journals
import io.stablepg.ledger.LedgerService
import io.stablepg.payment.PaymentRefundService
import io.stablepg.payment.PaymentStatus
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.PessimisticLockingFailureException
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigInteger
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ThreadLocalRandom

/** 환불 요청 입력. 형식 검증을 통과한 값이다. */
data class RefundCommand(val paymentKey: String, val amount: BigInteger, val toAddress: String, val reason: String? = null)

/** 환불 응답 값(설계 6.2). */
data class RefundView(
    val refundKey: String,
    val paymentKey: String,
    val amount: BigInteger,
    val feeRefund: BigInteger,
    val toAddress: String,
    val reason: String?,
    val status: RefundStatus,
    val txHash: String?,
    val createdAt: Instant,
    val completedAt: Instant?,
)

/**
 * 환불 요청과 조회(PAY-08, 09, 11). 가맹점 API가 쓴다.
 *
 * 접수는 한 트랜잭션이다: 한도 예약(설계 10장의 조건부 갱신 한 문장) → 환급 수수료 계산(설계 5.3) → refund 행(SENDING)
 * → REFUND_ACCEPTED 분개 → withdrawal 생성 → refund.accepted Outbox 기록.
 * 승인 통제(PAY-10)는 아직 없어 모든 환불이 바로 SENDING이 된다(WP-16).
 */
@Service
class RefundService internal constructor(
    private val store: RefundStore,
    private val payments: PaymentRefundService,
    private val withdrawals: WithdrawalService,
    private val ledger: LedgerService,
    private val events: EventRecorder,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val tx = TransactionTemplate(transactionManager)
    private val readTx = TransactionTemplate(transactionManager).apply { isReadOnly = true }

    /**
     * 환불을 접수한다. 같은 가맹점의 같은 멱등키면 처음 접수한 환불을 돌려준다.
     * 같은 멱등키에 결제·금액·주소·사유가 다르면 409 IDEMPOTENCY_CONFLICT다.
     *
     * 시도마다 새 트랜잭션을 쓴다. 멱등키 유일 제약에 걸리면 트랜잭션이 되돌려져 예약한 한도도 함께 풀리고,
     * 새 트랜잭션에서 먼저 접수된 환불을 찾아 돌려준다. 409·422로 거절할 때도 같은 멱등키의 동시 요청이 먼저 접수됐는지 다시 본다.
     */
    fun request(merchantId: Long, idempotencyKey: String, command: RefundCommand): RefundView {
        existing(merchantId, idempotencyKey)?.let { return replay(it, command) }
        var lastError: RuntimeException? = null
        repeat(MAX_ATTEMPTS) { attempt ->
            try {
                return tx.execute { accept(merchantId, idempotencyKey, command) }!!
            } catch (e: StablePgException) {
                if (e.errorCode != ErrorCode.REFUND_AMOUNT_EXCEEDED && e.errorCode != ErrorCode.INVALID_PAYMENT_STATUS) throw e
                existing(merchantId, idempotencyKey)?.let { return replay(it, command) }
                throw e
            } catch (e: DataIntegrityViolationException) {
                lastError = e
            } catch (e: PessimisticLockingFailureException) {
                lastError = e
            }
            existing(merchantId, idempotencyKey)?.let { return replay(it, command) }
            log.info("환불 접수 경합으로 다시 시도합니다: attempt={} cause={}", attempt + 1, lastError?.javaClass?.simpleName)
            Thread.sleep(ThreadLocalRandom.current().nextLong(5, 20L * (attempt + 1)))
        }
        throw IllegalStateException("환불을 ${MAX_ATTEMPTS}번 시도했으나 접수하지 못했습니다", lastError)
    }

    fun get(merchantId: Long, refundKey: String): RefundView = readTx.execute {
        view(store.findByKey(merchantId, refundKey) ?: throw StablePgException(ErrorCode.REFUND_NOT_FOUND, ErrorCode.REFUND_NOT_FOUND.defaultMessage))
    }!!

    private fun accept(merchantId: Long, idempotencyKey: String, command: RefundCommand): RefundView {
        val payment = payments.find(merchantId, command.paymentKey)
            ?: throw StablePgException(ErrorCode.PAYMENT_NOT_FOUND, ErrorCode.PAYMENT_NOT_FOUND.defaultMessage)
        val to = try {
            withdrawals.checkDestination(command.toAddress)
        } catch (e: InvalidWithdrawalAddressException) {
            throw StablePgException(ErrorCode.INVALID_REQUEST, "toAddress: ${e.message}")
        }

        if (!payments.reserve(payment.id, command.amount)) {
            val status = payments.lockStatus(payment.id)
            if (status !in REFUNDABLE) throw StablePgException(ErrorCode.INVALID_PAYMENT_STATUS, ErrorCode.INVALID_PAYMENT_STATUS.defaultMessage)
            throw StablePgException(ErrorCode.REFUND_AMOUNT_EXCEEDED, ErrorCode.REFUND_AMOUNT_EXCEEDED.defaultMessage)
        }
        // 예약으로 결제 행을 잠갔으므로 아래 값은 이 트랜잭션이 끝날 때까지 다른 환불이 바꾸지 못한다.
        val refundedBefore = payments.reservedAmount(payment.id) - command.amount
        val feeRefund = FeeCalculator.refundFee(
            approvedAmount = payment.amount,
            fee = payment.feeAmount,
            refundAmount = command.amount,
            refundedBefore = refundedBefore,
            feeRefundedBefore = store.holdingFeeRefund(payment.id),
        )

        val now = now()
        val refundKey = Ulid.next()
        val id = store.insert(
            NewRefund(
                refundKey = refundKey,
                paymentId = payment.id,
                merchantId = merchantId,
                amount = command.amount,
                feeRefund = feeRefund,
                toAddress = to,
                reason = command.reason,
                status = RefundStatus.REQUESTED.transitionTo(RefundStatus.SENDING),
                idempotencyKey = idempotencyKey,
                requestedBy = REQUESTED_BY_MERCHANT,
            ),
            now,
        )
        ledger.record(Journals.refundAccepted(id, merchantId, command.amount, feeRefund))
        withdrawals.request(WithdrawalSource.REFUND, id, to, command.amount)
        events.record(
            EventType.REFUND_ACCEPTED,
            payment.paymentKey,
            mapOf(
                "merchantId" to merchantId,
                "refundKey" to refundKey,
                "paymentKey" to payment.paymentKey,
                "amount" to command.amount.toString(),
                "feeRefund" to feeRefund.toString(),
            ),
        )
        return RefundView(refundKey, payment.paymentKey, command.amount, feeRefund, to, command.reason, RefundStatus.SENDING, null, now, null)
    }

    private fun existing(merchantId: Long, idempotencyKey: String): RefundView? =
        readTx.execute { store.findByIdempotencyKey(merchantId, idempotencyKey)?.let(::view) }

    private fun replay(existing: RefundView, command: RefundCommand): RefundView {
        val same = existing.paymentKey == command.paymentKey &&
            existing.amount == command.amount &&
            existing.toAddress == command.toAddress.lowercase() &&
            existing.reason == command.reason
        if (!same) throw StablePgException(ErrorCode.IDEMPOTENCY_CONFLICT, ErrorCode.IDEMPOTENCY_CONFLICT.defaultMessage)
        return existing
    }

    private fun view(r: RefundRow): RefundView = RefundView(
        refundKey = r.refundKey,
        paymentKey = checkNotNull(payments.findById(r.paymentId)) { "환불의 결제가 없습니다: ${r.paymentId}" }.paymentKey,
        amount = r.amount,
        feeRefund = r.feeRefund,
        toAddress = r.toAddress,
        reason = r.reason,
        status = r.status,
        txHash = withdrawals.find(WithdrawalSource.REFUND, r.id)?.txHash,
        createdAt = r.createdAt,
        completedAt = r.completedAt,
    )

    private fun now(): Instant = Instant.now(clock).truncatedTo(ChronoUnit.MICROS)

    companion object {
        private const val MAX_ATTEMPTS = 5
        private const val REQUESTED_BY_MERCHANT = "MERCHANT"
        private val REFUNDABLE = setOf(PaymentStatus.APPROVED, PaymentStatus.PARTIAL_REFUNDED)
    }
}
