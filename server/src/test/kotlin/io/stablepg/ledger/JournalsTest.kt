package io.stablepg.ledger

import io.stablepg.ledger.LedgerAccount.CUSTODY_DEPOSIT
import io.stablepg.ledger.LedgerAccount.CUSTODY_VAULT
import io.stablepg.ledger.LedgerAccount.FEE_REVENUE
import io.stablepg.ledger.LedgerAccount.MERCHANT_PAYABLE
import io.stablepg.ledger.LedgerAccount.PAYOUT_PAYABLE
import io.stablepg.ledger.LedgerAccount.REFUND_PAYABLE
import io.stablepg.ledger.LedgerAccount.SUSPENSE
import io.stablepg.ledger.Side.CR
import io.stablepg.ledger.Side.DR
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigInteger

class JournalsTest {

    private val merchant = 7L
    private val a = big(1_000_000)
    private val f = FeeCalculator.fee(a, 250) // 25,000
    private val r = big(400_000)
    private val fr = FeeCalculator.refundFee(a, f, r, BigInteger.ZERO, BigInteger.ZERO) // 10,000
    private val p = big(565_000)
    private val x = big(300_000)
    private val fx = FeeCalculator.fee(x, 250) // 7,500

    /** 분개 14종 각각에 대해, 팩토리로 만든 묶음과 설계 5.2 표에서 옮겨 적은 기대 행. */
    private val cases: Map<JournalType, Pair<Journal, List<JournalLine>>> = mapOf(
        JournalType.PAYMENT_APPROVED to (
            Journals.paymentApproved(1, merchant, a, f) to listOf(
                line(CUSTODY_DEPOSIT, DR, a),
                line(MERCHANT_PAYABLE, CR, a - f, merchant),
                line(FEE_REVENUE, CR, f),
            )
            ),
        JournalType.SWEEP_CONFIRMED to (
            Journals.sweepConfirmed(2, a) to listOf(
                line(CUSTODY_VAULT, DR, a),
                line(CUSTODY_DEPOSIT, CR, a),
            )
            ),
        JournalType.REFUND_ACCEPTED to (
            Journals.refundAccepted(3, merchant, r, fr) to listOf(
                line(MERCHANT_PAYABLE, DR, r - fr, merchant),
                line(FEE_REVENUE, DR, fr),
                line(REFUND_PAYABLE, CR, r),
            )
            ),
        JournalType.REFUND_COMPLETED to (
            Journals.refundCompleted(3, r) to listOf(
                line(REFUND_PAYABLE, DR, r),
                line(CUSTODY_VAULT, CR, r),
            )
            ),
        JournalType.REFUND_FAILED to (
            Journals.refundFailed(4, merchant, r, fr) to listOf(
                line(REFUND_PAYABLE, DR, r),
                line(MERCHANT_PAYABLE, CR, r - fr, merchant),
                line(FEE_REVENUE, CR, fr),
            )
            ),
        JournalType.SETTLEMENT_CONFIRMED to (
            Journals.settlementConfirmed(5, merchant, p) to listOf(
                line(MERCHANT_PAYABLE, DR, p, merchant),
                line(PAYOUT_PAYABLE, CR, p),
            )
            ),
        JournalType.PAYOUT_COMPLETED to (
            Journals.payoutCompleted(5, p) to listOf(
                line(PAYOUT_PAYABLE, DR, p),
                line(CUSTODY_VAULT, CR, p),
            )
            ),
        JournalType.PAYOUT_FAILED to (
            Journals.payoutFailed(6, merchant, p) to listOf(
                line(PAYOUT_PAYABLE, DR, p),
                line(MERCHANT_PAYABLE, CR, p, merchant),
            )
            ),
        JournalType.SUSPENSE_RECEIVED to (
            Journals.suspenseReceived(8, x) to listOf(
                line(CUSTODY_DEPOSIT, DR, x),
                line(SUSPENSE, CR, x),
            )
            ),
        JournalType.SUSPENSE_TO_MERCHANT to (
            Journals.suspenseToMerchant(8, merchant, x, fx) to listOf(
                line(SUSPENSE, DR, x),
                line(MERCHANT_PAYABLE, CR, x - fx, merchant),
                line(FEE_REVENUE, CR, fx),
            )
            ),
        JournalType.SUSPENSE_TO_REFUND to (
            Journals.suspenseToRefund(9, x) to listOf(
                line(SUSPENSE, DR, x),
                line(REFUND_PAYABLE, CR, x),
            )
            ),
        JournalType.PAYMENT_REVERTED to (
            Journals.paymentReverted(1, merchant, a, f) to listOf(
                line(MERCHANT_PAYABLE, DR, a - f, merchant),
                line(FEE_REVENUE, DR, f),
                line(CUSTODY_DEPOSIT, CR, a),
            )
            ),
        JournalType.SUSPENSE_REFUND_COMPLETED to (
            Journals.suspenseRefundCompleted(9, x) to listOf(
                line(REFUND_PAYABLE, DR, x),
                line(CUSTODY_VAULT, CR, x),
            )
            ),
        JournalType.SUSPENSE_REFUND_FAILED to (
            Journals.suspenseRefundFailed(9, x) to listOf(
                line(REFUND_PAYABLE, DR, x),
                line(SUSPENSE, CR, x),
            )
            ),
    )

    @Test
    fun `TC-LED-01 분개 14종을 각각 만들면 모든 묶음의 차변 합과 대변 합이 같다`() {
        assertThat(cases.keys).containsExactlyInAnyOrder(*JournalType.entries.toTypedArray())
        cases.values.forEach { (journal, _) ->
            assertThat(journal.debitTotal).describedAs(journal.type.name).isEqualTo(journal.creditTotal)
            assertThat(journal.debitTotal.signum()).isPositive()
        }
    }

    @Test
    fun `TC-LED-02 차변 합과 대변 합이 다른 묶음은 만들 수 없다`() {
        assertThatThrownBy {
            Journal(
                JournalType.SWEEP_CONFIRMED,
                1,
                listOf(line(CUSTODY_VAULT, DR, big(100)), line(CUSTODY_DEPOSIT, CR, big(99))),
            )
        }.isInstanceOf(UnbalancedJournalException::class.java)
            .hasMessageContaining("100").hasMessageContaining("99")

        assertThatThrownBy {
            Journal(
                JournalType.PAYMENT_APPROVED,
                1,
                listOf(
                    line(CUSTODY_DEPOSIT, DR, big(100)),
                    line(MERCHANT_PAYABLE, CR, big(99), merchant),
                    line(FEE_REVENUE, CR, big(2)),
                ),
            )
        }.isInstanceOf(UnbalancedJournalException::class.java)
    }

    @Test
    fun `TC-LED-06 분개 14종의 계정, 차대, 금액이 설계 5_2 표와 일치한다`() {
        cases.forEach { (type, case) ->
            val (journal, expected) = case
            assertThat(journal.type).isEqualTo(type)
            assertThat(journal.lines).describedAs(type.name).containsExactlyInAnyOrderElementsOf(expected)
        }
    }

    @Test
    fun `TC-LED-06 분개 이름마다 원인 종류가 정해져 있다`() {
        val expected = mapOf(
            JournalType.PAYMENT_APPROVED to RefType.PAYMENT,
            JournalType.PAYMENT_REVERTED to RefType.PAYMENT,
            JournalType.SWEEP_CONFIRMED to RefType.SWEEP,
            JournalType.REFUND_ACCEPTED to RefType.REFUND,
            JournalType.REFUND_COMPLETED to RefType.REFUND,
            JournalType.REFUND_FAILED to RefType.REFUND,
            JournalType.SETTLEMENT_CONFIRMED to RefType.SETTLEMENT,
            JournalType.PAYOUT_COMPLETED to RefType.SETTLEMENT,
            JournalType.PAYOUT_FAILED to RefType.SETTLEMENT,
            JournalType.SUSPENSE_RECEIVED to RefType.MISMATCH,
            JournalType.SUSPENSE_TO_MERCHANT to RefType.MISMATCH,
            JournalType.SUSPENSE_TO_REFUND to RefType.MISMATCH,
            JournalType.SUSPENSE_REFUND_COMPLETED to RefType.MISMATCH,
            JournalType.SUSPENSE_REFUND_FAILED to RefType.MISMATCH,
        )
        assertThat(JournalType.entries.associateWith { it.refType }).isEqualTo(expected)
    }

    @Test
    fun `TC-LED-06 금액이 0인 수수료 행은 만들지 않는다`() {
        val journal = Journals.paymentApproved(1, merchant, big(99), BigInteger.ZERO)

        assertThat(journal.lines).containsExactlyInAnyOrder(
            line(CUSTODY_DEPOSIT, DR, big(99)),
            line(MERCHANT_PAYABLE, CR, big(99), merchant),
        )
    }

    @Test
    fun `TC-LED-06 가맹점 ID는 MERCHANT_PAYABLE 행에만 둔다`() {
        assertThatThrownBy { JournalLine(MERCHANT_PAYABLE, CR, big(1)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { JournalLine(FEE_REVENUE, CR, big(1), merchant) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `TC-LED-06 음수 금액과 승인액보다 큰 수수료는 거부한다`() {
        assertThatThrownBy { JournalLine(CUSTODY_VAULT, DR, big(-1)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { Journals.sweepConfirmed(1, big(-5)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { Journals.paymentApproved(1, merchant, big(100), big(101)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { Journals.refundAccepted(1, merchant, big(100), big(-1)) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    private fun line(account: LedgerAccount, side: Side, amount: BigInteger, merchantId: Long? = null) =
        JournalLine(account, side, amount, merchantId)

    private fun big(value: Long) = BigInteger.valueOf(value)
}
