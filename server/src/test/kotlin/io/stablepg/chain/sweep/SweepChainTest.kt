package io.stablepg.chain.sweep

import io.stablepg.chain.scanner.BlockScanner
import io.stablepg.chain.scanner.ScanOutcome
import io.stablepg.common.Ulid
import io.stablepg.event.OutboxRelay
import io.stablepg.event.Topics
import io.stablepg.merchant.MerchantService
import io.stablepg.merchant.MerchantView
import io.stablepg.merchant.NewMerchant
import io.stablepg.payment.Actor
import io.stablepg.payment.CreatePaymentCommand
import io.stablepg.payment.PaymentMatcherConsumer
import io.stablepg.payment.PaymentService
import io.stablepg.payment.PaymentSnapshot
import io.stablepg.payment.PaymentStatus
import io.stablepg.payment.PaymentStatusService
import io.stablepg.support.AnvilNode
import io.stablepg.support.ChainTestSupport
import io.stablepg.support.TestKeys
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.math.BigInteger

/**
 * EIP-7702 수집(설계 8.4). 로컬 EVM 노드에서 입금 → 승인 → sweep-requester → 수집 워커 → 스캐너 확정까지 실제로 거친다.
 * 수집 컨트랙트는 ChainTestSupport가 수탁 지갑과 릴레이어를 고정해 배포한다. 입금 주소에는 ETH를 넣지 않는다.
 */
class SweepChainTest : ChainTestSupport() {

    @Autowired lateinit var scanner: BlockScanner
    @Autowired internal lateinit var relay: OutboxRelay
    @Autowired lateinit var worker: SweepWorker
    @Autowired lateinit var sweepService: SweepService
    @Autowired internal lateinit var payments: PaymentService
    @Autowired lateinit var statusService: PaymentStatusService
    @Autowired lateinit var merchants: MerchantService
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var transactionManager: PlatformTransactionManager

    private lateinit var merchant: MerchantView

    @BeforeEach
    fun setUp() {
        merchant = merchants.register(NewMerchant("수집 가맹점", 100, "0x" + "c9".repeat(20))).merchant
        anvil.mint(token, anvil.funder, BigInteger.TEN.pow(15))
        process()
        // 다른 테스트가 남긴 수집 요청을 먼저 처리해, 이 테스트의 실행 결과에 섞이지 않게 한다.
        drainSweeps()
    }

    @Test
    fun `TC-CHN-10 승인된 결제는 위임 서명과 함께 수탁 지갑으로 수집되고, 입금 주소의 ETH 잔액은 계속 0이다`() {
        val p = newPayment(25_000_000)
        assertThat(anvil.ethBalance(p.depositAddress)).isZero()
        deposit(p, 25_000_000)
        anvil.mine(CONFIRMATIONS)
        process()
        assertThat(paymentStatus(p.id)).isEqualTo("APPROVED")

        val requested = sweeps(p.id).single()
        assertThat(requested["status"]).isEqualTo("REQUESTED")
        assertThat(dec(requested["amount"])).isEqualTo(BigInteger.valueOf(25_000_000))

        val vaultBefore = anvil.tokenBalance(token, vault)
        assertThat(worker.runOnce().sent).isEqualTo(1)
        val sent = sweeps(p.id).single()
        assertThat(sent["status"]).isEqualTo("SENT")
        val txHash = sent["tx_hash"] as String
        assertThat(anvil.transactionShape(txHash)).isEqualTo("0x4" to 1)

        anvil.mine(CONFIRMATIONS)
        process()

        val confirmed = sweeps(p.id).single()
        assertThat(confirmed["status"]).isEqualTo("CONFIRMED")
        assertThat(anvil.tokenBalance(token, p.depositAddress)).isZero()
        assertThat(anvil.tokenBalance(token, vault) - vaultBefore).isEqualTo(BigInteger.valueOf(25_000_000))
        val sweepId = confirmed["id"] as Long
        assertThat(journalCount("SWEEP_CONFIRMED", sweepId)).isEqualTo(1)
        assertThat(entryAmount("SWEEP_CONFIRMED", sweepId, "CUSTODY_VAULT", "DR")).isEqualTo(BigInteger.valueOf(25_000_000))
        assertThat(entryAmount("SWEEP_CONFIRMED", sweepId, "CUSTODY_DEPOSIT", "CR")).isEqualTo(BigInteger.valueOf(25_000_000))
        assertThat(transferDirection(txHash)).isEqualTo("SWEEP")

        // 입금 주소는 수집 컨트랙트에 위임됐고, 가스비는 릴레이어가 냈다.
        assertThat(anvil.code(p.depositAddress)).isEqualTo("0xef0100" + sweepDelegate.removePrefix("0x"))
        assertThat(anvil.nonce(p.depositAddress)).isEqualTo(1)
        assertThat(anvil.ethBalance(p.depositAddress)).isZero()
    }

    @Test
    fun `TC-CHN-11 릴레이어가 아닌 계정은 수집 함수를 부를 수 없고, 수신처는 수탁 지갑으로 고정된다`() {
        val p = approveAndSweep(25_000_000)
        // 위임된 입금 주소에 다시 잔액을 넣되 처리하지 않는다.
        deposit(p, 3_000_000)
        val stranger = "0x" + "d1".repeat(20)
        anvil.impersonate(stranger)
        val sweepCall = RelayerWallet.SWEEP_SELECTOR + AnvilNode.word(token)

        assertThat(anvil.tryCall(stranger, p.depositAddress, sweepCall)).isFalse()
        // 수신처를 바꾸거나 임의 호출을 하려는 시도. 그런 함수가 없으므로 모두 되돌려진다.
        val attempts = listOf(
            "0x6817031b" + AnvilNode.word(stranger), // setVault(address)
            "0xf2fde38b" + AnvilNode.word(stranger), // transferOwnership(address)
            "0xb8dc491b" + AnvilNode.word(token) + AnvilNode.word(stranger), // sweep(address,address)
        )
        attempts.forEach { assertThat(anvil.tryCall(stranger, p.depositAddress, it)).isFalse() }
        assertThat(anvil.tokenBalance(token, p.depositAddress)).isEqualTo(BigInteger.valueOf(3_000_000))
        assertThat(anvil.tokenBalance(token, stranger)).isZero()

        // 릴레이어가 불러도 수신처는 수탁 지갑뿐이다.
        anvil.impersonate(TestKeys.relayerAddress)
        val vaultBefore = anvil.tokenBalance(token, vault)
        attempts.forEach { assertThat(anvil.tryCall(TestKeys.relayerAddress, p.depositAddress, it)).isFalse() }
        assertThat(anvil.tryCall(TestKeys.relayerAddress, p.depositAddress, sweepCall)).isTrue()
        assertThat(anvil.tokenBalance(token, vault) - vaultBefore).isEqualTo(BigInteger.valueOf(3_000_000))
        assertThat(anvil.tokenBalance(token, stranger)).isZero()
        anvil.rpc("anvil_stopImpersonatingAccount", TestKeys.relayerAddress)
    }

    @Test
    fun `TC-CHN-12 수집이 끝난 주소로 다시 입금하면 중복 입금 불일치가 등록되고 위임 서명 없이 다시 수집된다`() {
        val p = approveAndSweep(25_000_000)
        assertThat(anvil.nonce(p.depositAddress)).isEqualTo(1)

        deposit(p, 7_000_000)
        anvil.mine(CONFIRMATIONS)
        process()

        val m = jdbc.queryForList("SELECT * FROM recon_mismatch WHERE payment_id = ?", p.id).single()
        assertThat(m["type"]).isEqualTo("DUPLICATE_DEPOSIT")
        val again = sweeps(p.id).last()
        assertThat(again["status"]).isEqualTo("REQUESTED")
        assertThat(dec(again["amount"])).isEqualTo(BigInteger.valueOf(7_000_000))

        val vaultBefore = anvil.tokenBalance(token, vault)
        assertThat(worker.runOnce().sent).isEqualTo(1)
        val txHash = sweeps(p.id).last()["tx_hash"] as String
        assertThat(anvil.transactionShape(txHash)).isEqualTo("0x2" to 0)
        anvil.mine(CONFIRMATIONS)
        process()

        val done = sweeps(p.id)
        assertThat(done.map { it["status"] }).containsExactly("CONFIRMED", "CONFIRMED")
        assertThat(anvil.tokenBalance(token, p.depositAddress)).isZero()
        assertThat(anvil.tokenBalance(token, vault) - vaultBefore).isEqualTo(BigInteger.valueOf(7_000_000))
        assertThat(entryAmount("SWEEP_CONFIRMED", done.last()["id"] as Long, "CUSTODY_VAULT", "DR")).isEqualTo(BigInteger.valueOf(7_000_000))
        // 위임 서명을 다시 하지 않았으므로 입금 주소의 nonce는 그대로다.
        assertThat(anvil.nonce(p.depositAddress)).isEqualTo(1)
        assertThat(anvil.ethBalance(p.depositAddress)).isZero()
    }

    @Test
    fun `과다 입금은 잔액 전부가 수집되고 SWEEP_CONFIRMED는 실제 수집 전송액으로 분개한다`() {
        val p = newPayment(100)
        deposit(p, 120)
        anvil.mine(CONFIRMATIONS)
        process()
        assertThat(paymentStatus(p.id)).isEqualTo("APPROVED")

        assertThat(worker.runOnce().sent).isEqualTo(1)
        anvil.mine(CONFIRMATIONS)
        process()

        val s = sweeps(p.id).single()
        assertThat(s["status"]).isEqualTo("CONFIRMED")
        assertThat(dec(s["amount"])).isEqualTo(BigInteger.valueOf(120))
        assertThat(entryAmount("SWEEP_CONFIRMED", s["id"] as Long, "CUSTODY_DEPOSIT", "CR")).isEqualTo(BigInteger.valueOf(120))
        assertThat(anvil.tokenBalance(token, p.depositAddress)).isZero()
    }

    @Test
    fun `만료된 결제의 주소로 들어온 지연 입금은 위임 서명과 함께 수집된다`() {
        val p = newPayment(25_000_000)
        TransactionTemplate(transactionManager).executeWithoutResult {
            statusService.changeStatus(p.id, PaymentStatus.REQUESTED, PaymentStatus.EXPIRED, "지연 입금 수집", Actor.System)
        }
        deposit(p, 25_000_000)
        anvil.mine(CONFIRMATIONS)
        process()
        assertThat(jdbc.queryForObject("SELECT type FROM recon_mismatch WHERE payment_id = ?", String::class.java, p.id)).isEqualTo("LATE_DEPOSIT")

        assertThat(worker.runOnce().sent).isEqualTo(1)
        val txHash = sweeps(p.id).single()["tx_hash"] as String
        assertThat(anvil.transactionShape(txHash)).isEqualTo("0x4" to 1)
        anvil.mine(CONFIRMATIONS)
        process()

        assertThat(sweeps(p.id).single()["status"]).isEqualTo("CONFIRMED")
        assertThat(anvil.tokenBalance(token, p.depositAddress)).isZero()
        assertThat(paymentStatus(p.id)).isEqualTo("EXPIRED")
    }

    @Test
    fun `잔액이 없는 주소의 수집 요청은 보내지 않고 FAILED로 끝난다`() {
        val p = approveAndSweep(25_000_000)
        val id = TransactionTemplate(transactionManager).execute { sweepService.request(p.id, p.depositAddress, BigInteger.ONE) }!!

        val result = worker.runOnce()
        assertThat(result.sent).isZero()
        assertThat(result.failed).isEqualTo(1)
        assertThat(jdbc.queryForObject("SELECT status FROM sweep WHERE id = ?", String::class.java, id)).isEqualTo("FAILED")
    }

    @Test
    fun `서명 후 보내기 전에 중단된 수집은 사라진 것으로 보고 같은 nonce로 다시 보내 한 번만 수집한다`() {
        val p = newPayment(25_000_000)
        deposit(p, 25_000_000)
        anvil.mine(CONFIRMATIONS)
        process()
        val sweepId = sweeps(p.id).single()["id"] as Long
        val chainNonce = relayerPendingNonce()

        // 릴레이어 nonce를 배정하고 SENT를 커밋한 뒤 전송 전에 프로세스가 죽은 상태를 만든다.
        jdbc.update(
            "INSERT INTO wallet_nonce (wallet_address, next_nonce) VALUES (?, ?) ON DUPLICATE KEY UPDATE next_nonce = VALUES(next_nonce)",
            TestKeys.relayerAddress, chainNonce + 1,
        )
        jdbc.update(
            "UPDATE sweep SET status = 'SENT', tx_hash = ?, updated_at = UTC_TIMESTAMP(6) - INTERVAL 10 MINUTE WHERE id = ?",
            "0x" + "ab".repeat(32), sweepId,
        )

        val result = worker.runOnce()
        assertThat(result.retried).isEqualTo(1)
        assertThat(result.sent).isEqualTo(1)
        val txHash = sweeps(p.id).single()["tx_hash"] as String
        assertThat(txHash).isNotEqualTo("0x" + "ab".repeat(32))
        assertThat(anvil.rpc("eth_getTransactionByHash", txHash)["nonce"].asText()).isEqualTo(AnvilNode.hex(chainNonce))
        assertThat(walletNextNonce()).isEqualTo(chainNonce + 1)

        anvil.mine(CONFIRMATIONS)
        process()
        assertThat(sweeps(p.id).single()["status"]).isEqualTo("CONFIRMED")
        assertThat(journalCount("SWEEP_CONFIRMED", sweepId)).isEqualTo(1)
        assertThat(sweepTransfers(p.depositAddress)).isEqualTo(1)
    }

    @Test
    fun `노드가 전송을 거부하면 REQUESTED로 되돌리고 배정한 nonce를 돌려놓은 뒤 다음 실행에서 보낸다`() {
        val p = newPayment(25_000_000)
        deposit(p, 25_000_000)
        anvil.mine(CONFIRMATIONS)
        process()
        val expectedNonce = maxOf(walletNextNonceOrNull() ?: 0L, relayerPendingNonce())

        // 릴레이어에 가스비가 없으면 노드가 트랜잭션을 받지 않는다.
        anvil.rpc("anvil_setBalance", TestKeys.relayerAddress, "0x0")
        try {
            val rejected = worker.runOnce()
            assertThat(rejected.sent).isZero()
            assertThat(rejected.retried).isEqualTo(1)
            val row = sweeps(p.id).single()
            assertThat(row["status"]).isEqualTo("REQUESTED")
            assertThat(row["tx_hash"]).isNull()
            // 배정했던 nonce(저장값과 체인 값 중 큰 값)를 돌려놓아 다음 전송이 같은 nonce를 쓴다.
            assertThat(walletNextNonce()).isEqualTo(expectedNonce)
        } finally {
            anvil.rpc("anvil_setBalance", TestKeys.relayerAddress, "0x56bc75e2d63100000")
        }

        assertThat(worker.runOnce().sent).isEqualTo(1)
        anvil.mine(CONFIRMATIONS)
        process()
        assertThat(sweeps(p.id).single()["status"]).isEqualTo("CONFIRMED")
        assertThat(anvil.tokenBalance(token, p.depositAddress)).isZero()
    }

    @Test
    fun `과소 입금 뒤 정확한 입금으로 승인되면 두 입금이 함께 수집되고 확정 처리는 실패하지 않는다`() {
        val p = newPayment(25_000_000)
        deposit(p, 20_000_000)
        anvil.mine(CONFIRMATIONS)
        process()
        assertThat(jdbc.queryForObject("SELECT type FROM recon_mismatch WHERE payment_id = ?", String::class.java, p.id)).isEqualTo("UNDERPAYMENT")

        deposit(p, 25_000_000)
        anvil.mine(CONFIRMATIONS)
        process()
        assertThat(paymentStatus(p.id)).isEqualTo("APPROVED")

        assertThat(worker.runOnce().sent).isEqualTo(1)
        anvil.mine(CONFIRMATIONS)
        process()

        // 과소 입금액은 분개하지 않았으므로(WP-08), 실제 수집 전송액 45로 분개하면 CUSTODY_DEPOSIT이 그만큼 더 줄어든다.
        val s = sweeps(p.id).single()
        assertThat(s["status"]).isEqualTo("CONFIRMED")
        assertThat(entryAmount("SWEEP_CONFIRMED", s["id"] as Long, "CUSTODY_DEPOSIT", "CR")).isEqualTo(BigInteger.valueOf(45_000_000))
        assertThat(anvil.tokenBalance(token, p.depositAddress)).isZero()
    }

    // ---- 도우미 ----

    private fun approveAndSweep(amount: Long): PaymentSnapshot {
        val p = newPayment(amount)
        deposit(p, amount)
        anvil.mine(CONFIRMATIONS)
        process()
        assertThat(worker.runOnce().sent).isEqualTo(1)
        anvil.mine(CONFIRMATIONS)
        process()
        assertThat(sweeps(p.id).single()["status"]).isEqualTo("CONFIRMED")
        return p
    }

    private fun drainSweeps() {
        repeat(5) {
            if (worker.runOnce() == SweepRunResult(0, 0, 0)) return
            anvil.mine(CONFIRMATIONS)
            process()
        }
    }

    private fun newPayment(amount: Long): PaymentSnapshot =
        payments.create(merchant, Ulid.next(), CreatePaymentCommand("SWEEP-" + Ulid.next(), BigInteger.valueOf(amount)))

    private fun deposit(p: PaymentSnapshot, amount: Long): String =
        anvil.transfer(token, anvil.funder, p.depositAddress, BigInteger.valueOf(amount))

    /** 스캔을 따라잡고 outbox를 발행해 payment-matcher와 sweep-requester가 끝까지 처리할 때까지 기다린다. */
    private fun process() {
        catchUp()
        drain()
    }

    private fun catchUp() {
        repeat(200) { if (scanner.scanOnce() is ScanOutcome.UpToDate) return }
        throw AssertionError("스캐너가 따라잡지 못했습니다")
    }

    private fun drain() {
        while (relay.relayOnce() > 0) Unit
        awaitConsumerIdle(PaymentMatcherConsumer.GROUP, Topics.CHAIN_TRANSFER)
        while (relay.relayOnce() > 0) Unit
        awaitConsumerIdle(SweepRequesterConsumer.GROUP, Topics.PAYMENT, Topics.RECON)
    }

    private fun relayerPendingNonce(): Long = AnvilNode.hexToLong(anvil.rpc("eth_getTransactionCount", TestKeys.relayerAddress, "pending").asText())

    private fun walletNextNonceOrNull(): Long? =
        jdbc.queryForList("SELECT next_nonce FROM wallet_nonce WHERE wallet_address = ?", Long::class.java, TestKeys.relayerAddress).firstOrNull()

    private fun walletNextNonce(): Long = walletNextNonceOrNull()!!

    private fun sweepTransfers(depositAddress: String): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM chain_transfer WHERE direction = 'SWEEP' AND from_address = ?", Int::class.java, depositAddress,
    )!!

    private fun paymentStatus(id: Long): String = jdbc.queryForObject("SELECT status FROM payment WHERE id = ?", String::class.java, id)!!

    private fun sweeps(paymentId: Long): List<Map<String, Any?>> =
        jdbc.queryForList("SELECT * FROM sweep WHERE payment_id = ? ORDER BY id", paymentId)

    private fun transferDirection(txHash: String): String =
        jdbc.queryForObject("SELECT direction FROM chain_transfer WHERE tx_hash = ?", String::class.java, txHash)!!

    private fun journalCount(type: String, sweepId: Long): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM ledger_txn WHERE txn_type = ? AND ref_type = 'SWEEP' AND ref_id = ?",
        Int::class.java, type, sweepId,
    )!!

    private fun entryAmount(type: String, sweepId: Long, account: String, side: String): BigInteger = dec(
        jdbc.queryForObject(
            "SELECT COALESCE(SUM(e.amount), 0) FROM ledger_entry e JOIN ledger_txn t ON t.id = e.txn_id " +
                "WHERE t.txn_type = ? AND t.ref_type = 'SWEEP' AND t.ref_id = ? AND e.account_code = ? AND e.side = ?",
            BigDecimal::class.java, type, sweepId, account, side,
        ),
    )

    private fun dec(v: Any?): BigInteger = (v as BigDecimal).toBigIntegerExact()
}
