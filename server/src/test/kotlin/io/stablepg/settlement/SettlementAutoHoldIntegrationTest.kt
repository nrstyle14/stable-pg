package io.stablepg.settlement

import com.fasterxml.jackson.databind.ObjectMapper
import io.stablepg.admin.AdminAccountService
import io.stablepg.admin.AdminRole
import io.stablepg.batch.BatchJobLauncher
import io.stablepg.batch.BatchTrigger
import io.stablepg.event.EventEnvelope
import io.stablepg.event.EventType
import io.stablepg.event.Topics
import io.stablepg.ledger.LedgerService
import io.stablepg.merchant.MerchantService
import io.stablepg.reconciliation.MismatchResolutionService
import io.stablepg.reconciliation.MismatchService
import io.stablepg.reconciliation.MismatchType
import io.stablepg.reconciliation.NewMismatch
import io.stablepg.reconciliation.ResolutionType
import io.stablepg.reconciliation.ResolveMismatchCommand
import io.stablepg.support.AdminApi
import io.stablepg.support.IntegrationTestSupport
import io.stablepg.support.SettlementFixtures
import io.stablepg.support.SettlementFixtures.Companion.freshDates
import io.stablepg.support.SettlementFixtures.Companion.kst
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.kafka.support.Acknowledgment
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigInteger
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * settlement-holder 컨슈머와 자동 보류(STL-09). 이 클래스만 SETTLEMENT_AUTO_HOLD를 켠 별도 컨텍스트로 띄운다.
 *
 * 캐시된 다른 테스트 컨텍스트(자동 보류 꺼짐)의 settlement-holder도 같은 컨슈머 그룹으로 떠 있어 Kafka로 보내면
 * 어느 쪽이 받을지 정해지지 않는다. 그래서 리스너를 띄우지 않고, outbox 행을 릴레이가 보내는 것과 같은 메시지로 만들어
 * 리스너 메서드에 직접 넣는다. Kafka 전달 자체는 TC-EVT-01~05가 확인한다.
 */
@TestPropertySource(properties = ["stablepg.settlement.auto-hold=true", "stablepg.consumers.auto-startup=false"])
class SettlementAutoHoldIntegrationTest : IntegrationTestSupport() {

    @Autowired internal lateinit var holder: SettlementHolderConsumer
    @Autowired lateinit var mismatches: MismatchService
    @Autowired lateinit var resolution: MismatchResolutionService
    @Autowired lateinit var merchants: MerchantService
    @Autowired lateinit var settlements: SettlementService
    @Autowired lateinit var launcher: BatchJobLauncher
    @Autowired lateinit var ledger: LedgerService
    @Autowired lateinit var accounts: AdminAccountService
    @Autowired lateinit var rest: TestRestTemplate
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var mapper: ObjectMapper
    @Autowired lateinit var transactionManager: PlatformTransactionManager

    private lateinit var fx: SettlementFixtures
    private lateinit var api: AdminApi
    private val merchantIds = mutableListOf<Long>()

    @BeforeEach
    fun setUp() {
        fx = SettlementFixtures(jdbc, ledger, merchants, transactionManager)
        api = AdminApi(rest, accounts)
    }

    @AfterEach
    fun cleanUp() {
        merchantIds.forEach {
            jdbc.update("DELETE w FROM withdrawal w JOIN settlement s ON w.source_type = 'SETTLEMENT' AND w.source_id = s.id WHERE s.merchant_id = ?", it)
        }
        merchantIds.clear()
    }

    @Test
    fun `TC-STL-05 자동 보류를 켜고 미해결 불일치가 있는 가맹점의 정산을 실행하면 HELD이고, 불일치를 해결한 뒤 해제 승인을 받으면 지급된다`() {
        val (date) = freshDates()
        val m = merchant()
        val other = merchant()
        fx.approved(m, 50 * T, kst(date))
        fx.approved(other, 50 * T, kst(date))

        val mismatchId = openMismatch(m)
        deliverOpened(mismatchId)
        assertThat(merchants.findById(m)!!.settlementHold).isTrue()
        assertThat(merchants.findById(other)!!.settlementHold).isFalse()

        runSettlement(date)
        val held = settlementOf(m, date)
        assertThat(held.status).isEqualTo(SettlementStatus.HELD)
        assertThat(withdrawals(held.id)).isEmpty()
        assertThat(journals(held.id)).isZero()
        // 불일치가 없는 가맹점은 영향이 없다.
        assertThat(settlementOf(other, date).status).isEqualTo(SettlementStatus.CONFIRMED)

        // 불일치를 해결해도 보류는 자동으로 풀리지 않는다(해제는 승인 절차).
        resolution.assign(mismatchId, "ops")
        resolution.resolve(mismatchId, ResolveMismatchCommand(ResolutionType.NO_ACTION, "가맹점 확인 완료"))
        assertThat(merchants.findById(m)!!.settlementHold).isTrue()
        assertThat(settlementOf(m, date).status).isEqualTo(SettlementStatus.HELD)

        val operator = api.newAdmin(AdminRole.OPERATOR)
        val approver = api.newAdmin(AdminRole.APPROVER)
        val release = api.post(operator.token, "/admin/v1/settlements/${held.id}/release")
        assertThat(release.statusCode.value()).isEqualTo(200)
        val approvalId = api.read(release)["approvalId"].asLong()
        assertThat(api.post(approver.token, "/admin/v1/approvals/$approvalId/approve").statusCode.value()).isEqualTo(200)

        assertThat(settlementOf(m, date).status).isEqualTo(SettlementStatus.CONFIRMED)
        assertThat(withdrawals(held.id)).containsExactly("REQUESTED")
        assertThat(journals(held.id)).isEqualTo(1)
        assertThat(merchants.findById(m)!!.settlementHold).isFalse()
    }

    @Test
    fun `TC-STL-05 다른 불일치가 남아 있으면 해제 승인을 거절하고, 모두 해결한 뒤 승인하면 지급된다`() {
        val (date) = freshDates()
        val m = merchant()
        fx.approved(m, 50 * T, kst(date))
        val first = openMismatch(m)
        deliverOpened(first)
        // 두 번째 불일치는 이미 보류된 뒤에 열려 보류 플래그를 바꾸지 않는다.
        val second = openMismatch(m)
        deliverOpened(second)
        runSettlement(date)
        val held = settlementOf(m, date)
        assertThat(held.status).isEqualTo(SettlementStatus.HELD)

        resolution.assign(first, "ops")
        resolution.resolve(first, ResolveMismatchCommand(ResolutionType.NO_ACTION, "첫 불일치만 해결"))
        val operator = api.newAdmin(AdminRole.OPERATOR)
        val approver = api.newAdmin(AdminRole.APPROVER)
        val rejected = api.post(operator.token, "/admin/v1/settlements/${held.id}/release")
        val rejectedId = api.read(rejected)["approvalId"].asLong()
        val refused = api.post(approver.token, "/admin/v1/approvals/$rejectedId/approve")

        assertThat(refused.statusCode.value()).isEqualTo(409)
        assertThat(api.read(refused)["code"].asText()).isEqualTo("INVALID_STATUS")
        assertThat(merchants.findById(m)!!.settlementHold).isTrue()
        assertThat(settlementOf(m, date).status).isEqualTo(SettlementStatus.HELD)
        assertThat(withdrawals(held.id)).isEmpty()

        resolution.assign(second, "ops")
        resolution.resolve(second, ResolveMismatchCommand(ResolutionType.NO_ACTION, "남은 불일치 해결"))
        assertThat(api.post(approver.token, "/admin/v1/approvals/$rejectedId/approve").statusCode.value()).isEqualTo(200)

        assertThat(settlementOf(m, date).status).isEqualTo(SettlementStatus.CONFIRMED)
        assertThat(withdrawals(held.id)).containsExactly("REQUESTED")
        assertThat(merchants.findById(m)!!.settlementHold).isFalse()
    }

    @Test
    fun `TC-STL-05 같은 mismatch_opened를 두 번 받아도 한 번만 처리한다`() {
        val m = merchant()
        val mismatchId = openMismatch(m)
        val record = openedRecord(mismatchId)
        holder.onMessage(record, NO_ACK)
        holder.onMessage(record, NO_ACK)
        assertThat(merchants.findById(m)!!.settlementHold).isTrue()
        assertThat(processed(record)).isEqualTo(1)
    }

    @Test
    fun `이벤트가 늦게 와서 그 사이 불일치가 해결됐으면 보류하지 않는다`() {
        val m = merchant()
        val mismatchId = openMismatch(m)
        resolution.assign(mismatchId, "ops")
        resolution.resolve(mismatchId, ResolveMismatchCommand(ResolutionType.NO_ACTION, "먼저 해결"))

        deliverOpened(mismatchId)

        assertThat(merchants.findById(m)!!.settlementHold).isFalse()
    }

    @Test
    fun `가맹점을 모르는 불일치는 보류할 가맹점이 없어 건너뛴다`() {
        val mismatchId = tx().execute {
            mismatches.open(NewMismatch(MismatchType.UNDETECTED_DEPOSIT, "address:0x${"ab".repeat(20)}:${UUID.randomUUID()}".take(100), null, null, null, BigInteger.TEN))
        }!!.id
        val record = openedRecord(mismatchId)

        assertThat(holder.consume(record, NO_ACK)).isTrue()
        assertThat(processed(record)).isEqualTo(1)
    }

    // ---- 도우미 ----

    private fun merchant(): Long = fx.merchant(feeBps = 100).also(merchantIds::add)

    private fun tx() = TransactionTemplate(transactionManager)

    private fun openMismatch(merchantId: Long): Long = tx().execute {
        mismatches.open(NewMismatch(MismatchType.UNDERPAYMENT, "transfer:${UUID.randomUUID()}", merchantId, null, null, BigInteger.ONE))
    }!!.id

    private fun deliverOpened(mismatchId: Long) = holder.onMessage(openedRecord(mismatchId), NO_ACK)

    /** 릴레이(OutboxRelay)가 보내는 것과 같은 키와 본문의 메시지. */
    private fun openedRecord(mismatchId: Long): ConsumerRecord<String, String> {
        val row = jdbc.queryForMap(
            "SELECT event_id, aggregate_key, payload, created_at FROM outbox_event WHERE event_type = 'mismatch.opened' " +
                "AND JSON_EXTRACT(payload, '$.mismatchId') = ?",
            mismatchId,
        )
        val envelope = EventEnvelope.of(
            row["event_id"] as String, EventType.MISMATCH_OPENED, (row["created_at"] as LocalDateTime).toInstant(ZoneOffset.UTC),
            row["aggregate_key"] as String, mapper.readTree(row["payload"] as String),
        )
        return ConsumerRecord(Topics.RECON, 0, 0L, envelope.aggregateKey, envelope.toJson(mapper))
    }

    private fun processed(record: ConsumerRecord<String, String>): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM processed_event WHERE consumer_group = ? AND event_id = ?", Int::class.java,
        SettlementHolderConsumer.GROUP, mapper.readTree(record.value())["eventId"].asText(),
    )!!

    private fun runSettlement(date: LocalDate) {
        launcher.launch("settlementJob", date.toString(), BatchTrigger.MANUAL)
    }

    private fun settlementOf(merchantId: Long, date: LocalDate): SettlementView =
        settlements.findByDate(date, 0, 10_000).single { it.merchantId == merchantId }

    private fun withdrawals(settlementId: Long): List<String> =
        jdbc.queryForList("SELECT status FROM withdrawal WHERE source_type = 'SETTLEMENT' AND source_id = ?", String::class.java, settlementId)

    private fun journals(settlementId: Long): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM ledger_txn WHERE txn_type = 'SETTLEMENT_CONFIRMED' AND ref_type = 'SETTLEMENT' AND ref_id = ?", Int::class.java, settlementId,
    )!!

    companion object {
        private const val T = 1_000_000L
        private val NO_ACK = Acknowledgment { }
    }
}
