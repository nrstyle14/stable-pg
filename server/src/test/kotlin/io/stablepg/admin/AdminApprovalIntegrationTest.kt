package io.stablepg.admin

import io.stablepg.common.Ulid
import io.stablepg.merchant.MerchantService
import io.stablepg.merchant.NewMerchant
import io.stablepg.support.AdminApi
import io.stablepg.support.IntegrationTestSupport
import io.stablepg.support.SettlementFaults
import io.stablepg.support.SettlementFixtures
import io.stablepg.support.SignedApiClient
import io.stablepg.support.concurrently
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.context.annotation.Import
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import java.math.BigDecimal
import java.math.BigInteger

/**
 * 환불 승인 통제(PAY-10)와 승인 흐름(ADM-04). 승인 기준 금액은 테스트 설정의 REFUND_APPROVAL_AMOUNT(1,000,000,000),
 * 반복 건수 기준은 기본값(60분 안에 5건)이다. 출금 워커는 돌리지 않고, 만든 출금은 테스트 뒤 지운다.
 */
@Import(SettlementFaults::class)
class AdminApprovalIntegrationTest : IntegrationTestSupport() {

    @Autowired lateinit var rest: TestRestTemplate
    @Autowired lateinit var accounts: AdminAccountService
    @Autowired lateinit var merchants: MerchantService
    @Autowired lateinit var jdbc: JdbcTemplate

    private lateinit var api: AdminApi
    private lateinit var operator: AdminApi.Session
    private lateinit var approver: AdminApi.Session
    private lateinit var approver2: AdminApi.Session
    private var merchantId = 0L
    private lateinit var client: SignedApiClient

    @BeforeEach
    fun setUp() {
        api = AdminApi(rest, accounts)
        operator = api.newAdmin(AdminRole.OPERATOR)
        approver = api.newAdmin(AdminRole.APPROVER)
        approver2 = api.newAdmin(AdminRole.APPROVER)
        val issued = merchants.register(NewMerchant("승인 가맹점", 100, SettlementFixtures.randomAddress()))
        merchantId = issued.merchant.id
        client = SignedApiClient(rest, issued)
    }

    @AfterEach
    fun cleanUp() {
        jdbc.update("DELETE w FROM withdrawal w JOIN refund r ON w.source_type = 'REFUND' AND w.source_id = r.id WHERE r.merchant_id = ?", merchantId)
    }

    @Test
    fun `TC-REF-07 승인 기준 금액 이상을 환불 요청하면 PENDING_APPROVAL, 출금과 분개 없음, 승인 요청 1건, 한도는 예약`() {
        val p = approved(LIMIT * 2)
        val response = merchantRefund(p, LIMIT)

        assertThat(response.statusCode.value()).isEqualTo(202)
        val body = api.read(response)
        assertThat(body["status"].asText()).isEqualTo("PENDING_APPROVAL")
        val refundId = refundId(body["refundKey"].asText())
        assertThat(withdrawals(refundId)).isEmpty()
        assertThat(journals(refundId)).isZero()
        assertThat(outbox(p.key)).isZero()
        assertThat(reserved(p.id)).isEqualTo(BigInteger.valueOf(LIMIT))
        val approvals = approvalsOf(refundId)
        assertThat(approvals).hasSize(1)
        assertThat(approvals.single()["action_type"]).isEqualTo("REFUND")
        assertThat(approvals.single()["status"]).isEqualTo("PENDING")
        assertThat(approvals.single()["requested_by"]).isEqualTo(0L)
        assertThat(api.read(api.get(approver.token, "/admin/v1/approvals?limit=200"))["items"].map { it["targetId"].asLong() }).contains(refundId)

        // 기준 금액 바로 아래는 통제 대상이 아니다.
        val small = merchantRefund(approved(LIMIT), LIMIT - 1)
        assertThat(api.read(small)["status"].asText()).isEqualTo("SENDING")
    }

    @Test
    fun `TC-REF-08 같은 가맹점이 60분 안에 여섯 번째 환불을 요청하면 여섯 번째만 PENDING_APPROVAL`() {
        val p = approved(1_000)
        val statuses = (1..6).map { api.read(merchantRefund(p, 10))["status"].asText() }

        assertThat(statuses.take(5)).containsOnly("SENDING")
        assertThat(statuses[5]).isEqualTo("PENDING_APPROVAL")
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM approval_request a JOIN refund r ON a.target_id = r.id WHERE a.target_type = 'REFUND' AND r.merchant_id = ?", Int::class.java, merchantId))
            .isEqualTo(1)
        val control = jdbc.queryForObject(
            "SELECT JSON_UNQUOTE(JSON_EXTRACT(a.payload, '$.control')) FROM approval_request a JOIN refund r ON a.target_id = r.id WHERE a.target_type = 'REFUND' AND r.merchant_id = ?",
            String::class.java, merchantId,
        )
        assertThat(control).isEqualTo("COUNT")
    }

    @Test
    fun `TC-REF-08 서로 다른 결제의 환불 8건이 동시에 들어와도 5건만 바로 전송하고 나머지는 PENDING_APPROVAL`() {
        val payments = (1..8).map { approved(1_000) }

        val statuses = concurrently(payments) { p -> api.read(merchantRefund(p, 10))["status"].asText() }

        assertThat(statuses.groupingBy { it }.eachCount()).isEqualTo(mapOf("SENDING" to 5, "PENDING_APPROVAL" to 3))
    }

    @Test
    fun `TC-REF-09 대기 환불을 승인하면 SENDING으로 진행하고, 다른 건을 반려하면 REJECTED와 예약 한도 복구`() {
        val p = approved(LIMIT * 3)
        val first = api.read(merchantRefund(p, LIMIT))
        val second = api.read(merchantRefund(p, LIMIT))
        val firstId = refundId(first["refundKey"].asText())
        val secondId = refundId(second["refundKey"].asText())
        assertThat(reserved(p.id)).isEqualTo(BigInteger.valueOf(LIMIT * 2))

        val approve = api.post(approver.token, "/admin/v1/approvals/${approvalsOf(firstId).single()["id"]}/approve")
        assertThat(approve.statusCode.value()).isEqualTo(200)
        assertThat(api.read(approve)["status"].asText()).isEqualTo("APPROVED")
        val approvedRow = jdbc.queryForMap("SELECT status, approved_by FROM refund WHERE id = ?", firstId)
        assertThat(approvedRow["status"]).isEqualTo("SENDING")
        assertThat(approvedRow["approved_by"]).isEqualTo("ADMIN:${approver.id}")
        assertThat(withdrawals(firstId)).containsExactly("REQUESTED")
        assertThat(journals(firstId)).isEqualTo(1)
        assertThat(outbox(p.key)).isEqualTo(1)
        assertThat(api.read(client.get("/api/v1/refunds/${first["refundKey"].asText()}"))["status"].asText()).isEqualTo("SENDING")

        val reject = api.post(approver.token, "/admin/v1/approvals/${approvalsOf(secondId).single()["id"]}/reject")
        assertThat(reject.statusCode.value()).isEqualTo(200)
        assertThat(jdbc.queryForObject("SELECT status FROM refund WHERE id = ?", String::class.java, secondId)).isEqualTo("REJECTED")
        assertThat(withdrawals(secondId)).isEmpty()
        assertThat(journals(secondId)).isZero()
        assertThat(reserved(p.id)).isEqualTo(BigInteger.valueOf(LIMIT))

        // 결정된 요청은 다시 승인·반려할 수 없다.
        val again = api.post(approver2.token, "/admin/v1/approvals/${approvalsOf(secondId).single()["id"]}/approve")
        assertThat(again.statusCode.value()).isEqualTo(409)
        assertThat(api.code(again)).isEqualTo("APPROVAL_NOT_PENDING")
        assertThat(api.read(api.get(approver.token, "/admin/v1/approvals?limit=200"))["items"].map { it["targetId"].asLong() })
            .doesNotContain(firstId, secondId)
    }

    @Test
    fun `TC-ADM-04 승인자가 자신이 요청한 환불을 승인하면 403 APPROVAL_SELF_NOT_ALLOWED이고 다른 승인자는 승인한다`() {
        val p = approved(LIMIT * 2)
        val requested = api.post(
            approver.token, "/admin/v1/payments/${p.key}/refunds",
            """{"amount":"$LIMIT","toAddress":"$BUYER"}""", mapOf("Idempotency-Key" to Ulid.next()),
        )
        assertThat(requested.statusCode.value()).isEqualTo(202)
        assertThat(api.read(requested)["status"].asText()).isEqualTo("PENDING_APPROVAL")
        val refundId = refundId(api.read(requested)["refundKey"].asText())
        assertThat(jdbc.queryForObject("SELECT requested_by FROM refund WHERE id = ?", String::class.java, refundId)).isEqualTo("ADMIN:${approver.id}")
        val approval = approvalsOf(refundId).single()
        assertThat(approval["requested_by"]).isEqualTo(approver.id)

        val self = api.post(approver.token, "/admin/v1/approvals/${approval["id"]}/approve")
        assertThat(self.statusCode.value()).isEqualTo(403)
        assertThat(api.code(self)).isEqualTo("APPROVAL_SELF_NOT_ALLOWED")
        val selfReject = api.post(approver.token, "/admin/v1/approvals/${approval["id"]}/reject")
        assertThat(selfReject.statusCode.value()).isEqualTo(403)
        assertThat(approvalsOf(refundId).single()["status"]).isEqualTo("PENDING")
        assertThat(withdrawals(refundId)).isEmpty()

        assertThat(api.post(approver2.token, "/admin/v1/approvals/${approval["id"]}/approve").statusCode.value()).isEqualTo(200)
        assertThat(withdrawals(refundId)).containsExactly("REQUESTED")
    }

    @Test
    fun `TC-ADM-05 같은 승인 요청을 동시에 두 번 승인하면 한 번만 반영되고 출금은 1건`() {
        val p = approved(LIMIT * 2)
        val refundId = refundId(api.read(merchantRefund(p, LIMIT))["refundKey"].asText())
        val approvalId = approvalsOf(refundId).single()["id"]

        val results = concurrently(listOf(approver.token, approver2.token, approver.token, approver2.token)) { token ->
            api.post(token, "/admin/v1/approvals/$approvalId/approve")
        }

        assertThat(results.count { it.statusCode.value() == 200 }).isEqualTo(1)
        assertThat(results.filter { it.statusCode.value() != 200 }.map { it.statusCode.value() to api.code(it) })
            .containsOnly(409 to "APPROVAL_NOT_PENDING")
        assertThat(withdrawals(refundId)).containsExactly("REQUESTED")
        assertThat(journals(refundId)).isEqualTo(1)
        assertThat(outbox(p.key)).isEqualTo(1)
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE target_type = 'APPROVAL' AND target_id = ?", Int::class.java, approvalId))
            .isEqualTo(1)
    }

    @Test
    fun `TC-ADM-04 본인이 올린 승인 요청만 결과와 함께 최신순으로 조회한다`() {
        val p = approved(LIMIT * 5)
        val approvalIds = (1..3).map {
            val r = api.post(
                operator.token, "/admin/v1/payments/${p.key}/refunds",
                """{"amount":"$LIMIT","toAddress":"$BUYER"}""", mapOf("Idempotency-Key" to Ulid.next()),
            )
            approvalsOf(refundId(api.read(r)["refundKey"].asText())).single()["id"] as Long
        }
        merchantRefund(p, LIMIT) // 가맹점 요청은 누구의 목록에도 없다.
        assertThat(api.post(approver.token, "/admin/v1/approvals/${approvalIds[0]}/approve").statusCode.value()).isEqualTo(200)
        assertThat(api.post(approver.token, "/admin/v1/approvals/${approvalIds[1]}/reject").statusCode.value()).isEqualTo(200)

        val first = api.read(api.get(operator.token, "/admin/v1/approvals/mine?limit=2"))
        assertThat(first["items"].map { it["id"].asLong() to it["status"].asText() })
            .containsExactly(approvalIds[2] to "PENDING", approvalIds[1] to "REJECTED")
        assertThat(first["items"][1]["decidedBy"].asLong()).isEqualTo(approver.id)
        val second = api.read(api.get(operator.token, "/admin/v1/approvals/mine?limit=2&cursor=${first["nextCursor"].asText()}"))
        assertThat(second["items"].map { it["id"].asLong() to it["status"].asText() }).containsExactly(approvalIds[0] to "APPROVED")
        assertThat(second["nextCursor"].isNull).isTrue()

        assertThat(api.read(api.get(approver.token, "/admin/v1/approvals/mine"))["items"]).isEmpty()
    }

    // ---- 도우미 ----

    data class Approved(val id: Long, val key: String)

    private fun approved(amount: Long): Approved {
        val r = client.post("/api/v1/payments", """{"orderNo":"ORD-${Ulid.next()}","amount":"$amount"}""", mapOf("Idempotency-Key" to Ulid.next()))
        val key = api.read(r)["paymentKey"].asText()
        jdbc.update("UPDATE payment SET status = 'APPROVED', fee_amount = 0, approved_at = UTC_TIMESTAMP(6) WHERE payment_key = ?", key)
        return Approved(jdbc.queryForObject("SELECT id FROM payment WHERE payment_key = ?", Long::class.java, key)!!, key)
    }

    private fun merchantRefund(p: Approved, amount: Long): ResponseEntity<String> =
        client.post("/api/v1/payments/${p.key}/refunds", """{"amount":"$amount","toAddress":"$BUYER"}""", mapOf("Idempotency-Key" to Ulid.next()))

    private fun refundId(refundKey: String): Long = jdbc.queryForObject("SELECT id FROM refund WHERE refund_key = ?", Long::class.java, refundKey)!!

    private fun approvalsOf(refundId: Long): List<Map<String, Any?>> =
        jdbc.queryForList("SELECT * FROM approval_request WHERE target_type = 'REFUND' AND target_id = ?", refundId)

    private fun withdrawals(refundId: Long): List<String> =
        jdbc.queryForList("SELECT status FROM withdrawal WHERE source_type = 'REFUND' AND source_id = ?", String::class.java, refundId)

    private fun journals(refundId: Long): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM ledger_txn WHERE txn_type = 'REFUND_ACCEPTED' AND ref_type = 'REFUND' AND ref_id = ?", Int::class.java, refundId,
    )!!

    private fun outbox(paymentKey: String): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM outbox_event WHERE event_type = 'refund.accepted' AND aggregate_key = ?", Int::class.java, paymentKey,
    )!!

    private fun reserved(paymentId: Long): BigInteger =
        jdbc.queryForObject("SELECT refund_reserved FROM payment WHERE id = ?", BigDecimal::class.java, paymentId)!!.toBigIntegerExact()

    companion object {
        private const val LIMIT = 1_000_000_000L
        private const val BUYER = "0x7e5700000000000000000000000000000000b0b1"
    }
}
