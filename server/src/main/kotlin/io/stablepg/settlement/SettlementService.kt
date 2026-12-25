package io.stablepg.settlement

import io.stablepg.chain.withdrawal.InvalidWithdrawalAddressException
import io.stablepg.common.error.ErrorCode
import io.stablepg.common.error.StablePgException
import io.stablepg.chain.withdrawal.WithdrawalService
import io.stablepg.chain.withdrawal.WithdrawalSource
import io.stablepg.event.EventRecorder
import io.stablepg.event.EventType
import io.stablepg.ledger.JournalType
import io.stablepg.ledger.Journals
import io.stablepg.ledger.LedgerService
import io.stablepg.merchant.MerchantService
import io.stablepg.reconciliation.MismatchService
import io.stablepg.reconciliation.MismatchStatus
import io.stablepg.payment.PaymentSettlementService
import io.stablepg.payment.SettlementPayment
import io.stablepg.refund.RefundSettlementService
import io.stablepg.refund.SettlementRefund
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 정산 조회와 지급 재시도. 백오피스 API(WP-16)와 정산 조회 API가 쓴다. */
/** 아직 지급이 끝나지 않은 정산의 건수와 지급액 합계. */
data class PendingPayout(val count: Long, val amount: BigInteger)

interface SettlementService {
    fun find(id: Long): SettlementView?

    /** 기준일의 정산을 기본키 순서로 afterId 다음부터 limit건. */
    fun findByDate(settleDate: LocalDate, afterId: Long = 0, limit: Int = 100): List<SettlementView>

    /** 정산 명세(STL-06)를 기본키 순서로 afterId 다음부터 limit건. */
    fun items(settlementId: Long, afterId: Long = 0, limit: Int = 1000): List<SettlementItemView>

    /** 정산 명세에 들어간 결제 ID. 대사의 정산 누락 확인(설계 9.5의 6번)이 쓴다. uk_item(item_type, item_id)을 탄다. */
    fun itemizedPayments(paymentIds: Collection<Long>): Set<Long>

    /**
     * 실패한 지급을 다시 보낸다(ADM-06, TC-STL-09). PAYOUT_FAILED → PAYOUT_REQUESTED.
     * 실패 분개로 MERCHANT_PAYABLE에 돌아간 지급액을 다음 회차의 SETTLEMENT_CONFIRMED로 다시 묶고, 같은 출금 행을 다시 보낸다.
     * PAYOUT_FAILED가 아니면 [IllegalStateException]을 던진다.
     */
    fun retryPayout(settlementId: Long): SettlementView

    /** 정산 목록(ADM-06). 기준일·가맹점·상태로 거르고 ID 순으로 afterId 다음부터 limit건. */
    fun search(settleDate: LocalDate?, merchantId: Long?, status: SettlementStatus?, afterId: Long, limit: Int): List<SettlementView>

    /**
     * 정산 대기 금액(ADM-10). 금액이 정해졌지만 가맹점에 아직 지급되지 않은 정산(CONFIRMED, PAYOUT_REQUESTED, PAYOUT_FAILED, HELD)의 합계다.
     * 계산 중(CALCULATED)이거나 이월된(CARRIED_OVER) 정산은 지급할 금액이 아니므로 뺀다.
     */
    fun pendingPayout(): PendingPayout

    /**
     * 보류 해제(STL-08). 승인된 해제 요청만 호출자의 트랜잭션 안에서 부른다. 요청 대상 정산이 아직 HELD여야 한다.
     * 그 가맹점의 보류 플래그를 끄고, 가맹점의 HELD 정산을 모두 CONFIRMED로 바꿔
     * SETTLEMENT_CONFIRMED 분개, 지급 출금, settlement.confirmed Outbox를 기록한다. 정산 지갑으로 출금할 수 없으면 HELD로 남긴다.
     * @return CONFIRMED로 바꾼 정산 ID
     * @throws io.stablepg.common.error.StablePgException 대상 정산이 HELD가 아니거나, 자동 보류를 켰는데 가맹점에 미해결 불일치가 남았으면
     *   INVALID_STATUS(승인도 되돌려진다)
     */
    fun release(settlementId: Long): List<Long>
}

/**
 * settlementJob(설계 9.4)의 스텝이 부르는 정산 처리. 배치 패키지는 이 인터페이스로만 정산 테이블을 쓴다.
 * 기준일의 하루는 KST 00:00 이상, 다음 날 00:00 미만이다(설계 9.2).
 */
interface SettlementProcessing {
    /** 1. prepareStep. 기준일에 승인·환불 완료 건이 있거나 이월 잔액이 있는 가맹점마다 CALCULATED 정산을 만든다. */
    fun prepare(settleDate: LocalDate)

    /** 기준일 정산의 가맹점 ID 범위. 파티션을 나눌 때 쓴다. 정산이 없으면 null. */
    fun merchantRange(settleDate: LocalDate): Pair<Long, Long>?

    /** 2. collectPaymentStep의 리더. */
    fun findApprovedPayments(settleDate: LocalDate, merchantFrom: Long, merchantTo: Long, afterId: Long, limit: Int): List<SettlementPayment>

    /** 3. collectRefundStep의 리더. */
    fun findCompletedRefunds(settleDate: LocalDate, merchantFrom: Long, merchantTo: Long, afterId: Long, limit: Int): List<SettlementRefund>

    /** 2·3번 스텝의 라이터. 명세를 넣고 (item_type, item_id) 중복은 무시한다. */
    fun addPaymentItems(settleDate: LocalDate, payments: List<SettlementPayment>)

    fun addRefundItems(settleDate: LocalDate, refunds: List<SettlementRefund>)

    /** 4. calculateStep. */
    fun calculate(settleDate: LocalDate, merchantFrom: Long, merchantTo: Long)

    /**
     * 4번 뒤 검증. CALCULATED 정산마다 명세에 든 결제의 PAYMENT_APPROVED와 환불의 REFUND_ACCEPTED 분개에서
     * MERCHANT_PAYABLE 증감을 더해 지급액 − 이월액과 같은지 본다. 다른 정산이 있으면 [SettlementVerificationException]을 던진다.
     */
    fun verify(settleDate: LocalDate)

    /** 5. confirmStep의 리더. */
    fun findCalculated(settleDate: LocalDate, afterId: Long, limit: Int): List<SettlementView>

    /**
     * 5. confirmStep의 라이터. 호출자의 트랜잭션(청크) 안에서 부른다. 이미 CALCULATED가 아니면 건너뛴다.
     * 지급액이 0 이하면 CARRIED_OVER, 보류 가맹점이면 HELD, 그 외에는 CONFIRMED로 바꾸고
     * SETTLEMENT_CONFIRMED 분개, 출금 생성, settlement.confirmed Outbox를 같은 트랜잭션에 기록한다.
     */
    fun confirm(settlementId: Long): SettlementStatus?
}

/** 명세와 원장이 맞지 않는 정산. Job을 실패시킨다. */
class SettlementVerificationException(message: String) : IllegalStateException(message)

@Service
internal class DefaultSettlementService(
    private val store: SettlementStore,
    private val payments: PaymentSettlementService,
    private val refunds: RefundSettlementService,
    private val merchants: MerchantService,
    private val ledger: LedgerService,
    private val withdrawals: WithdrawalService,
    private val events: EventRecorder,
    private val mismatches: MismatchService,
    @Value("\${stablepg.settlement.auto-hold}") private val autoHold: Boolean,
) : SettlementService, SettlementProcessing {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun find(id: Long): SettlementView? = store.find(id)

    override fun findByDate(settleDate: LocalDate, afterId: Long, limit: Int): List<SettlementView> =
        store.findByDate(settleDate, null, afterId, limit)

    override fun items(settlementId: Long, afterId: Long, limit: Int): List<SettlementItemView> = store.items(settlementId, afterId, limit)

    override fun itemizedPayments(paymentIds: Collection<Long>): Set<Long> = store.itemizedPayments(paymentIds)

    @Transactional
    override fun retryPayout(settlementId: Long): SettlementView {
        val settlement = store.lock(settlementId) ?: throw IllegalStateException("정산이 없습니다: $settlementId")
        if (settlement.status != SettlementStatus.PAYOUT_FAILED) {
            throw StablePgException(ErrorCode.INVALID_STATUS, "지급이 실패한 정산만 다시 보낼 수 있습니다: ${settlement.status}")
        }
        val attempt = ledger.count(JournalType.SETTLEMENT_CONFIRMED, settlementId)
        check(store.changeStatus(settlementId, SettlementStatus.PAYOUT_FAILED, SettlementStatus.PAYOUT_REQUESTED))
        ledger.record(Journals.settlementConfirmed(settlementId, settlement.merchantId, settlement.payoutAmount, attempt))
        withdrawals.retry(WithdrawalSource.SETTLEMENT, settlementId)
        log.info("정산 지급 재시도: settlementId={} attempt={}", settlementId, attempt)
        return store.find(settlementId)!!
    }

    @Transactional(readOnly = true)
    override fun search(settleDate: LocalDate?, merchantId: Long?, status: SettlementStatus?, afterId: Long, limit: Int): List<SettlementView> =
        store.search(settleDate, merchantId, status, afterId, limit)

    override fun pendingPayout(): PendingPayout = store.pendingPayout()

    @Transactional(propagation = Propagation.MANDATORY)
    override fun release(settlementId: Long): List<Long> {
        val target = store.lock(settlementId) ?: throw StablePgException(ErrorCode.RESOURCE_NOT_FOUND, "정산을 찾을 수 없습니다.")
        if (target.status != SettlementStatus.HELD) {
            // 같은 가맹점의 앞선 해제 승인으로 이미 지급됐거나, 상태가 바뀐 요청이다. 다시 건 보류를 풀지 않도록 거절한다.
            throw StablePgException(ErrorCode.INVALID_STATUS, "보류 중인 정산이 아닙니다: ${target.status}")
        }
        val merchantId = target.merchantId
        // 자동 보류(STL-09)를 켰으면 가맹점의 불일치가 모두 해결돼야 풀 수 있다. 보류는 불일치가 열릴 때만 걸리므로,
        // 여기서 막지 않으면 다른 불일치가 남은 채 풀린 보류가 다시 걸리지 않는다.
        if (autoHold && mismatches.search(emptyList(), UNRESOLVED_MISMATCH, merchantId, 0, 1).isNotEmpty()) {
            throw StablePgException(ErrorCode.INVALID_STATUS, "미해결 불일치가 남아 있어 정산 보류를 해제할 수 없습니다.")
        }
        merchants.setSettlementHold(merchantId, false)
        return store.heldIds(merchantId).filter { id ->
            val s = store.lock(id) ?: return@filter false
            s.status == SettlementStatus.HELD && payout(s) == SettlementStatus.CONFIRMED
        }.also { log.info("정산 보류 해제: merchantId={} 지급 개시 {}건", merchantId, it.size) }
    }

    @Transactional
    override fun prepare(settleDate: LocalDate) {
        val (from, to) = day(settleDate)
        val carryOvers = store.carryOvers(settleDate)
        val merchantIds = (payments.merchantsWithApprovals(from, to) + refunds.merchantsWithCompletedRefunds(from, to) + carryOvers.keys).toSet()
        store.insertCalculated(settleDate, merchantIds.associateWith { carryOvers[it] ?: BigInteger.ZERO })
        log.info("정산 준비: settleDate={} 가맹점 {}곳", settleDate, merchantIds.size)
    }

    override fun merchantRange(settleDate: LocalDate): Pair<Long, Long>? = store.merchantRange(settleDate)

    override fun findApprovedPayments(settleDate: LocalDate, merchantFrom: Long, merchantTo: Long, afterId: Long, limit: Int): List<SettlementPayment> {
        val (from, to) = day(settleDate)
        return payments.findApproved(merchantFrom, merchantTo, from, to, afterId, limit)
    }

    override fun findCompletedRefunds(settleDate: LocalDate, merchantFrom: Long, merchantTo: Long, afterId: Long, limit: Int): List<SettlementRefund> {
        val (from, to) = day(settleDate)
        return refunds.findCompleted(merchantFrom, merchantTo, from, to, afterId, limit)
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun addPaymentItems(settleDate: LocalDate, payments: List<SettlementPayment>) =
        addItems(settleDate, payments.map { NewSettlementItem(it.merchantId, SettlementItemType.PAYMENT, it.id, it.amount, it.fee) })

    @Transactional(propagation = Propagation.MANDATORY)
    override fun addRefundItems(settleDate: LocalDate, refunds: List<SettlementRefund>) =
        addItems(settleDate, refunds.map { NewSettlementItem(it.merchantId, SettlementItemType.REFUND, it.id, it.amount, it.feeRefund) })

    private fun addItems(settleDate: LocalDate, items: List<NewSettlementItem>) {
        val ids = store.idsByMerchant(settleDate, items.map { it.merchantId }.toSet())
        store.insertItems(items.map { item ->
            val settlementId = ids[item.merchantId] ?: throw IllegalStateException("정산 행이 없는 가맹점입니다: merchantId=${item.merchantId} settleDate=$settleDate")
            settlementId to item
        })
    }

    @Transactional
    override fun calculate(settleDate: LocalDate, merchantFrom: Long, merchantTo: Long) {
        store.calculate(settleDate, merchantFrom, merchantTo)
    }

    @Transactional(readOnly = true)
    override fun verify(settleDate: LocalDate) {
        val mismatches = mutableListOf<String>()
        var afterId = 0L
        while (true) {
            val page = store.findByDate(settleDate, SettlementStatus.CALCULATED, afterId, PAGE)
            page.forEach { s ->
                val ledgerNet = ledgerNet(s.id)
                val expected = s.payoutAmount - s.carryInAmount
                if (ledgerNet != expected) mismatches += "settlementId=${s.id} merchantId=${s.merchantId} 원장=$ledgerNet 정산=$expected"
            }
            if (page.size < PAGE) break
            afterId = page.last().id
        }
        if (mismatches.isNotEmpty()) {
            throw SettlementVerificationException("정산과 원장의 MERCHANT_PAYABLE 증감이 다릅니다($settleDate): ${mismatches.take(10)}")
        }
    }

    private fun ledgerNet(settlementId: Long): BigInteger {
        var net = BigInteger.ZERO
        var afterId = 0L
        while (true) {
            val items = store.items(settlementId, afterId, ITEM_PAGE)
            val (paymentItems, refundItems) = items.partition { it.itemType == SettlementItemType.PAYMENT }
            net += ledger.merchantPayableNet(JournalType.PAYMENT_APPROVED, paymentItems.map { it.itemId })
            net += ledger.merchantPayableNet(JournalType.REFUND_ACCEPTED, refundItems.map { it.itemId })
            if (items.size < ITEM_PAGE) return net
            afterId = items.last().id
        }
    }

    override fun findCalculated(settleDate: LocalDate, afterId: Long, limit: Int): List<SettlementView> =
        store.findByDate(settleDate, SettlementStatus.CALCULATED, afterId, limit)

    @Transactional(propagation = Propagation.MANDATORY)
    override fun confirm(settlementId: Long): SettlementStatus? {
        val s = store.lock(settlementId) ?: throw IllegalStateException("정산이 없습니다: $settlementId")
        if (s.status != SettlementStatus.CALCULATED) return null
        if (s.payoutAmount.signum() <= 0) return move(s, SettlementStatus.CARRIED_OVER)

        val merchant = merchants.findById(s.merchantId) ?: throw IllegalStateException("가맹점이 없습니다: ${s.merchantId}")
        if (merchant.settlementHold) return move(s, SettlementStatus.HELD)
        return payout(s)
    }

    /**
     * 지급 개시. CALCULATED 또는 HELD 정산을 CONFIRMED로 바꾸고 분개·출금·Outbox를 기록한다.
     * 정산 지갑으로 출금할 수 없으면 HELD로 둔다(이미 HELD면 그대로).
     */
    private fun payout(s: SettlementView): SettlementStatus {
        val merchant = merchants.findById(s.merchantId) ?: throw IllegalStateException("가맹점이 없습니다: ${s.merchantId}")
        val to = try {
            withdrawals.checkDestination(merchant.settlementAddress)
        } catch (e: InvalidWithdrawalAddressException) {
            log.error("정산 지갑으로 출금할 수 없어 보류합니다: settlementId={} merchantId={} reason={}", s.id, s.merchantId, e.message)
            return if (s.status == SettlementStatus.HELD) SettlementStatus.HELD else move(s, SettlementStatus.HELD)
        }

        move(s, SettlementStatus.CONFIRMED)
        ledger.record(Journals.settlementConfirmed(s.id, s.merchantId, s.payoutAmount))
        withdrawals.request(WithdrawalSource.SETTLEMENT, s.id, to, s.payoutAmount)
        events.record(EventType.SETTLEMENT_CONFIRMED, s.merchantId.toString(), payload(s))
        return SettlementStatus.CONFIRMED
    }

    private fun move(s: SettlementView, to: SettlementStatus): SettlementStatus {
        check(store.changeStatus(s.id, s.status, to)) { "정산 상태를 바꾸지 못했습니다: settlementId=${s.id} ${s.status} → $to" }
        return to
    }

    companion object {
        private const val PAGE = 500
        private const val ITEM_PAGE = 1000
        private val KST: ZoneId = ZoneId.of("Asia/Seoul")
        private val UNRESOLVED_MISMATCH = listOf(MismatchStatus.OPEN, MismatchStatus.INVESTIGATING)

        /** 기준일 하루의 UTC 구간 [from, to). */
        fun day(settleDate: LocalDate): Pair<Instant, Instant> =
            settleDate.atStartOfDay(KST).toInstant() to settleDate.plusDays(1).atStartOfDay(KST).toInstant()

        fun payload(s: SettlementView): Map<String, Any> = mapOf(
            "merchantId" to s.merchantId,
            "settlementId" to s.id,
            "settleDate" to s.settleDate.toString(),
            "payoutAmount" to s.payoutAmount.toString(),
        )
    }
}
