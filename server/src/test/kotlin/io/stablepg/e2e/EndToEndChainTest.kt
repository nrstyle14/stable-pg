package io.stablepg.e2e

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.stablepg.batch.BatchJobLauncher
import io.stablepg.batch.BatchRunResult
import io.stablepg.batch.BatchTrigger
import io.stablepg.chain.sweep.SweepWorker
import io.stablepg.chain.withdrawal.WithdrawalSource
import io.stablepg.chain.withdrawal.WithdrawalStatus
import io.stablepg.common.Ulid
import io.stablepg.event.OutboxRelay
import io.stablepg.event.Topics
import io.stablepg.ledger.LedgerAccount
import io.stablepg.ledger.LedgerService
import io.stablepg.merchant.MerchantService
import io.stablepg.merchant.NewMerchant
import io.stablepg.reconciliation.ReconService
import io.stablepg.settlement.SettlementService
import io.stablepg.settlement.SettlementStatus
import io.stablepg.support.SettlementFixtures.Companion.freshDates
import io.stablepg.support.SettlementFixtures.Companion.kst
import io.stablepg.support.SignedApiClient
import io.stablepg.support.WithdrawalChainSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.batch.core.BatchStatus
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.http.HttpStatus
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate

/**
 * 1단계 종단 검증(요구사항 9.3, QA 7.2). 로컬 EVM 노드에서 결제 생성부터 대사까지 한 흐름으로 실행한다.
 * 단계와 금액은 GIWA Sepolia 수동 절차서(docs/e2e-testnet.md)와 같다.
 *
 * - 결제 생성과 환불은 가맹점 서명 API로, 입금은 구매자 지갑의 토큰 전송으로 한다.
 * - 입금 감지·승인·수집 요청은 스캐너 → outbox → Kafka → 업무 컨슈머의 실제 경로로, 수집·환불·지급 전송은 워커가 노드에 보낸다.
 * - 정산과 대사는 지난 날만 기준일로 받으므로, 흐름이 끝난 뒤 이 테스트의 결제·환불·전송 시각을 새 기준일 정오(KST)로 옮긴 다음
 *   정산 Job과 대사 Job을 수동 실행한다. 시각만 옮기고 상태와 분개는 건드리지 않는다.
 *
 * 수탁 지갑에는 토큰을 따로 넣지 않는다. 환불과 지급은 이 흐름에서 수집한 토큰으로만 나간다.
 */
class EndToEndChainTest : WithdrawalChainSupport() {

    @Autowired lateinit var rest: TestRestTemplate
    @Autowired lateinit var merchants: MerchantService
    @Autowired lateinit var launcher: BatchJobLauncher
    @Autowired lateinit var settlements: SettlementService
    @Autowired lateinit var recon: ReconService
    @Autowired lateinit var ledger: LedgerService
    @Autowired lateinit var sweepWorker: SweepWorker
    @Autowired internal lateinit var relay: OutboxRelay

    private val json = jacksonObjectMapper()

    @BeforeEach
    fun setUp() {
        process()
        // 다른 테스트가 남긴 미확정 수집과 보내지 않은 출금은 이 흐름의 대상이 아니다. 그대로 두면 워커가 함께 보내
        // 수탁 지갑 잔액 변화와 대사 대상에 섞인다. 체인에 아무것도 보내지 않은 상태로만 정리한다.
        jdbc.update("UPDATE sweep SET status = 'CONFIRMED' WHERE status <> 'CONFIRMED'")
        jdbc.update("UPDATE withdrawal SET status = 'FAILED' WHERE status IN ('REQUESTED', 'SIGNED', 'SENT')")
    }

    @Test
    fun `QA-7-2 결제 생성, 입금, 승인, 수집, 부분 환불, 과다 입금, 정산, 지급, 대사를 한 번에 통과하고 원장이 온체인 잔액과 맞는다`() {
        val settlementWallet = randomAddress()
        val issued = merchants.register(NewMerchant("종단 가맹점", 100, settlementWallet))
        val merchantId = issued.merchant.id
        val api = SignedApiClient(rest, issued)
        val buyer = randomAddress()
        val vaultBefore = anvil.tokenBalance(token, vault)

        // 1. 결제 3건 생성(100, 250, 40)
        val amounts = listOf(100 * T, 250 * T, 40 * T)
        val created = amounts.map { createPayment(api, it) }
        created.forEach { assertThat(it["status"].asText()).isEqualTo("REQUESTED") }
        val keys = created.map { it["paymentKey"].asText() }
        val addresses = created.map { it["depositAddress"].asText() }
        val ids = keys.map { jdbc.queryForObject("SELECT id FROM payment WHERE payment_key = ?", Long::class.java, it)!! }

        // 2. 구매자 지갑에서 각 입금 주소로 요청 금액을 보낸다.
        anvil.mint(token, buyer, BigInteger.valueOf(amounts.sum()))
        anvil.impersonate(buyer)
        addresses.zip(amounts).forEach { (to, amount) -> anvil.transfer(token, buyer, to, BigInteger.valueOf(amount)) }
        anvil.mine(CONFIRMATIONS)
        process()

        // 3. 승인
        keys.forEach { assertThat(view(api, it)["status"].asText()).isEqualTo("APPROVED") }
        val fees = ids.map { dec("SELECT fee_amount FROM payment WHERE id = ?", it) }
        assertThat(fees).containsExactly(BigInteger.valueOf(1 * T), BigInteger.valueOf(2_500_000), BigInteger.valueOf(400_000))

        // 4. 수집: 세 입금 주소가 비고 수탁 지갑이 390 늘어난다.
        assertThat(sweepWorker.runOnce().sent).isEqualTo(3)
        anvil.mine(CONFIRMATIONS)
        process()
        val sweepIds = ids.map { jdbc.queryForObject("SELECT id FROM sweep WHERE payment_id = ? AND status = 'CONFIRMED'", Long::class.java, it)!! }
        addresses.forEach { assertThat(anvil.tokenBalance(token, it)).isZero() }
        assertThat(anvil.tokenBalance(token, vault) - vaultBefore).isEqualTo(BigInteger.valueOf(390 * T))

        // 5. 250 결제에서 100을 부분 환불하고 구매자 지갑 도착을 확인한다.
        val refundKey = refund(api, keys[1], buyer, 100 * T)
        settleAll(newWorker())
        val refundId = jdbc.queryForObject("SELECT id FROM refund WHERE refund_key = ?", Long::class.java, refundKey)!!
        assertThat(jdbc.queryForObject("SELECT status FROM refund WHERE id = ?", String::class.java, refundId)).isEqualTo("COMPLETED")
        assertThat(dec("SELECT fee_refund FROM refund WHERE id = ?", refundId)).isEqualTo(BigInteger.valueOf(1 * T)) // 2.5 × 100 ÷ 250
        assertThat(anvil.tokenBalance(token, buyer)).isEqualTo(BigInteger.valueOf(100 * T))
        with(view(api, keys[1])) {
            assertThat(this["status"].asText()).isEqualTo("PARTIAL_REFUNDED")
            assertThat(this["refunds"].single()["status"].asText()).isEqualTo("COMPLETED")
        }
        val refundTx = withdrawals.find(WithdrawalSource.REFUND, refundId)!!.txHash!!

        // 5. 네 번째 결제(10)에 15를 입금하면 승인되고, 실시간 경로가 과다 입금 불일치(초과분 5)를 등록한다. 이 결제도 수집된다.
        val over = createPayment(api, 10 * T)
        val overKey = over["paymentKey"].asText()
        val overAddress = over["depositAddress"].asText()
        val overId = jdbc.queryForObject("SELECT id FROM payment WHERE payment_key = ?", Long::class.java, overKey)!!
        anvil.mint(token, buyer, BigInteger.valueOf(15 * T))
        anvil.transfer(token, buyer, overAddress, BigInteger.valueOf(15 * T))
        anvil.mine(CONFIRMATIONS)
        process()
        assertThat(view(api, overKey)["status"].asText()).isEqualTo("APPROVED")
        val overpaid = jdbc.queryForMap("SELECT id, type, diff_amount, recon_run_id FROM recon_mismatch WHERE payment_id = ?", overId)
        assertThat(overpaid["type"]).isEqualTo("OVERPAYMENT")
        assertThat((overpaid["diff_amount"] as BigDecimal).toBigIntegerExact()).isEqualTo(BigInteger.valueOf(5 * T))
        assertThat(overpaid["recon_run_id"]).isNull()
        val overMismatchId = overpaid["id"] as Long
        assertThat(sweepWorker.runOnce().sent).isEqualTo(1)
        anvil.mine(CONFIRMATIONS)
        process()
        val overSweepId = jdbc.queryForObject("SELECT id FROM sweep WHERE payment_id = ? AND status = 'CONFIRMED'", Long::class.java, overId)!!
        assertThat(anvil.tokenBalance(token, vault) - vaultBefore).isEqualTo(BigInteger.valueOf(305 * T)) // 390 + 15 − 100

        // 6. 정산: 이 흐름을 새 기준일로 옮겨 정산 Job을 돌리고, 지급 출금이 정산 지갑에 도착할 때까지 처리한다.
        val (date) = freshDates()
        val delta = kst(date).epochSecond - Instant.now().epochSecond
        val allIds = ids + overId
        val allAddresses = addresses + overAddress
        moveToDate(delta, allIds, allAddresses, listOf(refundId), listOf(refundTx))
        launch("settlementJob", date)
        val s = settlements.findByDate(date, 0, 10_000).single { it.merchantId == merchantId }
        // 지급액 = 승인 400 − 환불 100 − 수수료(4.0 − 환급 1.0) = 297. 과다 입금 초과분은 정산에 들어가지 않는다.
        assertThat(s.approvedAmount).isEqualTo(BigInteger.valueOf(400 * T))
        assertThat(s.refundedAmount).isEqualTo(BigInteger.valueOf(100 * T))
        assertThat(s.feeAmount).isEqualTo(BigInteger.valueOf(3 * T))
        assertThat(s.payoutAmount).isEqualTo(BigInteger.valueOf(297 * T))
        assertThat(s.status).isEqualTo(SettlementStatus.CONFIRMED)
        settleAll(newWorker())
        assertThat(settlements.find(s.id)!!.status).isEqualTo(SettlementStatus.PAID)
        val payout = withdrawals.find(WithdrawalSource.SETTLEMENT, s.id)!!
        assertThat(payout.status).isEqualTo(WithdrawalStatus.CONFIRMED)
        assertThat(anvil.tokenBalance(token, settlementWallet)).isEqualTo(s.payoutAmount)
        moveToDate(delta, emptyList(), emptyList(), emptyList(), listOf(payout.txHash!!))

        // 7. 대사: 5단계의 과다 입금 외에 불일치가 없다. 대사는 이미 등록된 그 건을 다시 등록하지 않고 센다.
        // 입금 대조 4 + 승인 대조 4 + 출금 대조 2(환불, 지급) + 잔액 확인 4 + 정산 누락 확인 4
        launch("reconciliationJob", date)
        val run = recon.findRuns(date).last()
        assertThat(run.targetCount).isEqualTo(18)
        assertThat(run.matchedCount).isEqualTo(17)
        assertThat(run.mismatchCount).isEqualTo(1)
        assertThat(run.mismatchAmount).isEqualTo(BigInteger.valueOf(5 * T))
        assertThat(jdbc.queryForList(
            "SELECT id FROM recon_mismatch WHERE recon_run_id = ? OR payment_id IN (${allIds.joinToString(",")})", Long::class.java, run.id,
        )).containsExactly(overMismatchId)

        // 8. 원장: 공통 검증(QA 2.3)과 수탁 자산·온체인 잔액 일치
        assertLedgerIntegrity()
        val refs = allIds.map { "PAYMENT" to it } + (sweepIds + overSweepId).map { "SWEEP" to it } +
            listOf("REFUND" to refundId, "SETTLEMENT" to s.id, "MISMATCH" to overMismatchId)
        // 입금 주소는 모두 수집돼 비었고, 원장의 CUSTODY_DEPOSIT도 이 흐름에서 0으로 돌아왔다.
        assertThat(allAddresses.sumOf { anvil.tokenBalance(token, it) }).isZero()
        assertThat(ledgerNet(LedgerAccount.CUSTODY_DEPOSIT, refs)).isZero()
        // 수탁 지갑에는 순수수료 3과 과다 입금 5가 남고, 원장의 CUSTODY_VAULT 변화와 같다.
        val vaultDelta = anvil.tokenBalance(token, vault) - vaultBefore
        assertThat(vaultDelta).isEqualTo(BigInteger.valueOf(8 * T))
        assertThat(ledgerNet(LedgerAccount.CUSTODY_VAULT, refs)).isEqualTo(vaultDelta)
        assertThat(-ledgerNet(LedgerAccount.FEE_REVENUE, refs)).isEqualTo(BigInteger.valueOf(3 * T))
        assertThat(-ledgerNet(LedgerAccount.SUSPENSE, refs)).isEqualTo(BigInteger.valueOf(5 * T))
        assertThat(ledger.balance(LedgerAccount.MERCHANT_PAYABLE, merchantId)).isZero()
    }

    // ---- 도우미 ----

    private fun createPayment(api: SignedApiClient, amount: Long): JsonNode {
        val response = api.post(
            "/api/v1/payments",
            """{"orderNo":"E2E-${Ulid.next()}","amount":"$amount"}""",
            mapOf("Idempotency-Key" to Ulid.next()),
        )
        assertThat(response.statusCode).describedAs(response.body).isEqualTo(HttpStatus.CREATED)
        return json.readTree(response.body)
    }

    private fun view(api: SignedApiClient, paymentKey: String): JsonNode {
        val response = api.get("/api/v1/payments/$paymentKey")
        assertThat(response.statusCode).describedAs(response.body).isEqualTo(HttpStatus.OK)
        return json.readTree(response.body)
    }

    private fun refund(api: SignedApiClient, paymentKey: String, to: String, amount: Long): String {
        val response = api.post(
            "/api/v1/payments/$paymentKey/refunds",
            """{"amount":"$amount","toAddress":"$to"}""",
            mapOf("Idempotency-Key" to Ulid.next()),
        )
        assertThat(response.statusCode).describedAs(response.body).isEqualTo(HttpStatus.ACCEPTED)
        return json.readTree(response.body)["refundKey"].asText()
    }

    /** 스캔을 따라잡고, outbox를 모두 발행하고, payment-matcher와 sweep-requester가 끝까지 처리할 때까지 기다린다. */
    private fun process() {
        catchUp()
        while (relay.relayOnce() > 0) Unit
        awaitConsumerIdle("payment-matcher", Topics.CHAIN_TRANSFER)
        while (relay.relayOnce() > 0) Unit
        awaitConsumerIdle("sweep-requester", Topics.PAYMENT, Topics.RECON)
    }

    /** 결제·입금 전송·환불·출금 전송의 시각을 [delta]초만큼 옮긴다. 정산은 승인·완료 시각으로, 대사는 생성·감지 시각으로 대상을 고른다. */
    private fun moveToDate(delta: Long, paymentIds: List<Long>, depositAddresses: List<String>, refundIds: List<Long>, withdrawalTxs: List<String>) {
        paymentIds.forEach {
            jdbc.update(
                """
                UPDATE payment SET created_at = TIMESTAMPADD(SECOND, ?, created_at), expires_at = TIMESTAMPADD(SECOND, ?, expires_at),
                       approved_at = TIMESTAMPADD(SECOND, ?, approved_at), updated_at = TIMESTAMPADD(SECOND, ?, updated_at)
                 WHERE id = ?
                """.trimIndent(),
                delta, delta, delta, delta, it,
            )
        }
        depositAddresses.forEach {
            jdbc.update("UPDATE chain_transfer SET created_at = TIMESTAMPADD(SECOND, ?, created_at) WHERE direction = 'DEPOSIT' AND to_address = ?", delta, it)
        }
        refundIds.forEach {
            jdbc.update(
                """
                UPDATE refund SET created_at = TIMESTAMPADD(SECOND, ?, created_at), completed_at = TIMESTAMPADD(SECOND, ?, completed_at),
                       updated_at = TIMESTAMPADD(SECOND, ?, updated_at)
                 WHERE id = ?
                """.trimIndent(),
                delta, delta, delta, it,
            )
        }
        withdrawalTxs.forEach {
            jdbc.update("UPDATE chain_transfer SET created_at = TIMESTAMPADD(SECOND, ?, created_at) WHERE direction = 'WITHDRAWAL' AND tx_hash = ?", delta, it)
        }
    }

    private fun launch(job: String, date: LocalDate) {
        val result = launcher.launch(job, date.toString(), BatchTrigger.MANUAL) as BatchRunResult.Executed
        assertThat(result.status).describedAs(job).isEqualTo(BatchStatus.COMPLETED)
    }

    /** QA 2.3 공통 검증: 분개 묶음마다 차대 일치, 전체 차대 일치, 같은 원인·회차의 분개 묶음은 하나. */
    private fun assertLedgerIntegrity() {
        assertThat(jdbc.queryForList(
            "SELECT txn_id FROM ledger_entry GROUP BY txn_id " +
                "HAVING SUM(CASE WHEN side = 'DR' THEN amount ELSE 0 END) <> SUM(CASE WHEN side = 'CR' THEN amount ELSE 0 END)",
            Long::class.java,
        )).isEmpty()
        assertThat(ledger.trialBalance().balanced).isTrue()
        assertThat(jdbc.queryForList(
            "SELECT txn_type FROM ledger_txn GROUP BY txn_type, ref_type, ref_id, attempt HAVING COUNT(*) > 1", String::class.java,
        )).isEmpty()
    }

    /** 계정의 차변 − 대변을 주어진 원인(ref_type, ref_id)의 분개로만 더한다. 다른 테스트가 같은 계정에 남긴 분개를 빼기 위해서다. */
    private fun ledgerNet(account: LedgerAccount, refs: List<Pair<String, Long>>): BigInteger = refs.sumOf { (type, id) ->
        jdbc.queryForObject(
            """
            SELECT COALESCE(SUM(CASE e.side WHEN 'DR' THEN e.amount ELSE -e.amount END), 0)
              FROM ledger_entry e JOIN ledger_txn t ON t.id = e.txn_id
             WHERE t.ref_type = ? AND t.ref_id = ? AND e.account_code = ?
            """.trimIndent(),
            BigDecimal::class.java, type, id, account.name,
        )!!.toBigIntegerExact()
    }

    private fun dec(sql: String, id: Long): BigInteger = jdbc.queryForObject(sql, BigDecimal::class.java, id)!!.toBigIntegerExact()

    companion object {
        private const val T = 1_000_000L
    }
}
