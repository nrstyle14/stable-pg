package io.stablepg.refund

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.stablepg.common.Ulid
import io.stablepg.merchant.MerchantService
import io.stablepg.merchant.NewMerchant
import io.stablepg.support.IntegrationTestSupport
import io.stablepg.support.SignedApiClient
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import java.math.BigInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 환불 요청·조회 API(PAY-08, 09, NFR-03). 출금 워커는 돌리지 않는다. 전송·확정은 [RefundChainTest]에서 본다.
 * 승인된 결제는 API로 만든 결제를 SQL로 APPROVED로 바꿔 준비한다(승인 경로는 PaymentMatcherChainTest가 검증한다).
 * 이 클래스가 만든 출금은 체인 테스트의 출금 워커가 집어 가지 않도록 테스트마다 지운다.
 */
class RefundApiIntegrationTest : IntegrationTestSupport() {

    @Autowired lateinit var rest: TestRestTemplate
    @Autowired lateinit var merchants: MerchantService
    @Autowired lateinit var jdbc: JdbcTemplate

    private val json = jacksonObjectMapper()
    private var merchantIds = mutableListOf<Long>()
    private lateinit var a: SignedApiClient
    private lateinit var b: SignedApiClient

    @BeforeEach
    fun setUp() {
        val ma = merchants.register(NewMerchant("환불 가맹점 A", 100, "0x" + "c1".repeat(20)))
        val mb = merchants.register(NewMerchant("환불 가맹점 B", 100, "0x" + "c2".repeat(20)))
        merchantIds += listOf(ma.merchant.id, mb.merchant.id)
        a = SignedApiClient(rest, ma)
        b = SignedApiClient(rest, mb)
    }

    @AfterEach
    fun cleanUp() {
        merchantIds.forEach {
            jdbc.update(
                "DELETE w FROM withdrawal w JOIN refund r ON w.source_type = 'REFUND' AND w.source_id = r.id WHERE r.merchant_id = ?",
                it,
            )
        }
        merchantIds.clear()
    }

    @Test
    fun `환불을 요청하면 202, SENDING, 같은 트랜잭션에 REFUND_ACCEPTED 분개, 출금 1건, refund_accepted 기록`() {
        val p = approved(a, 100, fee = 1)
        val response = refund(a, p, newKey(), "40")

        assertThat(response.statusCode).isEqualTo(HttpStatus.ACCEPTED)
        val body = json.readTree(response.body)
        assertThat(body["refundKey"].asText()).hasSize(26)
        assertThat(body["paymentKey"].asText()).isEqualTo(p.key)
        assertThat(body["amount"].asText()).isEqualTo("40")
        assertThat(body["status"].asText()).isEqualTo("SENDING")
        assertThat(body["txHash"].isNull).isTrue()

        val row = refundRow(body["refundKey"].asText())
        assertThat(row["fee_refund"].toString()).isEqualTo("0") // 1 × 40 ÷ 100 = 0.4 → 0
        assertThat(row["to_address"]).isEqualTo(BUYER)
        assertThat(row["requested_by"]).isEqualTo("MERCHANT")
        assertThat(row["reason"]).isEqualTo("부분 취소")
        assertThat(body["reason"].asText()).isEqualTo("부분 취소")
        assertThat(reserved(p)).isEqualTo(BigInteger.valueOf(40))
        assertThat(journalCount("REFUND_ACCEPTED", row["id"] as Long)).isEqualTo(1)
        assertThat(withdrawals(row["id"] as Long)).containsExactly("REQUESTED")
        assertThat(outbox("refund.accepted", p.key)).isEqualTo(1)

        val get = json.readTree(a.get("/api/v1/refunds/${body["refundKey"].asText()}").body)
        assertThat(get["status"].asText()).isEqualTo("SENDING")
        assertThat(get["amount"].asText()).isEqualTo("40")
        assertThat(get["reason"].asText()).isEqualTo("부분 취소")
    }

    @Test
    fun `TC-REF-04 승인액 100인 결제에서 40 환불 뒤 70을 요청하면 422 REFUND_AMOUNT_EXCEEDED, refund_reserved 40 유지`() {
        val p = approved(a, 100, fee = 1)
        assertThat(refund(a, p, newKey(), "40").statusCode).isEqualTo(HttpStatus.ACCEPTED)

        val response = refund(a, p, newKey(), "70")

        assertThat(response.statusCode).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY)
        assertThat(code(response)).isEqualTo("REFUND_AMOUNT_EXCEEDED")
        assertThat(reserved(p)).isEqualTo(BigInteger.valueOf(40))
        assertThat(refundCount(p)).isEqualTo(1)
    }

    @Test
    fun `TC-REF-05 같은 멱등키로 환불을 두 번 요청하면 환불 1건, 출금 1건, 같은 응답`() {
        val p = approved(a, 100, fee = 1)
        val key = newKey()
        val first = json.readTree(refund(a, p, key, "30").body)
        val second = refund(a, p, key, "30")

        assertThat(second.statusCode).isEqualTo(HttpStatus.ACCEPTED)
        assertThat(json.readTree(second.body)["refundKey"].asText()).isEqualTo(first["refundKey"].asText())
        assertThat(refundCount(p)).isEqualTo(1)
        assertThat(withdrawals(refundRow(first["refundKey"].asText())["id"] as Long)).hasSize(1)
        assertThat(reserved(p)).isEqualTo(BigInteger.valueOf(30))
    }

    @Test
    fun `TC-REF-05 같은 멱등키에 다른 금액이면 409 IDEMPOTENCY_CONFLICT`() {
        val p = approved(a, 100, fee = 1)
        val key = newKey()
        refund(a, p, key, "30")

        val response = refund(a, p, key, "31")

        assertThat(response.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat(code(response)).isEqualTo("IDEMPOTENCY_CONFLICT")
        assertThat(reserved(p)).isEqualTo(BigInteger.valueOf(30))
    }

    @Test
    fun `TC-REF-05 같은 멱등키에 다른 사유면 409 IDEMPOTENCY_CONFLICT`() {
        val p = approved(a, 100, fee = 1)
        val key = newKey()
        refund(a, p, key, "30")

        val response = a.post(
            "/api/v1/payments/${p.key}/refunds",
            """{"amount":"30","toAddress":"$BUYER","reason":"다른 사유"}""",
            mapOf("Idempotency-Key" to key),
        )

        assertThat(response.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat(code(response)).isEqualTo("IDEMPOTENCY_CONFLICT")
    }

    @Test
    fun `환불 사유는 선택값이고, 200자를 넘으면 400 INVALID_REQUEST`() {
        val p = approved(a, 100, fee = 1)
        val withoutReason = a.post("/api/v1/payments/${p.key}/refunds", """{"amount":"10","toAddress":"$BUYER"}""", mapOf("Idempotency-Key" to newKey()))
        assertThat(withoutReason.statusCode).isEqualTo(HttpStatus.ACCEPTED)
        assertThat(json.readTree(withoutReason.body)["reason"].isNull).isTrue()
        assertThat(refundRow(json.readTree(withoutReason.body)["refundKey"].asText())["reason"]).isNull()

        val tooLong = a.post(
            "/api/v1/payments/${p.key}/refunds",
            """{"amount":"10","toAddress":"$BUYER","reason":"${"가".repeat(201)}"}""",
            mapOf("Idempotency-Key" to newKey()),
        )
        assertThat(tooLong.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat(code(tooLong)).isEqualTo("INVALID_REQUEST")
        assertThat(reserved(p)).isEqualTo(BigInteger.TEN)
    }

    @Test
    fun `TC-REF-05 같은 멱등키로 동시에 두 번 요청해도 환불 1건, 두 응답 모두 같은 환불`() {
        val p = approved(a, 100, fee = 1)
        val key = newKey()
        val responses = concurrently(2) { refund(a, p, key, "60") }

        assertThat(responses.map { it.statusCode }).containsOnly(HttpStatus.ACCEPTED)
        assertThat(responses.map { json.readTree(it.body)["refundKey"].asText() }.toSet()).hasSize(1)
        assertThat(refundCount(p)).isEqualTo(1)
        assertThat(reserved(p)).isEqualTo(BigInteger.valueOf(60))
    }

    @Test
    fun `TC-REF-06 REQUESTED, EXPIRED, REFUNDED 상태의 결제에 환불을 요청하면 409 INVALID_PAYMENT_STATUS`() {
        for (status in listOf("REQUESTED", "EXPIRED", "REFUNDED")) {
            val p = approved(a, 100, fee = 1)
            jdbc.update("UPDATE payment SET status = ? WHERE id = ?", status, p.id)

            val response = refund(a, p, newKey(), "10")

            assertThat(response.statusCode).describedAs(status).isEqualTo(HttpStatus.CONFLICT)
            assertThat(code(response)).describedAs(status).isEqualTo("INVALID_PAYMENT_STATUS")
            assertThat(reserved(p)).isZero()
            assertThat(refundCount(p)).isZero()
        }
    }

    @Test
    fun `TC-REF-11 수신 주소 없이, 형식이 틀린 주소로, 플랫폼 주소로 요청하면 400 INVALID_REQUEST`() {
        val p = approved(a, 100, fee = 1)
        val bodies = listOf(
            """{"amount":"10"}""",
            """{"amount":"10","toAddress":"0x1234"}""",
            """{"amount":"10","toAddress":"not-an-address"}""",
            """{"amount":"10","toAddress":"0x${"g".repeat(40)}"}""",
            // 입금 주소, 수탁 지갑, 0 주소로 보낸 출금은 스캐너가 입금·수집으로 잘못 분류한다.
            """{"amount":"10","toAddress":"${p.depositAddress}"}""",
            """{"amount":"10","toAddress":"${System.getProperty("VAULT_ADDRESS")}"}""",
            """{"amount":"10","toAddress":"0x${"0".repeat(40)}"}""",
        )
        for (body in bodies) {
            val response = a.post("/api/v1/payments/${p.key}/refunds", body, mapOf("Idempotency-Key" to newKey()))
            assertThat(response.statusCode).describedAs(body).isEqualTo(HttpStatus.BAD_REQUEST)
            assertThat(code(response)).describedAs(body).isEqualTo("INVALID_REQUEST")
        }
        assertThat(reserved(p)).isZero()
        assertThat(refundCount(p)).isZero()
    }

    @Test
    fun `TC-NFR-02 승인액 100인 결제에 60 환불을 동시에 2회 요청하면 1건 성공, 1건 422, refund_reserved 60`() {
        val p = approved(a, 100, fee = 1)

        val responses = concurrently(2) { refund(a, p, newKey(), "60") }

        assertThat(responses.map { it.statusCode })
            .containsExactlyInAnyOrder(HttpStatus.ACCEPTED, HttpStatus.UNPROCESSABLE_ENTITY)
        assertThat(code(responses.single { it.statusCode == HttpStatus.UNPROCESSABLE_ENTITY })).isEqualTo("REFUND_AMOUNT_EXCEEDED")
        assertThat(reserved(p)).isEqualTo(BigInteger.valueOf(60))
        assertThat(refundCount(p)).isEqualTo(1)
    }

    @Test
    fun `TC-PAY-06 가맹점 B의 키로 가맹점 A의 결제에 환불을 요청하거나 환불을 조회하면 404`() {
        val p = approved(a, 100, fee = 1)
        val refundKey = json.readTree(refund(a, p, newKey(), "10").body)["refundKey"].asText()

        val byOther = refund(b, p, newKey(), "10")
        assertThat(byOther.statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(code(byOther)).isEqualTo("PAYMENT_NOT_FOUND")

        val get = b.get("/api/v1/refunds/$refundKey")
        assertThat(get.statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(code(get)).isEqualTo("REFUND_NOT_FOUND")
        assertThat(reserved(p)).isEqualTo(BigInteger.TEN)
    }

    @Test
    fun `결제 조회 응답에 환불 내역이 담긴다`() {
        val p = approved(a, 100, fee = 1)
        val refundKey = json.readTree(refund(a, p, newKey(), "25").body)["refundKey"].asText()

        val refunds = json.readTree(a.get("/api/v1/payments/${p.key}").body)["refunds"]
        assertThat(refunds).hasSize(1)
        assertThat(refunds[0]["refundKey"].asText()).isEqualTo(refundKey)
        assertThat(refunds[0]["status"].asText()).isEqualTo("SENDING")
    }

    // ---- 도우미 ----

    private data class Approved(val id: Long, val key: String, val depositAddress: String)

    private fun approved(client: SignedApiClient, amount: Long, fee: Long): Approved {
        val body = json.readTree(
            client.post(
                "/api/v1/payments",
                """{"orderNo":"ORD-${Ulid.next()}","amount":"$amount"}""",
                mapOf("Idempotency-Key" to newKey()),
            ).body,
        )
        val key = body["paymentKey"].asText()
        jdbc.update(
            "UPDATE payment SET status = 'APPROVED', fee_amount = ?, approved_at = UTC_TIMESTAMP(6) WHERE payment_key = ?",
            fee, key,
        )
        val id = jdbc.queryForObject("SELECT id FROM payment WHERE payment_key = ?", Long::class.java, key)!!
        return Approved(id, key, body["depositAddress"].asText())
    }

    private fun refund(client: SignedApiClient, p: Approved, key: String, amount: String): ResponseEntity<String> =
        client.post(
            "/api/v1/payments/${p.key}/refunds",
            """{"amount":"$amount","toAddress":"$BUYER_MIXED","reason":"부분 취소"}""",
            mapOf("Idempotency-Key" to key),
        )

    private fun <T> concurrently(n: Int, block: () -> T): List<T> {
        val pool = Executors.newFixedThreadPool(n)
        val ready = CountDownLatch(n)
        val go = CountDownLatch(1)
        val futures = (1..n).map { pool.submit<T> { ready.countDown(); go.await(); block() } }
        ready.await()
        go.countDown()
        return futures.map { it.get(30, TimeUnit.SECONDS) }.also { pool.shutdown() }
    }

    private fun code(response: ResponseEntity<String>): String = json.readTree(response.body)["code"].asText()

    private fun reserved(p: Approved): BigInteger =
        jdbc.queryForObject("SELECT refund_reserved FROM payment WHERE id = ?", java.math.BigDecimal::class.java, p.id)!!.toBigIntegerExact()

    private fun refundCount(p: Approved): Int =
        jdbc.queryForObject("SELECT COUNT(*) FROM refund WHERE payment_id = ?", Int::class.java, p.id)!!

    private fun refundRow(refundKey: String): Map<String, Any?> =
        jdbc.queryForMap("SELECT * FROM refund WHERE refund_key = ?", refundKey)

    private fun withdrawals(refundId: Long): List<String> =
        jdbc.queryForList("SELECT status FROM withdrawal WHERE source_type = 'REFUND' AND source_id = ?", String::class.java, refundId)

    private fun journalCount(type: String, refundId: Long): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM ledger_txn WHERE txn_type = ? AND ref_type = 'REFUND' AND ref_id = ?", Int::class.java, type, refundId,
    )!!

    private fun outbox(type: String, paymentKey: String): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM outbox_event WHERE event_type = ? AND aggregate_key = ?", Int::class.java, type, paymentKey,
    )!!

    private fun newKey() = Ulid.next()

    companion object {
        private const val BUYER = "0x7e5700000000000000000000000000000000b0b0"
        /** 대소문자가 섞여 들어와도 소문자로 저장한다. */
        private val BUYER_MIXED = BUYER.replace("e", "E")
    }
}
