package io.stablepg.stat

import io.stablepg.common.Ulid
import io.stablepg.event.EventEnvelope
import io.stablepg.event.EventType
import io.stablepg.event.OutboxRelay
import io.stablepg.event.Topics
import io.stablepg.merchant.MerchantService
import io.stablepg.merchant.MerchantView
import io.stablepg.merchant.NewMerchant
import io.stablepg.payment.CreatePaymentCommand
import io.stablepg.payment.PaymentMatcherConsumer
import io.stablepg.payment.PaymentService
import io.stablepg.payment.PaymentSnapshot
import io.stablepg.refund.RefundCommand
import io.stablepg.refund.RefundService
import io.stablepg.support.WithdrawalChainSupport
import org.apache.kafka.clients.producer.ProducerRecord
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.kafka.core.KafkaTemplate
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

/**
 * stat-aggregator의 증분 갱신(AGG-01). 승인, 환불, 리오그를 로컬 EVM 노드에서 실제 경로로 일으킨다.
 * 값은 날짜와 관계없이 가맹점 합계로 본다. 테스트가 자정을 걸쳐도 같은 값이 나온다.
 */
class StatAggregatorChainTest : WithdrawalChainSupport() {

    @Autowired internal lateinit var relay: OutboxRelay
    @Autowired internal lateinit var payments: PaymentService
    @Autowired lateinit var refunds: RefundService
    @Autowired lateinit var merchants: MerchantService
    @Autowired lateinit var kafkaTemplate: KafkaTemplate<String, String>
    @Autowired lateinit var mapper: com.fasterxml.jackson.databind.ObjectMapper

    private lateinit var merchant: MerchantView

    @BeforeEach
    fun setUp() {
        merchant = merchants.register(NewMerchant("집계 가맹점", 100, "0x" + "d9".repeat(20))).merchant
        anvil.mint(token, anvil.funder, BigInteger.TEN.pow(15))
        process()
    }

    @Test
    fun `AGG-01 승인과 환불 완료가 오늘 집계에 더해지고 수수료는 환급분만큼 줄어든다`() {
        fundVault(100_000_000)
        val p = approve(25_000_000)
        approve(10_000_000)
        assertThat(stat()).isEqualTo(listOf<Long>(2, 35_000_000, 0, 0, 350_000))

        refunds.request(merchant.id, Ulid.next(), RefundCommand(p.paymentKey, BigInteger.valueOf(5_000_000), randomAddress()))
        settleAll(newWorker())
        process()

        assertThat(stat()).isEqualTo(listOf<Long>(2, 35_000_000, 1, 5_000_000, 300_000))
        // 승인·완료 시각은 분개 시각과 같다. 다르면 자정 경계에서 집계 검증이 실패한다.
        assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment p JOIN ledger_txn t ON t.ref_type = 'PAYMENT' AND t.ref_id = p.id AND t.txn_type = 'PAYMENT_APPROVED' " +
                    "WHERE p.merchant_id = ? AND p.approved_at = t.created_at",
                Int::class.java, merchant.id,
            ),
        ).isEqualTo(2)
        assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM refund r JOIN ledger_txn t ON t.ref_type = 'REFUND' AND t.ref_id = r.id AND t.txn_type = 'REFUND_COMPLETED' " +
                    "WHERE r.merchant_id = ? AND r.completed_at = t.created_at",
                Int::class.java, merchant.id,
            ),
        ).isEqualTo(1)
    }

    @Test
    fun `AGG-01 리오그로 승인이 되돌려지면 더했던 값을 뺀다`() {
        approve(10_000_000)
        val p = payments.create(merchant, Ulid.next(), command(25_000_000))
        val snapshot = anvil.snapshot()
        deposit(p, 25_000_000)
        assertThat(stat()).isEqualTo(listOf<Long>(2, 35_000_000, 0, 0, 350_000))

        val before = anvil.blockNumber()
        anvil.revert(snapshot)
        anvil.shiftNextBlockTime(3_000)
        anvil.mine((before - anvil.blockNumber()).toInt() + 2)
        process()

        assertThat(stat()).isEqualTo(listOf<Long>(1, 10_000_000, 0, 0, 100_000))
    }

    @Test
    fun `AGG-01 같은 이벤트를 여러 번 받아도 한 번만 더하고, 지난 날의 이벤트는 확정된 집계에 더하지 않는다`() {
        val p = payments.create(merchant, Ulid.next(), command(25_000_000))
        val yesterday = LocalDate.now(DefaultDailyStatService.KST).minusDays(1)
        jdbc.update("INSERT INTO daily_merchant_stat VALUES (?, ?, 3, 300, 0, 0, 3)", yesterday, merchant.id)
        val eventId = java.util.UUID.randomUUID().toString()
        repeat(3) { send(p, eventId, Instant.now()) }
        send(p, java.util.UUID.randomUUID().toString(), Instant.now().minus(Duration.ofDays(1)))
        process()

        val rows = jdbc.queryForList("SELECT stat_date, approved_count FROM daily_merchant_stat WHERE merchant_id = ? ORDER BY stat_date", merchant.id)
        assertThat(rows.map { it["approved_count"] }).containsExactly(3L, 1L)
    }

    // ---- 도우미 ----

    private fun command(amount: Long) = CreatePaymentCommand("STAT-" + Ulid.next(), BigInteger.valueOf(amount))

    private fun approve(amount: Long): PaymentSnapshot = payments.create(merchant, Ulid.next(), command(amount)).also { deposit(it, amount) }

    private fun deposit(p: PaymentSnapshot, amount: Long) {
        anvil.transfer(token, anvil.funder, p.depositAddress, BigInteger.valueOf(amount))
        anvil.mine(CONFIRMATIONS)
        process()
    }

    private fun send(p: PaymentSnapshot, eventId: String, at: Instant) {
        val payload = mapOf(
            "merchantId" to merchant.id, "paymentKey" to p.paymentKey, "orderNo" to p.orderNo, "amount" to "25000000", "feeAmount" to "250000",
            "txHash" to "0x" + "ab".repeat(32), "approvedAt" to EventEnvelope.display(at),
        )
        val json = EventEnvelope.of(eventId, EventType.PAYMENT_APPROVED, Instant.now(), p.paymentKey, mapper.valueToTree(payload)).toJson(mapper)
        kafkaTemplate.send(ProducerRecord(Topics.PAYMENT, p.paymentKey, json)).get()
    }

    private fun process() {
        catchUp()
        repeat(2) {
            while (relay.relayOnce() > 0) Unit
            awaitConsumerIdle(PaymentMatcherConsumer.GROUP, Topics.CHAIN_TRANSFER)
        }
        awaitConsumerIdle(StatAggregatorConsumer.GROUP, Topics.PAYMENT)
    }

    private fun stat(): List<Long> = jdbc.queryForMap(
        "SELECT SUM(approved_count) a, SUM(approved_amount) b, SUM(refunded_count) c, SUM(refunded_amount) d, SUM(fee_amount) e " +
            "FROM daily_merchant_stat WHERE merchant_id = ?",
        merchant.id,
    ).values.map { (it as BigDecimal).longValueExact() }
}
