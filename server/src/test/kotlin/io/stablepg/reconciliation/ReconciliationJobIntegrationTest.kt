package io.stablepg.reconciliation

import io.stablepg.batch.BatchJobLauncher
import io.stablepg.batch.BatchRunResult
import io.stablepg.batch.BatchTrigger
import io.stablepg.chain.withdrawal.WithdrawalService
import io.stablepg.chain.withdrawal.WithdrawalSource
import io.stablepg.chain.withdrawal.WithdrawalStatus
import io.stablepg.ledger.LedgerService
import io.stablepg.merchant.MerchantService
import io.stablepg.support.IntegrationTestSupport
import io.stablepg.support.ReconFaults
import io.stablepg.support.SettlementFixtures
import io.stablepg.support.SettlementFixtures.Companion.freshDates
import io.stablepg.support.SettlementFixtures.Companion.kst
import io.stablepg.support.SettlementFixtures.Companion.randomAddress
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.batch.core.BatchStatus
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.concurrent.ThreadLocalRandom

/**
 * reconciliationJob(설계 9.5)과 불일치 조치(REC-03, REC-04). 체인 없이 전송 행을 SQL로 넣는다.
 * 잔액 확인 스텝의 온체인 잔액은 수집한 이벤트 합과 같다고 두고([ReconFaults.balanceAt]), 고정 블록은 [ReconFaults.scannedBlock]으로 준다.
 * 온체인 잔액 비교 자체는 체인 테스트(ReconciliationChainTest)가 검증한다.
 */
class ReconciliationJobIntegrationTest : IntegrationTestSupport() {

    @Autowired lateinit var launcher: BatchJobLauncher
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var ledger: LedgerService
    @Autowired lateinit var merchants: MerchantService
    @Autowired lateinit var transactionManager: PlatformTransactionManager
    @Autowired lateinit var mismatches: MismatchService
    @Autowired lateinit var resolution: MismatchResolutionService
    @Autowired lateinit var recon: ReconService
    @Autowired lateinit var withdrawals: WithdrawalService
    @Autowired internal lateinit var refundHandler: MismatchRefundHandler

    private val fx by lazy { SettlementFixtures(jdbc, ledger, merchants, transactionManager) }
    private val tx by lazy { TransactionTemplate(transactionManager) }

    @BeforeEach
    fun setUp() {
        ReconFaults.scannedBlock = BLOCK
        ReconFaults.balanceAt = ::collectedBalance
        // 다른 테스트 클래스가 남긴 미확정 수집은 이 클래스의 검증 대상이 아니다. 그대로 두면 잔액 확인 대상에 섞여 건수가 달라진다.
        jdbc.update("UPDATE sweep SET status = 'CONFIRMED' WHERE status <> 'CONFIRMED'")
    }

    @AfterEach
    fun tearDown() = ReconFaults.reset()

    @Test
    fun `TC-REC-09 승인된 결제가 정산 명세에서 빠지면 정산 누락 1건`() {
        val (date) = freshDates()
        val m = fx.merchant(feeBps = 100)
        val kept = approvedWithDeposit(m, 1_000_000, date)
        val dropped = approvedWithDeposit(m, 2_000_000, date)
        itemize(kept)

        val run = reconcile(date)

        val missing = mismatchesOf(run.id, MismatchType.SETTLEMENT_MISSING)
        assertThat(missing).hasSize(1)
        with(missing.single()) {
            assertThat(paymentId).isEqualTo(dropped.id)
            assertThat(merchantId).isEqualTo(m)
            assertThat(diffAmount).isEqualTo(dropped.amount)
            assertThat(dedupKey).isEqualTo("payment:${dropped.id}")
            assertThat(status).isEqualTo(MismatchStatus.OPEN)
        }
        assertThat(mismatchesOfPayment(kept.id)).isEmpty()
    }

    @Test
    fun `TC-REC-10 불일치가 있는 날의 대사를 두 번 실행하면 불일치 행과 미확인 입금 분개가 늘지 않는다`() {
        val (date) = freshDates()
        val m = fx.merchant(feeBps = 100)
        itemize(approvedWithDeposit(m, 1_000_000, date))
        val lost = fx.approved(m, 3_000_000, kst(date)).also(::itemize) // 연결된 입금 전송이 없어 소실 트랜잭션
        val late = expiredPayment(m, 5_000_000, date)
        val lateTransfer = insertDeposit(late, 5_000_000, kst(date).plusSeconds(3600), linked = false)

        val first = reconcile(date)
        val rowsAfterFirst = jdbc.queryForObject("SELECT COUNT(*) FROM recon_mismatch", Long::class.java)
        val lateMismatch = mismatches.findByKey(listOf(MismatchType.LATE_DEPOSIT), "transfer:$lateTransfer")!!
        val second = reconcile(date, rerun = true)

        assertThat(second.id).isNotEqualTo(first.id)
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM recon_mismatch", Long::class.java)).isEqualTo(rowsAfterFirst)
        assertThat(mismatchesOfPayment(lost.id).map { it.type }).containsExactly(MismatchType.LOST_TRANSACTION)
        assertThat(lateMismatch.reconRunId).isEqualTo(first.id)
        assertThat(journalCount("SUSPENSE_RECEIVED", lateMismatch.id)).isEqualTo(1)
        // 두 번째 실행도 같은 불일치를 판정해 같은 건수와 금액을 남긴다.
        assertThat(listOf(second.targetCount, second.matchedCount, second.mismatchCount, second.mismatchAmount))
            .isEqualTo(listOf(first.targetCount, first.matchedCount, first.mismatchCount, first.mismatchAmount))
    }

    @Test
    fun `TC-REC-11 불일치를 조사 중으로 바꾸고 조치 유형과 사유를 적어 해결하면 상태, 조치, 해결 시각이 기록된다`() {
        val m = fx.merchant(feeBps = 100)
        val pay = fx.approved(m, 1_000_000, Instant.now())
        val mismatch = open(NewMismatch(MismatchType.SETTLEMENT_MISSING, "payment:${pay.id}", m, pay.id, null, pay.amount))

        // 조사 중이 아닌 불일치는 해결할 수 없다.
        assertThatThrownBy { resolution.resolve(mismatch, ResolveMismatchCommand(ResolutionType.NO_ACTION, "확인")) }
            .isInstanceOf(MismatchResolutionException::class.java)

        val assigned = resolution.assign(mismatch, "operator-1")
        assertThat(assigned.status).isEqualTo(MismatchStatus.INVESTIGATING)
        assertThat(assigned.assignee).isEqualTo("operator-1")
        assertThat(resolution.assign(mismatch, "operator-2").assignee).isEqualTo("operator-2")

        val resolved = resolution.resolve(mismatch, ResolveMismatchCommand(ResolutionType.NO_ACTION, "다음 정산에 반영 확인"))
        assertThat(resolved.status).isEqualTo(MismatchStatus.RESOLVED)
        assertThat(resolved.resolutionType).isEqualTo(ResolutionType.NO_ACTION)
        assertThat(resolved.resolutionNote).isEqualTo("다음 정산에 반영 확인")
        assertThat(resolved.resolvedAt).isNotNull()
        assertThat(outbox("mismatch.resolved", mismatch)).isEqualTo(1)

        assertThatThrownBy { resolution.resolve(mismatch, ResolveMismatchCommand(ResolutionType.NO_ACTION, "다시")) }
            .isInstanceOf(MismatchResolutionException::class.java)
        assertThatThrownBy { resolution.assign(mismatch, "operator-3") }.isInstanceOf(MismatchResolutionException::class.java)
        // 정산 누락에는 원장을 움직이는 조치를 허용하지 않는다.
        val other = open(NewMismatch(MismatchType.SETTLEMENT_MISSING, "payment:${pay.id}-x", m, pay.id, null, pay.amount))
        resolution.assign(other, "operator-1")
        assertThatThrownBy { resolution.resolve(other, ResolveMismatchCommand(ResolutionType.ASSIGN_TO_MERCHANT, "귀속")) }
            .isInstanceOf(MismatchResolutionException::class.java)
    }

    @Test
    fun `TC-REC-12 과다 입금 초과분 가맹점 귀속, 지연 입금 환불, 소실 역분개는 설계 5_2의 분개를 남기고 조치 없음은 분개가 없다`() {
        val m = fx.merchant(feeBps = 250)
        val pay = fx.approved(m, 10_000_000, Instant.now())

        // 과다 입금 초과분 2,000,000 → 가맹점 귀속: SUSPENSE_TO_MERCHANT(X−F, F)
        val over = suspense(NewMismatch(MismatchType.OVERPAYMENT, "transfer:${uniq()}", m, pay.id, null, BigInteger.valueOf(2_000_000)))
        resolution.assign(over, "operator-1")
        resolution.resolve(over, ResolveMismatchCommand(ResolutionType.ASSIGN_TO_MERCHANT, "가맹점 요청으로 귀속"))
        assertThat(entries("SUSPENSE_TO_MERCHANT", over)).containsExactlyInAnyOrder(
            "SUSPENSE DR 2000000", "MERCHANT_PAYABLE CR 1950000", "FEE_REVENUE CR 50000",
        )

        // 지연 입금 → 환불: SUSPENSE_TO_REFUND와 불일치 환불 출금. 전송 확정 전까지 조사 중이다.
        val late = suspense(NewMismatch(MismatchType.LATE_DEPOSIT, "transfer:${uniq()}", m, pay.id, null, BigInteger.valueOf(3_000_000)))
        val payer = randomAddress()
        resolution.assign(late, "operator-1")
        val refunding = resolution.resolve(late, ResolveMismatchCommand(ResolutionType.REFUND, "구매자 반환", payer))
        assertThat(refunding.status).isEqualTo(MismatchStatus.INVESTIGATING)
        assertThat(refunding.resolutionType).isEqualTo(ResolutionType.REFUND)
        assertThat(entries("SUSPENSE_TO_REFUND", late)).containsExactlyInAnyOrder("SUSPENSE DR 3000000", "REFUND_PAYABLE CR 3000000")
        val w = withdrawals.find(WithdrawalSource.MISMATCH, late)!!
        assertThat(w.toAddress).isEqualTo(payer)
        assertThat(w.amount).isEqualTo(BigInteger.valueOf(3_000_000))
        assertThat(w.status).isEqualTo(WithdrawalStatus.REQUESTED)
        // 진행 중에는 다른 조치를 할 수 없다.
        assertThatThrownBy { resolution.resolve(late, ResolveMismatchCommand(ResolutionType.NO_ACTION, "취소")) }
            .isInstanceOf(MismatchResolutionException::class.java)

        // 전송 실패: 미확인 입금으로 되돌리고 조사 중으로 남는다. 다시 환불하면 다음 회차로 같은 출금을 다시 보낸다.
        tx.executeWithoutResult { refundHandler.onFailed(w) }
        assertThat(entries("SUSPENSE_REFUND_FAILED", late)).containsExactlyInAnyOrder("REFUND_PAYABLE DR 3000000", "SUSPENSE CR 3000000")
        assertThat(mismatches.find(late)!!.resolutionType).isNull()
        jdbc.update("UPDATE withdrawal SET status = 'FAILED' WHERE id = ?", w.id)
        assertThatThrownBy { resolution.resolve(late, ResolveMismatchCommand(ResolutionType.REFUND, "다른 주소", randomAddress())) }
            .isInstanceOf(MismatchResolutionException::class.java)
        resolution.resolve(late, ResolveMismatchCommand(ResolutionType.REFUND, "재전송", payer))
        assertThat(attempts("SUSPENSE_TO_REFUND", late)).containsExactly(0, 1)
        assertThat(withdrawals.find(WithdrawalSource.MISMATCH, late)!!.status).isEqualTo(WithdrawalStatus.REQUESTED)
        tx.executeWithoutResult { refundHandler.onCompleted(withdrawals.find(WithdrawalSource.MISMATCH, late)!!) }
        assertThat(attempts("SUSPENSE_REFUND_COMPLETED", late)).containsExactly(1)
        assertThat(entries("SUSPENSE_REFUND_COMPLETED", late)).containsExactlyInAnyOrder("REFUND_PAYABLE DR 3000000", "CUSTODY_VAULT CR 3000000")
        with(mismatches.find(late)!!) {
            assertThat(status).isEqualTo(MismatchStatus.RESOLVED)
            assertThat(resolutionType).isEqualTo(ResolutionType.REFUND)
            assertThat(resolvedAt).isNotNull()
        }
        // 이 테스트는 출금 워커 없이 처리기만 불렀다. 뒤에 도는 체인 테스트의 출금 워커가 이 출금을 보내지 않게 닫는다.
        jdbc.update("UPDATE withdrawal SET status = 'FAILED' WHERE id = ?", w.id)

        // 소실 트랜잭션 → 역분개: PAYMENT_REVERTED, 결제 요청 상태 복구, payment.reverted
        val (date) = freshDates()
        val lostPay = fx.approved(m, 4_000_000, kst(date)).also(::itemize)
        val run = reconcile(date)
        val lost = mismatchesOf(run.id, MismatchType.LOST_TRANSACTION).single { it.paymentId == lostPay.id }
        resolution.assign(lost.id, "operator-1")
        resolution.resolve(lost.id, ResolveMismatchCommand(ResolutionType.REVERSAL, "입금 소실 확인"))
        assertThat(entries("PAYMENT_REVERTED", lostPay.id, "PAYMENT")).containsExactlyInAnyOrder(
            "MERCHANT_PAYABLE DR 3900000", "FEE_REVENUE DR 100000", "CUSTODY_DEPOSIT CR 4000000",
        )
        assertThat(jdbc.queryForMap("SELECT status, approved_at, fee_amount FROM payment WHERE id = ?", lostPay.id))
            .containsEntry("status", "REQUESTED").containsEntry("approved_at", null)
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE event_type = 'payment.reverted' AND JSON_EXTRACT(payload, '$.paymentKey') = (SELECT payment_key FROM payment WHERE id = ?)", Int::class.java, lostPay.id)).isEqualTo(1)

        // 조치 없음: 분개 없음
        val dup = suspense(NewMismatch(MismatchType.DUPLICATE_DEPOSIT, "transfer:${uniq()}", m, pay.id, null, BigInteger.valueOf(700_000)))
        resolution.assign(dup, "operator-1")
        resolution.resolve(dup, ResolveMismatchCommand(ResolutionType.NO_ACTION, "조사 결과 조치 불필요"))
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ledger_txn WHERE ref_type = 'MISMATCH' AND ref_id = ?", Int::class.java, dup))
            .describedAs("등록 때의 SUSPENSE_RECEIVED만 있다").isEqualTo(1)

        // 과소 입금은 원장에 잡힌 돈이 없어 환불 조치를 받지 않는다.
        val under = open(NewMismatch(MismatchType.UNDERPAYMENT, "transfer:${uniq()}", m, pay.id, null, BigInteger.valueOf(1_000)))
        resolution.assign(under, "operator-1")
        assertThatThrownBy { resolution.resolve(under, ResolveMismatchCommand(ResolutionType.REFUND, "환불", randomAddress())) }
            .isInstanceOf(MismatchResolutionException::class.java)
    }

    @Test
    fun `TC-REC-12 다시 승인된 결제의 입금까지 소실되면 역분개로 그 회차를 한 번 더 되돌린다`() {
        val (date) = freshDates()
        val m = fx.merchant(feeBps = 100)
        val pay = reapproved(m, 4_000_000, date).also(::itemize) // 연결된 입금 전송이 없다
        val lost = mismatchesOf(reconcile(date).id, MismatchType.LOST_TRANSACTION).single { it.paymentId == pay.id }
        resolution.assign(lost.id, "operator-1")

        resolution.resolve(lost.id, ResolveMismatchCommand(ResolutionType.REVERSAL, "입금 소실 확인"))

        assertThat(jdbc.queryForObject("SELECT status FROM payment WHERE id = ?", String::class.java, pay.id)).isEqualTo("REQUESTED")
        assertThat(journalCount("PAYMENT_REVERTED", pay.id, "PAYMENT")).isEqualTo(2)
        assertThat(ledger.balance(io.stablepg.ledger.LedgerAccount.MERCHANT_PAYABLE, m)).isZero()
    }

    /** 승인, 되돌림, 재승인을 거친 결제. */
    private fun reapproved(m: Long, amount: Long, date: LocalDate): SettlementFixtures.Pay = fx.approved(m, amount, kst(date)).also {
        ledger.record(io.stablepg.ledger.Journals.paymentReverted(it.id, m, it.amount, it.fee))
        ledger.record(io.stablepg.ledger.Journals.paymentApproved(it.id, m, it.amount, it.fee, attempt = 1))
    }

    @Test
    fun `TC-REC-13 불일치 2건이 있는 날의 대사 결과는 대상, 일치, 불일치 건수와 불일치 금액이 실제와 같다`() {
        val (date) = freshDates()
        val m = fx.merchant(feeBps = 100)
        itemize(approvedWithDeposit(m, 1_000_000, date)) // 모든 스텝 일치
        itemize(fx.approved(m, 2_000_000, kst(date))) // 입금 전송 없음: 소실 트랜잭션
        approvedWithDeposit(m, 3_000_000, date) // 정산 명세 없음: 정산 누락

        val run = reconcile(date)

        // 입금 대조 2 + 승인 대조 3 + 출금 대조 0 + 잔액 확인 3(기준일에 만든 결제의 주소) + 정산 누락 확인 3
        assertThat(run.targetCount).isEqualTo(11)
        assertThat(run.mismatchCount).isEqualTo(2)
        assertThat(run.matchedCount).isEqualTo(9)
        assertThat(run.mismatchAmount).isEqualTo(BigInteger.valueOf(5_000_000))
        assertThat(run.finishedAt).isNotNull()
        assertThat(recon.findRuns(date).map { it.id }).containsExactly(run.id)
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM recon_mismatch WHERE recon_run_id = ?", Int::class.java, run.id)).isEqualTo(2)
    }

    @Test
    fun `대사는 불일치를 해결하거나 결제를 바꾸지 않는다`() {
        val (date) = freshDates()
        val m = fx.merchant(feeBps = 100)
        val lost = fx.approved(m, 2_000_000, kst(date)).also(::itemize)
        val run = reconcile(date)
        assertThat(mismatchesOf(run.id, MismatchType.LOST_TRANSACTION).single().status).isEqualTo(MismatchStatus.OPEN)
        assertThat(jdbc.queryForObject("SELECT status FROM payment WHERE id = ?", String::class.java, lost.id)).isEqualTo("APPROVED")
        assertThat(journalCount("PAYMENT_REVERTED", lost.id, "PAYMENT")).isZero()
    }

    // ---- 데이터 ----

    private fun approvedWithDeposit(m: Long, amount: Long, date: LocalDate): SettlementFixtures.Pay {
        val pay = fx.approved(m, amount, kst(date))
        insertDeposit(pay.id, amount, kst(date), linked = true)
        return pay
    }

    /** 승인되지 않고 기준일 정오에 만료된 결제. 승인 분개가 없다. */
    private fun expiredPayment(m: Long, amount: Long, date: LocalDate): Long {
        val key = io.stablepg.common.Ulid.next()
        val at = utc(kst(date).minusSeconds(1800))
        jdbc.update(
            "INSERT INTO payment (payment_key, merchant_id, order_no, amount, fee_amount, deposit_address, derivation_index, status, " +
                "idempotency_key, request_hash, expires_at, created_at, updated_at) VALUES (?, ?, ?, ?, 0, ?, ?, 'EXPIRED', ?, ?, ?, ?, ?)",
            key, m, "ORD-$key", amount, randomAddress(), -uniq(), key, hex(32), utc(kst(date)), at, at,
        )
        return jdbc.queryForObject("SELECT id FROM payment WHERE payment_key = ?", Long::class.java, key)!!
    }

    private fun insertDeposit(paymentId: Long, amount: Long, at: Instant, linked: Boolean): Long {
        val address = jdbc.queryForObject("SELECT deposit_address FROM payment WHERE id = ?", String::class.java, paymentId)!!
        jdbc.update(
            """
            INSERT INTO chain_transfer (tx_hash, log_index, block_number, block_hash, from_address, to_address, amount, direction, status, payment_id, created_at)
            VALUES (?, 0, ?, ?, ?, ?, ?, 'DEPOSIT', 'CONFIRMED', ?, ?)
            """.trimIndent(),
            "0x" + hex(32), BLOCK - 10, "0x" + hex(32), randomAddress(), address, amount, if (linked) paymentId else null, utc(at),
        )
        return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long::class.java)!!
    }

    /** 고정 블록 시점의 잔액을 수집한 이벤트 합(입금 − 수집 전송 + 등록된 미감지 입금)과 같게 둔다. */
    private fun collectedBalance(owner: String, block: Long): BigInteger = jdbc.queryForObject(
        """
        SELECT COALESCE((SELECT SUM(amount) FROM chain_transfer WHERE to_address = ? AND direction = 'DEPOSIT' AND status <> 'ORPHANED' AND block_number <= ?), 0)
             - COALESCE((SELECT SUM(amount) FROM chain_transfer WHERE from_address = ? AND direction = 'SWEEP' AND status <> 'ORPHANED' AND block_number <= ?), 0)
             + COALESCE((SELECT SUM(m.diff_amount) FROM recon_mismatch m JOIN payment p ON p.id = m.payment_id
                          WHERE p.deposit_address = ? AND m.type = 'UNDETECTED_DEPOSIT'), 0)
        """.trimIndent(),
        java.math.BigDecimal::class.java, owner, block, owner, block, owner,
    )!!.toBigIntegerExact()

    private fun open(m: NewMismatch): Long = tx.execute { mismatches.open(m).id }!!

    /** 실시간 경로처럼 불일치와 SUSPENSE_RECEIVED를 함께 남긴다. */
    private fun suspense(m: NewMismatch): Long = tx.execute {
        val id = mismatches.open(m).id
        ledger.record(io.stablepg.ledger.Journals.suspenseReceived(id, m.diffAmount))
        id
    }!!

    /**
     * 정산 명세에 결제를 넣는다. 정산 Job은 지급 출금을 만들어 다른 체인 테스트의 출금 워커가 보낼 수 있으므로 돌리지 않고,
     * 정산이 남기는 명세 행만 넣는다. 정산 자체는 정산 테스트가 검증한다.
     */
    private fun itemize(pay: SettlementFixtures.Pay) {
        jdbc.update(
            "INSERT INTO settlement_item (settlement_id, item_type, item_id, amount, fee_amount) VALUES (0, 'PAYMENT', ?, ?, ?)",
            pay.id, pay.amount.toBigDecimal(), pay.fee.toBigDecimal(),
        )
    }

    private fun reconcile(date: LocalDate, rerun: Boolean = false): ReconRunView {
        val r = launcher.launch("reconciliationJob", date.toString(), BatchTrigger.MANUAL, rerun) as BatchRunResult.Executed
        assertThat(r.status).isEqualTo(BatchStatus.COMPLETED)
        return recon.findRuns(date).last()
    }

    private fun mismatchesOf(runId: Long, type: MismatchType): List<MismatchView> =
        jdbc.queryForList("SELECT id FROM recon_mismatch WHERE recon_run_id = ? AND type = ?", Long::class.java, runId, type.name)
            .map { mismatches.find(it)!! }

    private fun mismatchesOfPayment(paymentId: Long): List<MismatchView> =
        jdbc.queryForList("SELECT id FROM recon_mismatch WHERE payment_id = ?", Long::class.java, paymentId).map { mismatches.find(it)!! }

    private fun journalCount(type: String, refId: Long, refType: String = "MISMATCH"): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM ledger_txn WHERE txn_type = ? AND ref_type = ? AND ref_id = ?", Int::class.java, type, refType, refId,
    )!!

    private fun attempts(type: String, mismatchId: Long): List<Int> = jdbc.queryForList(
        "SELECT attempt FROM ledger_txn WHERE txn_type = ? AND ref_type = 'MISMATCH' AND ref_id = ? ORDER BY attempt", Int::class.java, type, mismatchId,
    )

    private fun entries(type: String, refId: Long, refType: String = "MISMATCH"): List<String> = jdbc.query(
        """
        SELECT e.account_code, e.side, e.amount FROM ledger_entry e JOIN ledger_txn t ON t.id = e.txn_id
         WHERE t.txn_type = ? AND t.ref_type = ? AND t.ref_id = ?
        """.trimIndent(),
        { rs, _ -> "${rs.getString(1)} ${rs.getString(2)} ${rs.getBigDecimal(3).toBigIntegerExact()}" },
        type, refType, refId,
    )

    private fun outbox(type: String, mismatchId: Long): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM outbox_event WHERE event_type = ? AND JSON_EXTRACT(payload, '$.mismatchId') = ?", Int::class.java, type, mismatchId,
    )!!

    private fun uniq() = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE)

    private fun hex(bytes: Int) = ByteArray(bytes).also(ThreadLocalRandom.current()::nextBytes).joinToString("") { "%02x".format(it) }

    private fun utc(i: Instant) = LocalDateTime.ofInstant(i, ZoneOffset.UTC)

    companion object {
        private const val BLOCK = 1_000_000L
    }
}
