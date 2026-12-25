package io.stablepg.admin

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.stablepg.chain.scanner.ScanLagMonitor
import io.stablepg.common.Ulid
import io.stablepg.ledger.Journals
import io.stablepg.ledger.LedgerService
import io.stablepg.merchant.MerchantService
import io.stablepg.merchant.NewMerchant
import io.stablepg.reconciliation.MismatchService
import io.stablepg.reconciliation.MismatchType
import io.stablepg.reconciliation.NewMismatch
import io.stablepg.support.AdminApi
import io.stablepg.support.IntegrationTestSupport
import io.stablepg.support.SettlementFaults
import io.stablepg.support.SettlementFixtures
import io.stablepg.support.SignedApiClient
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigInteger
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * 백오피스 API(ADM-01~03, 05, 09~11). 승인 흐름은 [AdminApprovalIntegrationTest], 정산·배치는 [AdminSettlementIntegrationTest]에서 본다.
 * 정산 테스트와 같은 컨텍스트를 쓰도록 [SettlementFaults]를 함께 들여온다.
 */
@Import(SettlementFaults::class)
class AdminApiIntegrationTest : IntegrationTestSupport() {

    @Autowired lateinit var rest: TestRestTemplate
    @Autowired lateinit var accounts: AdminAccountService
    @Autowired lateinit var merchants: MerchantService
    @Autowired lateinit var mismatches: MismatchService
    @Autowired lateinit var ledger: LedgerService
    @Autowired lateinit var audit: AuditLogService
    @Autowired lateinit var scanLag: ScanLagMonitor
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var transactionManager: PlatformTransactionManager

    private lateinit var api: AdminApi
    private lateinit var operator: AdminApi.Session
    private lateinit var approver: AdminApi.Session
    private val merchantIds = mutableListOf<Long>()
    private val transferIds = mutableListOf<Long>()

    @BeforeEach
    fun setUp() {
        api = AdminApi(rest, accounts)
        operator = api.newAdmin(AdminRole.OPERATOR)
        approver = api.newAdmin(AdminRole.APPROVER)
    }

    @AfterEach
    fun cleanUp() {
        merchantIds.forEach {
            jdbc.update("DELETE w FROM withdrawal w JOIN refund r ON w.source_type = 'REFUND' AND w.source_id = r.id WHERE r.merchant_id = ?", it)
        }
        transferIds.forEach { jdbc.update("DELETE FROM chain_transfer WHERE id = ?", it) }
        merchantIds.clear()
        transferIds.clear()
    }

    @Test
    fun `TC-ADM-01 로그인 없이 부르면 401, 운영자가 승인자 기능을 부르면 403, 각 역할은 허용된 기능을 부른다`() {
        val operatorEndpoints = listOf(
            HttpMethod.GET to "/admin/v1/payments",
            HttpMethod.GET to "/admin/v1/mismatches",
            HttpMethod.GET to "/admin/v1/settlements",
            HttpMethod.GET to "/admin/v1/batch/executions",
            HttpMethod.GET to "/admin/v1/merchants",
            HttpMethod.GET to "/admin/v1/approvals/mine",
            HttpMethod.GET to "/admin/v1/withdrawals",
            HttpMethod.GET to "/admin/v1/dlq",
            HttpMethod.GET to "/admin/v1/dashboard/summary",
        )
        val approverEndpoints = listOf(
            HttpMethod.GET to "/admin/v1/approvals",
            HttpMethod.POST to "/admin/v1/approvals/1/approve",
            HttpMethod.POST to "/admin/v1/approvals/1/reject",
            HttpMethod.GET to "/admin/v1/audit-logs",
        )
        val changing = listOf(
            HttpMethod.POST to "/admin/v1/payments/${Ulid.next()}/refunds",
            HttpMethod.POST to "/admin/v1/mismatches/1/assign",
            HttpMethod.POST to "/admin/v1/settlements/1/hold",
            HttpMethod.POST to "/admin/v1/batch/jobs/settlementJob/run",
            HttpMethod.PATCH to "/admin/v1/merchants/1",
            HttpMethod.POST to "/admin/v1/merchants/1/api-keys/rotate",
            HttpMethod.POST to "/admin/v1/withdrawals/1/resend",
            HttpMethod.POST to "/admin/v1/dlq/${java.util.UUID.randomUUID()}/reprocess",
        )

        (operatorEndpoints + approverEndpoints + changing).forEach { (method, path) ->
            val noToken = api.send(method, path, null, "{}")
            assertThat(noToken.statusCode.value()).describedAs("$method $path 미로그인").isEqualTo(401)
            assertThat(api.code(noToken)).isEqualTo("UNAUTHORIZED")
            val badToken = api.send(method, path, operator.token.dropLast(2) + "xx", "{}")
            assertThat(badToken.statusCode.value()).describedAs("$method $path 변조 토큰").isEqualTo(401)
        }
        approverEndpoints.forEach { (method, path) ->
            val r = api.send(method, path, operator.token, null)
            assertThat(r.statusCode.value()).describedAs("$method $path 운영자").isEqualTo(403)
            assertThat(api.code(r)).isEqualTo("FORBIDDEN")
        }
        operatorEndpoints.forEach { (method, path) ->
            assertThat(api.send(method, path, operator.token, null).statusCode.value()).describedAs("$method $path 운영자").isEqualTo(200)
            assertThat(api.send(method, path, approver.token, null).statusCode.value()).describedAs("$method $path 승인자").isEqualTo(200)
        }
        assertThat(api.get(approver.token, "/admin/v1/approvals").statusCode.value()).isEqualTo(200)
        assertThat(api.get(approver.token, "/admin/v1/audit-logs").statusCode.value()).isEqualTo(200)

        val wrong = api.post(null, "/admin/v1/auth/login", """{"loginId":"${operator.loginId}","password":"wrong-password-123"}""")
        assertThat(wrong.statusCode.value()).isEqualTo(401)
        val unknown = api.post(null, "/admin/v1/auth/login", """{"loginId":"nobody-${Ulid.next()}","password":"wrong-password-123"}""")
        assertThat(unknown.statusCode.value()).isEqualTo(401)
        assertThat(api.read(unknown)["message"].asText()).isEqualTo(api.read(wrong)["message"].asText())
    }

    @Test
    fun `TC-ADM-01 역할을 낮추거나 계정을 지우면 이미 발급한 토큰에도 바로 적용된다`() {
        val admin = api.newAdmin(AdminRole.APPROVER)
        assertThat(api.get(admin.token, "/admin/v1/approvals").statusCode.value()).isEqualTo(200)

        jdbc.update("UPDATE admin_user SET role = 'OPERATOR' WHERE id = ?", admin.id)
        assertThat(api.get(admin.token, "/admin/v1/approvals").statusCode.value()).isEqualTo(403)
        assertThat(api.get(admin.token, "/admin/v1/merchants").statusCode.value()).isEqualTo(200)

        jdbc.update("DELETE FROM admin_user WHERE id = ?", admin.id)
        val gone = api.get(admin.token, "/admin/v1/merchants")
        assertThat(gone.statusCode.value()).isEqualTo(401)
        assertThat(api.code(gone)).isEqualTo("UNAUTHORIZED")
    }

    @Test
    fun `ADM-10 대시보드 요약은 일별 거래액, 미해결 불일치, 정산 대기 금액, 체인 지연을 함께 준다`() {
        val (m, _) = merchant()
        val today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Seoul"))
        val day = today.minusDays(3)
        fun summary(): JsonNode = api.get(operator.token, "/admin/v1/dashboard/summary").let {
            assertThat(it.statusCode.value()).isEqualTo(200)
            api.read(it)
        }
        fun of(s: JsonNode, date: java.time.LocalDate) = s["days"].single { it["date"].asText() == date.toString() }
        fun amount(node: JsonNode) = node.also { assertThat(it.isTextual).isTrue() }.asText().toBigInteger()
        fun mismatchCount(s: JsonNode) = s["unresolvedMismatches"].sumOf { it["count"].asLong() }

        scanLag.observe(1_000, 990)
        val before = summary()
        assertThat(before["days"].map { it["date"].asText() }).containsExactlyElementsOf((0L until 7).map { today.minusDays(it).toString() })

        jdbc.update("INSERT INTO daily_merchant_stat VALUES (?, ?, 3, 30000000, 1, 5000000, 250000)", day, m)
        // 지급이 끝나지 않은 정산만 더한다. 계산 중, 지급 완료, 이월은 빼야 한다.
        listOf("CONFIRMED", "PAYOUT_REQUESTED", "PAYOUT_FAILED", "HELD", "CALCULATED", "PAID", "CARRIED_OVER").forEachIndexed { i, status ->
            jdbc.update(
                """
                INSERT INTO settlement (merchant_id, settle_date, approved_amount, refunded_amount, fee_amount, carry_in_amount, payout_amount, status, created_at, updated_at)
                VALUES (?, ?, 0, 0, 0, 0, ?, ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """.trimIndent(),
                m, java.time.LocalDate.of(2001, 1, 1).plusDays(i.toLong()), 1L shl i, status,
            )
        }
        try {
            val after = summary()
            assertThat(of(after, day)["approvedCount"].asLong() - of(before, day)["approvedCount"].asLong()).isEqualTo(3)
            assertThat(amount(of(after, day)["approvedAmount"]) - amount(of(before, day)["approvedAmount"])).isEqualTo(30_000_000.toBigInteger())
            assertThat(amount(of(after, day)["refundedAmount"]) - amount(of(before, day)["refundedAmount"])).isEqualTo(5_000_000.toBigInteger())
            assertThat(after["pendingSettlementCount"].asLong() - before["pendingSettlementCount"].asLong()).isEqualTo(4)
            assertThat(amount(after["pendingSettlementAmount"]) - amount(before["pendingSettlementAmount"])).isEqualTo(15.toBigInteger())
            assertThat(mismatchCount(after)).isEqualTo(mismatches.countUnresolved().values.sum())
            assertThat(after["chainLagBlocks"].asLong()).isEqualTo(scanLag.lagBlocks())
        } finally {
            jdbc.update("DELETE FROM daily_merchant_stat WHERE merchant_id = ?", m)
            jdbc.update("DELETE FROM settlement WHERE merchant_id = ?", m)
        }
    }

    @Test
    fun `TC-ADM-11 중첩된 맵과 목록, 객체 안의 비밀값도 감사 로그에 남기지 않는다`() {
        data class Nested(val apiKey: String, val name: String)
        val targetId = System.nanoTime()
        val after = mapOf(
            "token" to "hidden-1",
            "merchant" to mapOf("signingSecret" to "hidden-2", "id" to 7),
            "list" to listOf(mapOf("password" to "hidden-3"), Nested("hidden-4", "shown")),
        )

        TransactionTemplate(transactionManager).executeWithoutResult {
            audit.record(AdminPrincipal(operator.id, operator.loginId, AdminRole.OPERATOR), "TEST", AuditTarget.MERCHANT, targetId, after, after)
        }

        val row = audit.search(AuditTarget.MERCHANT, targetId, null, null, 10).single()
        listOf(row.beforeJson, row.afterJson).forEach {
            assertThat(it).doesNotContain("hidden").contains("shown")
            assertThat(jacksonObjectMapper().readTree(it)["merchant"]["id"].asInt()).isEqualTo(7)
        }
    }

    @Test
    fun `TC-ADM-02 기간, 가맹점, 상태, 주문번호, 트랜잭션 해시로 검색하면 조건에 맞는 결제만 나오고 페이지 사이에 중복과 누락이 없다`() {
        val (m, client) = merchant()
        val (other, otherClient) = merchant()
        val base = Instant.now().minus(10, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS)
        // 같은 생성 시각을 둘씩 둬 키셋 커서의 동률 처리를 본다.
        val keys = (0 until 7).map { i -> create(client, "ORD-A$i-${Ulid.next()}").also { setCreatedAt(it, base.plusSeconds((i / 2) * 60L)) } }
        create(otherClient, "ORD-B-${Ulid.next()}").also { setCreatedAt(it, base) }
        jdbc.update("UPDATE payment SET status = 'APPROVED', approved_at = UTC_TIMESTAMP(6) WHERE payment_key IN (?, ?)", keys[1], keys[4])

        // 가맹점 + 페이지 넘김: 최신순, 중복·누락 없음
        val pages = mutableListOf<String>()
        var cursor: String? = null
        do {
            val page = api.read(api.get(operator.token, "/admin/v1/payments?merchantId=$m&limit=3" + (cursor?.let { "&cursor=$it" } ?: "")))
            page["items"].forEach { pages += it["paymentKey"].asText() }
            cursor = page["nextCursor"].takeUnless { it.isNull }?.asText()
        } while (cursor != null)
        assertThat(pages).hasSize(7).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(keys)
        assertThat(pages.take(1)).containsAnyOf(keys[6])

        // 기간 [from, to)
        val period = items("/admin/v1/payments?merchantId=$m&from=${base.plusSeconds(60)}&to=${base.plusSeconds(120)}")
        assertThat(period).containsExactlyInAnyOrder(keys[2], keys[3])

        // 상태
        assertThat(items("/admin/v1/payments?merchantId=$m&status=APPROVED")).containsExactlyInAnyOrder(keys[1], keys[4])

        // 주문번호
        val orderNo = jdbc.queryForObject("SELECT order_no FROM payment WHERE payment_key = ?", String::class.java, keys[5])
        assertThat(items("/admin/v1/payments?orderNo=$orderNo")).containsExactly(keys[5])

        // 트랜잭션 해시(대소문자 무관)
        val txHash = "0x" + "ab".repeat(32)
        transfer(keys[3], txHash)
        assertThat(items("/admin/v1/payments?txHash=${txHash.uppercase().replace("0X", "0x")}")).containsExactly(keys[3])
        assertThat(items("/admin/v1/payments?txHash=0x" + "cd".repeat(32))).isEmpty()

        // 다른 가맹점 결제는 가맹점 조건에서 빠진다
        assertThat(items("/admin/v1/payments?merchantId=$other")).hasSize(1).doesNotContainAnyElementsOf(keys)
    }

    @Test
    fun `TC-ADM-03 부분 환불된 결제의 상세에 상태 이력, 분개, 환불, 온체인 전송이 모두 나온다`() {
        val (m, client) = merchant()
        val key = create(client, "ORD-D-${Ulid.next()}")
        val paymentId = jdbc.queryForObject("SELECT id FROM payment WHERE payment_key = ?", Long::class.java, key)!!
        jdbc.update("UPDATE payment SET status = 'APPROVED', fee_amount = 1, approved_at = UTC_TIMESTAMP(6) WHERE id = ?", paymentId)
        jdbc.update(
            "INSERT INTO payment_status_history (payment_id, from_status, to_status, reason, actor, created_at) VALUES (?, 'REQUESTED', 'APPROVED', '입금 확정', 'SYSTEM', UTC_TIMESTAMP(6))",
            paymentId,
        )
        TransactionTemplate(transactionManager).executeWithoutResult {
            ledger.record(Journals.paymentApproved(paymentId, m, BigInteger.valueOf(100), BigInteger.ONE))
        }
        transfer(key, "0x" + "ef".repeat(32))
        val refund = api.post(
            operator.token, "/admin/v1/payments/$key/refunds",
            """{"amount":"40","toAddress":"0x${"b0".repeat(20)}","reason":"부분 취소"}""", mapOf("Idempotency-Key" to Ulid.next()),
        )
        assertThat(refund.statusCode.value()).isEqualTo(202)

        val detail = api.read(api.get(operator.token, "/admin/v1/payments/$key"))

        assertThat(detail["payment"]["paymentKey"].asText()).isEqualTo(key)
        assertThat(detail["payment"]["refundReserved"].asText()).isEqualTo("40")
        assertThat(detail["history"].map { it["toStatus"].asText() }).containsExactly("REQUESTED", "APPROVED")
        assertThat(detail["journals"].map { it["txnType"].asText() }).containsExactly("PAYMENT_APPROVED", "REFUND_ACCEPTED")
        assertThat(detail["journals"][0]["entries"].size()).isGreaterThanOrEqualTo(2)
        assertThat(detail["refunds"].size()).isEqualTo(1)
        assertThat(detail["refunds"][0]["amount"].asText()).isEqualTo("40")
        assertThat(detail["refunds"][0]["requestedBy"].asText()).isEqualTo("ADMIN:${operator.id}")
        assertThat(detail["transfers"].size()).isEqualTo(1)
        assertThat(detail["transfers"][0]["txHash"].asText()).isEqualTo("0x" + "ef".repeat(32))

        assertThat(api.get(operator.token, "/admin/v1/payments/${Ulid.next()}").statusCode.value()).isEqualTo(404)
    }

    @Test
    fun `TC-ADM-06 불일치를 유형과 상태로 걸러 담당자를 지정하고 해결하면 목록에서 상태가 바뀌고 해결 건은 기본 목록에서 빠진다`() {
        val (m, _) = merchant()
        val under = openMismatch(MismatchType.UNDERPAYMENT, m)
        val over = openMismatch(MismatchType.OVERPAYMENT, m)

        val all = mismatchList("merchantId=$m")
        assertThat(all.map { it["id"].asLong() }).containsExactly(under, over)
        assertThat(mismatchList("merchantId=$m&type=UNDERPAYMENT").map { it["id"].asLong() }).containsExactly(under)

        val assigned = api.post(operator.token, "/admin/v1/mismatches/$under/assign", """{"assignee":"kim"}""")
        assertThat(api.read(assigned)["status"].asText()).isEqualTo("INVESTIGATING")
        assertThat(mismatchList("merchantId=$m&status=INVESTIGATING").map { it["id"].asLong() }).containsExactly(under)
        assertThat(mismatchList("merchantId=$m&status=OPEN").map { it["id"].asLong() }).containsExactly(over)

        // 과소 입금에 허용하지 않는 조치는 409
        val wrong = api.post(operator.token, "/admin/v1/mismatches/$under/resolve", """{"resolutionType":"MANUAL_MATCH","note":"확인"}""")
        assertThat(wrong.statusCode.value()).isEqualTo(409)
        val resolved = api.post(operator.token, "/admin/v1/mismatches/$under/resolve", """{"resolutionType":"NO_ACTION","note":"구매자와 통화해 차액 포기 확인"}""")
        assertThat(resolved.statusCode.value()).isEqualTo(200)
        assertThat(api.read(resolved)["status"].asText()).isEqualTo("RESOLVED")

        assertThat(mismatchList("merchantId=$m").map { it["id"].asLong() }).containsExactly(over)
        assertThat(mismatchList("merchantId=$m&status=RESOLVED").map { it["id"].asLong() }).containsExactly(under)
        assertThat(auditActions(AuditTarget.MISMATCH, under)).containsExactly("MISMATCH_ASSIGN", "MISMATCH_RESOLVE")
    }

    @Test
    fun `TC-ADM-06 불일치 응답에 결제의 paymentKey가 있고, 결제와 이어지지 않은 건은 비어 있다`() {
        val (m, client) = merchant()
        val key = create(client, "ORD-K-${Ulid.next()}")
        val paymentId = jdbc.queryForObject("SELECT id FROM payment WHERE payment_key = ?", Long::class.java, key)!!
        val linked = openMismatch(MismatchType.UNDERPAYMENT, m, paymentId)
        val unlinked = openMismatch(MismatchType.UNDERPAYMENT, m)

        val rows = mismatchList("merchantId=$m").associateBy { it["id"].asLong() }
        assertThat(rows[linked]!!["paymentKey"].asText()).isEqualTo(key)
        assertThat(rows[unlinked]!!["paymentKey"].isNull).isTrue()

        assertThat(api.read(api.post(operator.token, "/admin/v1/mismatches/$linked/assign"))["paymentKey"].asText()).isEqualTo(key)
        val resolved = api.post(operator.token, "/admin/v1/mismatches/$linked/resolve", """{"resolutionType":"NO_ACTION","note":"확인"}""")
        assertThat(api.read(resolved)["paymentKey"].asText()).isEqualTo(key)
    }

    @Test
    fun `TC-ADM-10 API 키를 재발급하면 이전 키는 401, 새 키는 발급 응답에서만 평문으로 보인다`() {
        val issued = merchants.register(NewMerchant("키 가맹점", 100, SettlementFixtures.randomAddress()))
        merchantIds += issued.merchant.id
        val oldClient = SignedApiClient(rest, issued)
        assertThat(oldClient.get("/api/v1/payments?orderNo=none").statusCode.value()).isEqualTo(404)

        val rotated = api.post(operator.token, "/admin/v1/merchants/${issued.merchant.id}/api-keys/rotate")
        assertThat(rotated.statusCode.value()).isEqualTo(200)
        val newKey = api.read(rotated)["apiKey"].asText()
        assertThat(newKey).isNotEqualTo(issued.apiKey)

        assertThat(oldClient.get("/api/v1/payments?orderNo=none").statusCode.value()).isEqualTo(401)
        val newClient = SignedApiClient(rest, io.stablepg.merchant.IssuedCredentials(issued.merchant, newKey, issued.signingSecret))
        assertThat(newClient.get("/api/v1/payments?orderNo=none").statusCode.value()).isEqualTo(404)

        val listed = api.get(operator.token, "/admin/v1/merchants?limit=200").body!!
        assertThat(listed).doesNotContain(newKey).doesNotContain(issued.apiKey)
        val logs = jdbc.queryForList(
            "SELECT CONCAT(COALESCE(before_json, ''), COALESCE(after_json, '')) FROM audit_log WHERE target_type = 'MERCHANT' AND target_id = ?",
            String::class.java, issued.merchant.id,
        )
        assertThat(logs).hasSize(1)
        assertThat(logs.single()).contains("apiKeyPrefix").doesNotContain(newKey).doesNotContain(issued.apiKey).doesNotContain(issued.signingSecret)
    }

    @Test
    fun `TC-ADM-11 환불 승인, 정산 보류, 수수료율 변경을 하면 작업마다 감사 로그 1행이 수행자, 대상, 변경 전후 값과 함께 남고 비밀값은 없다`() {
        val (m, client) = merchant()
        val issued = credentials.getValue(m)
        // 환불 승인: 기준 금액 이상의 가맹점 환불을 승인자가 승인한다.
        val key = create(client, "ORD-AU-${Ulid.next()}", amount = "2000000000")
        jdbc.update("UPDATE payment SET status = 'APPROVED', fee_amount = 0, approved_at = UTC_TIMESTAMP(6) WHERE payment_key = ?", key)
        val refund = client.post(
            "/api/v1/payments/$key/refunds", """{"amount":"1000000000","toAddress":"0x${"b1".repeat(20)}"}""", mapOf("Idempotency-Key" to Ulid.next()),
        )
        assertThat(api.read(refund)["status"].asText()).isEqualTo("PENDING_APPROVAL")
        val approvalId = jdbc.queryForObject(
            "SELECT a.id FROM approval_request a JOIN refund r ON a.target_id = r.id AND a.target_type = 'REFUND' WHERE r.refund_key = ?",
            Long::class.java, api.read(refund)["refundKey"].asText(),
        )!!
        assertThat(api.post(approver.token, "/admin/v1/approvals/$approvalId/approve").statusCode.value()).isEqualTo(200)

        // 정산 보류
        val settlementId = settlement(m)
        assertThat(api.post(operator.token, "/admin/v1/settlements/$settlementId/hold").statusCode.value()).isEqualTo(200)

        // 쓸 수 없는 웹훅 주소는 거절하고 감사 로그도 남기지 않는다.
        val badUrl = api.patch(operator.token, "/admin/v1/merchants/$m", """{"webhookUrl":"ftp://merchant.example.com/"}""")
        assertThat(badUrl.statusCode.value()).isEqualTo(400)
        assertThat(merchants.findById(m)!!.webhookUrl).isNull()

        // 수수료율 변경
        assertThat(api.patch(operator.token, "/admin/v1/merchants/$m", """{"feeRateBps":250}""").statusCode.value()).isEqualTo(200)

        val approval = audit(AuditTarget.APPROVAL, approvalId)
        assertThat(approval).hasSize(1)
        assertThat(approval.single()["actor_id"]).isEqualTo(approver.id)
        assertThat(approval.single()["action"]).isEqualTo("APPROVAL_APPROVE")
        assertThat(json(approval.single()["before_json"])["status"].asText()).isEqualTo("PENDING")
        assertThat(json(approval.single()["after_json"])["status"].asText()).isEqualTo("APPROVED")
        assertThat(json(approval.single()["after_json"])["actionType"].asText()).isEqualTo("REFUND")

        val hold = audit(AuditTarget.SETTLEMENT, settlementId)
        assertThat(hold).hasSize(1)
        assertThat(hold.single()["actor_id"]).isEqualTo(operator.id)
        assertThat(json(hold.single()["before_json"])["settlementHold"].asBoolean()).isFalse()
        assertThat(json(hold.single()["after_json"])["settlementHold"].asBoolean()).isTrue()

        val fee = audit(AuditTarget.MERCHANT, m)
        assertThat(fee).hasSize(1)
        assertThat(fee.single()["action"]).isEqualTo("MERCHANT_UPDATE")
        assertThat(json(fee.single()["before_json"])["feeRateBps"].asInt()).isEqualTo(100)
        assertThat(json(fee.single()["after_json"])["feeRateBps"].asInt()).isEqualTo(250)

        // 조회는 남기지 않는다.
        val before = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Long::class.java)!!
        api.get(operator.token, "/admin/v1/merchants")
        api.get(operator.token, "/admin/v1/settlements/$settlementId")
        val logs = api.read(api.get(approver.token, "/admin/v1/audit-logs?targetType=MERCHANT&targetId=$m"))
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Long::class.java)).isEqualTo(before)
        assertThat(logs["items"].map { it["action"].asText() }).containsExactly("MERCHANT_UPDATE")

        val all = (approval + hold + fee).joinToString { "${it["before_json"]}${it["after_json"]}" }
        assertThat(all).doesNotContain(issued.apiKey).doesNotContain(issued.signingSecret)
            .doesNotContain(operator.token).doesNotContain(approver.token).doesNotContainIgnoringCase("password")
    }

    // ---- 도우미 ----

    private val credentials = mutableMapOf<Long, io.stablepg.merchant.IssuedCredentials>()

    private fun merchant(): Pair<Long, SignedApiClient> {
        val issued = merchants.register(NewMerchant("백오피스 가맹점", 100, SettlementFixtures.randomAddress()))
        merchantIds += issued.merchant.id
        credentials[issued.merchant.id] = issued
        return issued.merchant.id to SignedApiClient(rest, issued)
    }

    private fun create(client: SignedApiClient, orderNo: String, amount: String = "100"): String {
        val r = client.post("/api/v1/payments", """{"orderNo":"$orderNo","amount":"$amount"}""", mapOf("Idempotency-Key" to Ulid.next()))
        check(r.statusCode.value() == 201) { "결제 생성 실패: ${r.statusCode} ${r.body}" }
        return api.read(r)["paymentKey"].asText()
    }

    private fun setCreatedAt(paymentKey: String, at: Instant) {
        jdbc.update("UPDATE payment SET created_at = ? WHERE payment_key = ?", java.time.LocalDateTime.ofInstant(at, java.time.ZoneOffset.UTC), paymentKey)
    }

    /** 결제에 연결된 전송 1건. 다른 테스트의 작업자가 집어 가지 않도록 ORPHANED로 넣고 테스트 뒤 지운다. */
    private fun transfer(paymentKey: String, txHash: String) {
        val p = jdbc.queryForMap("SELECT id, deposit_address FROM payment WHERE payment_key = ?", paymentKey)
        jdbc.update(
            "INSERT INTO chain_transfer (tx_hash, log_index, block_number, block_hash, from_address, to_address, amount, direction, status, payment_id, created_at) " +
                "VALUES (?, 0, 1, ?, ?, ?, 100, 'DEPOSIT', 'ORPHANED', ?, UTC_TIMESTAMP(6))",
            txHash, "0x" + "00".repeat(32), "0x" + "99".repeat(20), p["deposit_address"], p["id"],
        )
        transferIds += jdbc.queryForObject("SELECT id FROM chain_transfer WHERE tx_hash = ? AND log_index = 0", Long::class.java, txHash)!!
    }

    private fun items(path: String): List<String> = api.read(api.get(operator.token, path))["items"].map { it["paymentKey"].asText() }

    private fun openMismatch(type: MismatchType, merchantId: Long, paymentId: Long? = null): Long = TransactionTemplate(transactionManager).execute {
        mismatches.open(NewMismatch(type, "admin-test:${Ulid.next()}", merchantId, paymentId, null, BigInteger.TEN)).id
    }!!

    private fun mismatchList(query: String): List<JsonNode> = api.read(api.get(operator.token, "/admin/v1/mismatches?$query"))["items"].toList()

    private fun settlement(merchantId: Long): Long {
        val (date) = SettlementFixtures.freshDates()
        jdbc.update(
            "INSERT INTO settlement (merchant_id, settle_date, approved_amount, refunded_amount, fee_amount, carry_in_amount, payout_amount, status, created_at, updated_at) " +
                "VALUES (?, ?, 0, 0, 0, 0, 0, 'CARRIED_OVER', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))",
            merchantId, date,
        )
        return jdbc.queryForObject("SELECT id FROM settlement WHERE merchant_id = ? AND settle_date = ?", Long::class.java, merchantId, date)!!
    }

    private fun audit(target: AuditTarget, id: Long): List<Map<String, Any?>> =
        jdbc.queryForList("SELECT * FROM audit_log WHERE target_type = ? AND target_id = ? ORDER BY id", target.name, id)

    private fun json(value: Any?): JsonNode = jacksonObjectMapper().readTree(value as String)

    private fun auditActions(target: AuditTarget, id: Long): List<String> = audit(target, id).map { it["action"] as String }
}
