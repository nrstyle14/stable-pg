package io.stablepg.payment

import com.fasterxml.jackson.databind.ObjectMapper
import io.stablepg.chain.scanner.BlockScanner
import io.stablepg.batch.PaymentExpireJobConfig
import io.stablepg.chain.scanner.ScanOutcome
import io.stablepg.chain.scanner.ScanStore
import io.stablepg.common.config.StablePgProperties
import io.stablepg.common.Ulid
import io.stablepg.event.EventEnvelope
import io.stablepg.event.EventType
import io.stablepg.event.OutboxRelay
import io.stablepg.event.Topics
import io.stablepg.ledger.LedgerAccount
import io.stablepg.ledger.LedgerService
import io.stablepg.merchant.MerchantService
import io.stablepg.merchant.MerchantView
import io.stablepg.merchant.NewMerchant
import io.stablepg.support.AnvilNode
import io.stablepg.support.ChainTestSupport
import org.apache.kafka.clients.admin.AdminClient
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.OffsetSpec
import io.stablepg.reconciliation.MismatchResolutionService
import io.stablepg.reconciliation.ResolutionType
import io.stablepg.reconciliation.ResolveMismatchCommand
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.TopicPartition
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * 입금 매칭과 승인. 로컬 EVM 노드에 입금하고 스캐너 → outbox 릴레이 → Kafka → payment-matcher 전 경로를 거친다.
 * 컨펌 수는 3이다(ChainTestSupport).
 */
class PaymentMatcherChainTest : ChainTestSupport() {

    @Autowired lateinit var scanner: BlockScanner
    @Autowired internal lateinit var relay: OutboxRelay
    @Autowired internal lateinit var payments: PaymentService
    @Autowired lateinit var statusService: PaymentStatusService
    @Autowired lateinit var merchants: MerchantService
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var ledger: LedgerService
    @Autowired lateinit var resolution: MismatchResolutionService
    @Autowired lateinit var kafkaTemplate: KafkaTemplate<String, String>
    @Autowired lateinit var mapper: ObjectMapper
    @Autowired lateinit var transactionManager: PlatformTransactionManager
    @Autowired lateinit var expiry: PaymentExpiryService
    @Autowired internal lateinit var scanStore: ScanStore
    @Autowired lateinit var properties: StablePgProperties

    private lateinit var merchant: MerchantView

    @BeforeEach
    fun setUp() {
        merchant = merchants.register(NewMerchant("매칭 가맹점", 100, "0x" + "b8".repeat(20))).merchant
        anvil.mint(token, anvil.funder, BigInteger.TEN.pow(15))
        process()
    }

    @Test
    fun `TC-PAY-07 요청 금액을 입금하고 컨펌 수를 채우면 APPROVED, 수수료 확정, 분개 1묶음, payment_approved 1건`() {
        val p = newPayment(25_000_000)
        val tx = deposit(p, 25_000_000)
        anvil.mine(CONFIRMATIONS)
        process()

        val row = payment(p.id)
        assertThat(row["status"]).isEqualTo("APPROVED")
        assertThat(dec(row["fee_amount"])).isEqualTo(BigInteger.valueOf(250_000))
        assertThat(row["approved_at"]).isNotNull()
        assertThat(journalCount("PAYMENT_APPROVED", "PAYMENT", p.id)).isEqualTo(1)
        assertThat(entryAmount("PAYMENT_APPROVED", "PAYMENT", p.id, "FEE_REVENUE")).isEqualTo(BigInteger.valueOf(250_000))
        assertThat(outbox("payment.approved", p.paymentKey)).isEqualTo(1)
        assertThat(transferPayment(tx)).isEqualTo(p.id)
        assertThat(history(p.id)).containsExactly("null>REQUESTED", "REQUESTED>DETECTED", "DETECTED>APPROVED")
        assertThat(mismatchCount(p.id)).isZero()
    }

    @Test
    fun `TC-PAY-08 요청 금액을 입금하고 컨펌 수를 채우지 않으면 DETECTED 유지, 분개 없음`() {
        val p = newPayment(25_000_000)
        deposit(p, 25_000_000)
        anvil.mine(CONFIRMATIONS - 1)
        process()

        assertThat(payment(p.id)["status"]).isEqualTo("DETECTED")
        assertThat(journalCount("PAYMENT_APPROVED", "PAYMENT", p.id)).isZero()
        assertThat(outbox("payment.approved", p.paymentKey)).isZero()
    }

    @Test
    fun `TC-PAY-09 요청 금액보다 적게 입금하면 미승인, 과소 입금 불일치 1건`() {
        val p = newPayment(25_000_000)
        deposit(p, 20_000_000)
        anvil.mine(CONFIRMATIONS)
        process()

        assertThat(payment(p.id)["status"]).isEqualTo("REQUESTED")
        assertThat(journalCount("PAYMENT_APPROVED", "PAYMENT", p.id)).isZero()
        val m = mismatches(p.id)
        assertThat(m).hasSize(1)
        assertThat(m.single()["type"]).isEqualTo("UNDERPAYMENT")
        assertThat(dec(m.single()["diff_amount"])).isEqualTo(BigInteger.valueOf(5_000_000))
        assertThat(m.single()["status"]).isEqualTo("OPEN")
        assertThat(journalCount("SUSPENSE_RECEIVED", "MISMATCH", m.single()["id"] as Long)).isZero()
    }

    @Test
    fun `TC-PAY-10 요청 100에 120을 입금하면 100으로 승인, 초과 20은 SUSPENSE_RECEIVED, 과다 입금 불일치 1건`() {
        val p = newPayment(100)
        deposit(p, 120)
        anvil.mine(CONFIRMATIONS)
        process()

        assertThat(payment(p.id)["status"]).isEqualTo("APPROVED")
        assertThat(entryAmount("PAYMENT_APPROVED", "PAYMENT", p.id, "CUSTODY_DEPOSIT")).isEqualTo(BigInteger.valueOf(100))
        val m = mismatches(p.id).single()
        assertThat(m["type"]).isEqualTo("OVERPAYMENT")
        assertThat(dec(m["diff_amount"])).isEqualTo(BigInteger.valueOf(20))
        assertThat(entryAmount("SUSPENSE_RECEIVED", "MISMATCH", m["id"] as Long, "SUSPENSE")).isEqualTo(BigInteger.valueOf(20))
    }

    @Test
    fun `TC-PAY-11 승인된 결제의 주소로 다시 입금하면 상태 불변, 중복 입금 불일치 1건, 입금액은 SUSPENSE`() {
        val p = newPayment(25_000_000)
        deposit(p, 25_000_000)
        anvil.mine(CONFIRMATIONS)
        process()
        assertThat(payment(p.id)["status"]).isEqualTo("APPROVED")

        val again = deposit(p, 7_000_000)
        anvil.mine(CONFIRMATIONS)
        process()

        assertThat(payment(p.id)["status"]).isEqualTo("APPROVED")
        assertThat(journalCount("PAYMENT_APPROVED", "PAYMENT", p.id)).isEqualTo(1)
        val m = mismatches(p.id).single()
        assertThat(m["type"]).isEqualTo("DUPLICATE_DEPOSIT")
        assertThat(dec(m["diff_amount"])).isEqualTo(BigInteger.valueOf(7_000_000))
        assertThat(entryAmount("SUSPENSE_RECEIVED", "MISMATCH", m["id"] as Long, "SUSPENSE")).isEqualTo(BigInteger.valueOf(7_000_000))
        assertThat(transferPayment(again)).isNull()
        assertThat(outbox("mismatch.opened", merchant.id.toString())).isGreaterThanOrEqualTo(1)
    }

    @Test
    fun `TC-PAY-15 만료되거나 취소된 결제의 주소로 입금하면 상태 불변, 지연 입금 불일치 1건, 입금액은 SUSPENSE`() {
        val canceled = newPayment(25_000_000)
        payments.cancel(merchant.id, canceled.paymentKey)
        val expired = newPayment(25_000_000)
        jdbcTx { statusService.changeStatus(expired.id, PaymentStatus.REQUESTED, PaymentStatus.EXPIRED, "TC-PAY-15", Actor.System) }

        deposit(canceled, 25_000_000)
        deposit(expired, 25_000_000)
        anvil.mine(CONFIRMATIONS)
        process()

        mapOf(canceled to "CANCELED", expired to "EXPIRED").forEach { (p, status) ->
            assertThat(payment(p.id)["status"]).isEqualTo(status)
            val m = mismatches(p.id).single()
            assertThat(m["type"]).isEqualTo("LATE_DEPOSIT")
            assertThat(entryAmount("SUSPENSE_RECEIVED", "MISMATCH", m["id"] as Long, "SUSPENSE")).isEqualTo(BigInteger.valueOf(25_000_000))
            assertThat(journalCount("PAYMENT_APPROVED", "PAYMENT", p.id)).isZero()
        }
    }

    @Test
    fun `TC-NFR-07 블록 시각이 만료 전인 입금은 만료 시각이 지난 뒤 처리해도 승인되고, 그 사이 만료 Job은 결제를 만료하지 않는다`() {
        val p = newPayment(25_000_000)
        val tx = deposit(p, 25_000_000)
        catchUp()
        val blockTime = transferBlockTime(tx)
        val expiresAt = blockTime.plusSeconds(1)
        setExpiresAt(p.id, expiresAt)
        awaitPast(expiresAt)

        // 스캐너는 입금 블록까지 읽었다. 만료 기준 시각은 그 블록 시각이라 아직 만료 대상이 아니다(설계 9.3).
        val cutoff = PaymentExpireJobConfig.cutoff(Instant.now(), scanStore.progress(properties.chain.id)?.blockTime)
        assertThat(cutoff).isEqualTo(blockTime)
        assertThat(expiry.findExpired(cutoff, p.id - 1, 1).map { it.id }).doesNotContain(p.id)

        anvil.mine(CONFIRMATIONS)
        process()

        assertThat(payment(p.id)["status"]).isEqualTo("APPROVED")
        assertThat(mismatchCount(p.id)).isZero()
        assertThat(journalCount("PAYMENT_APPROVED", "PAYMENT", p.id)).isEqualTo(1)
    }

    @Test
    fun `TC-NFR-07 블록 시각이 만료 시각과 같거나 늦은 입금은 결제가 아직 요청 상태여도 지연 입금으로 등록된다`() {
        val p = newPayment(25_000_000)
        setExpiresAt(p.id, Instant.now().minusSeconds(60))

        val tx = deposit(p, 25_000_000)
        anvil.mine(CONFIRMATIONS)
        process()

        assertThat(transferBlockTime(tx)).isAfter(Instant.now().minusSeconds(60))
        assertThat(payment(p.id)["status"]).isEqualTo("REQUESTED")
        val m = mismatches(p.id).single()
        assertThat(m["type"]).isEqualTo("LATE_DEPOSIT")
        assertThat(entryAmount("SUSPENSE_RECEIVED", "MISMATCH", m["id"] as Long, "SUSPENSE")).isEqualTo(BigInteger.valueOf(25_000_000))
        assertThat(journalCount("PAYMENT_APPROVED", "PAYMENT", p.id)).isZero()
    }

    @Test
    fun `TC-NFR-07 매칭이 아직 처리하지 않은 만료 전 입금이 있으면 만료 Job이 결제를 만료하지 않는다`() {
        val p = newPayment(25_000_000)
        val tx = deposit(p, 25_000_000)
        anvil.mine(CONFIRMATIONS)
        catchUp()
        val expiresAt = transferBlockTime(tx).plusSeconds(1)
        setExpiresAt(p.id, expiresAt)
        awaitPast(expiresAt)

        // 컨슈머가 이벤트를 받기 전이다. 만료 시각은 지났고 스캔도 지났지만, 만료 전 입금이 매칭을 기다린다.
        val target = expiry.findExpired(Instant.now(), p.id - 1, 1).single()
        assertThat(target.id).isEqualTo(p.id)
        assertThat(TransactionTemplate(transactionManager).execute { expiry.expire(target) }).isFalse()
        assertThat(payment(p.id)["status"]).isEqualTo("REQUESTED")

        process()
        assertThat(payment(p.id)["status"]).isEqualTo("APPROVED")
        assertThat(mismatchCount(p.id)).isZero()
    }

    @Test
    fun `TC-CHN-04 입금 감지 상태에서 블록이 되돌려지면 결제가 REQUESTED로 복구된다`() {
        val p = newPayment(25_000_000)
        val snapshot = anvil.snapshot()
        val tx = deposit(p, 25_000_000)
        process()
        assertThat(payment(p.id)["status"]).isEqualTo("DETECTED")

        reorgFrom(snapshot)
        process()

        assertThat(transferStatus(tx)).isEqualTo("ORPHANED")
        assertThat(payment(p.id)["status"]).isEqualTo("REQUESTED")
        assertThat(transferPayment(tx)).isNull()
        assertThat(history(p.id)).endsWith("REQUESTED>DETECTED", "DETECTED>REQUESTED")
        assertThat(mismatchCount(p.id)).isZero()
    }

    @Test
    fun `TC-CHN-05 승인시킨 뒤 블록을 되돌리면 PAYMENT_REVERTED 분개, 결제 상태 복구, 소실 트랜잭션 불일치 1건`() {
        val p = newPayment(25_000_000)
        val snapshot = anvil.snapshot()
        val tx = deposit(p, 25_000_000)
        anvil.mine(CONFIRMATIONS)
        process()
        assertThat(payment(p.id)["status"]).isEqualTo("APPROVED")

        reorgFrom(snapshot)
        process()

        assertThat(transferStatus(tx)).isEqualTo("ORPHANED")
        val row = payment(p.id)
        assertThat(row["status"]).isEqualTo("REQUESTED")
        assertThat(dec(row["fee_amount"])).isZero()
        assertThat(row["approved_at"]).isNull()
        assertThat(journalCount("PAYMENT_REVERTED", "PAYMENT", p.id)).isEqualTo(1)
        assertThat(entryAmount("PAYMENT_REVERTED", "PAYMENT", p.id, "CUSTODY_DEPOSIT")).isEqualTo(BigInteger.valueOf(25_000_000))
        val m = mismatches(p.id).single()
        assertThat(m["type"]).isEqualTo("LOST_TRANSACTION")
        assertThat(dec(m["diff_amount"])).isEqualTo(BigInteger.valueOf(25_000_000))
        assertThat(outbox("payment.reverted", p.paymentKey)).isEqualTo(1)
        assertThat(history(p.id)).endsWith("DETECTED>APPROVED", "APPROVED>REQUESTED")
    }

    @Test
    fun `TC-CHN-05 되돌려진 결제에 다시 입금하면 다음 회차로 승인 분개를 기록하고, 다시 소실되면 그 회차를 되돌린다`() {
        val p = newPayment(25_000_000)
        val first = anvil.snapshot()
        deposit(p, 25_000_000)
        anvil.mine(CONFIRMATIONS)
        process()
        reorgFrom(first)
        process()
        assertThat(payable()).isZero()

        val second = anvil.snapshot()
        deposit(p, 25_000_000)
        anvil.mine(CONFIRMATIONS)
        process()

        assertThat(payment(p.id)["status"]).isEqualTo("APPROVED")
        assertThat(attempts("PAYMENT_APPROVED", p.id)).containsExactly(0, 1)
        assertThat(attempts("PAYMENT_REVERTED", p.id)).containsExactly(0)
        assertThat(payable()).describedAs("25 − 수수료 0.25").isEqualTo(BigInteger.valueOf(24_750_000))
        assertThat(outbox("payment.approved", p.paymentKey)).isEqualTo(2)

        // 첫 소실의 불일치를 뒤늦게 역분개로 처리해도 다시 승인된 결제는 그대로다.
        val lost = mismatches(p.id).first { it["type"] == "LOST_TRANSACTION" }["id"] as Long
        resolution.assign(lost, "operator-1")
        resolution.resolve(lost, ResolveMismatchCommand(ResolutionType.REVERSAL, "입금 소실 확인"))
        assertThat(payment(p.id)["status"]).isEqualTo("APPROVED")
        assertThat(payable()).isEqualTo(BigInteger.valueOf(24_750_000))

        reorgFrom(second)
        process()

        assertThat(payment(p.id)["status"]).isEqualTo("REQUESTED")
        assertThat(attempts("PAYMENT_REVERTED", p.id)).containsExactly(0, 1)
        assertThat(payable()).isZero()
    }

    @Test
    fun `TC-EVT-03 같은 eventId의 입금 확정 이벤트를 3회 받아도 분개 1묶음, processed_event 1행`() {
        val p = newPayment(25_000_000)
        deposit(p, 25_000_000)
        anvil.mine(CONFIRMATIONS - 1)
        process()
        assertThat(payment(p.id)["status"]).isEqualTo("DETECTED")

        anvil.mine(1)
        catchUp()
        val confirmed = jdbc.queryForMap(
            "SELECT id, event_id, aggregate_key, payload, created_at FROM outbox_event WHERE event_type = 'transfer.confirmed' AND published_at IS NULL " +
                "AND JSON_UNQUOTE(JSON_EXTRACT(payload, '$.toAddress')) = ?",
            p.depositAddress,
        )
        val envelope = EventEnvelope.of(
            confirmed["event_id"] as String,
            EventType.TRANSFER_CONFIRMED,
            (confirmed["created_at"] as java.time.LocalDateTime).toInstant(ZoneOffset.UTC),
            confirmed["aggregate_key"] as String,
            mapper.readTree(confirmed["payload"] as String),
        ).toJson(mapper)
        // 릴레이 대신 직접 3회 발행한다. outbox 행은 발행된 것으로 표시해 릴레이가 한 번 더 보내지 않게 한다.
        jdbc.update("UPDATE outbox_event SET published_at = UTC_TIMESTAMP(6) WHERE id = ?", confirmed["id"])
        repeat(3) { kafkaTemplate.send(ProducerRecord(Topics.CHAIN_TRANSFER, p.depositAddress, envelope)).get() }
        process()

        assertThat(payment(p.id)["status"]).isEqualTo("APPROVED")
        assertThat(journalCount("PAYMENT_APPROVED", "PAYMENT", p.id)).isEqualTo(1)
        assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM processed_event WHERE consumer_group = ? AND event_id = ?",
                Int::class.java, PaymentMatcherConsumer.GROUP, confirmed["event_id"],
            ),
        ).isEqualTo(1)
        assertThat(outbox("payment.approved", p.paymentKey)).isEqualTo(1)
    }

    @Test
    fun `TC-EVT-06 입금이 리오그로 사라진 뒤 재처리한 감지·확정 이벤트는 결제를 바꾸지 않는다`() {
        val p = newPayment(25_000_000)
        val snapshot = anvil.snapshot()
        val tx = deposit(p, 25_000_000)
        anvil.mine(CONFIRMATIONS)
        catchUp()
        val detected = hold(EventType.TRANSFER_DETECTED, p)
        val confirmed = hold(EventType.TRANSFER_CONFIRMED, p)
        reorgFrom(snapshot)
        process()
        assertThat(transferStatus(tx)).isEqualTo("ORPHANED")

        listOf(detected, confirmed).forEach { republish(it, p) }
        process()

        assertThat(processed(detected) + processed(confirmed)).isEqualTo(2)
        assertThat(history(p.id)).containsExactly("null>REQUESTED")
        assertThat(transferPayment(tx)).isNull()
        assertThat(journalCount("PAYMENT_APPROVED", "PAYMENT", p.id)).isZero()
        assertThat(outbox("payment.approved", p.paymentKey)).isZero()
        assertThat(mismatchCount(p.id)).isZero()
    }

    @Test
    fun `TC-EVT-06 무효화됐던 입금이 다시 확정된 뒤 재처리한 무효화 이벤트는 승인된 결제를 되돌리지 않는다`() {
        val p = newPayment(25_000_000)
        // 리오그 뒤에도 같은 트랜잭션 해시가 나오도록 nonce와 수수료를 고정한다.
        val fixed = mapOf(
            "nonce" to AnvilNode.hex(anvil.nonce(anvil.funder)), "gas" to "0x30000", "maxFeePerGas" to "0x77359400", "maxPriorityFeePerGas" to "0x1",
        )
        val send = { anvil.transfer(token, anvil.funder, p.depositAddress, BigInteger.valueOf(25_000_000), fixed) }
        val snapshot = anvil.snapshot()
        val tx = send()
        anvil.mine(CONFIRMATIONS)
        process()
        assertThat(payment(p.id)["status"]).isEqualTo("APPROVED")

        anvil.revert(snapshot)
        anvil.changeMiner()
        assertThat(send()).isEqualTo(tx)
        anvil.mine(CONFIRMATIONS + 1)
        catchUp()
        val orphaned = hold(EventType.TRANSFER_ORPHANED, p)
        process()
        assertThat(transferStatus(tx)).isEqualTo("CONFIRMED")

        republish(orphaned, p)
        process()

        assertThat(processed(orphaned)).isEqualTo(1)
        assertThat(payment(p.id)["status"]).isEqualTo("APPROVED")
        assertThat(transferPayment(tx)).isEqualTo(p.id)
        assertThat(journalCount("PAYMENT_REVERTED", "PAYMENT", p.id)).isZero()
        assertThat(outbox("payment.reverted", p.paymentKey)).isZero()
        assertThat(mismatchCount(p.id)).isZero()
    }

    // ---- 도우미 ----

    /** DLQ에 빠진 것처럼, 아직 발행하지 않은 이벤트를 릴레이가 보내지 않게 하고 (eventId, 본문)을 돌려준다. */
    private fun hold(type: EventType, p: PaymentSnapshot): Pair<String, String> {
        val row = jdbc.queryForMap(
            "SELECT id, event_id, payload, created_at FROM outbox_event WHERE event_type = ? AND aggregate_key = ? AND published_at IS NULL",
            type.wireName, p.depositAddress,
        )
        jdbc.update("UPDATE outbox_event SET published_at = UTC_TIMESTAMP(6) WHERE id = ?", row["id"])
        val id = row["event_id"] as String
        val at = (row["created_at"] as LocalDateTime).toInstant(ZoneOffset.UTC)
        return id to EventEnvelope.of(id, type, at, p.depositAddress, mapper.readTree(row["payload"] as String)).toJson(mapper)
    }

    private fun republish(event: Pair<String, String>, p: PaymentSnapshot) {
        kafkaTemplate.send(ProducerRecord(Topics.CHAIN_TRANSFER, p.depositAddress, event.second)).get()
    }

    private fun processed(event: Pair<String, String>): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM processed_event WHERE consumer_group = ? AND event_id = ?", Int::class.java, PaymentMatcherConsumer.GROUP, event.first,
    )!!

    private fun newPayment(amount: Long): PaymentSnapshot =
        payments.create(merchant, Ulid.next(), CreatePaymentCommand("MATCH-" + Ulid.next(), BigInteger.valueOf(amount)))

    private fun deposit(p: PaymentSnapshot, amount: Long): String = anvil.transfer(token, anvil.funder, p.depositAddress, BigInteger.valueOf(amount))

    /** 스냅샷 이전으로 되돌리고, 다른 해시의 블록을 원래보다 많이 쌓는다. */
    private fun reorgFrom(snapshot: String) {
        val before = anvil.blockNumber()
        anvil.revert(snapshot)
        anvil.changeMiner()
        anvil.mine((before - anvil.blockNumber()).toInt() + 2)
    }

    /** 스캔을 따라잡고, outbox를 모두 발행하고, payment-matcher가 토픽 끝까지 처리할 때까지 기다린다. */
    private fun process() {
        catchUp()
        while (relay.relayOnce() > 0) Unit
        awaitMatcherIdle()
    }

    private fun catchUp() {
        repeat(200) { if (scanner.scanOnce() is ScanOutcome.UpToDate) return }
        throw AssertionError("스캐너가 따라잡지 못했습니다")
    }

    private fun awaitMatcherIdle(timeout: Duration = Duration.ofSeconds(60)) {
        AdminClient.create(mapOf(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to kafka.bootstrapServers)).use { admin ->
            val partitions = (0 until 3).map { TopicPartition(Topics.CHAIN_TRANSFER, it) }
            val ends = admin.listOffsets(partitions.associateWith { OffsetSpec.latest() }).all().get().mapValues { it.value.offset() }
            val deadline = System.nanoTime() + timeout.toNanos()
            while (System.nanoTime() < deadline) {
                val committed = admin.listConsumerGroupOffsets(PaymentMatcherConsumer.GROUP).partitionsToOffsetAndMetadata().get()
                if (partitions.all { tp -> (ends[tp] ?: 0L) == 0L || (committed[tp]?.offset() ?: -1L) >= ends.getValue(tp) }) return
                Thread.sleep(200)
            }
            throw AssertionError("payment-matcher가 시간 안에 처리하지 못했습니다")
        }
    }

    private fun transferBlockTime(tx: String): Instant = jdbc.queryForObject(
        "SELECT block_timestamp FROM chain_transfer WHERE tx_hash = ?", java.sql.Timestamp::class.java, tx,
    )!!.toLocalDateTime().toInstant(ZoneOffset.UTC)

    private fun setExpiresAt(paymentId: Long, at: Instant) {
        jdbc.update("UPDATE payment SET expires_at = ? WHERE id = ?", LocalDateTime.ofInstant(at, ZoneOffset.UTC), paymentId)
    }

    private fun awaitPast(at: Instant) {
        while (!Instant.now().isAfter(at)) Thread.sleep(100)
    }

    private fun jdbcTx(block: () -> Unit) = TransactionTemplate(transactionManager).executeWithoutResult { block() }

    private fun payment(id: Long): Map<String, Any?> = jdbc.queryForMap("SELECT * FROM payment WHERE id = ?", id)

    private fun history(id: Long): List<String> = jdbc.queryForList(
        "SELECT CONCAT(IFNULL(from_status, 'null'), '>', to_status) FROM payment_status_history WHERE payment_id = ? ORDER BY id",
        String::class.java, id,
    )

    private fun transferPayment(tx: String): Long? =
        jdbc.queryForObject("SELECT payment_id FROM chain_transfer WHERE tx_hash = ?", Long::class.javaObjectType, tx)

    private fun transferStatus(tx: String): String =
        jdbc.queryForObject("SELECT status FROM chain_transfer WHERE tx_hash = ?", String::class.java, tx)!!

    private fun mismatches(paymentId: Long): List<Map<String, Any?>> =
        jdbc.queryForList("SELECT * FROM recon_mismatch WHERE payment_id = ? ORDER BY id", paymentId)

    private fun mismatchCount(paymentId: Long): Int = mismatches(paymentId).size

    private fun journalCount(type: String, refType: String, refId: Long): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM ledger_txn WHERE txn_type = ? AND ref_type = ? AND ref_id = ?",
        Int::class.java, type, refType, refId,
    )!!

    private fun entryAmount(type: String, refType: String, refId: Long, account: String): BigInteger = dec(
        jdbc.queryForObject(
            "SELECT COALESCE(SUM(e.amount), 0) FROM ledger_entry e JOIN ledger_txn t ON t.id = e.txn_id " +
                "WHERE t.txn_type = ? AND t.ref_type = ? AND t.ref_id = ? AND e.account_code = ?",
            BigDecimal::class.java, type, refType, refId, account,
        ),
    )

    private fun attempts(type: String, paymentId: Long): List<Int> = jdbc.queryForList(
        "SELECT attempt FROM ledger_txn WHERE txn_type = ? AND ref_type = 'PAYMENT' AND ref_id = ? ORDER BY attempt", Int::class.java, type, paymentId,
    )

    private fun payable(): BigInteger = ledger.balance(LedgerAccount.MERCHANT_PAYABLE, merchant.id)

    private fun outbox(type: String, key: String): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM outbox_event WHERE event_type = ? AND aggregate_key = ?",
        Int::class.java, type, key,
    )!!

    private fun dec(v: Any?): BigInteger = (v as BigDecimal).toBigIntegerExact()
}
