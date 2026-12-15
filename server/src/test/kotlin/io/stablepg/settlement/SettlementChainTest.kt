package io.stablepg.settlement

import io.stablepg.batch.BatchJobLauncher
import io.stablepg.batch.BatchRunResult
import io.stablepg.batch.BatchTrigger
import io.stablepg.chain.withdrawal.WithdrawalSource
import io.stablepg.chain.withdrawal.WithdrawalStatus
import io.stablepg.common.error.ErrorCode
import io.stablepg.common.error.StablePgException
import io.stablepg.ledger.LedgerAccount
import io.stablepg.ledger.LedgerService
import io.stablepg.merchant.MerchantService
import io.stablepg.support.SettlementFixtures
import io.stablepg.support.SettlementFixtures.Companion.freshDates
import io.stablepg.support.SettlementFixtures.Companion.kst
import io.stablepg.support.WithdrawalChainSupport
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.batch.core.BatchStatus
import org.springframework.beans.factory.annotation.Autowired
import java.math.BigInteger

/**
 * 정산 지급(STL-07, STL-04). 정산 Job이 만든 출금을 출금 워커가 로컬 EVM 노드로 보내고, 스캐너 확정까지 거친다.
 */
class SettlementChainTest : WithdrawalChainSupport() {

    @Autowired lateinit var launcher: BatchJobLauncher
    @Autowired lateinit var settlements: SettlementService
    @Autowired lateinit var ledger: LedgerService
    @Autowired lateinit var merchants: MerchantService

    private val fx by lazy { SettlementFixtures(jdbc, ledger, merchants, transactionManager) }

    @Test
    fun `TC-STL-08 정산을 확정하고 출금 확정을 기다리면 PAID, 트랜잭션 해시 기록, 정산 지갑에 지급액 도착, PAYOUT_COMPLETED 분개`() {
        catchUp()
        val wallet = randomAddress()
        val s = confirmedSettlement(wallet, 120 * T)
        assertThat(anvil.tokenBalance(token, wallet)).isZero()

        fundVault(s.payoutAmount.toLong())
        settleAll(newWorker())

        assertThat(settlements.find(s.id)!!.status).isEqualTo(SettlementStatus.PAID)
        val w = withdrawals.find(WithdrawalSource.SETTLEMENT, s.id)!!
        assertThat(w.status).isEqualTo(WithdrawalStatus.CONFIRMED)
        assertThat(w.txHash).matches("0x[0-9a-f]{64}")
        assertThat(anvil.tokenBalance(token, wallet)).isEqualTo(s.payoutAmount)
        assertThat(journals("PAYOUT_COMPLETED", s.id)).containsExactly(0)
        assertThat(paidEvents(s.id)).containsExactly(w.txHash)
        // 가맹점 미정산금은 지급액만큼 줄어 0이 되고, 전송 중 정산 지급도 남지 않는다.
        assertThat(ledger.balance(LedgerAccount.MERCHANT_PAYABLE, s.merchantId)).isZero()
    }

    @Test
    fun `TC-STL-09 지급 출금이 실패하면 PAYOUT_FAILED와 실패 분개, 재시도하면 다음 회차로 다시 보내 PAID`() {
        catchUp()
        val wallet = randomAddress()
        val s = confirmedSettlement(wallet, 80 * T)
        fundVault(s.payoutAmount.toLong())
        assertThat(newWorker(unreachable()).runOnce().signed).isGreaterThanOrEqualTo(1)

        // 서명 뒤 수탁 지갑의 토큰 잔액을 0으로 만들어 보낸 트랜잭션이 블록 안에서 되돌려지게 한다.
        withEmptyVault {
            val worker = newWorker()
            worker.runOnce()
            anvil.mine(CONFIRMATIONS)
            catchUp()
            worker.runOnce()
        }

        assertThat(withdrawals.find(WithdrawalSource.SETTLEMENT, s.id)!!.status).isEqualTo(WithdrawalStatus.FAILED)
        assertThat(settlements.find(s.id)!!.status).isEqualTo(SettlementStatus.PAYOUT_FAILED)
        assertThat(journals("PAYOUT_FAILED", s.id)).containsExactly(0)
        assertThat(outboxCount("settlement.payout_failed", s.id)).isEqualTo(1)
        // 실패 분개로 지급액이 가맹점 미정산금에 돌아왔다.
        assertThat(ledger.balance(LedgerAccount.MERCHANT_PAYABLE, s.merchantId)).isEqualTo(s.payoutAmount)
        assertThat(anvil.tokenBalance(token, wallet)).isZero()

        val retried = settlements.retryPayout(s.id)
        assertThat(retried.status).isEqualTo(SettlementStatus.PAYOUT_REQUESTED)
        assertThat(journals("SETTLEMENT_CONFIRMED", s.id)).containsExactly(0, 1)
        val reset = withdrawals.find(WithdrawalSource.SETTLEMENT, s.id)!!
        assertThat(reset.status).isEqualTo(WithdrawalStatus.REQUESTED)
        assertThat(reset.nonce).isNull()
        assertThat(reset.txHash).isNull()
        // 지급 중이 아닌 정산은 다시 보낼 수 없다.
        assertThatThrownBy { settlements.retryPayout(s.id) }
            .isInstanceOfSatisfying(StablePgException::class.java) { assertThat(it.errorCode).isEqualTo(ErrorCode.INVALID_STATUS) }

        settleAll(newWorker())

        assertThat(settlements.find(s.id)!!.status).isEqualTo(SettlementStatus.PAID)
        assertThat(journals("PAYOUT_COMPLETED", s.id)).containsExactly(1)
        assertThat(journals("PAYOUT_FAILED", s.id)).containsExactly(0)
        assertThat(anvil.tokenBalance(token, wallet)).isEqualTo(s.payoutAmount)
        assertThat(ledger.balance(LedgerAccount.MERCHANT_PAYABLE, s.merchantId)).isZero()
        assertThat(withdrawalTransfers(wallet)).isEqualTo(1)
    }

    /** 기준일에 승인 결제 하나를 만들고 정산 Job을 돌려 CONFIRMED 정산을 만든다. */
    private fun confirmedSettlement(wallet: String, amount: Long): SettlementView {
        val (date) = freshDates()
        val m = fx.merchant(feeBps = 100, address = wallet)
        fx.approved(m, amount, kst(date))
        val result = launcher.launch("settlementJob", date.toString(), BatchTrigger.MANUAL) as BatchRunResult.Executed
        assertThat(result.status).isEqualTo(BatchStatus.COMPLETED)
        val s = settlements.findByDate(date, 0, 10_000).single { it.merchantId == m }
        assertThat(s.status).isEqualTo(SettlementStatus.CONFIRMED)
        assertThat(s.payoutAmount).isEqualTo(BigInteger.valueOf(amount - amount / 100))
        return s
    }

    private fun journals(type: String, settlementId: Long): List<Int> = jdbc.queryForList(
        "SELECT attempt FROM ledger_txn WHERE txn_type = ? AND ref_type = 'SETTLEMENT' AND ref_id = ? ORDER BY attempt", Int::class.java, type, settlementId,
    )

    private fun paidEvents(settlementId: Long): List<String> = jdbc.queryForList(
        "SELECT JSON_UNQUOTE(JSON_EXTRACT(payload, '$.txHash')) FROM outbox_event WHERE event_type = 'settlement.paid' AND JSON_EXTRACT(payload, '$.settlementId') = ?",
        String::class.java, settlementId,
    )

    private fun outboxCount(type: String, settlementId: Long): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM outbox_event WHERE event_type = ? AND JSON_EXTRACT(payload, '$.settlementId') = ?", Int::class.java, type, settlementId,
    )!!

    companion object {
        private const val T = 1_000_000L
    }
}
