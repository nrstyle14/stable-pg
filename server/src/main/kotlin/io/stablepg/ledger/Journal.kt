package io.stablepg.ledger

import java.math.BigInteger
import java.time.Instant

/** 차변 합과 대변 합이 다른 분개 묶음. 저장하지 않는다. */
class UnbalancedJournalException(message: String) : IllegalArgumentException(message)

/** 분개 행 하나. merchantId는 MERCHANT_PAYABLE 행에만 둔다. */
data class JournalLine(
    val account: LedgerAccount,
    val side: Side,
    val amount: BigInteger,
    val merchantId: Long? = null,
) {
    init {
        require(amount.signum() > 0) { "분개 금액은 0보다 커야 합니다: $account $side $amount" }
        require(amount < MAX_AMOUNT) { "분개 금액이 DECIMAL(38,0) 범위를 넘습니다: $amount" }
        if (account.perMerchant) {
            require(merchantId != null && merchantId > 0) { "$account 행에는 가맹점 ID가 있어야 합니다" }
        } else {
            require(merchantId == null) { "$account 행에는 가맹점 ID를 둘 수 없습니다" }
        }
    }

    companion object {
        /** DECIMAL(38,0)이 담을 수 있는 값의 상한(제외). */
        val MAX_AMOUNT: BigInteger = BigInteger.TEN.pow(38)
    }
}

/**
 * 기록할 분개 묶음. 분개 이름, 원인 참조, 회차, 분개 행 목록으로 이뤄진다.
 * 원인의 종류(ref_type)는 분개 이름이 정한다.
 * 회차(attempt)는 정산 지급, 불일치 환불, 결제 승인·되돌림에만 쓴다(설계 5.3). 그 밖의 분개는 회차 0 하나뿐이다.
 * 만드는 시점에 차변 합과 대변 합을 검사하므로, 균형이 맞지 않는 묶음은 존재할 수 없다.
 */
class Journal(
    val type: JournalType,
    val refId: Long,
    lines: List<JournalLine>,
    val attempt: Int = 0,
) {
    val lines: List<JournalLine> = lines.toList()
    val refType: RefType get() = type.refType

    init {
        require(refId > 0) { "원인 참조 ID는 양수여야 합니다: $refId" }
        require(attempt >= 0) { "회차는 0 이상이어야 합니다: $attempt" }
        require(this.lines.size >= 2) { "분개 묶음에는 행이 2개 이상 있어야 합니다: ${this.lines.size}개" }
        val debit = total(this.lines, Side.DR)
        val credit = total(this.lines, Side.CR)
        if (debit != credit) {
            throw UnbalancedJournalException("$type($refId)의 차변 합 $debit 과 대변 합 $credit 이 다릅니다")
        }
    }

    val debitTotal: BigInteger get() = total(lines, Side.DR)
    val creditTotal: BigInteger get() = total(lines, Side.CR)

    override fun toString(): String = "Journal(type=$type, refId=$refId, attempt=$attempt, lines=$lines)"

    private companion object {
        fun total(lines: List<JournalLine>, side: Side): BigInteger =
            lines.filter { it.side == side }.fold(BigInteger.ZERO) { acc, line -> acc + line.amount }
    }
}

/** 저장된 분개 묶음. newlyRecorded가 false이면 같은 원인으로 이미 기록돼 있던 묶음이다. */
data class RecordedJournal(
    val txnId: Long,
    val type: JournalType,
    val refType: RefType,
    val refId: Long,
    val lines: List<JournalLine>,
    val createdAt: Instant,
    val newlyRecorded: Boolean,
    val attempt: Int = 0,
)

/** 전체 계정의 차변 합계와 대변 합계. */
data class TrialBalance(val debitTotal: BigInteger, val creditTotal: BigInteger) {
    val balanced: Boolean get() = debitTotal == creditTotal
}
