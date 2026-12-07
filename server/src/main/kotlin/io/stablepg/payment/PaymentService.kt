package io.stablepg.payment

import io.stablepg.chain.address.DepositAddressService
import io.stablepg.common.Ulid
import io.stablepg.common.config.StablePgProperties
import io.stablepg.common.error.ErrorCode
import io.stablepg.common.error.StablePgException
import io.stablepg.merchant.MerchantView
import io.stablepg.refund.RefundQueryService
import io.stablepg.refund.RefundSummary
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.PessimisticLockingFailureException
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigInteger
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.HexFormat
import java.util.concurrent.ThreadLocalRandom

/** 결제 생성 입력. 검증을 통과한 값이다. */
internal data class CreatePaymentCommand(val orderNo: String, val amount: BigInteger)

/** 결제와 그 환불 내역. 조회·취소 응답에 쓴다. */
internal data class PaymentDetail(val payment: PaymentSnapshot, val refunds: List<RefundSummary>)

/** 응답에 쓰는 결제 값. 엔티티를 트랜잭션 밖으로 내보내지 않기 위해 복사한다. */
internal data class PaymentSnapshot(
    val id: Long,
    val paymentKey: String,
    val orderNo: String,
    val amount: BigInteger,
    val status: PaymentStatus,
    val depositAddress: String,
    val derivationIndex: Long,
    val expiresAt: Instant,
    val approvedAt: Instant?,
    val requestHash: String,
) {
    companion object {
        fun of(p: Payment) = PaymentSnapshot(
            id = checkNotNull(p.id),
            paymentKey = p.paymentKey,
            orderNo = p.orderNo,
            amount = p.amount,
            status = p.status,
            depositAddress = p.depositAddress,
            derivationIndex = p.derivationIndex,
            expiresAt = p.expiresAt,
            approvedAt = p.approvedAt,
            requestHash = p.requestHash,
        )
    }
}

/**
 * 결제 생성·조회·취소(PAY-01~03, 06). 가맹점 API 컨트롤러가 쓴다.
 * 모든 조회는 가맹점 ID를 조건에 넣는다. 다른 가맹점의 결제는 없는 결제와 똑같이 404로 응답한다.
 */
@Service
internal class PaymentService(
    private val payments: PaymentRepository,
    private val statusService: DefaultPaymentStatusService,
    private val addresses: DepositAddressService,
    private val refunds: RefundQueryService,
    private val properties: StablePgProperties,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val tx = TransactionTemplate(transactionManager)
    private val readTx = TransactionTemplate(transactionManager).apply { isReadOnly = true }

    /**
     * 결제를 만든다. 같은 가맹점의 같은 멱등키면 최초 결과를 돌려준다(PAY-02, 설계 10장).
     *
     * 시도마다 새 트랜잭션을 쓴다. 유일 제약 위반, 교착, 잠금 대기 초과가 나면 새 트랜잭션에서
     * 멱등키 → 주문번호 순서로 기존 행을 찾는다. 같은 멱등키·같은 주문번호의 재요청은 어느 유일 제약으로든 걸릴 수 있으므로
     * 멱등키를 먼저 본다. 둘 다 없으면 일시적인 경합으로 보고 잠깐 기다렸다 다시 시도한다.
     */
    fun create(merchant: MerchantView, idempotencyKey: String, command: CreatePaymentCommand): PaymentSnapshot {
        val requestHash = requestHash(command)
        findByIdempotencyKey(merchant.id, idempotencyKey)?.let { return replay(it, requestHash) }

        var lastError: RuntimeException? = null
        repeat(MAX_CREATE_ATTEMPTS) { attempt ->
            try {
                return tx.execute { insert(merchant, idempotencyKey, requestHash, command) }!!
            } catch (e: DataIntegrityViolationException) {
                lastError = e
            } catch (e: PessimisticLockingFailureException) {
                lastError = e
            }
            // 두 조회를 한 트랜잭션(같은 스냅샷)에서 한다. 따로 읽으면 그 사이 커밋된 같은 멱등키 결제를
            // 주문번호 중복으로 잘못 볼 수 있다.
            when (val found = readTx.execute { lookupAfterConflict(merchant.id, idempotencyKey, command.orderNo) }) {
                is Conflict.SameKey -> return replay(found.payment, requestHash)
                is Conflict.SameOrderNo ->
                    throw StablePgException(ErrorCode.DUPLICATE_ORDER_NO, ErrorCode.DUPLICATE_ORDER_NO.defaultMessage)
                else -> Unit
            }
            log.info("결제 생성 경합으로 다시 시도합니다: attempt={} cause={}", attempt + 1, lastError?.javaClass?.simpleName)
            Thread.sleep(ThreadLocalRandom.current().nextLong(5, 20L * (attempt + 1)))
        }
        throw IllegalStateException("결제를 ${MAX_CREATE_ATTEMPTS}번 시도했으나 만들지 못했습니다", lastError)
    }

    fun get(merchantId: Long, paymentKey: String): PaymentDetail = readTx.execute {
        detail(payments.findByMerchantIdAndPaymentKey(merchantId, paymentKey) ?: throw notFound())
    }!!

    fun getByOrderNo(merchantId: Long, orderNo: String): PaymentDetail = readTx.execute {
        detail(payments.findByMerchantIdAndOrderNo(merchantId, orderNo) ?: throw notFound())
    }!!

    /** 가맹점 취소(PAY-06). REQUESTED인 행만 조건부 갱신으로 CANCELED로 바꾼다. */
    fun cancel(merchantId: Long, paymentKey: String): PaymentDetail = tx.execute {
        val payment = payments.findByMerchantIdAndPaymentKey(merchantId, paymentKey) ?: throw notFound()
        val id = checkNotNull(payment.id)
        val current = payment.status
        current.transitionTo(PaymentStatus.CANCELED)
        if (!statusService.changeStatus(id, current, PaymentStatus.CANCELED, "가맹점 취소", Actor.Merchant)) {
            // 읽은 뒤 다른 처리(입금 감지, 만료)가 먼저 상태를 바꿨다.
            throw StablePgException(ErrorCode.INVALID_PAYMENT_STATUS, ErrorCode.INVALID_PAYMENT_STATUS.defaultMessage)
        }
        detail(payments.findById(id).orElseThrow())
    }!!

    private fun insert(
        merchant: MerchantView,
        idempotencyKey: String,
        requestHash: String,
        command: CreatePaymentCommand,
    ): PaymentSnapshot {
        // 파생 번호는 payment.id(AUTO_INCREMENT)를 쓴다(설계 8.3의 "DB 시퀀스"). id는 삽입해야 정해지므로
        // 겹치지 않는 임시값으로 먼저 넣고, 같은 트랜잭션에서 id와 그 번호의 주소로 바꾼다. 임시값은 커밋 전에 사라진다.
        val now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS)
        val payment = payments.saveAndFlush(
            Payment(
                paymentKey = Ulid.next(),
                merchantId = merchant.id,
                orderNo = command.orderNo,
                amount = command.amount,
                depositAddress = PENDING_ADDRESS_PREFIX + Ulid.next(),
                derivationIndex = -ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE),
                idempotencyKey = idempotencyKey,
                requestHash = requestHash,
                expiresAt = now.plusSeconds(properties.payment.expireMinutes * 60).truncatedTo(ChronoUnit.SECONDS),
                createdAt = now,
                updatedAt = now,
            ),
        )
        val derivationIndex = checkNotNull(payment.id)
        payment.derivationIndex = derivationIndex
        payment.depositAddress = addresses.addressOf(derivationIndex)
        payments.flush()
        statusService.recordCreated(checkNotNull(payment.id), Actor.Merchant, now)
        return PaymentSnapshot.of(payment)
    }

    private sealed interface Conflict {
        data class SameKey(val payment: PaymentSnapshot) : Conflict
        data object SameOrderNo : Conflict
    }

    private fun lookupAfterConflict(merchantId: Long, idempotencyKey: String, orderNo: String): Conflict? {
        payments.findByMerchantIdAndIdempotencyKey(merchantId, idempotencyKey)?.let { return Conflict.SameKey(PaymentSnapshot.of(it)) }
        return if (payments.existsByMerchantIdAndOrderNo(merchantId, orderNo)) Conflict.SameOrderNo else null
    }

    private fun findByIdempotencyKey(merchantId: Long, idempotencyKey: String): PaymentSnapshot? =
        readTx.execute { payments.findByMerchantIdAndIdempotencyKey(merchantId, idempotencyKey)?.let(PaymentSnapshot::of) }

    /**
     * 같은 멱등키의 재요청. 본문이 같으면 최초 응답을 다시 만든다. 최초 응답의 상태는 언제나 REQUESTED이므로,
     * 그 뒤 상태가 바뀌었어도 재요청 응답은 생성 당시 값을 돌려준다.
     */
    private fun replay(existing: PaymentSnapshot, requestHash: String): PaymentSnapshot {
        if (existing.requestHash != requestHash) {
            throw StablePgException(ErrorCode.IDEMPOTENCY_CONFLICT, ErrorCode.IDEMPOTENCY_CONFLICT.defaultMessage)
        }
        return existing.copy(status = PaymentStatus.REQUESTED, approvedAt = null)
    }

    private fun detail(payment: Payment): PaymentDetail =
        PaymentDetail(PaymentSnapshot.of(payment), refunds.findByPayment(checkNotNull(payment.id)))

    private fun notFound() = StablePgException(ErrorCode.PAYMENT_NOT_FOUND, ErrorCode.PAYMENT_NOT_FOUND.defaultMessage)

    companion object {
        private const val MAX_CREATE_ATTEMPTS = 10

        /** 삽입 직후 잠깐 쓰는 임시 주소의 접두어. 0x 주소가 아니므로 실제 주소와 겹치지 않는다. */
        private const val PENDING_ADDRESS_PREFIX = "pending-"

        /** 같은 멱등키의 본문 비교용 해시. 검증한 필드를 정해진 순서로 이어 SHA-256을 낸다. JSON 공백·순서와 무관하다. */
        fun requestHash(command: CreatePaymentCommand): String {
            val canonical = "orderNo=${command.orderNo}\namount=${command.amount}"
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8)))
        }
    }
}
