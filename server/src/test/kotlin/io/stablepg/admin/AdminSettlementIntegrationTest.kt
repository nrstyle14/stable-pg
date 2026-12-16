package io.stablepg.admin

import io.stablepg.batch.BatchJobLauncher
import io.stablepg.batch.BatchTrigger
import io.stablepg.ledger.LedgerService
import io.stablepg.merchant.MerchantService
import io.stablepg.support.AdminApi
import io.stablepg.support.IntegrationTestSupport
import io.stablepg.support.SettlementFaults
import io.stablepg.support.SettlementFixtures
import io.stablepg.support.SettlementFixtures.Companion.freshDates
import io.stablepg.support.SettlementFixtures.Companion.kst
import io.stablepg.support.concurrently
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.batch.core.BatchStatus
import org.springframework.batch.core.JobParametersBuilder
import org.springframework.batch.core.StepExecution
import org.springframework.batch.core.repository.JobRepository
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import java.time.LocalDate
import javax.sql.DataSource

/**
 * 백오피스 정산·배치·가맹점 지갑(ADM-06, 07, 09, STL-08). 정산은 백오피스 배치 실행 API로 돌린다.
 * 테스트마다 겹치지 않는 지난 기준일과 새 가맹점을 쓰고, 만든 정산 출금은 테스트 뒤 지운다.
 */
@Import(SettlementFaults::class)
class AdminSettlementIntegrationTest : IntegrationTestSupport() {

    @Autowired lateinit var rest: TestRestTemplate
    @Autowired lateinit var accounts: AdminAccountService
    @Autowired lateinit var merchants: MerchantService
    @Autowired lateinit var ledger: LedgerService
    @Autowired lateinit var faults: SettlementFaults
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var jobRepository: JobRepository
    @Autowired lateinit var dataSource: DataSource
    @Autowired lateinit var transactionManager: PlatformTransactionManager

    private lateinit var api: AdminApi
    private lateinit var operator: AdminApi.Session
    private lateinit var approver: AdminApi.Session
    private lateinit var fx: SettlementFixtures
    private val merchantIds = mutableListOf<Long>()

    @BeforeEach
    fun setUp() {
        api = AdminApi(rest, accounts)
        operator = api.newAdmin(AdminRole.OPERATOR)
        approver = api.newAdmin(AdminRole.APPROVER)
        fx = SettlementFixtures(jdbc, ledger, merchants, transactionManager)
        faults.reset()
    }

    @AfterEach
    fun cleanUp() {
        faults.reset()
        merchantIds.forEach {
            jdbc.update("DELETE w FROM withdrawal w JOIN settlement s ON w.source_type = 'SETTLEMENT' AND w.source_id = s.id WHERE s.merchant_id = ?", it)
        }
        merchantIds.clear()
    }

    @Test
    fun `TC-STL-04 보류 가맹점 C의 정산은 HELD이고 출금이 없으며, 보류 해제를 요청해 승인하면 지급이 진행된다`() {
        val (date) = freshDates()
        val c = merchant(hold = true)
        fx.approved(c, 50 * T, kst(date))

        runSettlement(date)
        val held = settlementOf(c, date)
        assertThat(held["status"]).isEqualTo("HELD")
        assertThat(withdrawals(held.id())).isEmpty()
        assertThat(journals(held.id())).isZero()

        val release = api.post(operator.token, "/admin/v1/settlements/${held.id()}/release")
        assertThat(release.statusCode.value()).isEqualTo(200)
        val approvalId = api.read(release)["approvalId"].asLong()
        // 승인 전에는 그대로다.
        assertThat(settlementOf(c, date)["status"]).isEqualTo("HELD")
        assertThat(withdrawals(held.id())).isEmpty()

        assertThat(api.post(approver.token, "/admin/v1/approvals/$approvalId/approve").statusCode.value()).isEqualTo(200)

        assertThat(settlementOf(c, date)["status"]).isEqualTo("CONFIRMED")
        assertThat(withdrawals(held.id())).containsExactly("REQUESTED")
        assertThat(journals(held.id())).isEqualTo(1)
        assertThat(merchants.findById(c)!!.settlementHold).isFalse()
    }

    @Test
    fun `TC-ADM-07 정산을 보류하고, 해제를 요청해 승인하고, 실패한 지급을 재시도하면 상태가 설계대로 바뀐다`() {
        val (d1, d2) = freshDates(2)
        val m = merchant()
        fx.approved(m, 30 * T, kst(d1))
        fx.approved(m, 40 * T, kst(d2))
        runSettlement(d1)
        val first = settlementOf(m, d1)
        assertThat(first["status"]).isEqualTo("CONFIRMED")

        // 보류: 이미 확정된 정산은 그대로, 이후 정산이 HELD
        val hold = api.post(operator.token, "/admin/v1/settlements/${first.id()}/hold")
        assertThat(hold.statusCode.value()).isEqualTo(200)
        assertThat(api.read(hold)["status"].asText()).isEqualTo("CONFIRMED")
        assertThat(merchants.findById(m)!!.settlementHold).isTrue()
        runSettlement(d2)
        val second = settlementOf(m, d2)
        assertThat(second["status"]).isEqualTo("HELD")

        // 보류 중이 아닌 정산은 해제를 요청할 수 없다.
        assertThat(api.post(operator.token, "/admin/v1/settlements/${first.id()}/release").statusCode.value()).isEqualTo(409)
        val release = api.read(api.post(operator.token, "/admin/v1/settlements/${second.id()}/release"))
        // 같은 정산에 대기 중인 해제 요청이 있으면 다시 요청할 수 없다.
        assertThat(api.post(operator.token, "/admin/v1/settlements/${second.id()}/release").statusCode.value()).isEqualTo(409)
        assertThat(api.post(approver.token, "/admin/v1/approvals/${release["approvalId"].asLong()}/approve").statusCode.value()).isEqualTo(200)
        assertThat(settlementOf(m, d2)["status"]).isEqualTo("CONFIRMED")
        assertThat(withdrawals(second.id())).containsExactly("REQUESTED")

        // 지급 실패 뒤 재시도
        assertThat(api.post(operator.token, "/admin/v1/settlements/${second.id()}/retry-payout").statusCode.value()).isEqualTo(409)
        jdbc.update("UPDATE settlement SET status = 'PAYOUT_FAILED' WHERE id = ?", second.id())
        jdbc.update("UPDATE withdrawal SET status = 'FAILED' WHERE source_type = 'SETTLEMENT' AND source_id = ?", second.id())
        val retry = api.post(operator.token, "/admin/v1/settlements/${second.id()}/retry-payout")
        assertThat(retry.statusCode.value()).isEqualTo(200)
        assertThat(api.read(retry)["status"].asText()).isEqualTo("PAYOUT_REQUESTED")
        assertThat(withdrawals(second.id())).containsExactly("REQUESTED")
        assertThat(journals(second.id())).isEqualTo(2)

        // 목록과 상세
        val list = api.read(api.get(operator.token, "/admin/v1/settlements?merchantId=$m"))["items"]
        assertThat(list.map { it["status"].asText() }).containsExactly("CONFIRMED", "PAYOUT_REQUESTED")
        val detail = api.read(api.get(operator.token, "/admin/v1/settlements/${second.id()}"))
        assertThat(detail["settlement"]["approvedAmount"].asText()).isEqualTo((40 * T).toString())
        assertThat(detail["items"]["items"].size()).isEqualTo(1)
        assertThat(api.read(api.get(operator.token, "/admin/v1/settlements?settleDate=$d2&merchantId=$m"))["items"].map { it["id"].asLong() })
            .containsExactly(second.id())

        val actions = jdbc.queryForList(
            "SELECT action FROM audit_log WHERE target_type = 'SETTLEMENT' AND target_id IN (?, ?) ORDER BY id", String::class.java, first.id(), second.id(),
        )
        assertThat(actions).containsExactly("SETTLEMENT_HOLD", "SETTLEMENT_RELEASE_REQUEST", "SETTLEMENT_RETRY_PAYOUT")
    }

    @Test
    fun `TC-ADM-07 정산 명세의 결제와 환불에 원 결제의 paymentKey가 있다`() {
        val (date) = freshDates()
        val m = merchant()
        val a = fx.approved(m, 30 * T, kst(date))
        val b = fx.approved(m, 40 * T, kst(date))
        val refundId = fx.refunded(b, 10 * T, kst(date))
        runSettlement(date)

        val items = api.read(api.get(operator.token, "/admin/v1/settlements/${settlementOf(m, date).id()}"))["items"]["items"]

        fun key(id: Long) = jdbc.queryForObject("SELECT payment_key FROM payment WHERE id = ?", String::class.java, id)!!
        assertThat(items.map { Triple(it["itemType"].asText(), it["itemId"].asLong(), it["paymentKey"].asText()) }).containsExactlyInAnyOrder(
            Triple("PAYMENT", a.id, key(a.id)), Triple("PAYMENT", b.id, key(b.id)), Triple("REFUND", refundId, key(b.id)),
        )
    }

    @Test
    fun `앞선 해제 승인으로 지급된 정산의 남은 해제 요청을 승인하면 409이고 다시 건 보류는 유지된다`() {
        val (d1, d2) = freshDates(2)
        val m = merchant(hold = true)
        fx.approved(m, 10 * T, kst(d1))
        fx.approved(m, 20 * T, kst(d2))
        runSettlement(d1)
        runSettlement(d2)
        val s1 = settlementOf(m, d1).id()
        val s2 = settlementOf(m, d2).id()
        val r1 = api.read(api.post(operator.token, "/admin/v1/settlements/$s1/release"))["approvalId"].asLong()
        val r2 = api.read(api.post(operator.token, "/admin/v1/settlements/$s2/release"))["approvalId"].asLong()

        assertThat(api.post(approver.token, "/admin/v1/approvals/$r1/approve").statusCode.value()).isEqualTo(200)
        // 가맹점 단위로 풀리므로 둘 다 지급된다.
        assertThat(listOf(settlementOf(m, d1)["status"], settlementOf(m, d2)["status"])).containsOnly("CONFIRMED")
        api.post(operator.token, "/admin/v1/settlements/$s1/hold")

        val stale = api.post(approver.token, "/admin/v1/approvals/$r2/approve")
        assertThat(stale.statusCode.value()).isEqualTo(409)
        assertThat(api.code(stale)).isEqualTo("INVALID_STATUS")
        assertThat(merchants.findById(m)!!.settlementHold).isTrue()
        assertThat(jdbc.queryForObject("SELECT status FROM approval_request WHERE id = ?", String::class.java, r2)).isEqualTo("PENDING")
        // 남은 요청은 반려로 정리한다.
        assertThat(api.post(approver.token, "/admin/v1/approvals/$r2/reject").statusCode.value()).isEqualTo(200)
        assertThat(merchants.findById(m)!!.settlementHold).isTrue()
    }

    @Test
    fun `TC-ADM-08 배치 실행 이력에 시작·종료 시각, 처리 건수, 결과가 나오고 실패한 실행을 재시작하면 완료된다`() {
        val (date) = freshDates()
        val m = merchant()
        fx.approvedMany(m, listOf(1 * T, 2 * T, 3 * T), kst(date))
        faults.failWhen = { _, chunk -> chunk.items.any { it.merchantId == m } }

        val failed = api.post(operator.token, "/admin/v1/batch/jobs/settlementJob/run", """{"base":"$date"}""")
        assertThat(failed.statusCode.value()).isEqualTo(200)
        assertThat(api.read(failed)["status"].asText()).isEqualTo("FAILED")
        val failedId = api.read(failed)["executionId"].asLong()

        val history = api.read(api.get(operator.token, "/admin/v1/batch/executions?jobName=settlementJob&limit=5"))["items"]
        val failedRow = history.first { it["executionId"].asLong() == failedId }
        assertThat(failedRow["status"].asText()).isEqualTo("FAILED")
        assertThat(failedRow["base"].asText()).isEqualTo(date.toString())
        assertThat(failedRow["trigger"].asText()).isEqualTo("MANUAL")
        assertThat(failedRow["requestedBy"].asText()).isEqualTo("ADMIN:${operator.id}")
        assertThat(failedRow["startTime"].isNull).isFalse()
        assertThat(failedRow["endTime"].isNull).isFalse()

        // 진행 중이거나 완료된 실행은 재시작하지 않는다. 없는 실행은 404.
        assertThat(api.post(operator.token, "/admin/v1/batch/executions/999999999/restart").statusCode.value()).isEqualTo(404)

        // 재시작한 사람은 처음 실행한 사람과 따로 남는다.
        val restarted = api.post(approver.token, "/admin/v1/batch/executions/$failedId/restart")
        assertThat(restarted.statusCode.value()).isEqualTo(200)
        val restartedBody = api.read(restarted)
        assertThat(restartedBody["status"].asText()).isEqualTo("COMPLETED")
        val restartedId = restartedBody["executionId"].asLong()

        val after = api.read(api.get(operator.token, "/admin/v1/batch/executions?jobName=settlementJob&limit=5"))["items"]
        val done = after.first { it["executionId"].asLong() == restartedId }
        assertThat(done["status"].asText()).isEqualTo("COMPLETED")
        assertThat(done["base"].asText()).isEqualTo(date.toString())
        assertThat(done["requestedBy"].asText()).isEqualTo("ADMIN:${approver.id}")
        assertThat(done["readCount"].asLong()).isGreaterThan(0)
        assertThat(done["writeCount"].asLong()).isGreaterThan(0)
        assertThat(settlementOf(m, date)["status"]).isEqualTo("CONFIRMED")

        // 완료된 실행은 다시 재시작할 수 없고, 같은 기준일을 rerun 없이 실행해도 거부된다.
        assertThat(api.post(operator.token, "/admin/v1/batch/executions/$restartedId/restart").statusCode.value()).isEqualTo(409)
        assertThat(api.post(operator.token, "/admin/v1/batch/jobs/settlementJob/run", """{"base":"$date"}""").statusCode.value()).isEqualTo(409)
        assertThat(api.post(operator.token, "/admin/v1/batch/jobs/noSuchJob/run", """{"base":"$date"}""").statusCode.value()).isEqualTo(404)
        assertThat(api.post(operator.token, "/admin/v1/batch/jobs/settlementJob/run", """{"base":"not-a-date"}""").statusCode.value()).isEqualTo(400)

        val audits = jdbc.queryForList(
            "SELECT action FROM audit_log WHERE target_type = 'BATCH' AND target_id IN (?, ?) ORDER BY id", String::class.java, failedId, restartedId,
        )
        assertThat(audits).containsExactly("BATCH_RUN", "BATCH_RESTART")
    }

    @Test
    fun `TC-ADM-08 서버가 죽어 멈춘 실행을 승인자가 정리하면 FAILED가 되고 재시작하면 완료된다`() {
        val (date) = freshDates()
        val m = merchant()
        fx.approved(m, 5 * T, kst(date))
        val stale = jobRepository.createJobExecution(
            "settlementJob",
            JobParametersBuilder()
                .addString("settleDate", date.toString(), true)
                .addString(BatchJobLauncher.TRIGGER, BatchTrigger.SCHEDULE.name, false)
                .toJobParameters(),
        )
        jobRepository.add(StepExecution("prepareStep", stale).apply { status = BatchStatus.STARTED })
        val abandon = "/admin/v1/batch/executions/${stale.id}/abandon"

        assertThat(api.post(operator.token, "/admin/v1/batch/executions/${stale.id}/restart").statusCode.value()).isEqualTo(409)
        assertThat(api.post(operator.token, abandon).statusCode.value()).isEqualTo(403)
        assertThat(api.post(approver.token, "/admin/v1/batch/executions/999999999/abandon").statusCode.value()).isEqualTo(404)
        // 같은 기준값의 잠금을 쥔 실행이 있으면 살아 있는 실행이라 정리하지 않는다.
        dataSource.connection.use { other ->
            other.createStatement().use { it.execute("SELECT GET_LOCK('stablepg.batch:settlementJob|$date', 0)") }
            assertThat(api.post(approver.token, abandon).statusCode.value()).isEqualTo(409)
            other.createStatement().use { it.execute("SELECT RELEASE_LOCK('stablepg.batch:settlementJob|$date')") }
        }

        val done = api.post(approver.token, abandon)
        assertThat(done.statusCode.value()).describedAs(done.body).isEqualTo(200)
        assertThat(api.read(done)["status"].asText()).isEqualTo("FAILED")
        assertThat(jdbc.queryForObject("SELECT STATUS FROM BATCH_STEP_EXECUTION WHERE JOB_EXECUTION_ID = ?", String::class.java, stale.id)).isEqualTo("FAILED")
        assertThat(api.post(approver.token, abandon).statusCode.value()).isEqualTo(409)
        assertThat(jdbc.queryForList("SELECT actor_id FROM audit_log WHERE action = 'BATCH_ABANDON' AND target_id = ?", Long::class.java, stale.id))
            .containsExactly(approver.id)

        val restarted = api.post(operator.token, "/admin/v1/batch/executions/${stale.id}/restart")
        assertThat(api.read(restarted)["status"].asText()).isEqualTo("COMPLETED")
        assertThat(settlementOf(m, date)["status"]).isEqualTo("CONFIRMED")
    }

    @Test
    fun `TC-ADM-07 같은 정산의 해제 요청과 지급 재시도가 동시에 들어와도 한 번만 반영되고 나머지는 409`() {
        val (date) = freshDates()
        val m = merchant(hold = true)
        fx.approved(m, 10 * T, kst(date))
        runSettlement(date)
        val id = settlementOf(m, date).id()
        val tokens = listOf(operator.token, approver.token, operator.token, approver.token)

        val releases = concurrently(tokens) { api.post(it, "/admin/v1/settlements/$id/release") }
        assertThat(releases.map { it.statusCode.value() }).containsExactlyInAnyOrder(200, 409, 409, 409)
        assertThat(releases.filter { it.statusCode.value() == 409 }.map { api.code(it) }).containsOnly("INVALID_STATUS")
        val approvalId = jdbc.queryForObject("SELECT id FROM approval_request WHERE action_type = 'SETTLEMENT_RELEASE' AND target_id = ?", Long::class.java, id)
        val another = api.newAdmin(AdminRole.APPROVER)
        // 반려로 끝난 요청은 다음 요청을 막지 않는다.
        assertThat(api.post(another.token, "/admin/v1/approvals/$approvalId/reject").statusCode.value()).isEqualTo(200)
        val again = api.read(api.post(operator.token, "/admin/v1/settlements/$id/release"))["approvalId"].asLong()
        assertThat(api.post(another.token, "/admin/v1/approvals/$again/approve").statusCode.value()).isEqualTo(200)

        jdbc.update("UPDATE settlement SET status = 'PAYOUT_FAILED' WHERE id = ?", id)
        jdbc.update("UPDATE withdrawal SET status = 'FAILED' WHERE source_type = 'SETTLEMENT' AND source_id = ?", id)
        val retries = concurrently(tokens) { api.post(it, "/admin/v1/settlements/$id/retry-payout") }
        assertThat(retries.map { it.statusCode.value() }).containsExactlyInAnyOrder(200, 409, 409, 409)
        assertThat(retries.filter { it.statusCode.value() == 409 }.map { api.code(it) }).containsOnly("INVALID_STATUS")
        assertThat(withdrawals(id)).containsExactly("REQUESTED")
        assertThat(journals(id)).isEqualTo(2)
    }

    @Test
    fun `TC-ADM-09 정산 지갑 변경을 요청하면 승인 전 정산은 기존 주소로, 승인 후 정산은 새 주소로 지급한다`() {
        val (d1, d2) = freshDates(2)
        val oldAddress = SettlementFixtures.randomAddress()
        val newAddress = SettlementFixtures.randomAddress()
        val m = merchant(address = oldAddress)
        fx.approved(m, 10 * T, kst(d1))
        fx.approved(m, 20 * T, kst(d2))

        val requested = api.post(operator.token, "/admin/v1/merchants/$m/settlement-address", """{"settlementAddress":"${newAddress.uppercase().replace("0X", "0x")}"}""")
        assertThat(requested.statusCode.value()).isEqualTo(200)
        val approvalId = api.read(requested)["approvalId"].asLong()
        assertThat(merchants.findById(m)!!.settlementAddress).isEqualTo(oldAddress)

        runSettlement(d1)
        assertThat(withdrawalAddress(settlementOf(m, d1).id())).isEqualTo(oldAddress)

        assertThat(api.post(approver.token, "/admin/v1/approvals/$approvalId/approve").statusCode.value()).isEqualTo(200)
        assertThat(merchants.findById(m)!!.settlementAddress).isEqualTo(newAddress)

        runSettlement(d2)
        assertThat(withdrawalAddress(settlementOf(m, d2).id())).isEqualTo(newAddress)

        // 주소 형식이나 받을 수 없는 주소는 요청 때 400
        assertThat(api.post(operator.token, "/admin/v1/merchants/$m/settlement-address", """{"settlementAddress":"0x1234"}""").statusCode.value()).isEqualTo(400)
        assertThat(api.post(operator.token, "/admin/v1/merchants/$m/settlement-address", """{"settlementAddress":"0x${"00".repeat(20)}"}""").statusCode.value()).isEqualTo(400)
    }

    // ---- 도우미 ----

    private fun merchant(hold: Boolean = false, address: String = SettlementFixtures.randomAddress()): Long =
        fx.merchant(feeBps = 100, hold = hold, address = address).also { merchantIds += it }

    private fun runSettlement(date: LocalDate) {
        val r = api.post(operator.token, "/admin/v1/batch/jobs/settlementJob/run", """{"base":"$date"}""")
        check(r.statusCode.value() == 200 && api.read(r)["status"].asText() == "COMPLETED") { "정산 실행 실패: ${r.statusCode} ${r.body}" }
    }

    private fun settlementOf(merchantId: Long, date: LocalDate): Map<String, Any?> =
        jdbc.queryForMap("SELECT * FROM settlement WHERE merchant_id = ? AND settle_date = ?", merchantId, date)

    private fun Map<String, Any?>.id(): Long = this["id"] as Long

    private fun withdrawals(settlementId: Long): List<String> =
        jdbc.queryForList("SELECT status FROM withdrawal WHERE source_type = 'SETTLEMENT' AND source_id = ?", String::class.java, settlementId)

    private fun withdrawalAddress(settlementId: Long): String =
        jdbc.queryForObject("SELECT to_address FROM withdrawal WHERE source_type = 'SETTLEMENT' AND source_id = ?", String::class.java, settlementId)!!

    private fun journals(settlementId: Long): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM ledger_txn WHERE txn_type = 'SETTLEMENT_CONFIRMED' AND ref_type = 'SETTLEMENT' AND ref_id = ?", Int::class.java, settlementId,
    )!!

    companion object {
        private const val T = 1_000_000L
    }
}
