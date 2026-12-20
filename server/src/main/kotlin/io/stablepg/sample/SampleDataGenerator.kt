package io.stablepg.sample

import io.stablepg.chain.scanner.SampleTransfer
import io.stablepg.chain.scanner.TransferDirection
import io.stablepg.chain.scanner.TransferSampleWriter
import io.stablepg.chain.withdrawal.SampleWithdrawal
import io.stablepg.chain.withdrawal.WithdrawalSampleWriter
import io.stablepg.common.Ulid
import io.stablepg.common.config.StablePgProperties
import io.stablepg.ledger.FeeCalculator
import io.stablepg.ledger.Journal
import io.stablepg.ledger.Journals
import io.stablepg.ledger.LedgerSampleWriter
import io.stablepg.merchant.MerchantService
import io.stablepg.merchant.NewMerchant
import io.stablepg.payment.PaymentSampleWriter
import io.stablepg.payment.PaymentStatus
import io.stablepg.payment.PaymentStatus.APPROVED
import io.stablepg.payment.PaymentStatus.CANCELED
import io.stablepg.payment.PaymentStatus.DETECTED
import io.stablepg.payment.PaymentStatus.EXPIRED
import io.stablepg.payment.PaymentStatus.PARTIAL_REFUNDED
import io.stablepg.payment.PaymentStatus.REFUNDED
import io.stablepg.payment.PaymentStatus.REQUESTED
import io.stablepg.payment.SampleHistory
import io.stablepg.payment.SamplePayment
import io.stablepg.refund.RefundSampleWriter
import io.stablepg.refund.SampleRefund
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigInteger
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.concurrent.ThreadLocalRandom

/** sampleDataJob(설계 9.7)의 입력. 거래는 [fromDate, toDate](KST)에 고르게 퍼진다. */
data class SampleSpec(val count: Long, val merchantCount: Int, val fromDate: LocalDate, val toDate: LocalDate) {
    init {
        require(count > 0) { "count는 1 이상이어야 합니다: $count" }
        require(merchantCount in 1..MAX_MERCHANTS) { "merchantCount는 1~${MAX_MERCHANTS}이어야 합니다: $merchantCount" }
        require(!toDate.isBefore(fromDate)) { "toDate가 fromDate보다 빠릅니다: $fromDate $toDate" }
    }

    companion object {
        const val MAX_MERCHANTS = 1000
    }
}

data class SampleMerchant(val id: Long, val feeRateBps: Int)

/**
 * 합성 거래 생성(설계 9.7, BAT-06). 결제 100건마다 취소 2, 만료 3, 전액 환불 2, 부분 환불 3, 승인 90건이다.
 *
 * - 승인 결제: 확정된 입금 전송 1건, PAYMENT_APPROVED 1묶음. 승인 시각과 분개 시각이 같다.
 * - 환불: 완료된 환불, 확정된 출금과 출금 전송 1건씩, REFUND_ACCEPTED와 REFUND_COMPLETED 1묶음씩.
 * - 이벤트(outbox), 수집, 정산, 집계는 만들지 않는다. 주소와 해시는 무작위라 온체인에 없다.
 */
@Service
class SampleDataGenerator(
    private val merchants: MerchantService,
    private val payments: PaymentSampleWriter,
    private val refunds: RefundSampleWriter,
    private val transfers: TransferSampleWriter,
    private val withdrawals: WithdrawalSampleWriter,
    private val ledger: LedgerSampleWriter,
    private val properties: StablePgProperties,
) {
    @Transactional(propagation = Propagation.MANDATORY)
    fun createMerchants(count: Int): List<Long> = (1..count).map { n ->
        merchants.register(NewMerchant("합성 가맹점 $n", feeRateBps = 50 + (n % 6) * 50, settlementAddress = hex(20))).merchant.id
    }

    fun merchants(ids: List<Long>): List<SampleMerchant> =
        ids.map { id -> SampleMerchant(id, checkNotNull(merchants.findById(id)) { "합성 가맹점이 없습니다: $id" }.feeRateBps) }

    /** [indexes](0 이상 count 미만)에 해당하는 거래를 호출자의 트랜잭션(청크)에 쓴다. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun write(spec: SampleSpec, merchants: List<SampleMerchant>, indexes: List<Long>) {
        val start = spec.fromDate.atStartOfDay(KST).toInstant()
        // 마지막 결제의 승인과 환불도 toDate 안에서 끝나게 한 시간을 남긴다.
        val spanMicros = ChronoUnit.MICROS.between(start, spec.toDate.plusDays(1).atStartOfDay(KST).toInstant()) - Duration.ofHours(1).toNanos() / 1000
        val drafts = indexes.map { i ->
            val createdAt = start.plus((spanMicros.toDouble() * i / spec.count).toLong(), ChronoUnit.MICROS)
            // 100건마다 한 칸씩 밀어, 가맹점마다 거래 유형(번호 % 100)이 고정되지 않게 한다.
            draft(i, spec.count, merchants[((i + i / 100) % merchants.size).toInt()], createdAt)
        }
        val ids = payments.insert(drafts.map { it.payment })
        val paid = drafts.zip(ids).filter { (d, _) -> d.payment.approvedAt != null }
        val refunded = paid.filter { (d, _) -> d.refund != null }
        val refundIds = refunds.insertCompleted(refunded.map { (d, id) -> d.refund!!.copy(paymentId = id) })

        transfers.insertConfirmed(
            paid.map { (d, id) ->
                with(d.payment) { SampleTransfer(d.depositTx, d.block, hex(20), depositAddress, amount, TransferDirection.DEPOSIT, id, approvedAt!!) }
            } + refunded.map { (d, _) ->
                with(d.refund!!) { SampleTransfer(d.refundTx, d.block, properties.vault.address.lowercase(), toAddress, amount, TransferDirection.WITHDRAWAL, null, completedAt) }
            },
        )
        withdrawals.insertConfirmed(
            refunded.zip(refundIds) { (d, _), id -> with(d.refund!!) { SampleWithdrawal(id, toAddress, amount, d.refundTx, createdAt, completedAt) } },
        )
        val journals = mutableListOf<Pair<Journal, Instant>>()
        paid.forEach { (d, id) -> with(d.payment) { journals += Journals.paymentApproved(id, merchantId, amount, fee) to approvedAt!! } }
        refunded.zip(refundIds) { (d, _), id ->
            with(d.refund!!) {
                journals += Journals.refundAccepted(id, merchantId, amount, feeRefund) to createdAt
                journals += Journals.refundCompleted(id, amount) to completedAt
            }
        }
        ledger.recordAll(journals)
    }

    private class Draft(val payment: SamplePayment, val refund: SampleRefund?, val block: Long, val depositTx: String, val refundTx: String)

    private fun draft(index: Long, count: Long, merchant: SampleMerchant, createdAt: Instant): Draft {
        val random = ThreadLocalRandom.current()
        val expiresAt = createdAt.plus(Duration.ofMinutes(15))
        val amount = BigInteger.valueOf(random.nextLong(1_000_000, 500_000_000))
        val depositTx = hex(32)
        val history = mutableListOf(SampleHistory(null, REQUESTED, "결제 생성", "MERCHANT", createdAt))
        var status: PaymentStatus = REQUESTED
        fun move(to: PaymentStatus, reason: String, actor: String, at: Instant) {
            history += SampleHistory(status, to, reason, actor, at)
            status = to
        }

        var fee = BigInteger.ZERO
        var approvedAt: Instant? = null
        var refund: SampleRefund? = null
        when (val kind = index % 100) {
            in 0L..1L -> move(CANCELED, "가맹점 취소", "MERCHANT", createdAt.plusSeconds(60))
            in 2L..4L -> move(EXPIRED, "만료 시각 경과", "SYSTEM", expiresAt)
            else -> {
                val at = createdAt.plusSeconds(random.nextLong(10, 300))
                fee = FeeCalculator.fee(amount, merchant.feeRateBps)
                approvedAt = at
                move(DETECTED, "입금 감지 tx=$depositTx", "SYSTEM", at.minusSeconds(5))
                move(APPROVED, "컨펌 수 충족 tx=$depositTx", "SYSTEM", at)
                if (kind <= 9) {
                    val full = kind <= 6
                    val r = if (full) amount else amount / BigInteger.TWO
                    val requestedAt = at.plusSeconds(random.nextLong(60, 1200))
                    refund = SampleRefund(
                        0, merchant.id, r, FeeCalculator.refundFee(amount, fee, r, BigInteger.ZERO, BigInteger.ZERO), hex(20),
                        requestedAt, requestedAt.plusSeconds(random.nextLong(10, 60)),
                    )
                    move(if (full) REFUNDED else PARTIAL_REFUNDED, "환불 완료", "SYSTEM", refund!!.completedAt)
                }
            }
        }
        val payment = SamplePayment(
            Ulid.next(createdAt.toEpochMilli()), merchant.id, amount, fee, refund?.amount ?: BigInteger.ZERO, hex(20), status, expiresAt, approvedAt, createdAt, history,
        )
        return Draft(payment, refund, block = -(count - index) / 100 - 1, depositTx = depositTx, refundTx = hex(32))
    }

    companion object {
        private val KST: ZoneId = ZoneId.of("Asia/Seoul")
        private const val HEX = "0123456789abcdef"

        /** 0x로 시작하는 무작위 주소(20바이트)나 해시(32바이트). */
        private fun hex(bytes: Int): String {
            val random = ThreadLocalRandom.current()
            return buildString(2 + bytes * 2) {
                append("0x")
                repeat(bytes * 2) { append(HEX[random.nextInt(16)]) }
            }
        }
    }
}
