package io.stablepg.chain.withdrawal

import io.stablepg.chain.scanner.BlockScanner
import io.stablepg.chain.scanner.ChainRpcClient
import io.stablepg.chain.scanner.ChainRpcException
import io.stablepg.chain.scanner.ChainTransferService
import io.stablepg.chain.scanner.ScanOutcome
import io.stablepg.common.config.StablePgProperties
import io.stablepg.merchant.MerchantService
import io.stablepg.merchant.NewMerchant
import io.stablepg.support.AnvilNode
import io.stablepg.support.ChainTestSupport
import io.stablepg.support.TestWithdrawalSourceHandler
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.web3j.crypto.Hash
import org.web3j.crypto.Keys
import org.web3j.utils.Numeric
import java.math.BigInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 출금 워커(설계 8.5). 로컬 EVM 노드에서 서명 → 저장 → 전송 → 스캐너 확정까지 실제로 거친다.
 * 원천은 테스트용 정산 처리기([TestWithdrawalSourceHandler])다. 재기동은 워커를 새로 만들어 흉내 낸다.
 */
class WithdrawalChainTest : ChainTestSupport() {

    @Autowired lateinit var scanner: BlockScanner
    @Autowired lateinit var withdrawals: WithdrawalService
    @Autowired internal lateinit var store: WithdrawalStore
    @Autowired internal lateinit var nonces: VaultNonceStore
    @Autowired internal lateinit var wallet: VaultWallet
    @Autowired internal lateinit var handlers: WithdrawalSourceHandlers
    @Autowired lateinit var transfers: ChainTransferService
    @Autowired lateinit var rpc: ChainRpcClient
    @Autowired lateinit var properties: StablePgProperties
    @Autowired lateinit var transactionManager: PlatformTransactionManager
    @Autowired lateinit var handler: TestWithdrawalSourceHandler
    @Autowired lateinit var merchants: MerchantService
    @Autowired lateinit var jdbc: JdbcTemplate

    private var merchantId = 0L

    @BeforeEach
    fun setUp() {
        merchantId = merchants.register(NewMerchant("출금 가맹점", 100, "0x" + "e5".repeat(20))).merchant.id
        catchUp()
    }

    @Test
    fun `TC-CHN-13 출금 전송 직후 상태 갱신 전에 종료하고 재기동하면 저장된 서명 트랜잭션을 그대로 다시 보내 온체인 출금 1건, 분개 1묶음`() {
        fundVault(5_000_000)
        val startNonce = anvil.nonce(vault)
        val w = request(5_000_000)

        // 서명·저장·전송까지 하고, SENT로 바꾸기 전에 프로세스가 죽은 상태로 되돌린다.
        assertThat(newWorker().runOnce().sent).isEqualTo(1)
        jdbc.update("UPDATE withdrawal SET status = 'SIGNED' WHERE id = ?", w.id)
        val rawBefore = store.rawTransaction(w.id)
        val signed = store.find(w.id)!!
        assertThat(signed.nonce).isEqualTo(startNonce)

        // 재기동
        val restarted = newWorker()
        assertThat(restarted.runOnce().sent).isEqualTo(1)
        assertThat(store.rawTransaction(w.id)).isEqualTo(rawBefore)
        assertThat(store.find(w.id)!!.status).isEqualTo(WithdrawalStatus.SENT)

        anvil.mine(CONFIRMATIONS)
        catchUp()
        assertThat(restarted.runOnce().confirmed).isEqualTo(1)

        assertThat(store.find(w.id)!!.status).isEqualTo(WithdrawalStatus.CONFIRMED)
        assertThat(withdrawalTransfers(w.toAddress)).isEqualTo(1)
        assertThat(anvil.tokenBalance(token, w.toAddress)).isEqualTo(BigInteger.valueOf(5_000_000))
        assertThat(anvil.nonce(vault)).isEqualTo(startNonce + 1)
        assertThat(journalCount("PAYOUT_COMPLETED", w.sourceId)).isEqualTo(1)
        assertThat(handler.notifications.filter { it.first == w.sourceId }).containsExactly(Triple(w.sourceId, "COMPLETED", true))

        // 재기동 뒤 새 출금은 다음 nonce를 받는다.
        fundVault(1_000)
        val next = request(1_000)
        restarted.runOnce()
        assertThat(store.find(next.id)!!.nonce).isEqualTo(startNonce + 1)
        settleAll(restarted)
    }

    @Test
    fun `TC-CHN-13 서명을 저장한 뒤 보내기 전에 종료하면 재기동 후 같은 서명 트랜잭션을 보내고 새 출금은 그 다음 nonce를 받는다`() {
        fundVault(4_000_000)
        val startNonce = anvil.nonce(vault)
        val w = request(4_000_000)

        // 전송이 닿지 않는 워커. SIGNED까지만 남는다.
        assertThat(newWorker(unreachable()).runOnce().signed).isEqualTo(1)
        assertThat(store.find(w.id)!!.status).isEqualTo(WithdrawalStatus.SIGNED)
        assertThat(anvil.nonce(vault)).isEqualTo(startNonce)
        val rawBefore = store.rawTransaction(w.id)

        // 재기동. 체인은 이 nonce를 모르지만, 서명해 둔 출금이 있으므로 새 출금에 같은 nonce를 주지 않는다.
        fundVault(2_000)
        val next = request(2_000)
        val restarted = newWorker()
        val result = restarted.runOnce()
        assertThat(result.sent).isEqualTo(2)
        assertThat(store.rawTransaction(w.id)).isEqualTo(rawBefore)
        assertThat(store.find(w.id)!!.nonce).isEqualTo(startNonce)
        assertThat(store.find(next.id)!!.nonce).isEqualTo(startNonce + 1)

        settleAll(restarted)
        assertThat(store.find(w.id)!!.status).isEqualTo(WithdrawalStatus.CONFIRMED)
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

        val signed = requested.map { store.find(it.id)!! }
        assertThat(signed.map { it.nonce }.sortedBy { it }).containsExactlyElementsOf((startNonce until startNonce + 10).toList())

        settleAll(worker)
        assertThat(requested.map { store.find(it.id)!!.status }).containsOnly(WithdrawalStatus.CONFIRMED)
        assertThat(anvil.nonce(vault)).isEqualTo(startNonce + 10)
        requested.forEach { assertThat(withdrawalTransfers(it.toAddress)).isEqualTo(1) }
    }

    @Test
    fun `TC-CHN-15 출금 트랜잭션이 실패 영수증으로 확정되면 FAILED, 원천의 실패 분개 기록`() {
        fundVault(3_000_000)
        val w = request(3_000_000)
        handler.register(w.sourceId, merchantId)
        assertThat(newWorker(unreachable()).runOnce().signed).isEqualTo(1)

        // 서명 뒤 수탁 지갑의 토큰 잔액을 0으로 만들어, 보낸 트랜잭션이 블록 안에서 되돌려지게 한다.
        val slot = balanceSlot(vault)
        val saved = anvil.rpc("eth_getStorageAt", token, slot, "latest").asText()
        anvil.rpc("anvil_setStorageAt", token, slot, "0x" + "0".repeat(64))
        try {
            val worker = newWorker()
            assertThat(worker.runOnce().sent).isEqualTo(1)
            assertThat(rpc.receipt(store.find(w.id)!!.txHash!!)!!.succeeded).isFalse()

            // 실패 영수증이 컨펌 수만큼 쌓이기 전에는 바꾸지 않는다.
            assertThat(worker.runOnce().failed).isZero()
            assertThat(store.find(w.id)!!.status).isEqualTo(WithdrawalStatus.SENT)

            anvil.mine(CONFIRMATIONS)
            catchUp()
            assertThat(worker.runOnce().failed).isEqualTo(1)
        } finally {
            anvil.rpc("anvil_setStorageAt", token, slot, saved)
            anvil.mine(1)
        }

        assertThat(store.find(w.id)!!.status).isEqualTo(WithdrawalStatus.FAILED)
        assertThat(handler.notifications.filter { it.first == w.sourceId }).containsExactly(Triple(w.sourceId, "FAILED", true))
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

        handler.failing += stuck.sourceId
        try {
            anvil.mine(CONFIRMATIONS)
            catchUp()
            assertThat(worker.runOnce().confirmed).isEqualTo(1)
            assertThat(store.find(stuck.id)!!.status).isEqualTo(WithdrawalStatus.SENT)
            assertThat(store.find(other.id)!!.status).isEqualTo(WithdrawalStatus.CONFIRMED)
            assertThat(journalCount("PAYOUT_COMPLETED", stuck.sourceId)).isZero()
        } finally {
            handler.failing -= stuck.sourceId
        }

        assertThat(worker.runOnce().confirmed).isEqualTo(1)
        assertThat(store.find(stuck.id)!!.status).isEqualTo(WithdrawalStatus.CONFIRMED)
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
        assertThat(store.find(w.id)!!.status).isEqualTo(WithdrawalStatus.REQUESTED)

        fundVault(7_000_000)
        assertThat(worker.runOnce().sent).isEqualTo(1)
        settleAll(worker)
        assertThat(store.find(w.id)!!.status).isEqualTo(WithdrawalStatus.CONFIRMED)
    }

    @Test
    fun `같은 원천의 출금을 다시 요청하면 새로 만들지 않고 기존 출금을 돌려주고, 처리기가 없는 원천은 받지 않는다`() {
        val sourceId = nextSourceId()
        val to = randomAddress()
        val first = tx { withdrawals.request(WithdrawalSource.SETTLEMENT, sourceId, to, BigInteger.TEN) }
        val again = tx { withdrawals.request(WithdrawalSource.SETTLEMENT, sourceId, to, BigInteger.TEN) }
        assertThat(again.id).isEqualTo(first.id)
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM withdrawal WHERE source_type = 'SETTLEMENT' AND source_id = ?", Int::class.java, sourceId)).isEqualTo(1)

        assertThatThrownBy { tx { withdrawals.request(WithdrawalSource.REFUND, nextSourceId(), to, BigInteger.TEN) } }
            .isInstanceOf(IllegalArgumentException::class.java)

        // 이 테스트의 출금은 보내지 않고 정리한다.
        jdbc.update("DELETE FROM withdrawal WHERE id = ?", first.id)
    }

    // ---- 도우미 ----

    private fun newWorker(client: ChainRpcClient = rpc) =
        WithdrawalWorker(store, nonces, wallet, handlers, transfers, client, properties, transactionManager)

    /** 트랜잭션 전송만 닿지 않는 RPC. 서명을 저장한 뒤 보내기 전에 중단된 상황을 만든다. */
    private fun unreachable(): ChainRpcClient = object : ChainRpcClient by rpc {
        override fun sendRawTransaction(rawTransaction: String) = throw ChainRpcException("전송 직전 중단")
    }

    private fun request(amount: Long): WithdrawalView =
        tx { withdrawals.request(WithdrawalSource.SETTLEMENT, nextSourceId(), randomAddress(), BigInteger.valueOf(amount)) }

    private fun <T> tx(block: () -> T): T = TransactionTemplate(transactionManager).execute { block() }!!

    private fun fundVault(amount: Long) = anvil.mint(token, vault, BigInteger.valueOf(amount))

    /** 남은 출금이 모두 확정·실패될 때까지 블록을 쌓고 스캔한다. */
    private fun settleAll(worker: WithdrawalWorker) {
        repeat(10) {
            worker.runOnce()
            anvil.mine(CONFIRMATIONS)
            catchUp()
            worker.runOnce()
            val open = jdbc.queryForObject("SELECT COUNT(*) FROM withdrawal WHERE status IN ('SIGNED', 'SENT')", Int::class.java)!!
            if (open == 0) return
        }
        throw AssertionError("출금이 확정되지 않았습니다")
    }

    private fun catchUp() {
        repeat(200) { if (scanner.scanOnce() is ScanOutcome.UpToDate) return }
        throw AssertionError("스캐너가 따라잡지 못했습니다")
    }

    /** TestToken의 balanceOf는 저장소 1번 슬롯의 매핑이다(totalSupply가 0번). */
    private fun balanceSlot(owner: String): String =
        Numeric.toHexString(Hash.sha3(Numeric.hexStringToByteArray(AnvilNode.word(owner) + AnvilNode.word(BigInteger.ONE))))

    private fun withdrawalTransfers(to: String): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM chain_transfer WHERE direction = 'WITHDRAWAL' AND to_address = ? AND status = 'CONFIRMED'", Int::class.java, to,
    )!!

    private fun journalCount(type: String, settlementId: Long): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM ledger_txn WHERE txn_type = ? AND ref_type = 'SETTLEMENT' AND ref_id = ?", Int::class.java, type, settlementId,
    )!!

    private fun randomAddress(): String = "0x" + Keys.getAddress(Keys.createEcKeyPair()).lowercase()

    companion object {
        /** 테스트용 원천 ID. 실제 정산 ID와 겹치지 않도록 큰 수에서 시작한다. */
        private val sourceIds = AtomicLong(9_000_000_000L + (System.nanoTime() % 1_000_000))

        private fun nextSourceId() = sourceIds.incrementAndGet()
    }
}
