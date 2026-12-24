package io.stablepg.settlement

import com.fasterxml.jackson.databind.ObjectMapper
import io.stablepg.event.EventEnvelope
import io.stablepg.event.EventType
import io.stablepg.event.Topics
import io.stablepg.merchant.MerchantService
import io.stablepg.merchant.NewMerchant
import io.stablepg.reconciliation.MismatchService
import io.stablepg.reconciliation.MismatchType
import io.stablepg.reconciliation.NewMismatch
import io.stablepg.support.IntegrationTestSupport
import io.stablepg.support.SettlementFixtures
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.kafka.support.Acknowledgment
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigInteger
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID

/** SETTLEMENT_AUTO_HOLD 기본값(false)에서는 settlement-holder가 불일치 이벤트를 받아도 보류하지 않는다. */
class SettlementHolderDisabledIntegrationTest : IntegrationTestSupport() {

    @Autowired internal lateinit var holder: SettlementHolderConsumer
    @Autowired lateinit var mismatches: MismatchService
    @Autowired lateinit var merchants: MerchantService
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var mapper: ObjectMapper
    @Autowired lateinit var transactionManager: PlatformTransactionManager

    @Test
    fun `TC-STL-05 자동 보류가 꺼져 있으면 미해결 불일치가 생겨도 보류하지 않는다`() {
        val m = merchants.register(NewMerchant("보류 꺼짐 가맹점", 100, SettlementFixtures.randomAddress())).merchant.id
        val mismatchId = TransactionTemplate(transactionManager).execute {
            mismatches.open(NewMismatch(MismatchType.UNDERPAYMENT, "transfer:${UUID.randomUUID()}", m, null, null, BigInteger.ONE))
        }!!.id
        val row = jdbc.queryForMap(
            "SELECT event_id, aggregate_key, payload, created_at FROM outbox_event WHERE event_type = 'mismatch.opened' AND JSON_EXTRACT(payload, '$.mismatchId') = ?",
            mismatchId,
        )
        val envelope = EventEnvelope.of(
            row["event_id"] as String, EventType.MISMATCH_OPENED, (row["created_at"] as LocalDateTime).toInstant(ZoneOffset.UTC),
            row["aggregate_key"] as String, mapper.readTree(row["payload"] as String),
        )

        assertThat(holder.consume(ConsumerRecord(Topics.RECON, 0, 0L, envelope.aggregateKey, envelope.toJson(mapper)), Acknowledgment { })).isTrue()

        assertThat(merchants.findById(m)!!.settlementHold).isFalse()
    }
}
