package io.stablepg.webhook

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.stablepg.chain.scanner.BlockScanner
import io.stablepg.chain.scanner.ScanOutcome
import io.stablepg.common.Ulid
import io.stablepg.event.EventRecorder
import io.stablepg.event.EventType
import io.stablepg.event.OutboxRelay
import io.stablepg.event.RecordedEvents
import io.stablepg.event.Topics
import io.stablepg.merchant.IssuedCredentials
import io.stablepg.merchant.MerchantService
import io.stablepg.merchant.NewMerchant
import io.stablepg.merchant.WebhookUrlPolicy
import io.stablepg.payment.CreatePaymentCommand
import io.stablepg.payment.PaymentMatcherConsumer
import io.stablepg.payment.PaymentService
import io.stablepg.payment.PaymentSnapshot
import io.stablepg.support.ChainTestSupport
import io.stablepg.support.WebhookReceiver
import io.stablepg.support.concurrently
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigInteger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 웹훅(PAY-12, EVT-06). 결제는 로컬 EVM 노드에 입금해 실제 경로(스캐너 → outbox → Kafka → payment-matcher)로 승인하고,
 * webhook-sender 컨슈머가 만든 발송 행을 워커가 로컬 수신 서버로 보낸다.
 * 재시도 간격은 기다리지 않고, 예약된 시각을 확인한 뒤 DB에서 앞당긴다.
 */
class WebhookChainTest : ChainTestSupport() {

    @Autowired lateinit var scanner: BlockScanner
    @Autowired internal lateinit var relay: OutboxRelay
    @Autowired internal lateinit var worker: WebhookWorker
    @Autowired internal lateinit var store: WebhookDeliveryStore
    @Autowired lateinit var recorded: RecordedEvents
    @Autowired internal lateinit var payments: PaymentService
    @Autowired lateinit var merchants: MerchantService
    @Autowired lateinit var events: EventRecorder
    @Autowired lateinit var mapper: ObjectMapper
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var transactionManager: PlatformTransactionManager

    private lateinit var receiver: WebhookReceiver

    @BeforeEach
    fun setUp() {
        receiver = WebhookReceiver()
        anvil.mint(token, anvil.funder, BigInteger.TEN.pow(15))
        process()
        jdbc.update("DELETE FROM webhook_delivery")
    }

    @AfterEach
    fun tearDown() = receiver.close()

    @Test
    fun `TC-EVT-07 웹훅 수신 서버를 내린 채 결제를 승인시키면 승인과 분개는 정상이고 웹훅만 재시도 대기다`() {
        receiver.close()
        val issued = merchant(receiver.url)
        val p = approve(issued)

        assertApproved(p)
        val created = deliveries(issued).single()
        assertThat(created["status"]).isEqualTo("PENDING")
        assertThat(created["attempt"]).isEqualTo(0)

        val before = utcNow()
        assertThat(worker.runOnce()).isEqualTo(1)

        assertApproved(p)
        val row = deliveries(issued).single()
        assertThat(row["status"]).isEqualTo("PENDING")
        assertThat(row["attempt"]).isEqualTo(1)
        assertThat(row["last_response_code"]).isNull()
        assertRetryIn(row, Duration.ofMinutes(1), before)
        // 예약한 시각이 되기 전에는 다시 보내지 않는다.
        assertThat(worker.runOnce()).isZero()
    }

    @Test
    fun `TC-EVT-07 수신 서버가 응답하지 않고 붙잡고 있어도 그동안 다른 결제가 승인된다`() {
        val release = CountDownLatch(1)
        receiver.respond = { release.await(30, TimeUnit.SECONDS); 200 }
        val issued = merchant(receiver.url)
        approve(issued)
        val sending = CompletableFuture.supplyAsync { worker.runOnce() }
        try {
            await("수신 서버가 요청을 받음") { receiver.received.size == 1 }

            assertApproved(approve(issued))

            assertThat(sending.isDone).isFalse()
        } finally {
            release.countDown()
        }
        assertThat(sending.get(30, TimeUnit.SECONDS)).isEqualTo(1)
        assertThat(deliveries(issued).map { it["status"] }).containsExactly("DELIVERED", "PENDING")
    }

    @Test
    fun `TC-EVT-08 수신 서버가 500을 주다가 200을 주면 서명이 맞는 같은 본문을 다시 보내고 DELIVERED가 된다`() {
        receiver.respond = { if (it <= 2) 500 else 200 }
        val issued = merchant(receiver.url)
        val p = approve(issued)

        for (interval in listOf(Duration.ofMinutes(1), Duration.ofMinutes(5))) {
            val before = utcNow()
            assertThat(worker.runOnce()).isEqualTo(1)
            val row = deliveries(issued).single()
            assertThat(row["status"]).isEqualTo("PENDING")
            assertThat(row["last_response_code"]).isEqualTo(500)
            assertRetryIn(row, interval, before)
            makeDue(issued)
        }
        assertThat(worker.runOnce()).isEqualTo(1)

        val row = deliveries(issued).single()
        assertThat(row["status"]).isEqualTo("DELIVERED")
        assertThat(row["attempt"]).isEqualTo(3)
        assertThat(row["last_response_code"]).isEqualTo(200)
        assertThat(row["next_retry_at"]).isNull()
        assertThat(worker.runOnce()).isZero()

        assertThat(receiver.received).hasSize(3)
        receiver.received.forEach { assertSigned(it, issued) }
        assertThat(receiver.received.map { String(it.body) }.toSet()).hasSize(1)
        val body = json(receiver.received.first())
        assertThat(body["eventId"].asText()).isEqualTo(row["event_id"])
        assertThat(body["type"].asText()).isEqualTo("payment.approved")
        assertThat(body["payload"].fieldNames().asSequence().toList()).containsExactly("paymentKey", "orderNo", "amount", "txHash", "approvedAt")
        assertThat(body["payload"]["paymentKey"].asText()).isEqualTo(p.paymentKey)
        assertThat(body["payload"]["amount"].asText()).isEqualTo("25000000")
        val approvedAt = jdbc.queryForObject("SELECT approved_at FROM payment WHERE id = ?", LocalDateTime::class.java, p.id)!!
        assertThat(OffsetDateTime.parse(body["payload"]["approvedAt"].asText()).toInstant()).isEqualTo(approvedAt.toInstant(ZoneOffset.UTC))
    }

    @Test
    fun `TC-EVT-08 설계 간격으로 5회 재시도까지 모두 실패하면 FAILED가 되고 더 보내지 않는다`() {
        receiver.respond = { 500 }
        val issued = merchant(receiver.url)
        approve(issued)

        val intervals = listOf(Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(30), Duration.ofHours(2), Duration.ofHours(6))
        for (interval in intervals) {
            val before = utcNow()
            worker.runOnce()
            assertRetryIn(deliveries(issued).single(), interval, before)
            makeDue(issued)
        }
        worker.runOnce()

        val row = deliveries(issued).single()
        assertThat(row["status"]).isEqualTo("FAILED")
        assertThat(row["attempt"]).isEqualTo(6)
        assertThat(row["next_retry_at"]).isNull()
        assertThat(worker.runOnce()).isZero()
        assertThat(receiver.received).hasSize(6)
        assertThat(receiver.received.map { json(it)["eventId"].asText() }.toSet()).containsExactly(row["event_id"] as String)
    }

    @Test
    fun `PAY-12 웹훅 주소가 없는 가맹점은 발송 행을 만들지 않는다`() {
        val issued = merchant(null)
        val p = approve(issued)

        assertApproved(p)
        assertThat(deliveries(issued)).isEmpty()
        val eventId = jdbc.queryForObject(
            "SELECT event_id FROM outbox_event WHERE event_type = 'payment.approved' AND aggregate_key = ?", String::class.java, p.paymentKey,
        )
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM processed_event WHERE consumer_group = 'webhook-sender' AND event_id = ?", Int::class.java, eventId))
            .isEqualTo(1)
    }

    @Test
    fun `PAY-12 설계 6_3의 이벤트만 정해진 항목으로 보낸다`() {
        val issued = merchant(receiver.url)
        val m = issued.merchant.id
        val key = payments.create(issued.merchant, Ulid.next(), command()).paymentKey
        val common = mapOf("merchantId" to m, "paymentKey" to key, "orderNo" to "O-1", "refundKey" to "R-1", "amount" to "5", "feeAmount" to "1", "txHash" to "0xab")
        val settlement = mapOf("merchantId" to m, "settlementId" to 7, "settleDate" to "2026-12-14", "payoutAmount" to "9", "txHash" to "0xcd")
        val sent = mapOf(
            record(EventType.PAYMENT_EXPIRED, key, common) to listOf("paymentKey", "orderNo"),
            record(EventType.REFUND_COMPLETED, key, common) to listOf("refundKey", "paymentKey", "amount", "txHash"),
            record(EventType.REFUND_FAILED, key, common) to listOf("refundKey", "paymentKey", "amount"),
            record(EventType.SETTLEMENT_PAID, m.toString(), settlement) to listOf("settlementId", "settleDate", "payoutAmount", "txHash"),
        )
        record(EventType.PAYMENT_CANCELED, key, common)
        record(EventType.REFUND_ACCEPTED, key, common)
        record(EventType.SETTLEMENT_CONFIRMED, m.toString(), settlement)
        record(EventType.SETTLEMENT_PAYOUT_FAILED, m.toString(), settlement)
        process()

        worker.runOnce()

        val bodies = receiver.received.map(::json)
        assertThat(bodies.associate { it["eventId"].asText() to it["payload"].fieldNames().asSequence().toList() }).isEqualTo(sent)
        assertThat(deliveries(issued).map { it["status"] }.toSet()).containsExactly("DELIVERED")
    }

    @Test
    fun `PAY-12 리다이렉트 응답은 따라가지 않고 실패로 본다`() {
        receiver.respond = { 302 }
        val issued = merchant(receiver.url)
        approve(issued)

        worker.runOnce()

        assertThat(receiver.received.map { it.path }).containsExactly("/webhook")
        val row = deliveries(issued).single()
        assertThat(row["status"]).isEqualTo("PENDING")
        assertThat(row["last_response_code"]).isEqualTo(302)
    }

    @Test
    fun `PAY-12 내부 주소를 막는 설정이면 이미 등록된 내부 주소로도 보내지 않는다`() {
        val issued = merchant(receiver.url)
        approve(issued)
        val strict = WebhookWorker(store, recorded, merchants, WebhookUrlPolicy(allowInternal = false), mapper, Clock.systemUTC())

        try {
            assertThat(strict.runOnce()).isEqualTo(1)
        } finally {
            strict.destroy()
        }

        assertThat(receiver.received).isEmpty()
        val row = deliveries(issued).single()
        assertThat(row["status"]).isEqualTo("PENDING")
        assertThat(row["attempt"]).isEqualTo(1)
        assertThat(row["last_response_code"]).isNull()
    }

    @Test
    fun `PAY-12 워커 여럿이 동시에 돌아도 웹훅마다 한 번만 보낸다`() {
        val issued = merchant(receiver.url)
        val key = payments.create(issued.merchant, Ulid.next(), command()).paymentKey
        val expired = mapOf("merchantId" to issued.merchant.id, "paymentKey" to key, "orderNo" to "O-1")
        val eventIds = (1..20).map { record(EventType.PAYMENT_EXPIRED, key, expired) }
        process()

        concurrently((1..4).toList()) { worker.runOnce() }
        // 잠긴 행을 건너뛴 실행이 있을 수 있어 남은 건을 마저 보낸다.
        while (worker.runOnce() > 0) Unit

        assertThat(receiver.received.map { json(it)["eventId"].asText() }).containsExactlyInAnyOrderElementsOf(eventIds)
        assertThat(deliveries(issued).map { it["status"] to it["attempt"] }.toSet()).containsExactly("DELIVERED" to 1)
    }

    // ---- 도우미 ----

    private fun merchant(webhookUrl: String?): IssuedCredentials =
        merchants.register(NewMerchant("웹훅 가맹점", 100, "0x" + "c7".repeat(20), webhookUrl))

    private fun command() = CreatePaymentCommand("HOOK-" + Ulid.next(), BigInteger.valueOf(25_000_000))

    /** 결제를 만들고 입금해 승인까지 처리한다. */
    private fun approve(issued: IssuedCredentials): PaymentSnapshot {
        val p = payments.create(issued.merchant, Ulid.next(), command())
        anvil.transfer(token, anvil.funder, p.depositAddress, BigInteger.valueOf(25_000_000))
        anvil.mine(CONFIRMATIONS)
        process()
        return p
    }

    private fun process() {
        run {
            repeat(200) { if (scanner.scanOnce() is ScanOutcome.UpToDate) return@run }
            throw AssertionError("스캐너가 따라잡지 못했습니다")
        }
        // payment-matcher가 남긴 payment.approved까지 발행되도록 두 번 돈다.
        repeat(2) {
            while (relay.relayOnce() > 0) Unit
            awaitConsumerIdle(PaymentMatcherConsumer.GROUP, Topics.CHAIN_TRANSFER)
        }
        awaitConsumerIdle(WebhookSenderConsumer.GROUP, Topics.PAYMENT, Topics.SETTLEMENT)
    }

    private fun record(type: EventType, key: String, payload: Map<String, Any>): String =
        TransactionTemplate(transactionManager).execute { events.record(type, key, payload) }!!

    private fun assertApproved(p: PaymentSnapshot) {
        assertThat(jdbc.queryForObject("SELECT status FROM payment WHERE id = ?", String::class.java, p.id)).isEqualTo("APPROVED")
        assertThat(
            jdbc.queryForObject("SELECT COUNT(*) FROM ledger_txn WHERE txn_type = 'PAYMENT_APPROVED' AND ref_type = 'PAYMENT' AND ref_id = ?", Int::class.java, p.id),
        ).isEqualTo(1)
    }

    /** 가맹점이 하는 검증을 그대로 한다. 발급받은 서명 비밀키로 HMAC-SHA256(timestamp + body)을 계산해 비교한다. */
    private fun assertSigned(r: WebhookReceiver.Received, issued: IssuedCredentials) {
        val timestamp = r.headers.getValue("x-stablepg-timestamp")
        assertThat(Duration.between(Instant.ofEpochSecond(timestamp.toLong()), Instant.now()).abs()).isLessThan(Duration.ofMinutes(1))
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(issued.signingSecret.toByteArray(), "HmacSHA256")) }
        val expected = HexFormat.of().formatHex(mac.doFinal(timestamp.toByteArray() + r.body))
        assertThat(r.headers.getValue("x-stablepg-signature")).isEqualTo(expected)
    }

    private fun json(r: WebhookReceiver.Received): JsonNode = mapper.readTree(r.body)

    private fun deliveries(issued: IssuedCredentials): List<Map<String, Any?>> =
        jdbc.queryForList("SELECT * FROM webhook_delivery WHERE merchant_id = ? ORDER BY id", issued.merchant.id)

    private fun makeDue(issued: IssuedCredentials) {
        jdbc.update("UPDATE webhook_delivery SET next_retry_at = ? WHERE merchant_id = ? AND status = 'PENDING'", utcNow().minusSeconds(1), issued.merchant.id)
    }

    private fun assertRetryIn(row: Map<String, Any?>, interval: Duration, before: LocalDateTime) {
        assertThat(row["status"]).isEqualTo("PENDING")
        assertThat(row["next_retry_at"] as LocalDateTime).isBetween(before.plus(interval).minusSeconds(1), utcNow().plus(interval).plusSeconds(1))
    }

    private fun utcNow(): LocalDateTime = LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC)

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(50)
        }
        throw AssertionError("시간 안에 충족되지 않았습니다: $what")
    }
}
