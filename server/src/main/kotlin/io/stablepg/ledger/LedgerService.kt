package io.stablepg.ledger

import java.math.BigInteger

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

/** 원장 조회 전용 공개 서비스. 백오피스 결제 상세(ADM-03)가 분개 내역을 보여 줄 때 쓴다. 기록하는 기능은 없다. */
interface LedgerQueryService {
    /** 원인(ref_type, ref_id)들의 분개 묶음과 분개 행. ix_ledger_ref, ix_entry_txn을 탄다. */
    fun journals(refType: String, refIds: Collection<Long>): List<JournalView>
}

@org.springframework.stereotype.Service
internal class DefaultLedgerQueryService(private val store: LedgerStore) : LedgerQueryService {
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    override fun journals(refType: String, refIds: Collection<Long>): List<JournalView> =
        if (refIds.isEmpty()) emptyList() else refIds.chunked(1000).flatMap { store.journals(refType, it) }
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
