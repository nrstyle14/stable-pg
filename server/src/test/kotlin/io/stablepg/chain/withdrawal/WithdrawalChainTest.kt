package io.stablepg.chain.withdrawal

import io.micrometer.core.instrument.MeterRegistry
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import io.stablepg.ledger.Journals
import io.stablepg.ledger.LedgerService
import io.stablepg.merchant.MerchantService
import io.stablepg.merchant.NewMerchant
import io.stablepg.support.WithdrawalChainSupport
import io.stablepg.payment.DepositAddressDirectory
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.math.BigInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 출금 워커(설계 8.5). 로컬 EVM 노드에서 서명 → 저장 → 전송 → 스캐너 확정까지 실제로 거친다.
 * 원천은 정산 지급이다. 출금마다 CONFIRMED 정산 행과 SETTLEMENT_CONFIRMED 분개를 만들어 실제 정산 처리기가 완료·실패를 받게 한다.
 * 재기동은 워커를 새로 만들어 흉내 낸다.
 */
@ExtendWith(OutputCaptureExtension::class)
class WithdrawalChainTest : WithdrawalChainSupport() {

    @Autowired lateinit var ledger: LedgerService
    @Autowired lateinit var merchants: MerchantService
    @Autowired internal lateinit var stuckMetric: WithdrawalStuckMetric
    @Autowired lateinit var meters: MeterRegistry
    @Autowired lateinit var paymentDirectory: DepositAddressDirectory

    private var merchantId = 0L

    @BeforeEach
    fun setUp() {
        merchantId = merchants.register(NewMerchant("출금 가맹점", 100, "0x" + "e5".repeat(20))).merchant.id
        catchUp()
    }

    @Test
    fun `TC-CHN-13 출금 전송 직후 상태 갱신 전에 종료하고 재기동하면 저장된 서명 트랜잭션을 그대로 다시 보내 온체인 출금 1건, 분개 1묶음`(output: CapturedOutput) {
        fundVault(5_000_000)
        val startNonce = anvil.nonce(vault)
        val w = request(5_000_000)

        // 서명·저장·전송까지 하고, SENT로 바꾸기 전에 프로세스가 죽은 상태로 되돌린다.
        assertThat(newWorker().runOnce().sent).isEqualTo(1)
        jdbc.update("UPDATE withdrawal SET status = 'SIGNED' WHERE id = ?", w.id)
        val rawBefore = withdrawalStore.rawTransaction(w.id)
        val signed = withdrawalStore.find(w.id)!!
        assertThat(signed.nonce).isEqualTo(startNonce)

        // 재기동
        val restarted = newWorker()
        assertThat(restarted.runOnce().sent).isEqualTo(1)
        assertThat(withdrawalStore.rawTransaction(w.id)).isEqualTo(rawBefore)
        assertThat(withdrawalStore.find(w.id)!!.status).isEqualTo(WithdrawalStatus.SENT)
        // 재전송을 로그로 남긴다.
        assertThat(output.out).contains("서명한 출금 트랜잭션을 다시 보냅니다: withdrawalId=${w.id} nonce=$startNonce txHash=${signed.txHash}")

        anvil.mine(CONFIRMATIONS)
        catchUp()
        assertThat(restarted.runOnce().confirmed).isEqualTo(1)

        assertThat(withdrawalStore.find(w.id)!!.status).isEqualTo(WithdrawalStatus.CONFIRMED)
        assertThat(withdrawalTransfers(w.toAddress)).isEqualTo(1)
        assertThat(anvil.tokenBalance(token, w.toAddress)).isEqualTo(BigInteger.valueOf(5_000_000))
        assertThat(anvil.nonce(vault)).isEqualTo(startNonce + 1)
        assertThat(journalCount("PAYOUT_COMPLETED", w.sourceId)).isEqualTo(1)
        assertThat(settlementStatus(w.sourceId)).isEqualTo("PAID")

        // 재기동 뒤 새 출금은 다음 nonce를 받는다.
        fundVault(1_000)
        val next = request(1_000)
        restarted.runOnce()
        assertThat(withdrawalStore.find(next.id)!!.nonce).isEqualTo(startNonce + 1)
        settleAll(restarted)
    }

    @Test
    fun `TC-CHN-13 서명을 저장한 뒤 보내기 전에 종료하면 재기동 후 같은 서명 트랜잭션을 보내고 새 출금은 그 다음 nonce를 받는다`() {
        fundVault(4_000_000)
        val startNonce = anvil.nonce(vault)
        val w = request(4_000_000)

        // 전송이 닿지 않는 워커. SIGNED까지만 남는다.
        assertThat(newWorker(unreachable()).runOnce().signed).isEqualTo(1)
        assertThat(withdrawalStore.find(w.id)!!.status).isEqualTo(WithdrawalStatus.SIGNED)
        assertThat(anvil.nonce(vault)).isEqualTo(startNonce)
        val rawBefore = withdrawalStore.rawTransaction(w.id)

        // 재기동. 체인은 이 nonce를 모르지만, 서명해 둔 출금이 있으므로 새 출금에 같은 nonce를 주지 않는다.
        fundVault(2_000)
        val next = request(2_000)
        val restarted = newWorker()
        val result = restarted.runOnce()
        assertThat(result.sent).isEqualTo(2)
        assertThat(withdrawalStore.rawTransaction(w.id)).isEqualTo(rawBefore)
        assertThat(withdrawalStore.find(w.id)!!.nonce).isEqualTo(startNonce)
        assertThat(withdrawalStore.find(next.id)!!.nonce).isEqualTo(startNonce + 1)

        settleAll(restarted)
        assertThat(withdrawalStore.find(w.id)!!.status).isEqualTo(WithdrawalStatus.CONFIRMED)
        assertThat(withdrawalTransfers(w.toAddress)).isEqualTo(1)
        assertThat(journalCount("PAYOUT_COMPLETED", w.sourceId)).isEqualTo(1)
    }

    @Test
    fun `TC-CHN-14 출금 10건을 동시에 요청하면 nonce가 연속이고 중복 없이 10건 모두 확정된다`() {
        fundVault(10 * 1_000_000L)
        val startNonce = anvil.nonce(vault)

        val ready = CountDownLatch(10)
        val go = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(10)
        val futures = (1..10).map {
            pool.submit<WithdrawalView> {
                ready.countDown()
                go.await()
                request(1_000_000)
            }
        }
        ready.await()
        go.countDown()
        val requested = futures.map { it.get(30, TimeUnit.SECONDS) }
        pool.shutdown()
        assertThat(requested.map { it.id }.toSet()).hasSize(10)

        // 워커 스레드 둘이 같은 지갑의 nonce 행을 두고 경합한다.
        val worker = newWorker()
        val workers = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        val runs = (1..2).map { workers.submit<WithdrawalRunResult> { start.await(); worker.runOnce() } }
        start.countDown()
        assertThat(runs.sumOf { it.get(60, TimeUnit.SECONDS).signed }).isEqualTo(10)
        workers.shutdown()

        val signed = requested.map { withdrawalStore.find(it.id)!! }
        assertThat(signed.map { it.nonce }.sortedBy { it }).containsExactlyElementsOf((startNonce until startNonce + 10).toList())

        settleAll(worker)
        assertThat(requested.map { withdrawalStore.find(it.id)!!.status }).containsOnly(WithdrawalStatus.CONFIRMED)
        assertThat(anvil.nonce(vault)).isEqualTo(startNonce + 10)
        requested.forEach { assertThat(withdrawalTransfers(it.toAddress)).isEqualTo(1) }
    }

    @Test
    fun `TC-CHN-15 출금 트랜잭션이 실패 영수증으로 확정되면 FAILED, 원천의 실패 분개 기록`() {
        fundVault(3_000_000)
        val w = request(3_000_000)
        assertThat(newWorker(unreachable()).runOnce().signed).isEqualTo(1)

        // 서명 뒤 수탁 지갑의 토큰 잔액을 0으로 만들어, 보낸 트랜잭션이 블록 안에서 되돌려지게 한다.
        withEmptyVault {
            val worker = newWorker()
            assertThat(worker.runOnce().sent).isEqualTo(1)
            assertThat(rpc.receipt(withdrawalStore.find(w.id)!!.txHash!!)!!.succeeded).isFalse()

            // 실패 영수증이 컨펌 수만큼 쌓이기 전에는 바꾸지 않는다.
            assertThat(worker.runOnce().failed).isZero()
            assertThat(withdrawalStore.find(w.id)!!.status).isEqualTo(WithdrawalStatus.SENT)

            anvil.mine(CONFIRMATIONS)
            catchUp()
            assertThat(worker.runOnce().failed).isEqualTo(1)
        }

        assertThat(withdrawalStore.find(w.id)!!.status).isEqualTo(WithdrawalStatus.FAILED)
        assertThat(settlementStatus(w.sourceId)).isEqualTo("PAYOUT_FAILED")
        assertThat(journalCount("PAYOUT_FAILED", w.sourceId)).isEqualTo(1)
        assertThat(journalCount("PAYOUT_COMPLETED", w.sourceId)).isZero()
        assertThat(withdrawalTransfers(w.toAddress)).isZero()
    }

    @Test
    fun `원천 처리가 실패한 출금은 상태를 그대로 두고 같은 실행의 다른 출금은 확정되며, 원천이 회복되면 다음 실행에서 확정된다`() {
        fundVault(2_000_000)
        val stuck = request(1_000_000)
        val other = request(1_000_000)
        val worker = newWorker()
        assertThat(worker.runOnce().sent).isEqualTo(2)

        // 정산을 지급 중이 아닌 상태로 돌려 놓아 정산 처리기가 예외를 던지게 한다.
        jdbc.update("UPDATE settlement SET status = 'CALCULATED' WHERE id = ?", stuck.sourceId)
        try {
            anvil.mine(CONFIRMATIONS)
            catchUp()
            assertThat(worker.runOnce().confirmed).isEqualTo(1)
            assertThat(withdrawalStore.find(stuck.id)!!.status).isEqualTo(WithdrawalStatus.SENT)
            assertThat(withdrawalStore.find(other.id)!!.status).isEqualTo(WithdrawalStatus.CONFIRMED)
            assertThat(journalCount("PAYOUT_COMPLETED", stuck.sourceId)).isZero()
        } finally {
            jdbc.update("UPDATE settlement SET status = 'CONFIRMED' WHERE id = ?", stuck.sourceId)
        }

        assertThat(worker.runOnce().confirmed).isEqualTo(1)
        assertThat(withdrawalStore.find(stuck.id)!!.status).isEqualTo(WithdrawalStatus.CONFIRMED)
        assertThat(journalCount("PAYOUT_COMPLETED", stuck.sourceId)).isEqualTo(1)
        assertThat(journalCount("PAYOUT_COMPLETED", other.sourceId)).isEqualTo(1)
    }

    @Test
    fun `수탁 지갑 잔액이 모자라면 실패시키지 않고 대기했다가 잔액이 생기면 보낸다`() {
        val worker = newWorker()
        settleAll(worker)
        val balance = anvil.tokenBalance(token, vault)
        val w = request(balance.toLong() + 7_000_000)

        val waiting = worker.runOnce()
        assertThat(waiting.waiting).isEqualTo(1)
        assertThat(waiting.signed).isZero()
        assertThat(withdrawalStore.find(w.id)!!.status).isEqualTo(WithdrawalStatus.REQUESTED)

        fundVault(7_000_000)
        assertThat(worker.runOnce().sent).isEqualTo(1)
        settleAll(worker)
        assertThat(withdrawalStore.find(w.id)!!.status).isEqualTo(WithdrawalStatus.CONFIRMED)
    }

    @Test
    fun `TC-NFR-14 전송이 계속 실패하는 SIGNED 출금도 멈춘 출금 지표에 잡힌다`() {
        fundVault(1_000_000)
        val w = request(1_000_000)
        assertThat(newWorker(unreachable()).runOnce().signed).isEqualTo(1)
        // 서명한 지 11분(기준 10분)이 지났고, 그 뒤로도 전송이 실패한다.
        jdbc.update("UPDATE withdrawal SET updated_at = updated_at - INTERVAL 11 MINUTE WHERE id = ?", w.id)
        val attemptBefore = attempt(w.id)
        assertThat(newWorker(unreachable()).runOnce().sent).isZero()
        assertThat(attempt(w.id)).isEqualTo(attemptBefore + 1)

        stuckMetric.refresh()
        assertThat(meters.get(WithdrawalStuckMetric.METRIC).tag("status", "SIGNED").gauge().value()).isEqualTo(1.0)

        settleAll(newWorker())
        stuckMetric.refresh()
        assertThat(meters.get(WithdrawalStuckMetric.METRIC).tag("status", "SIGNED").gauge().value()).isZero()
    }

    private fun attempt(id: Long): Int = jdbc.queryForObject("SELECT attempt FROM withdrawal WHERE id = ?", Int::class.java, id)!!

    @Test
    fun `같은 원천의 출금을 다시 요청하면 새로 만들지 않고 기존 출금을 돌려주고, 처리기가 없는 원천은 받지 않는다`() {
        val sourceId = nextSourceId()
        val to = randomAddress()
        val first = tx { withdrawals.request(WithdrawalSource.SETTLEMENT, sourceId, to, BigInteger.TEN) }
        val again = tx { withdrawals.request(WithdrawalSource.SETTLEMENT, sourceId, to, BigInteger.TEN) }
        assertThat(again.id).isEqualTo(first.id)
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM withdrawal WHERE source_type = 'SETTLEMENT' AND source_id = ?", Int::class.java, sourceId)).isEqualTo(1)

        // 처리기가 하나도 없는 출금 서비스는 어느 원천도 받지 않는다.
        val withoutHandlers = DefaultWithdrawalService(withdrawalStore, emptyList(), paymentDirectory, properties)
        assertThatThrownBy { withoutHandlers.request(WithdrawalSource.REFUND, nextSourceId(), to, BigInteger.TEN) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("처리기가 없는")

        // 이 테스트의 출금은 보내지 않고 정리한다.
        jdbc.update("DELETE FROM withdrawal WHERE id = ?", first.id)
    }

    // ---- 도우미 ----

    /** 확정된 정산 1건과 그 지급 출금을 만든다. 정산 기준일은 가맹점마다 겹치지 않게 하루씩 늘린다. */
    private fun request(amount: Long): WithdrawalView = tx {
        val payout = BigInteger.valueOf(amount)
        jdbc.update(
            """
            INSERT INTO settlement (merchant_id, settle_date, approved_amount, refunded_amount, fee_amount, carry_in_amount, payout_amount, status, created_at, updated_at)
            VALUES (?, ?, ?, 0, 0, 0, ?, 'CONFIRMED', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
            """.trimIndent(),
            merchantId, java.time.LocalDate.of(2000, 1, 1).plusDays(dates.incrementAndGet()), amount, amount,
        )
        val settlementId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long::class.java)!!
        ledger.record(Journals.settlementConfirmed(settlementId, merchantId, payout))
        withdrawals.request(WithdrawalSource.SETTLEMENT, settlementId, randomAddress(), payout)
    }

    private fun settlementStatus(settlementId: Long): String =
        jdbc.queryForObject("SELECT status FROM settlement WHERE id = ?", String::class.java, settlementId)!!

    private fun journalCount(type: String, settlementId: Long): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM ledger_txn WHERE txn_type = ? AND ref_type = 'SETTLEMENT' AND ref_id = ?", Int::class.java, type, settlementId,
    )!!

    companion object {
        /** 테스트용 원천 ID. 실제 정산 ID와 겹치지 않도록 큰 수에서 시작한다. */
        private val sourceIds = AtomicLong(9_000_000_000L + (System.nanoTime() % 1_000_000))

        private fun nextSourceId() = sourceIds.incrementAndGet()

        private val dates = AtomicLong()
    }
}
