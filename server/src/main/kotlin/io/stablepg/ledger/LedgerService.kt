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

    /** 전체 계정의 차변 합계와 대변 합계(LED-06). */
    fun trialBalance(): TrialBalance

    /**
     * 계정 잔액. 자산은 차변−대변, 부채와 수익은 대변−차변이다.
     * MERCHANT_PAYABLE은 merchantId를 주면 그 가맹점의 잔액을, 주지 않으면 전체 가맹점 합계를 돌려준다.
     */
    fun balance(account: LedgerAccount, merchantId: Long? = null): BigInteger
}
