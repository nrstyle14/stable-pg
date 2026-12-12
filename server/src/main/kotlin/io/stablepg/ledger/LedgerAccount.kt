package io.stablepg.ledger

/** 분개 행의 차변(DR)과 대변(CR). ledger_entry.side에 이름 그대로 저장한다. */
enum class Side { DR, CR }

/** 계정의 성격. 자산은 차변이, 부채와 수익은 대변이 늘어나는 쪽이다. */
enum class AccountNature(val increaseSide: Side) {
    ASSET(Side.DR),
    LIABILITY(Side.CR),
    REVENUE(Side.CR),
}

/** 설계 문서 5.1의 계정 7개. ledger_entry.account_code에 이름 그대로 저장한다. */
enum class LedgerAccount(val nature: AccountNature) {
    /** 입금 주소에 남아 있는 토큰 */
    CUSTODY_DEPOSIT(AccountNature.ASSET),

    /** 수탁 지갑에 있는 토큰 */
    CUSTODY_VAULT(AccountNature.ASSET),

    /** 가맹점 미정산금. 가맹점별로 구분한다 */
    MERCHANT_PAYABLE(AccountNature.LIABILITY),

    /** 전송 중인 환불 */
    REFUND_PAYABLE(AccountNature.LIABILITY),

    /** 전송 중인 정산 지급 */
    PAYOUT_PAYABLE(AccountNature.LIABILITY),

    /** 주인이 정해지지 않은 미확인 입금 */
    SUSPENSE(AccountNature.LIABILITY),

    /** 수수료 수익 */
    FEE_REVENUE(AccountNature.REVENUE),
    ;

    /** 가맹점별로 구분하는 계정인지. DB 설계상 merchant_id는 MERCHANT_PAYABLE 행에만 있다. */
    val perMerchant: Boolean get() = this == MERCHANT_PAYABLE
}

/** ledger_txn.ref_type. 분개의 원인이 된 건이 어느 테이블에 있는지 나타낸다. */
enum class RefType { PAYMENT, REFUND, SETTLEMENT, SWEEP, MISMATCH }

/** 설계 문서 5.2의 분개 14종. ledger_txn.txn_type에 이름 그대로 저장한다. */
enum class JournalType(val refType: RefType) {
    PAYMENT_APPROVED(RefType.PAYMENT),
    SWEEP_CONFIRMED(RefType.SWEEP),
    REFUND_ACCEPTED(RefType.REFUND),
    REFUND_COMPLETED(RefType.REFUND),
    REFUND_FAILED(RefType.REFUND),
    SETTLEMENT_CONFIRMED(RefType.SETTLEMENT),
    PAYOUT_COMPLETED(RefType.SETTLEMENT),
    PAYOUT_FAILED(RefType.SETTLEMENT),
    SUSPENSE_RECEIVED(RefType.MISMATCH),
    SUSPENSE_TO_MERCHANT(RefType.MISMATCH),
    SUSPENSE_TO_REFUND(RefType.MISMATCH),
    PAYMENT_REVERTED(RefType.PAYMENT),
    SUSPENSE_REFUND_COMPLETED(RefType.MISMATCH),
    SUSPENSE_REFUND_FAILED(RefType.MISMATCH),
}
