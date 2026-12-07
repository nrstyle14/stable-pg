package io.stablepg.payment

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.stablepg.chain.address.DepositAddressService
import io.stablepg.common.Ulid
import io.stablepg.merchant.IssuedCredentials
import io.stablepg.merchant.MerchantService
import io.stablepg.merchant.NewMerchant
import io.stablepg.support.IntegrationTestSupport
import io.stablepg.support.SignedApiClient
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime

class PaymentApiIntegrationTest : IntegrationTestSupport() {

    @Autowired
    lateinit var rest: TestRestTemplate

    @Autowired
    lateinit var merchants: MerchantService

    @Autowired
    lateinit var statusService: PaymentStatusService

    @Autowired
    lateinit var addresses: DepositAddressService

    @Autowired
    lateinit var jdbc: JdbcTemplate

    private val json = jacksonObjectMapper()
    private lateinit var merchantA: IssuedCredentials
    private lateinit var a: SignedApiClient
    private lateinit var b: SignedApiClient

    @BeforeEach
    fun setUp() {
        merchantA = merchants.register(NewMerchant("가맹점 A", 100, "0x" + "a1".repeat(20)))
        a = SignedApiClient(rest, merchantA)
        b = SignedApiClient(rest, merchants.register(NewMerchant("가맹점 B", 100, "0x" + "b2".repeat(20))))
    }

    @Test
    fun `TC-PAY-01 주문번호와 금액으로 결제를 만들면 201, REQUESTED, 입금 주소와 만료 시각, 상태 이력 1행`() {
        val orderNo = newOrderNo()
        val before = Instant.now()

        val response = create(a, newKey(), orderNo, "25000000")

        assertThat(response.statusCode).isEqualTo(HttpStatus.CREATED)
        val body = json.readTree(response.body)
        assertThat(body["paymentKey"].asText()).hasSize(26)
        assertThat(body["orderNo"].asText()).isEqualTo(orderNo)
        assertThat(body["amount"].asText()).isEqualTo("25000000")
        assertThat(body["status"].asText()).isEqualTo("REQUESTED")
        assertThat(body["depositAddress"].asText()).matches("^0x[0-9a-f]{40}$")
        assertThat(body["tokenAddress"].asText()).isEqualTo("0x1e743c166faeeee5b840a471a6760535ae4076b0")
        assertThat(body["chainId"].asLong()).isEqualTo(91342L)

        val expiresAt = OffsetDateTime.parse(body["expiresAt"].asText())
        assertThat(expiresAt.offset.totalSeconds).isEqualTo(9 * 3600)
        assertThat(Duration.between(before, expiresAt.toInstant()).toMinutes()).isBetween(14L, 15L)

        val row = paymentRow(body["paymentKey"].asText())
        assertThat(row["deposit_address"]).isEqualTo(body["depositAddress"].asText())
        assertThat(addresses.addressOf((row["derivation_index"] as Number).toLong())).isEqualTo(body["depositAddress"].asText())

        val history = history((row["id"] as Number).toLong())
        assertThat(history).hasSize(1)
        assertThat(history[0]["from_status"]).isNull()
        assertThat(history[0]["to_status"]).isEqualTo("REQUESTED")
        assertThat(history[0]["actor"]).isEqualTo("MERCHANT")
        assertThat(history[0]["reason"] as String).isNotBlank()
    }

    @Test
    fun `TC-PAY-02 같은 멱등키와 같은 본문으로 다시 요청하면 최초와 같은 응답이고 결제 행은 1개`() {
        val key = newKey()
        val orderNo = newOrderNo()
        val first = create(a, key, orderNo, "1000")

        val second = create(a, key, orderNo, "1000")
        // 공백과 필드 순서가 달라도 같은 본문으로 본다.
        val third = a.post(PATH, """{ "amount" : "1000",  "orderNo" : "$orderNo" }""", mapOf(IDEMPOTENCY to key))

        assertThat(first.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(second.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(json.readTree(second.body)).isEqualTo(json.readTree(first.body))
        assertThat(json.readTree(third.body)).isEqualTo(json.readTree(first.body))
        assertThat(countByKey(key)).isEqualTo(1)
    }

    @Test
    fun `TC-PAY-02 최초 결제의 상태가 바뀐 뒤에 재요청해도 최초 응답을 돌려준다`() {
        val key = newKey()
        val orderNo = newOrderNo()
        val first = create(a, key, orderNo, "1000")
        a.post("$PATH/${json.readTree(first.body)["paymentKey"].asText()}/cancel", null)

        val replay = create(a, key, orderNo, "1000")

        assertThat(json.readTree(replay.body)).isEqualTo(json.readTree(first.body))
    }

    @Test
    fun `TC-PAY-03 같은 멱등키에 금액을 바꿔 요청하면 409 IDEMPOTENCY_CONFLICT이고 기존 결제는 그대로다`() {
        val key = newKey()
        val orderNo = newOrderNo()
        val first = json.readTree(create(a, key, orderNo, "1000").body)

        val response = create(a, key, orderNo, "2000")

        assertError(response, HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT")
        val row = paymentRow(first["paymentKey"].asText())
        assertThat(row["amount"].toString()).isEqualTo("1000")
        assertThat(row["status"]).isEqualTo("REQUESTED")
        assertThat(countByKey(key)).isEqualTo(1)
    }

    @Test
    fun `TC-PAY-04 다른 멱등키로 같은 주문번호를 요청하면 409 DUPLICATE_ORDER_NO`() {
        val orderNo = newOrderNo()
        create(a, newKey(), orderNo, "1000")

        val response = create(a, newKey(), orderNo, "1000")

        assertError(response, HttpStatus.CONFLICT, "DUPLICATE_ORDER_NO")
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payment WHERE order_no = ?", Int::class.java, orderNo)).isEqualTo(1)
    }

    @Test
    fun `TC-PAY-05 결제 키와 주문번호로 각각 조회하면 같은 결제와 환불 내역이 나온다`() {
        val orderNo = newOrderNo()
        val paymentKey = json.readTree(create(a, newKey(), orderNo, "5000").body)["paymentKey"].asText()
        val paymentId = (paymentRow(paymentKey)["id"] as Number).toLong()
        // 환불 생성 API는 WP-11에서 만든다. 여기서는 환불 행을 직접 넣어 조회 응답에 담기는지만 본다.
        insertRefund(paymentId, "1000", "COMPLETED")
        insertRefund(paymentId, "500", "SENDING")

        val byKey = a.get("$PATH/$paymentKey")
        val byOrderNo = a.get("$PATH?orderNo=$orderNo")

        assertThat(byKey.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(byOrderNo.statusCode).isEqualTo(HttpStatus.OK)
        val body = json.readTree(byKey.body)
        assertThat(json.readTree(byOrderNo.body)).isEqualTo(body)
        assertThat(body["paymentKey"].asText()).isEqualTo(paymentKey)
        assertThat(body["orderNo"].asText()).isEqualTo(orderNo)
        assertThat(body["refunds"].map { it["amount"].asText() to it["status"].asText() })
            .containsExactly("1000" to "COMPLETED", "500" to "SENDING")
    }

    @Test
    fun `TC-PAY-06 가맹점 B의 키로 가맹점 A의 결제를 조회·취소하면 모두 404이고 A의 결제는 그대로다`() {
        val orderNo = newOrderNo()
        val paymentKey = json.readTree(create(a, newKey(), orderNo, "1000").body)["paymentKey"].asText()
        val id = (paymentRow(paymentKey)["id"] as Number).toLong()

        assertError(b.get("$PATH/$paymentKey"), HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND")
        assertError(b.get("$PATH?orderNo=$orderNo"), HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND")
        assertError(b.post("$PATH/$paymentKey/cancel", null), HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND")

        assertThat(paymentRow(paymentKey)["status"]).isEqualTo("REQUESTED")
        assertThat(history(id)).hasSize(1)
    }

    @Test
    fun `TC-PAY-12 REQUESTED 상태의 결제를 취소하면 CANCELED가 되고 이력이 남는다`() {
        val paymentKey = json.readTree(create(a, newKey(), newOrderNo(), "1000").body)["paymentKey"].asText()

        val response = a.post("$PATH/$paymentKey/cancel", null)

        assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(json.readTree(response.body)["status"].asText()).isEqualTo("CANCELED")
        val id = (paymentRow(paymentKey)["id"] as Number).toLong()
        assertThat(paymentRow(paymentKey)["status"]).isEqualTo("CANCELED")
        val last = history(id).last()
        assertThat(last["from_status"]).isEqualTo("REQUESTED")
        assertThat(last["to_status"]).isEqualTo("CANCELED")
        assertThat(last["actor"]).isEqualTo("MERCHANT")
        assertThat(last["reason"] as String).isNotBlank()
    }

    @Test
    fun `TC-PAY-13 DETECTED, APPROVED 상태의 결제를 취소하면 409 INVALID_PAYMENT_STATUS이고 상태는 그대로다`() {
        // 입금 감지·승인은 WP-08에서 만든다. 여기서는 상태 변경 서비스로 결제를 해당 상태로 옮긴다.
        val detectedKey = json.readTree(create(a, newKey(), newOrderNo(), "1000").body)["paymentKey"].asText()
        val detectedId = (paymentRow(detectedKey)["id"] as Number).toLong()
        statusService.changeStatus(detectedId, PaymentStatus.REQUESTED, PaymentStatus.DETECTED, "입금 관측", Actor.System)

        val approvedKey = json.readTree(create(a, newKey(), newOrderNo(), "1000").body)["paymentKey"].asText()
        val approvedId = (paymentRow(approvedKey)["id"] as Number).toLong()
        statusService.changeStatus(approvedId, PaymentStatus.REQUESTED, PaymentStatus.DETECTED, "입금 관측", Actor.System)
        statusService.changeStatus(approvedId, PaymentStatus.DETECTED, PaymentStatus.APPROVED, "컨펌 수 충족", Actor.System)

        assertError(a.post("$PATH/$detectedKey/cancel", null), HttpStatus.CONFLICT, "INVALID_PAYMENT_STATUS")
        assertError(a.post("$PATH/$approvedKey/cancel", null), HttpStatus.CONFLICT, "INVALID_PAYMENT_STATUS")
        assertThat(paymentRow(detectedKey)["status"]).isEqualTo("DETECTED")
        assertThat(paymentRow(approvedKey)["status"]).isEqualTo("APPROVED")
        assertThat(history(detectedId)).hasSize(2)
        assertThat(history(approvedId)).hasSize(3)
    }

    @Test
    fun `TC-PAY-16 전이 표에 없는 상태 변경은 예외이고 결제 상태와 이력은 그대로다`() {
        val paymentKey = json.readTree(create(a, newKey(), newOrderNo(), "1000").body)["paymentKey"].asText()
        val id = (paymentRow(paymentKey)["id"] as Number).toLong()

        assertThatThrownBy {
            statusService.changeStatus(id, PaymentStatus.REQUESTED, PaymentStatus.APPROVED, "건너뛰기", Actor.System)
        }.isInstanceOf(InvalidPaymentTransitionException::class.java)

        assertThat(paymentRow(paymentKey)["status"]).isEqualTo("REQUESTED")
        assertThat(history(id)).hasSize(1)
    }

    @Test
    fun `TC-PAY-16 현재 상태가 기대한 상태가 아니면 아무것도 바꾸지 않는다`() {
        val paymentKey = json.readTree(create(a, newKey(), newOrderNo(), "1000").body)["paymentKey"].asText()
        val id = (paymentRow(paymentKey)["id"] as Number).toLong()

        val changed = statusService.changeStatus(id, PaymentStatus.DETECTED, PaymentStatus.APPROVED, "컨펌 수 충족", Actor.System)

        assertThat(changed).isFalse()
        assertThat(paymentRow(paymentKey)["status"]).isEqualTo("REQUESTED")
        assertThat(history(id)).hasSize(1)
    }

    @Test
    fun `TC-PAY-17 생성부터 환불 완료까지 진행하면 전이마다 이력 1행이 남고 원인과 수행 주체가 채워진다`() {
        // 승인(WP-08)과 환불(WP-11) 전이는 해당 WP가 쓸 상태 변경 서비스로 진행한다.
        val paymentKey = json.readTree(create(a, newKey(), newOrderNo(), "1000").body)["paymentKey"].asText()
        val id = (paymentRow(paymentKey)["id"] as Number).toLong()
        val steps = listOf(
            Triple(PaymentStatus.REQUESTED, PaymentStatus.DETECTED, "요청 금액과 일치하는 입금 관측"),
            Triple(PaymentStatus.DETECTED, PaymentStatus.APPROVED, "컨펌 수 충족"),
            Triple(PaymentStatus.APPROVED, PaymentStatus.PARTIAL_REFUNDED, "부분 환불 완료"),
            Triple(PaymentStatus.PARTIAL_REFUNDED, PaymentStatus.REFUNDED, "누적 환불액이 승인액에 도달"),
        )
        steps.forEach { (from, to, reason) -> assertThat(statusService.changeStatus(id, from, to, reason, Actor.System)).isTrue() }

        val history = history(id)
        assertThat(history.map { it["from_status"] to it["to_status"] }).containsExactly(
            null to "REQUESTED",
            "REQUESTED" to "DETECTED",
            "DETECTED" to "APPROVED",
            "APPROVED" to "PARTIAL_REFUNDED",
            "PARTIAL_REFUNDED" to "REFUNDED",
        )
        assertThat(history.map { it["actor"] }).containsExactly("MERCHANT", "SYSTEM", "SYSTEM", "SYSTEM", "SYSTEM")
        assertThat(history.drop(1).map { it["reason"] }).containsExactlyElementsOf(steps.map { it.third })
        assertThat(history).allSatisfy { assertThat(it["created_at"]).isNotNull() }
        assertThat(paymentRow(paymentKey)["status"]).isEqualTo("REFUNDED")
    }

    @Test
    fun `TC-PAY-01 필수 값이나 멱등키가 없으면 400 INVALID_REQUEST`() {
        assertError(a.post(PATH, """{"orderNo":"${newOrderNo()}","amount":"100"}"""), HttpStatus.BAD_REQUEST, "INVALID_REQUEST")
        assertError(create(a, newKey(), newOrderNo(), "0"), HttpStatus.BAD_REQUEST, "INVALID_REQUEST")
        assertError(create(a, newKey(), newOrderNo(), "-5"), HttpStatus.BAD_REQUEST, "INVALID_REQUEST")
        assertError(create(a, newKey(), newOrderNo(), "1.5"), HttpStatus.BAD_REQUEST, "INVALID_REQUEST")
        assertError(create(a, newKey(), "", "100"), HttpStatus.BAD_REQUEST, "INVALID_REQUEST")
        assertError(a.post(PATH, """{"orderNo":"x"}""", mapOf(IDEMPOTENCY to newKey())), HttpStatus.BAD_REQUEST, "INVALID_REQUEST")
    }

    private fun create(client: SignedApiClient, key: String, orderNo: String, amount: String): ResponseEntity<String> =
        client.post(PATH, """{"orderNo":"$orderNo","amount":"$amount"}""", mapOf(IDEMPOTENCY to key))

    private fun assertError(response: ResponseEntity<String>, status: HttpStatus, code: String) {
        assertThat(response.statusCode).isEqualTo(status)
        val body: JsonNode = json.readTree(response.body)
        assertThat(body["code"].asText()).isEqualTo(code)
        assertThat(body["traceId"].asText()).isNotBlank()
    }

    private fun paymentRow(paymentKey: String): Map<String, Any?> =
        jdbc.queryForMap("SELECT * FROM payment WHERE payment_key = ?", paymentKey)

    private fun history(paymentId: Long): List<Map<String, Any?>> =
        jdbc.queryForList("SELECT * FROM payment_status_history WHERE payment_id = ? ORDER BY id", paymentId)

    private fun countByKey(key: String): Int =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM payment WHERE merchant_id = ? AND idempotency_key = ?",
            Int::class.java,
            merchantA.merchant.id,
            key,
        )!!

    private fun insertRefund(paymentId: Long, amount: String, status: String) {
        jdbc.update(
            "INSERT INTO refund (refund_key, payment_id, merchant_id, amount, fee_refund, to_address, status, idempotency_key, " +
                "requested_by, created_at, updated_at) VALUES (?, ?, ?, ?, 0, ?, ?, ?, 'MERCHANT', NOW(6), NOW(6))",
            Ulid.next(), paymentId, merchantA.merchant.id, amount, "0x" + "c3".repeat(20), status, newKey(),
        )
    }

    private fun newKey() = "idem-" + Ulid.next()
    private fun newOrderNo() = "ORD-" + Ulid.next()

    companion object {
        const val PATH = "/api/v1/payments"
        const val IDEMPOTENCY = "Idempotency-Key"
    }
}
