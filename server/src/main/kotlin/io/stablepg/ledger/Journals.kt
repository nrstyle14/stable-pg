package io.stablepg.ledger

import io.stablepg.ledger.LedgerAccount.CUSTODY_DEPOSIT
import io.stablepg.ledger.LedgerAccount.CUSTODY_VAULT
import io.stablepg.ledger.LedgerAccount.FEE_REVENUE
import io.stablepg.ledger.LedgerAccount.MERCHANT_PAYABLE
import io.stablepg.ledger.LedgerAccount.PAYOUT_PAYABLE
import io.stablepg.ledger.LedgerAccount.REFUND_PAYABLE
import io.stablepg.ledger.LedgerAccount.SUSPENSE
import java.math.BigInteger

/**
 * 설계 문서 5.2의 분개 12종을 만드는 팩토리.
 *
 * 금액은 호출자가 확정한 값을 받는다. 수수료 F와 환급 수수료 f는 [FeeCalculator]로 계산해
 * payment.fee_amount, refund.fee_refund에 저장한 값을 넘긴다. 실패·역분개가 원래 분개와 같은 금액을 쓰게 하기 위함이다.
 * 금액이 0인 행은 만들지 않는다. 예를 들어 F가 0이면 FEE_REVENUE 행이 없다.
 */
object Journals {

    /** 결제 승인. 차변 CUSTODY_DEPOSIT A, 대변 MERCHANT_PAYABLE A−F, FEE_REVENUE F. attempt는 승인 회차([LedgerQueryService.paymentAttempt])다. */
    fun paymentApproved(paymentId: Long, merchantId: Long, approvedAmount: BigInteger, fee: BigInteger, attempt: Int = 0): Journal {
        requireFeeWithin(fee, approvedAmount)
        return journal(JournalType.PAYMENT_APPROVED, paymentId, attempt) {
            debit(CUSTODY_DEPOSIT, approvedAmount)
            credit(MERCHANT_PAYABLE, approvedAmount - fee, merchantId)
            credit(FEE_REVENUE, fee)
        }
    }

    /** 수집 확정. 차변 CUSTODY_VAULT S, 대변 CUSTODY_DEPOSIT S. S는 확정된 수집 전송액이다(설계 5.2). */
    fun sweepConfirmed(sweepId: Long, sweptAmount: BigInteger): Journal =
        journal(JournalType.SWEEP_CONFIRMED, sweepId) {
            debit(CUSTODY_VAULT, sweptAmount)
            credit(CUSTODY_DEPOSIT, sweptAmount)
        }

    /** 환불 전송 개시. 차변 MERCHANT_PAYABLE R−f, FEE_REVENUE f, 대변 REFUND_PAYABLE R. */
    fun refundAccepted(refundId: Long, merchantId: Long, refundAmount: BigInteger, feeRefund: BigInteger): Journal {
        requireFeeWithin(feeRefund, refundAmount)
        return journal(JournalType.REFUND_ACCEPTED, refundId) {
            debit(MERCHANT_PAYABLE, refundAmount - feeRefund, merchantId)
            debit(FEE_REVENUE, feeRefund)
            credit(REFUND_PAYABLE, refundAmount)
        }
    }

    /** 환불 전송 확정. 차변 REFUND_PAYABLE R, 대변 CUSTODY_VAULT R. */
    fun refundCompleted(refundId: Long, refundAmount: BigInteger): Journal =
        journal(JournalType.REFUND_COMPLETED, refundId) {
            debit(REFUND_PAYABLE, refundAmount)
            credit(CUSTODY_VAULT, refundAmount)
        }

    /** 환불 전송 실패. 차변 REFUND_PAYABLE R, 대변 MERCHANT_PAYABLE R−f, FEE_REVENUE f. */
    fun refundFailed(refundId: Long, merchantId: Long, refundAmount: BigInteger, feeRefund: BigInteger): Journal {
        requireFeeWithin(feeRefund, refundAmount)
        return journal(JournalType.REFUND_FAILED, refundId) {
            debit(REFUND_PAYABLE, refundAmount)
            credit(MERCHANT_PAYABLE, refundAmount - feeRefund, merchantId)
            credit(FEE_REVENUE, feeRefund)
        }
    }

    /**
     * 정산 확정. 차변 MERCHANT_PAYABLE P, 대변 PAYOUT_PAYABLE P.
     * 지급이 실패해 다시 보낼 때는 회차를 하나 올려 다시 기록한다. 정산 지급 분개 셋은 같은 회차끼리 짝을 이룬다.
     */
    fun settlementConfirmed(settlementId: Long, merchantId: Long, payoutAmount: BigInteger, attempt: Int = 0): Journal =
        journal(JournalType.SETTLEMENT_CONFIRMED, settlementId, attempt) {
            debit(MERCHANT_PAYABLE, payoutAmount, merchantId)
            credit(PAYOUT_PAYABLE, payoutAmount)
        }

    /** 정산 지급 확정. 차변 PAYOUT_PAYABLE P, 대변 CUSTODY_VAULT P. */
    fun payoutCompleted(settlementId: Long, payoutAmount: BigInteger, attempt: Int = 0): Journal =
        journal(JournalType.PAYOUT_COMPLETED, settlementId, attempt) {
            debit(PAYOUT_PAYABLE, payoutAmount)
            credit(CUSTODY_VAULT, payoutAmount)
        }

    /** 정산 지급 실패. 차변 PAYOUT_PAYABLE P, 대변 MERCHANT_PAYABLE P. */
    fun payoutFailed(settlementId: Long, merchantId: Long, payoutAmount: BigInteger, attempt: Int = 0): Journal =
        journal(JournalType.PAYOUT_FAILED, settlementId, attempt) {
            debit(PAYOUT_PAYABLE, payoutAmount)
            credit(MERCHANT_PAYABLE, payoutAmount, merchantId)
        }

    /** 과다·중복·지연·미감지 입금 등록. 차변 CUSTODY_DEPOSIT X, 대변 SUSPENSE X. */
    fun suspenseReceived(mismatchId: Long, amount: BigInteger): Journal =
        journal(JournalType.SUSPENSE_RECEIVED, mismatchId) {
            debit(CUSTODY_DEPOSIT, amount)
            credit(SUSPENSE, amount)
        }

    /** 운영자가 가맹점 귀속 또는 수동 승인. 차변 SUSPENSE X, 대변 MERCHANT_PAYABLE X−F, FEE_REVENUE F. */
    fun suspenseToMerchant(mismatchId: Long, merchantId: Long, amount: BigInteger, fee: BigInteger): Journal {
        requireFeeWithin(fee, amount)
        return journal(JournalType.SUSPENSE_TO_MERCHANT, mismatchId) {
            debit(SUSPENSE, amount)
            credit(MERCHANT_PAYABLE, amount - fee, merchantId)
            credit(FEE_REVENUE, fee)
        }
    }

    /** 운영자가 환불 처리. 차변 SUSPENSE X, 대변 REFUND_PAYABLE X. attempt는 불일치 환불 전송 회차다. */
    fun suspenseToRefund(mismatchId: Long, amount: BigInteger, attempt: Int = 0): Journal =
        journal(JournalType.SUSPENSE_TO_REFUND, mismatchId, attempt) {
            debit(SUSPENSE, amount)
            credit(REFUND_PAYABLE, amount)
        }

    /** 불일치 환불 전송 확정. 차변 REFUND_PAYABLE X, 대변 CUSTODY_VAULT X. */
    fun suspenseRefundCompleted(mismatchId: Long, amount: BigInteger, attempt: Int = 0): Journal =
        journal(JournalType.SUSPENSE_REFUND_COMPLETED, mismatchId, attempt) {
            debit(REFUND_PAYABLE, amount)
            credit(CUSTODY_VAULT, amount)
        }

    /** 불일치 환불 전송 실패. 차변 REFUND_PAYABLE X, 대변 SUSPENSE X. 미확인 입금으로 되돌린다. */
    fun suspenseRefundFailed(mismatchId: Long, amount: BigInteger, attempt: Int = 0): Journal =
        journal(JournalType.SUSPENSE_REFUND_FAILED, mismatchId, attempt) {
            debit(REFUND_PAYABLE, amount)
            credit(SUSPENSE, amount)
        }

    /** 리오그로 입금 소실. 차변 MERCHANT_PAYABLE A−F, FEE_REVENUE F, 대변 CUSTODY_DEPOSIT A. attempt는 되돌리는 승인의 회차다. */
    fun paymentReverted(paymentId: Long, merchantId: Long, approvedAmount: BigInteger, fee: BigInteger, attempt: Int = 0): Journal {
        requireFeeWithin(fee, approvedAmount)
        return journal(JournalType.PAYMENT_REVERTED, paymentId, attempt) {
            debit(MERCHANT_PAYABLE, approvedAmount - fee, merchantId)
            debit(FEE_REVENUE, fee)
            credit(CUSTODY_DEPOSIT, approvedAmount)
        }
    }

    private fun requireFeeWithin(fee: BigInteger, amount: BigInteger) {
        require(fee.signum() >= 0) { "수수료는 음수일 수 없습니다: $fee" }
        require(fee <= amount) { "수수료 $fee 가 금액 $amount 보다 큽니다" }
    }

    private fun journal(type: JournalType, refId: Long, attempt: Int = 0, build: LineBuilder.() -> Unit): Journal =
        Journal(type, refId, LineBuilder().apply(build).lines, attempt)

    private class LineBuilder {
        val lines = mutableListOf<JournalLine>()

        fun debit(account: LedgerAccount, amount: BigInteger, merchantId: Long? = null) =
            add(account, Side.DR, amount, merchantId)

        fun credit(account: LedgerAccount, amount: BigInteger, merchantId: Long? = null) =
            add(account, Side.CR, amount, merchantId)

        private fun add(account: LedgerAccount, side: Side, amount: BigInteger, merchantId: Long?) {
            require(amount.signum() >= 0) { "분개 금액은 음수일 수 없습니다: $account $side $amount" }
            if (amount.signum() == 0) return
            lines += JournalLine(account, side, amount, merchantId)
        }
    }
}
