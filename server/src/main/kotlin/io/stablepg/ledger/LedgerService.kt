package io.stablepg.ledger

import java.math.BigInteger
import java.time.Instant

/**
 * 원장 패키지의 공개 서비스 인터페이스. 다른 패키지는 이 인터페이스로만 원장을 쓴다.
 * 분개를 고치거나 지우는 기능은 두지 않는다(LED-02). 정정은 역분개로 새로 기록한다.
 */
interface LedgerService {

    /**
     * 분개 묶음을 기록한다. 호출자의 트랜잭션에 참여하므로 상태 변경, Outbox와 함께 커밋된다.
     * 같은 (분개 이름, 원인) 묶음이 이미 있으면 새로 쓰지 않고 기존 묶음을 반환한다.
     */
    fun record(journal: Journal): RecordedJournal

    /** 같은 (분개 이름, 원인)으로 기록된 묶음 수. 정산 지급 분개의 다음 회차를 정할 때 쓴다. */
    fun count(type: JournalType, refId: Long): Int

    /**
     * 주어진 원인들의 [type] 분개에서 MERCHANT_PAYABLE을 대변 − 차변으로 더한 값. 가맹점 미정산금이 늘어난 양이다.
     * 원인마다 마지막 회차만 센다. 되돌린 뒤 다시 승인된 결제의 이전 승인은 들어가지 않는다.
     * 정산 검증(설계 9.4)이 명세에 든 결제·환불의 분개와 정산 금액을 맞춰 볼 때 쓴다.
     */
    fun merchantPayableNet(type: JournalType, refIds: Collection<Long>): BigInteger

    /** 전체 계정의 차변 합계와 대변 합계(LED-06). */
    fun trialBalance(): TrialBalance

    /**
     * 계정 잔액. 자산은 차변−대변, 부채와 수익은 대변−차변이다.
     * MERCHANT_PAYABLE은 merchantId를 주면 그 가맹점의 잔액을, 주지 않으면 전체 가맹점 합계를 돌려준다.
     */
    fun balance(account: LedgerAccount, merchantId: Long? = null): BigInteger
}

data class LedgerDailyTotals(
    val approvedCount: Long,
    val approvedAmount: BigInteger,
    val approvedFee: BigInteger,
    val refundedCount: Long,
    val refundedAmount: BigInteger,
    val feeRefund: BigInteger,
)

/** 원장 조회 전용 공개 서비스. 백오피스 결제 상세(ADM-03)와 집계 검증(설계 9.6)이 쓴다. 기록하는 기능은 없다. */
interface LedgerQueryService {
    /** 원인(ref_type, ref_id)들의 분개 묶음과 분개 행. ix_ledger_ref, ix_entry_txn을 탄다. */
    fun journals(refType: String, refIds: Collection<Long>): List<JournalView>

    /**
     * 결제의 현재 승인 회차. 지금까지의 PAYMENT_REVERTED 수와 같다. 다음 승인 분개와, 그 승인을 되돌리는 분개가 이 회차를 쓴다.
     * 잠그지 않고 읽는다. 잠금 읽기는 바로 앞의 PAYMENT_APPROVED 끝까지 갭을 잠가 다른 결제의 승인을 막기 때문이다.
     * 그래서 다른 트랜잭션이 방금 커밋한 되돌림을 놓칠 수 있다. 호출자는 결제 행을 잠그고, 기록 결과가 새 분개인지 확인한다.
     */
    fun paymentAttempt(paymentId: Long): Int

    /** 되돌리지 않은 승인 분개가 있는지. */
    fun hasActiveApproval(paymentId: Long): Boolean

    /**
     * 분개 시각이 [from, to)인 승인·환불 완료 분개의 합계. 집계 검증(설계 9.6)이 쓴다.
     * - 승인은 PAYMENT_APPROVED다. PAYMENT_REVERTED로 되돌린 승인은 되돌린 날과 관계없이 뺀다.
     * - 환불은 REFUND_COMPLETED다. 환급 수수료는 그 환불의 REFUND_ACCEPTED 분개에서 읽는다(전송 개시일이 다를 수 있다).
     */
    fun dailyTotals(from: Instant, to: Instant): LedgerDailyTotals
}

@org.springframework.stereotype.Service
internal class DefaultLedgerQueryService(private val store: LedgerStore) : LedgerQueryService {
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    override fun journals(refType: String, refIds: Collection<Long>): List<JournalView> =
        if (refIds.isEmpty()) emptyList() else refIds.chunked(1000).flatMap { store.journals(refType, it) }

    override fun paymentAttempt(paymentId: Long): Int = store.countTxn(JournalType.PAYMENT_REVERTED, paymentId)

    override fun hasActiveApproval(paymentId: Long): Boolean =
        store.countTxn(JournalType.PAYMENT_APPROVED, paymentId) > store.countTxn(JournalType.PAYMENT_REVERTED, paymentId)

    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    override fun dailyTotals(from: Instant, to: Instant): LedgerDailyTotals {
        val (approvedCount, approvedAmount) = store.sumApproved(LedgerAccount.CUSTODY_DEPOSIT, Side.DR, from, to)
        val (_, approvedFee) = store.sumApproved(LedgerAccount.FEE_REVENUE, Side.CR, from, to)
        val (refundedCount, refundedAmount) = store.sumRefundCompleted(from, to)
        return LedgerDailyTotals(approvedCount, approvedAmount, approvedFee, refundedCount, refundedAmount, store.sumFeeRefund(from, to))
    }
}

data class JournalEntryView(val account: String, val merchantId: Long?, val side: String, val amount: BigInteger)

data class JournalView(
    val id: Long,
    val txnType: String,
    val refType: String,
    val refId: Long,
    val attempt: Int,
    val createdAt: java.time.Instant,
    val entries: List<JournalEntryView>,
)
