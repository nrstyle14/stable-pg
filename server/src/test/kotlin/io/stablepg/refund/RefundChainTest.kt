package io.stablepg.refund

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.stablepg.common.Ulid
import io.stablepg.merchant.MerchantService
import io.stablepg.merchant.NewMerchant
import io.stablepg.support.SignedApiClient
import io.stablepg.support.WithdrawalChainSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.http.HttpStatus
import java.math.BigDecimal
import java.math.BigInteger

/**
 * 환불 전 과정(PAY-08, 11). API로 접수하고, 출금 워커가 로컬 EVM 노드에 보내고, 스캐너 확정 또는 실패 영수증으로 끝난다.
 * 승인된 결제는 API로 만든 결제를 SQL로 APPROVED로 바꿔 준비하고, 수탁 지갑에는 토큰을 직접 발행해 둔다.
 */
class RefundChainTest : WithdrawalChainSupport() {

    @Autowired lateinit var rest: TestRestTemplate
    @Autowired lateinit var merchants: MerchantService

    private val json = jacksonObjectMapper()
    private lateinit var api: SignedApiClient
    private var merchantId = 0L

    @BeforeEach
    fun setUp() {
        val issued = merchants.register(NewMerchant("환불 체인 가맹점", 100, "0x" + "d4".repeat(20)))
        merchantId = issued.merchant.id
        api = SignedApiClient(rest, issued)
        catchUp()
    }

    @Test
    fun `TC-REF-01 승인액 100, 수수료 1인 결제를 전액 환불하면 환불 COMPLETED, 결제 REFUNDED, 환급 수수료 1, 구매자 지갑에 100 도착`() {
        val p = approved(100, fee = 1)
        val buyer = randomAddress()
        fundVault(100)

        val refundKey = refund(p, buyer, 100)
        assertThat(refundRow(refundKey)["status"]).isEqualTo("SENDING")
        settleAll(newWorker())

        val row = refundRow(refundKey)
        val refundId = row["id"] as Long
        assertThat(row["status"]).isEqualTo("COMPLETED")
        assertThat(row["completed_at"]).isNotNull()
        assertThat(dec(row["fee_refund"])).isEqualTo(BigInteger.ONE)
        assertThat(paymentStatus(p)).isEqualTo("REFUNDED")
        assertThat(history(p)).endsWith("APPROVED>REFUNDED")
        assertThat(anvil.tokenBalance(token, buyer)).isEqualTo(BigInteger.valueOf(100))
        assertThat(withdrawalTransfers(buyer)).isEqualTo(1)

        assertThat(journalCount("REFUND_ACCEPTED", refundId)).isEqualTo(1)
        assertThat(journalCount("REFUND_COMPLETED", refundId)).isEqualTo(1)
        assertThat(entry("REFUND_ACCEPTED", refundId, "FEE_REVENUE", "DR")).isEqualTo(BigInteger.ONE)
        assertThat(entry("REFUND_ACCEPTED", refundId, "MERCHANT_PAYABLE", "DR")).isEqualTo(BigInteger.valueOf(99))
        assertThat(entry("REFUND_COMPLETED", refundId, "CUSTODY_VAULT", "CR")).isEqualTo(BigInteger.valueOf(100))
        assertThat(refundPayableBalance(refundId)).isZero()
        assertThat(outbox("refund.completed", p.key)).isEqualTo(1)

        val view = json.readTree(api.get("/api/v1/refunds/$refundKey").body)
        assertThat(view["status"].asText()).isEqualTo("COMPLETED")
        assertThat(view["txHash"].asText()).isEqualTo(
            jdbc.queryForObject("SELECT tx_hash FROM withdrawal WHERE source_type = 'REFUND' AND source_id = ?", String::class.java, refundId),
        )
    }

    @Test
    fun `TC-REF-02 승인액 100인 결제에서 40을 환불하면 결제 PARTIAL_REFUNDED, 환급 수수료는 비율대로 절사`() {
        val p = approved(100, fee = 3)
        val buyer = randomAddress()
        fundVault(40)

        val refundKey = refund(p, buyer, 40)
        settleAll(newWorker())

        val row = refundRow(refundKey)
        assertThat(row["status"]).isEqualTo("COMPLETED")
        assertThat(dec(row["fee_refund"])).isEqualTo(BigInteger.ONE) // 3 × 40 ÷ 100 = 1.2 → 1
        assertThat(paymentStatus(p)).isEqualTo("PARTIAL_REFUNDED")
        assertThat(anvil.tokenBalance(token, buyer)).isEqualTo(BigInteger.valueOf(40))
        assertThat(reserved(p)).isEqualTo(BigInteger.valueOf(40))
    }

    @Test
    fun `TC-REF-03 40 환불 뒤 60을 환불하면 결제 REFUNDED, 환급 수수료 합계가 승인 수수료와 같음`() {
        val p = approved(100, fee = 3)
        val buyer = randomAddress()
        fundVault(100)
        val worker = newWorker()

        val first = refund(p, buyer, 40)
        settleAll(worker)
        assertThat(paymentStatus(p)).isEqualTo("PARTIAL_REFUNDED")
        val second = refund(p, buyer, 60)
        settleAll(worker)

        assertThat(dec(refundRow(first)["fee_refund"])).isEqualTo(BigInteger.ONE)
        assertThat(dec(refundRow(second)["fee_refund"])).isEqualTo(BigInteger.TWO) // 마지막 환불은 남은 수수료 전부
        assertThat(refundRows(p).map { dec(it["fee_refund"]) }.fold(BigInteger.ZERO, BigInteger::add)).isEqualTo(BigInteger.valueOf(3))
        assertThat(paymentStatus(p)).isEqualTo("REFUNDED")
        assertThat(history(p)).endsWith("APPROVED>PARTIAL_REFUNDED", "PARTIAL_REFUNDED>REFUNDED")
        assertThat(anvil.tokenBalance(token, buyer)).isEqualTo(BigInteger.valueOf(100))
    }

    @Test
    fun `TC-REF-10 출금 트랜잭션이 실패하면 환불 FAILED, REFUND_FAILED 분개, 예약 한도 복구, 다시 요청하면 성공`() {
        val p = approved(100, fee = 1)
        val buyer = randomAddress()
        fundVault(100)

        val failedKey = refund(p, buyer, 100)
        assertThat(newWorker(unreachable()).runOnce().signed).isEqualTo(1)
        // 서명 뒤 수탁 지갑 잔액을 0으로 만들어 보낸 출금이 블록 안에서 되돌려지게 한다.
        withEmptyVault {
            val worker = newWorker()
            assertThat(worker.runOnce().sent).isEqualTo(1)
            anvil.mine(CONFIRMATIONS)
            catchUp()
            assertThat(worker.runOnce().failed).isEqualTo(1)
        }

        val failed = refundRow(failedKey)
        val failedId = failed["id"] as Long
        assertThat(failed["status"]).isEqualTo("FAILED")
        assertThat(journalCount("REFUND_FAILED", failedId)).isEqualTo(1)
        assertThat(journalCount("REFUND_COMPLETED", failedId)).isZero()
        assertThat(entry("REFUND_FAILED", failedId, "FEE_REVENUE", "CR")).isEqualTo(BigInteger.ONE)
        assertThat(entry("REFUND_FAILED", failedId, "MERCHANT_PAYABLE", "CR")).isEqualTo(BigInteger.valueOf(99))
        assertThat(refundPayableBalance(failedId)).isZero()
        assertThat(reserved(p)).isZero()
        assertThat(paymentStatus(p)).isEqualTo("APPROVED")
        assertThat(outbox("refund.failed", p.key)).isEqualTo(1)
        assertThat(anvil.tokenBalance(token, buyer)).isZero()

        // 새 멱등키로 다시 요청하면 성공한다.
        val retryKey = refund(p, buyer, 100)
        settleAll(newWorker())

        val retry = refundRow(retryKey)
        assertThat(retry["status"]).isEqualTo("COMPLETED")
        assertThat(dec(retry["fee_refund"])).isEqualTo(BigInteger.ONE)
        assertThat(paymentStatus(p)).isEqualTo("REFUNDED")
        assertThat(reserved(p)).isEqualTo(BigInteger.valueOf(100))
        assertThat(anvil.tokenBalance(token, buyer)).isEqualTo(BigInteger.valueOf(100))
    }

    // ---- 도우미 ----

    private data class Approved(val id: Long, val key: String)

    private fun approved(amount: Long, fee: Long): Approved {
        val key = json.readTree(
            api.post(
                "/api/v1/payments",
                """{"orderNo":"ORD-${Ulid.next()}","amount":"$amount"}""",
                mapOf("Idempotency-Key" to Ulid.next()),
            ).body,
        )["paymentKey"].asText()
        jdbc.update(
            "UPDATE payment SET status = 'APPROVED', fee_amount = ?, approved_at = UTC_TIMESTAMP(6) WHERE payment_key = ?",
            fee, key,
        )
        return Approved(jdbc.queryForObject("SELECT id FROM payment WHERE payment_key = ?", Long::class.java, key)!!, key)
    }

    private fun refund(p: Approved, to: String, amount: Long): String {
        val response = api.post(
            "/api/v1/payments/${p.key}/refunds",
            """{"amount":"$amount","toAddress":"$to"}""",
            mapOf("Idempotency-Key" to Ulid.next()),
        )
        assertThat(response.statusCode).describedAs(response.body).isEqualTo(HttpStatus.ACCEPTED)
        return json.readTree(response.body)["refundKey"].asText()
    }

    private fun refundRow(refundKey: String): Map<String, Any?> = jdbc.queryForMap("SELECT * FROM refund WHERE refund_key = ?", refundKey)

    private fun refundRows(p: Approved): List<Map<String, Any?>> = jdbc.queryForList("SELECT * FROM refund WHERE payment_id = ? ORDER BY id", p.id)

    private fun paymentStatus(p: Approved): String = jdbc.queryForObject("SELECT status FROM payment WHERE id = ?", String::class.java, p.id)!!

    private fun reserved(p: Approved): BigInteger =
        jdbc.queryForObject("SELECT refund_reserved FROM payment WHERE id = ?", BigDecimal::class.java, p.id)!!.toBigIntegerExact()

    private fun history(p: Approved): List<String> = jdbc.queryForList(
        "SELECT CONCAT(COALESCE(from_status, 'null'), '>', to_status) FROM payment_status_history WHERE payment_id = ? ORDER BY id",
        String::class.java, p.id,
    )

    private fun journalCount(type: String, refundId: Long): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM ledger_txn WHERE txn_type = ? AND ref_type = 'REFUND' AND ref_id = ?", Int::class.java, type, refundId,
    )!!

    private fun entry(type: String, refundId: Long, account: String, side: String): BigInteger = jdbc.queryForObject(
        """
        SELECT COALESCE(SUM(e.amount), 0) FROM ledger_entry e JOIN ledger_txn t ON t.id = e.txn_id
         WHERE t.txn_type = ? AND t.ref_type = 'REFUND' AND t.ref_id = ? AND e.account_code = ? AND e.side = ?
        """.trimIndent(),
        BigDecimal::class.java, type, refundId, account, side,
    )!!.toBigIntegerExact()

    /** 환불 하나의 REFUND_PAYABLE 잔액(대변 − 차변). 완료·실패 뒤에는 0이어야 한다. */
    private fun refundPayableBalance(refundId: Long): BigInteger = jdbc.queryForObject(
        """
        SELECT COALESCE(SUM(CASE e.side WHEN 'CR' THEN e.amount ELSE -e.amount END), 0)
          FROM ledger_entry e JOIN ledger_txn t ON t.id = e.txn_id
         WHERE t.ref_type = 'REFUND' AND t.ref_id = ? AND e.account_code = 'REFUND_PAYABLE'
        """.trimIndent(),
        BigDecimal::class.java, refundId,
    )!!.toBigIntegerExact()

    private fun outbox(type: String, paymentKey: String): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM outbox_event WHERE event_type = ? AND aggregate_key = ?", Int::class.java, type, paymentKey,
    )!!

    private fun dec(value: Any?): BigInteger = (value as BigDecimal).toBigIntegerExact()
}
