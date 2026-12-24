package io.stablepg.chain.scanner

import io.micrometer.core.instrument.MeterRegistry
import io.stablepg.common.Ulid
import io.stablepg.merchant.MerchantService
import io.stablepg.merchant.MerchantView
import io.stablepg.merchant.NewMerchant
import io.stablepg.payment.CreatePaymentCommand
import io.stablepg.payment.PaymentService
import io.stablepg.support.AnvilNode
import io.stablepg.support.ChainTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import java.math.BigInteger

class BlockScannerChainTest : ChainTestSupport() {

    @Autowired lateinit var scanner: BlockScanner
    @Autowired lateinit var lagMonitor: ScanLagMonitor
    @Autowired lateinit var meters: MeterRegistry
    @Autowired lateinit var merchants: MerchantService
    @Autowired internal lateinit var payments: PaymentService
    @Autowired lateinit var jdbc: JdbcTemplate

    private lateinit var merchant: MerchantView
    private val amount = BigInteger.valueOf(25_000_000)

    @BeforeEach
    fun setUp() {
        merchant = merchants.register(NewMerchant("체인 가맹점", 100, "0x" + "f6".repeat(20))).merchant
        anvil.mint(token, anvil.funder, BigInteger.TEN.pow(15))
        catchUp()
    }

    @Test
    fun `TC-CHN-01 스캐너를 멈춘 사이 만든 입금 3건을 커서 다음 블록부터 모두 수집한다`() {
        val cursorBefore = cursor()
        val deposits = (1..3).map { newDepositAddress() }
        val txs = deposits.map { anvil.transfer(token, anvil.funder, it, amount) }
        anvil.mine(SCAN_BATCH_BLOCKS * 2)

        val outcomes = catchUp()

        val scanned = outcomes.filterIsInstance<ScanOutcome.Scanned>()
        assertThat(scanned.first().fromBlock).isEqualTo(cursorBefore + 1)
        assertThat(scanned.size).isGreaterThan(1)
        assertThat(cursor()).isEqualTo(anvil.blockNumber())
        txs.zip(deposits).forEach { (tx, address) ->
            val row = transfer(tx)
            assertThat(row["direction"]).isEqualTo("DEPOSIT")
            assertThat(row["to_address"]).isEqualTo(address)
            assertThat(row["from_address"]).isEqualTo(anvil.funder)
            assertThat((row["amount"] as java.math.BigDecimal).toBigIntegerExact()).isEqualTo(amount)
            assertThat(row["payment_id"]).isNull()
            assertThat(outboxCount("transfer.detected", row["id"] as Long)).isEqualTo(1)
        }
    }

    @Test
    fun `TC-CHN-01 전송을 DEPOSIT, SWEEP, WITHDRAWAL로 분류하고 어느 쪽도 아닌 전송은 저장하지 않는다`() {
        val cursorBefore = cursor()
        val deposit = newDepositAddress()
        val outsider = "0x" + "12".repeat(20)
        val depositTx = anvil.transfer(token, anvil.funder, deposit, amount)
        anvil.impersonate(deposit)
        val sweepTx = anvil.transfer(token, deposit, vault, amount)
        anvil.mint(token, vault, amount)
        anvil.impersonate(vault)
        val withdrawalTx = anvil.transfer(token, vault, outsider, BigInteger.ONE)
        val ignoredTx = anvil.transfer(token, anvil.funder, outsider, BigInteger.TWO)

        catchUp()

        assertThat(transfer(depositTx)["direction"]).isEqualTo("DEPOSIT")
        assertThat(transfer(sweepTx)["direction"]).isEqualTo("SWEEP")
        assertThat(transfer(withdrawalTx)["direction"]).isEqualTo("WITHDRAWAL")
        assertThat(transferCount(ignoredTx)).isZero()
        // 발행(0x0 → 수탁 지갑)도 어느 쪽에도 해당하지 않는다. DB를 함께 쓰는 다른 테스트가 입금 주소로 발행한 전송은 세지 않도록 이 테스트의 블록만 본다.
        assertThat(jdbc.queryForObject(
            "SELECT COUNT(*) FROM chain_transfer WHERE from_address = ? AND block_number > ?", Int::class.java, ZERO_ADDRESS, cursorBefore,
        )).isZero()
        // 이벤트 키: 입금은 수신 주소, 수집은 송신 입금 주소
        assertThat(outboxKey("transfer.detected", transfer(depositTx)["id"] as Long)).isEqualTo(deposit)
        assertThat(outboxKey("transfer.detected", transfer(sweepTx)["id"] as Long)).isEqualTo(deposit)
    }

    @Test
    fun `TC-CHN-02 커서를 뒤로 돌려 같은 구간을 다시 수집해도 chain_transfer 행과 이벤트와 분개가 늘지 않는다`() {
        val tx = anvil.transfer(token, anvil.funder, newDepositAddress(), amount)
        anvil.mine(4)
        catchUp()
        val block = (transfer(tx)["block_number"] as Long)
        val transfers = count("SELECT COUNT(*) FROM chain_transfer")
        val detected = count("SELECT COUNT(*) FROM outbox_event WHERE event_type = 'transfer.detected'")
        val journals = count("SELECT COUNT(*) FROM ledger_txn")

        jdbc.update("UPDATE scan_cursor SET last_block_number = ? WHERE chain_id = ?", block - 2, anvil.chainId)
        val outcomes = catchUp()

        assertThat(outcomes.filterIsInstance<ScanOutcome.Scanned>().first().fromBlock).isEqualTo(block - 1)
        assertThat(cursor()).isEqualTo(anvil.blockNumber())
        assertThat(count("SELECT COUNT(*) FROM chain_transfer")).isEqualTo(transfers)
        assertThat(count("SELECT COUNT(*) FROM outbox_event WHERE event_type = 'transfer.detected'")).isEqualTo(detected)
        assertThat(count("SELECT COUNT(*) FROM ledger_txn")).isEqualTo(journals)
    }

    @Test
    fun `TC-CHN-03 컨펌 수보다 하나 적으면 DETECTED, 채우면 CONFIRMED와 transfer_confirmed 1건`() {
        val tx = anvil.transfer(token, anvil.funder, newDepositAddress(), amount)
        anvil.mine(CONFIRMATIONS - 1)
        catchUp()
        val id = transfer(tx)["id"] as Long
        assertThat(transfer(tx)["status"]).isEqualTo("DETECTED")
        assertThat(outboxCount("transfer.confirmed", id)).isZero()

        anvil.mine(1)
        catchUp()

        assertThat(transfer(tx)["status"]).isEqualTo("CONFIRMED")
        assertThat(outboxCount("transfer.confirmed", id)).isEqualTo(1)

        anvil.mine(2)
        catchUp()
        assertThat(outboxCount("transfer.confirmed", id)).isEqualTo(1)
    }

    @Test
    fun `TC-CHN-04 입금 감지 뒤 블록을 되돌리고 다른 블록을 쌓으면 전송 ORPHANED, 커서가 공통 블록으로 이동`() {
        val address = newDepositAddress()
        val snapshot = anvil.snapshot()
        val common = anvil.blockNumber()
        val tx = anvil.transfer(token, anvil.funder, address, amount)
        catchUp()
        val row = transfer(tx)
        val id = row["id"] as Long
        val oldHash = row["block_hash"] as String
        assertThat(row["status"]).isEqualTo("DETECTED")

        anvil.revert(snapshot)
        anvil.changeMiner()
        anvil.mine(3)
        assertThat(anvil.blockHash(common + 1)).isNotEqualTo(oldHash)

        val outcome = scanner.scanOnce()

        assertThat(outcome).isEqualTo(ScanOutcome.Reorged(fromCursor = common + 1, commonBlock = common, orphaned = 1))
        assertThat(transfer(tx)["status"]).isEqualTo("ORPHANED")
        assertThat(outboxCount("transfer.orphaned", id)).isEqualTo(1)
        assertThat(cursor()).isEqualTo(common)
        assertThat(count("SELECT COUNT(*) FROM scanned_block WHERE block_number > $common")).isZero()

        catchUp()
        assertThat(transfer(tx)["status"]).isEqualTo("ORPHANED")
        assertThat(jdbc.queryForObject("SELECT block_hash FROM scanned_block WHERE block_number = ?", String::class.java, common + 1))
            .isEqualTo(anvil.blockHash(common + 1))
    }

    @Test
    fun `리오그로 사라진 트랜잭션이 새 블록에 다시 포함되면 같은 전송 행을 DETECTED로 되살린다`() {
        val address = newDepositAddress()
        val nonce = anvil.nonce(anvil.funder)
        val fixed = mapOf("nonce" to AnvilNode.hex(nonce), "gas" to "0x30000", "maxFeePerGas" to "0x77359400", "maxPriorityFeePerGas" to "0x1")
        val snapshot = anvil.snapshot()
        val tx = anvil.transfer(token, anvil.funder, address, amount, fixed)
        catchUp()
        val id = transfer(tx)["id"] as Long
        val oldHash = transfer(tx)["block_hash"] as String

        anvil.revert(snapshot)
        anvil.changeMiner()
        val again = anvil.transfer(token, anvil.funder, address, amount, fixed)
        anvil.mine(1)
        assertThat(again).isEqualTo(tx)

        catchUp()

        val row = transfer(tx)
        assertThat(row["id"]).isEqualTo(id)
        assertThat(row["status"]).isEqualTo("DETECTED")
        assertThat(row["block_hash"]).isNotEqualTo(oldHash)
        assertThat(outboxCount("transfer.orphaned", id)).isEqualTo(1)
        assertThat(outboxCount("transfer.detected", id)).isEqualTo(2)
        assertThat(transferCount(tx)).isEqualTo(1)
    }

    @Test
    fun `TC-CHN-16 스캐너를 멈추고 블록을 쌓으면 처리 지연 지표가 쌓인 블록 수만큼 증가한다`() {
        lagMonitor.refresh()
        assertThat(lagGauge()).isEqualTo(0.0)

        anvil.mine(7)
        lagMonitor.refresh()
        assertThat(lagGauge()).isEqualTo(7.0)

        catchUp()
        lagMonitor.refresh()
        assertThat(lagGauge()).isEqualTo(0.0)
    }

    private fun lagGauge(): Double = meters.get(ScanLagMonitor.METRIC).gauge().value()

    private fun newDepositAddress(): String =
        payments.create(merchant, Ulid.next(), CreatePaymentCommand("CHN-" + Ulid.next(), amount)).depositAddress

    /** 새 블록이 없을 때까지 스캐너를 돌린다. */
    private fun catchUp(): List<ScanOutcome> {
        val outcomes = mutableListOf<ScanOutcome>()
        repeat(200) {
            val outcome = scanner.scanOnce()
            outcomes += outcome
            if (outcome is ScanOutcome.UpToDate) return outcomes
        }
        throw AssertionError("스캐너가 따라잡지 못했습니다: ${outcomes.takeLast(5)}")
    }

    private fun cursor(): Long =
        jdbc.queryForObject("SELECT last_block_number FROM scan_cursor WHERE chain_id = ?", Long::class.java, anvil.chainId)!!

    private fun transfer(txHash: String): Map<String, Any?> =
        jdbc.queryForMap("SELECT * FROM chain_transfer WHERE tx_hash = ?", txHash)

    private fun transferCount(txHash: String): Int = count("SELECT COUNT(*) FROM chain_transfer WHERE tx_hash = '$txHash'")

    private fun outboxCount(type: String, transferId: Long): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM outbox_event WHERE event_type = ? AND JSON_EXTRACT(payload, '$.transferId') = ?",
        Int::class.java, type, transferId,
    )!!

    private fun outboxKey(type: String, transferId: Long): String = jdbc.queryForObject(
        "SELECT aggregate_key FROM outbox_event WHERE event_type = ? AND JSON_EXTRACT(payload, '$.transferId') = ?",
        String::class.java, type, transferId,
    )!!

    private fun count(sql: String): Int = jdbc.queryForObject(sql, Int::class.java)!!

    companion object {
        private const val ZERO_ADDRESS = "0x0000000000000000000000000000000000000000"
    }
}
