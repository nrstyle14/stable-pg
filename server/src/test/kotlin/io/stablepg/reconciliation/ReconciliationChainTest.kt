package io.stablepg.reconciliation

import io.stablepg.batch.BatchJobLauncher
import io.stablepg.batch.BatchRunResult
import io.stablepg.batch.BatchTrigger
import io.stablepg.chain.sweep.SweepWorker
import io.stablepg.chain.withdrawal.WithdrawalSource
import io.stablepg.common.Ulid
import io.stablepg.event.OutboxRelay
import io.stablepg.event.Topics
import io.stablepg.ledger.Journals
import io.stablepg.ledger.LedgerAccount
import io.stablepg.ledger.LedgerService
import io.stablepg.merchant.MerchantService
import io.stablepg.merchant.MerchantView
import io.stablepg.merchant.NewMerchant
import io.stablepg.payment.CreatePaymentCommand
import io.stablepg.payment.PaymentService
import io.stablepg.payment.PaymentSnapshot
import io.stablepg.support.AnvilNode
import io.stablepg.support.ReconFaults
import io.stablepg.support.SettlementFixtures.Companion.freshDates
import io.stablepg.support.SettlementFixtures.Companion.kst
import io.stablepg.support.WithdrawalChainSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.batch.core.BatchStatus
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.web3j.crypto.Hash
import org.web3j.utils.Numeric
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate

/**
 * reconciliationJob을 로컬 EVM 노드에서 돌린다(REC-01, REC-02, REC-06, CHN-04).
 * 입금은 스캐너 → outbox → Kafka → payment-matcher 실제 경로로 처리하고, 끝난 뒤 이 테스트의 결제와 전송 시각을 새 기준일로 옮겨 대사한다.
 * 실시간 등록을 건너뛰는 경우는 [ReconFaults.skipRealtime]으로 만든다.
 */
@ExtendWith(OutputCaptureExtension::class)
class ReconciliationChainTest : WithdrawalChainSupport() {

    @Autowired lateinit var launcher: BatchJobLauncher
    @Autowired lateinit var recon: ReconService
    @Autowired lateinit var mismatches: MismatchService
    @Autowired lateinit var ledger: LedgerService
    @Autowired lateinit var resolution: MismatchResolutionService
    @Autowired lateinit var merchants: MerchantService
    @Autowired lateinit var sweepWorker: SweepWorker
    @Autowired internal lateinit var relay: OutboxRelay
    @Autowired internal lateinit var payments: PaymentService

    private lateinit var merchant: MerchantView

    @BeforeEach
    fun setUp() {
        merchant = merchants.register(NewMerchant("대사 가맹점", 100, randomAddress())).merchant
        process()
        // 다른 테스트가 남긴 미확정 수집은 이 테스트의 검증 대상이 아니다. 그대로 두면 잔액 확인 대상과 건수에 섞인다.
        jdbc.update("UPDATE sweep SET status = 'CONFIRMED' WHERE status <> 'CONFIRMED'")
    }

    @AfterEach
    fun tearDown() = ReconFaults.reset()

    @Test
    fun `TC-REC-01 정상 거래만 있는 날의 대사는 불일치 0건이고 대상 건수와 일치 건수가 같다`() {
        val p = newPayment(50_000_000)
        deposit(p, 50_000_000)
        anvil.mine(CONFIRMATIONS)
        process()
        assertThat(status(p)).isEqualTo("APPROVED")
        val date = moveToFreshDate(listOf(p))
        itemize(p)

        val run = reconcile(date)

        // 입금 대조 1 + 승인 대조 1 + 잔액 확인 1 + 정산 누락 확인 1
        assertThat(run.targetCount).isEqualTo(4)
        assertThat(run.matchedCount).isEqualTo(run.targetCount)
        assertThat(run.mismatchCount).isZero()
        assertThat(run.mismatchAmount).isZero()
        assertThat(runMismatches(run.id)).isEmpty()
    }

    @Test
    fun `TC-REC-02 이벤트 없이 입금 주소 잔액만 늘면 미감지 입금 1건과 SUSPENSE_RECEIVED`() {
        val p = newPayment(30_000_000)
        setTokenBalance(p.depositAddress, BigInteger.valueOf(12_000_000))
        anvil.mine(1)
        process()
        val date = moveToFreshDate(listOf(p))

        val run = reconcile(date)

        val m = runMismatches(run.id).single()
        assertThat(m.type).isEqualTo(MismatchType.UNDETECTED_DEPOSIT)
        assertThat(m.dedupKey).isEqualTo("address:${p.depositAddress}:$date")
        assertThat(m.diffAmount).isEqualTo(BigInteger.valueOf(12_000_000))
        assertThat(m.paymentId).isEqualTo(p.id)
        assertThat(m.chainTransferId).isNull()
        assertThat(suspense(m.id)).isEqualTo(BigInteger.valueOf(12_000_000))

        // 다음 날 대사는 이미 등록한 미감지 입금을 기대 잔액에 넣어 다시 등록하지 않는다.
        val nextDay = recon.findRuns(date).single().let { date.plusDays(1) }
        jdbc.update("UPDATE payment SET created_at = TIMESTAMPADD(DAY, 1, created_at) WHERE id = ?", p.id)
        val next = reconcile(nextDay)
        assertThat(runMismatches(next.id)).isEmpty()
        assertThat(next.matchedCount).isEqualTo(next.targetCount)
    }

    @Test
    fun `TC-CHN-06 스캐너를 끈 구간에 입금하고 커서를 그 뒤로 옮긴 뒤 대사하면 미감지 입금 1건, 차이 금액은 입금액`() {
        val p = newPayment(40_000_000)
        catchUp()
        deposit(p, 40_000_000)
        anvil.mine(CONFIRMATIONS)
        skipScannerTo(anvil.blockNumber())
        process()
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chain_transfer WHERE to_address = ?", Int::class.java, p.depositAddress)).isZero()
        val date = moveToFreshDate(listOf(p))

        val run = reconcile(date)

        val m = runMismatches(run.id).single()
        assertThat(m.type).isEqualTo(MismatchType.UNDETECTED_DEPOSIT)
        assertThat(m.diffAmount).isEqualTo(BigInteger.valueOf(40_000_000))
        assertThat(suspense(m.id)).isEqualTo(BigInteger.valueOf(40_000_000))
    }

    @Test
    fun `TC-REC-03 과소 입금의 실시간 등록을 건너뛰면 대사가 과소 입금 1건을 등록한다`() {
        val p = newPayment(10_000_000)
        realtimeSkipped { deposit(p, 6_000_000) }
        assertThat(mismatchesOf(p)).isEmpty()
        val date = moveToFreshDate(listOf(p))

        val run = reconcile(date)

        val m = mismatchesOf(p).single()
        assertThat(m.type).isEqualTo(MismatchType.UNDERPAYMENT)
        assertThat(m.diffAmount).isEqualTo(BigInteger.valueOf(4_000_000))
        assertThat(m.reconRunId).isEqualTo(run.id)
        assertThat(m.dedupKey).isEqualTo("transfer:${m.chainTransferId}")
        assertThat(suspense(m.id)).isZero()
        assertThat(status(p)).isEqualTo("REQUESTED")
    }

    @Test
    fun `TC-REC-04 과다 입금의 실시간 등록을 건너뛰면 대사가 과다 입금 1건과 초과분 SUSPENSE_RECEIVED를 등록한다`() {
        val p = newPayment(10_000_000)
        realtimeSkipped { deposit(p, 12_000_000) }
        assertThat(status(p)).isEqualTo("APPROVED")
        assertThat(mismatchesOf(p)).isEmpty()
        val date = moveToFreshDate(listOf(p))
        itemize(p)

        val run = reconcile(date)

        val m = mismatchesOf(p).single()
        assertThat(m.type).isEqualTo(MismatchType.OVERPAYMENT)
        assertThat(m.diffAmount).isEqualTo(BigInteger.valueOf(2_000_000))
        assertThat(m.reconRunId).isEqualTo(run.id)
        assertThat(suspense(m.id)).isEqualTo(BigInteger.valueOf(2_000_000))
    }

    @Test
    fun `TC-REC-05 중복 입금의 실시간 등록을 건너뛰면 대사가 중복 입금 1건을 등록한다`() {
        val p = newPayment(10_000_000)
        deposit(p, 10_000_000)
        anvil.mine(CONFIRMATIONS)
        process()
        assertThat(status(p)).isEqualTo("APPROVED")
        realtimeSkipped { deposit(p, 3_000_000) }
        assertThat(mismatchesOf(p)).isEmpty()
        val date = moveToFreshDate(listOf(p))
        itemize(p)

        val run = reconcile(date)

        val m = mismatchesOf(p).single()
        assertThat(m.type).isEqualTo(MismatchType.DUPLICATE_DEPOSIT)
        assertThat(m.diffAmount).isEqualTo(BigInteger.valueOf(3_000_000))
        assertThat(m.reconRunId).isEqualTo(run.id)
        assertThat(suspense(m.id)).isEqualTo(BigInteger.valueOf(3_000_000))
    }

    @Test
    fun `TC-REC-06 지연 입금의 실시간 등록을 건너뛰면 대사가 지연 입금 1건을 등록한다`() {
        val p = newPayment(10_000_000)
        jdbc.update("UPDATE payment SET expires_at = TIMESTAMPADD(SECOND, -1, UTC_TIMESTAMP(6)) WHERE id = ?", p.id)
        realtimeSkipped { deposit(p, 10_000_000) }
        assertThat(status(p)).isEqualTo("REQUESTED")
        assertThat(mismatchesOf(p)).isEmpty()
        val date = moveToFreshDate(listOf(p))

        val run = reconcile(date)

        val m = mismatchesOf(p).single()
        assertThat(m.type).isEqualTo(MismatchType.LATE_DEPOSIT)
        assertThat(m.diffAmount).isEqualTo(BigInteger.valueOf(10_000_000))
        assertThat(m.reconRunId).isEqualTo(run.id)
        assertThat(suspense(m.id)).isEqualTo(BigInteger.valueOf(10_000_000))
    }

    @Test
    fun `TC-REC-07 승인 분개가 가리키는 전송이 ORPHANED가 되면 소실 트랜잭션 1건`() {
        val p = newPayment(20_000_000)
        deposit(p, 20_000_000)
        anvil.mine(CONFIRMATIONS)
        process()
        assertThat(status(p)).isEqualTo("APPROVED")
        val transfer = jdbc.queryForObject("SELECT id FROM chain_transfer WHERE payment_id = ?", Long::class.java, p.id)!!
        // 리오그 이벤트 없이 전송만 무효화하고, 사라진 입금처럼 주소 잔액도 0으로 만든다.
        jdbc.update("UPDATE chain_transfer SET status = 'ORPHANED' WHERE id = ?", transfer)
        setTokenBalance(p.depositAddress, BigInteger.ZERO)
        anvil.mine(1)
        process()
        val date = moveToFreshDate(listOf(p))
        itemize(p)

        val run = reconcile(date)

        val m = runMismatches(run.id).single()
        assertThat(m.type).isEqualTo(MismatchType.LOST_TRANSACTION)
        assertThat(m.dedupKey).isEqualTo("transfer:$transfer")
        assertThat(m.diffAmount).isEqualTo(BigInteger.valueOf(20_000_000))
        assertThat(m.paymentId).isEqualTo(p.id)
        // 대사는 결제를 되돌리지 않는다. 역분개는 운영자 조치다.
        assertThat(status(p)).isEqualTo("APPROVED")
    }

    @Test
    fun `TC-REC-08 수탁 지갑에서 시스템 밖으로 직접 보내면 출금 불일치 1건`() {
        val outsider = randomAddress()
        fundVault(9_000_000)
        anvil.impersonate(vault)
        anvil.transfer(token, vault, outsider, BigInteger.valueOf(9_000_000))
        anvil.mine(CONFIRMATIONS)
        process()
        val transfer = jdbc.queryForObject(
            "SELECT id FROM chain_transfer WHERE direction = 'WITHDRAWAL' AND to_address = ? AND status = 'CONFIRMED'", Long::class.java, outsider,
        )!!
        val date = moveToFreshDate(emptyList(), listOf(transfer))

        val run = reconcile(date)

        val m = runMismatches(run.id).single()
        assertThat(m.type).isEqualTo(MismatchType.WITHDRAWAL_MISMATCH)
        assertThat(m.dedupKey).isEqualTo("transfer:$transfer")
        assertThat(m.chainTransferId).isEqualTo(transfer)
        assertThat(m.diffAmount).isEqualTo(BigInteger.valueOf(9_000_000))
        assertThat(m.merchantId).isNull()
        assertThat(run.targetCount).describedAs("출금 대조 1건").isEqualTo(1)
    }

    @Test
    fun `TC-REC-14 수집 전과 수집 후 결제가 섞여 있으면 입금 주소 잔액 합은 CUSTODY_DEPOSIT, 수탁 지갑 잔액은 CUSTODY_VAULT의 변화와 같다`() {
        val vaultBefore = anvil.tokenBalance(token, vault)

        val swept = newPayment(15_000_000)
        deposit(swept, 15_000_000)
        anvil.mine(CONFIRMATIONS)
        process()
        assertThat(sweepWorker.runOnce().sent).isEqualTo(1)
        anvil.mine(CONFIRMATIONS)
        process()
        val sweepId = jdbc.queryForObject("SELECT id FROM sweep WHERE payment_id = ? AND status = 'CONFIRMED'", Long::class.java, swept.id)!!

        val unswept = newPayment(25_000_000)
        deposit(unswept, 25_000_000)
        anvil.mine(CONFIRMATIONS)
        process()
        assertThat(status(unswept)).isEqualTo("APPROVED")

        // 원장은 이 테스트의 결제와 수집이 남긴 분개만 더한다. 블록을 쌓으면 다른 테스트 클래스가 남긴 입금도 함께 확정돼
        // 계정 전체 잔액의 변화에는 그 분개가 섞인다.
        val refs = listOf("PAYMENT" to swept.id, "PAYMENT" to unswept.id, "SWEEP" to sweepId)
        val onchainDeposits = listOf(swept, unswept).sumOf { anvil.tokenBalance(token, it.depositAddress) }
        assertThat(onchainDeposits).isEqualTo(BigInteger.valueOf(25_000_000))
        assertThat(ledgerNet(LedgerAccount.CUSTODY_DEPOSIT, refs)).isEqualTo(onchainDeposits)
        assertThat(anvil.tokenBalance(token, vault) - vaultBefore).isEqualTo(BigInteger.valueOf(15_000_000))
        assertThat(ledgerNet(LedgerAccount.CUSTODY_VAULT, refs)).isEqualTo(anvil.tokenBalance(token, vault) - vaultBefore)

        val date = moveToFreshDate(listOf(swept, unswept))
        itemize(swept)
        itemize(unswept)
        val run = reconcile(date)

        assertThat(runMismatches(run.id)).isEmpty()
        assertThat(run.matchedCount).isEqualTo(run.targetCount)
    }

    @Test
    fun `TC-REC-14 컨펌을 기다리는 수집은 합계 비교에서 수집 전 잔액으로 센다`(output: CapturedOutput) {
        val p = newPayment(20_000_000)
        deposit(p, 20_000_000)
        anvil.mine(CONFIRMATIONS)
        process()
        assertThat(status(p)).isEqualTo("APPROVED")
        val vaultBefore = anvil.tokenBalance(token, vault)
        val sweepLedgerBefore = ledger.balance(LedgerAccount.CUSTODY_VAULT)
        // 수집이 블록에 들어갔고 스캐너도 읽었지만 컨펌 수를 채우지 못했다. SWEEP_CONFIRMED는 아직 없다.
        assertThat(sweepWorker.runOnce().sent).isEqualTo(1)
        process()
        assertThat(jdbc.queryForObject("SELECT status FROM sweep WHERE payment_id = ?", String::class.java, p.id)).isEqualTo("SENT")
        assertThat(ledger.balance(LedgerAccount.CUSTODY_VAULT)).isEqualTo(sweepLedgerBefore)
        assertThat(anvil.tokenBalance(token, p.depositAddress)).isZero()
        val pinned = jdbc.queryForObject("SELECT last_block_number FROM scan_cursor", Long::class.java)!!
        val date = moveToFreshDate(listOf(p))
        itemize(p)

        val run = reconcile(date)

        // 계정 전체 잔액에는 다른 테스트의 분개가 섞여 일치 여부는 볼 수 없다. 비교에 쓴 온체인 쪽 값을 확인한다.
        assertThat(runMismatches(run.id)).isEmpty()
        val compared = output.out.lines().last { "수탁 자산 잔액이 원장" in it }
        assertThat(compared).contains("block=${pinned - CONFIRMATIONS} ")
        assertThat(compared).containsPattern("(입금주소합|deposit)=20000000 ")
        assertThat(compared).containsPattern("(수탁지갑|vault)=$vaultBefore( |$)")
        anvil.mine(CONFIRMATIONS)
        process()
    }

    @Test
    fun `TC-REC-14 대사 도중 확정된 입금, 수집, 출금은 합계 비교의 양쪽 값을 바꾸지 않는다`(output: CapturedOutput) {
        // 기준일 결제 하나와, 기준일 밖의 결제 하나. 둘 다 승인됐고 아직 수집 전이다.
        val inDate = newPayment(11_000_000)
        val outside = newPayment(12_000_000)
        listOf(inDate to 11_000_000L, outside to 12_000_000L).forEach { (p, amount) -> deposit(p, amount) }
        fundVault(3_000_000)
        anvil.mine(CONFIRMATIONS)
        process()
        val date = moveToFreshDate(listOf(inDate))
        itemize(inDate)
        val pinned = jdbc.queryForObject("SELECT last_block_number FROM scan_cursor", Long::class.java)!!
        reconcile(date)
        val before = compared(output)
        assertThat(before).containsPattern("(입금주소합|deposit)=23000000 ")
        val ledgerBefore = ledger.balance(LedgerAccount.CUSTODY_DEPOSIT) to ledger.balance(LedgerAccount.CUSTODY_VAULT)

        // 고정 블록을 잡은 뒤: 두 결제의 수집, 정산 지급 출금, 과다 입금 승인, 만료 뒤 입금이 모두 확정되고 분개까지 남는다.
        val payout = requestPayout(3_000_000)
        val worker = newWorker()
        assertThat(sweepWorker.runOnce().sent).isEqualTo(2)
        assertThat(worker.runOnce().sent).isEqualTo(1)
        val over = newPayment(5_000_000)
        deposit(over, 7_000_000)
        val late = newPayment(4_000_000)
        jdbc.update("UPDATE payment SET expires_at = TIMESTAMPADD(SECOND, -60, UTC_TIMESTAMP(6)) WHERE id = ?", late.id)
        deposit(late, 4_000_000)
        anvil.mine(CONFIRMATIONS)
        process()
        assertThat(worker.runOnce().confirmed).isEqualTo(1)
        assertThat(ledgerNet(LedgerAccount.CUSTODY_VAULT, listOf("SETTLEMENT" to payout))).isEqualTo(BigInteger.valueOf(-3_000_000))
        // 원장 전체 잔액은 실제로 움직였다. 입금: 수집 −23, 승인 +5, 과다 +2, 지연 +4. 지갑: 수집 +23, 지급 −3.
        assertThat(ledger.balance(LedgerAccount.CUSTODY_DEPOSIT) - ledgerBefore.first).isEqualTo(BigInteger.valueOf(-12_000_000))
        assertThat(ledger.balance(LedgerAccount.CUSTODY_VAULT) - ledgerBefore.second).isEqualTo(BigInteger.valueOf(20_000_000))

        ReconFaults.scannedBlock = pinned
        reconcile(date, rerun = true)

        assertThat(compared(output)).isEqualTo(before)
    }

    @Test
    fun `TC-REC-14 과소 입금은 수집 전에도 수집 뒤에도 합계 비교에 차이를 만들지 않는다`(output: CapturedOutput) {
        // 계정 전체 잔액에는 다른 테스트의 분개가 섞이므로, 과소 입금 전후로 비교의 차이가 그대로인지 본다.
        anvil.mine(CONFIRMATIONS)
        process()
        jdbc.update("UPDATE sweep SET status = 'CONFIRMED' WHERE status <> 'CONFIRMED'")
        fun compare(ps: List<PaymentSnapshot>): Compared {
            reconcile(moveToFreshDate(ps))
            return comparedValues(output)
        }
        val base = compare(emptyList())
        assertThat(base.onchain).isZero()

        // 기준일 결제에 과소 입금: 주소 잔액에는 있고 원장에는 없다.
        val waiting = newPayment(10_000_000)
        deposit(waiting, 6_000_000)
        anvil.mine(CONFIRMATIONS)
        process()
        assertThat(mismatchesOf(waiting).single().type).isEqualTo(MismatchType.UNDERPAYMENT)
        with(compare(listOf(waiting))) {
            assertThat(onchain).isEqualTo(BigInteger.valueOf(6_000_000))
            assertThat(diff).isEqualTo(base.diff)
            assertThat(underpaid - base.underpaid).isEqualTo(BigInteger.valueOf(6_000_000))
        }
        // 다음 기준일에는 이 주소가 대상이 아니다. 합계에 없는 금액을 빼면 안 된다.
        assertThat(compare(emptyList())).isEqualTo(base)

        // 과소 입금 뒤 정확한 입금으로 승인된 결제: 수집 전에는 주소에 두 입금이 함께 있다.
        val paid = newPayment(10_000_000)
        deposit(paid, 3_000_000)
        anvil.mine(CONFIRMATIONS)
        process()
        deposit(paid, 10_000_000)
        anvil.mine(CONFIRMATIONS)
        process()
        assertThat(status(paid)).isEqualTo("APPROVED")
        with(compare(emptyList())) {
            assertThat(onchain).isEqualTo(BigInteger.valueOf(13_000_000))
            assertThat(diff).isEqualTo(base.diff)
            assertThat(underpaid - base.underpaid).isEqualTo(BigInteger.valueOf(3_000_000))
        }

        // 수집은 두 입금을 함께 옮기고 그 금액으로 분개한다. 주소는 비었지만 CUSTODY_DEPOSIT은 과소 입금액만큼 더 줄어 있다.
        assertThat(sweepWorker.runOnce().sent).isEqualTo(1)
        anvil.mine(CONFIRMATIONS)
        process()
        assertThat(ledgerNet(LedgerAccount.CUSTODY_DEPOSIT, listOf("PAYMENT" to paid.id, "SWEEP" to sweepIdOf(paid)))).isEqualTo(BigInteger.valueOf(-3_000_000))
        with(compare(emptyList())) {
            assertThat(onchain).isZero()
            assertThat(diff).isEqualTo(base.diff)
            assertThat(vaultDiff).isEqualTo(base.vaultDiff)
            assertThat(underpaid - base.underpaid).isEqualTo(BigInteger.valueOf(3_000_000))
        }
    }

    @Test
    fun `TC-REC-14 고정 블록 직전에 생긴 미감지 입금은 등록한 금액 그대로 합계에 든다`(output: CapturedOutput) {
        val p = newPayment(9_000_000)
        // 스캐너가 읽지 못한 입금이 고정 블록에 있다. 대사가 등록하며 원장에도 넣으므로 합계에서도 빼지 않는다.
        catchUp()
        deposit(p, 9_000_000)
        skipScannerTo(anvil.rpc("eth_blockNumber").asText().removePrefix("0x").toLong(16))
        val date = moveToFreshDate(listOf(p))

        val run = reconcile(date)

        assertThat(runMismatches(run.id).single().type).isEqualTo(MismatchType.UNDETECTED_DEPOSIT)
        assertThat(output.out.lines().last { "수탁 자산 잔액이 원장" in it }).containsPattern("(입금주소합|deposit)=9000000 ")
    }

    @Test
    fun `잔액 확인은 고정 블록 뒤에 확정된 수집을 빼지 않는다`() {
        val p = newPayment(20_000_000)
        deposit(p, 20_000_000)
        anvil.mine(CONFIRMATIONS)
        process()
        assertThat(status(p)).isEqualTo("APPROVED")
        val pinned = jdbc.queryForObject("SELECT last_block_number FROM scan_cursor", Long::class.java)!!
        assertThat(sweepWorker.runOnce().sent).isEqualTo(1)
        anvil.mine(CONFIRMATIONS)
        process()
        assertThat(jdbc.queryForObject("SELECT status FROM sweep WHERE payment_id = ?", String::class.java, p.id)).isEqualTo("CONFIRMED")
        assertThat(anvil.tokenBalance(token, p.depositAddress)).isZero()
        // 대사를 시작한 뒤 수집이 확정된 상황: 고정 블록의 잔액에는 아직 수집 전 입금액이 남아 있다.
        ReconFaults.scannedBlock = pinned
        val date = moveToFreshDate(listOf(p))
        itemize(p)

        val run = reconcile(date)

        assertThat(runMismatches(run.id)).isEmpty()
        assertThat(run.matchedCount).isEqualTo(run.targetCount)
    }

    @Test
    fun `지연 입금을 환불 조치하면 불일치 환불 출금이 전송·확정되고 SUSPENSE_REFUND_COMPLETED와 함께 해결된다`() {
        val p = newPayment(7_000_000)
        jdbc.update("UPDATE payment SET expires_at = TIMESTAMPADD(SECOND, -1, UTC_TIMESTAMP(6)) WHERE id = ?", p.id)
        deposit(p, 7_000_000)
        anvil.mine(CONFIRMATIONS)
        process()
        val late = mismatchesOf(p).single()
        assertThat(late.type).isEqualTo(MismatchType.LATE_DEPOSIT)
        assertThat(suspense(late.id)).isEqualTo(BigInteger.valueOf(7_000_000))
        val payer = randomAddress()
        fundVault(7_000_000)

        resolution.assign(late.id, "operator-1")
        resolution.resolve(late.id, ResolveMismatchCommand(ResolutionType.REFUND, "구매자 반환", payer))
        assertThat(mismatches.find(late.id)!!.status).isEqualTo(MismatchStatus.INVESTIGATING)
        settleAll(newWorker())

        val w = withdrawals.find(io.stablepg.chain.withdrawal.WithdrawalSource.MISMATCH, late.id)!!
        assertThat(w.status).isEqualTo(io.stablepg.chain.withdrawal.WithdrawalStatus.CONFIRMED)
        assertThat(anvil.tokenBalance(token, payer)).isEqualTo(BigInteger.valueOf(7_000_000))
        assertThat(jdbc.queryForObject(
            "SELECT COUNT(*) FROM ledger_txn WHERE txn_type = 'SUSPENSE_REFUND_COMPLETED' AND ref_type = 'MISMATCH' AND ref_id = ?", Int::class.java, late.id,
        )).isEqualTo(1)
        with(mismatches.find(late.id)!!) {
            assertThat(status).isEqualTo(MismatchStatus.RESOLVED)
            assertThat(resolutionType).isEqualTo(ResolutionType.REFUND)
            assertThat(resolvedAt).isNotNull()
        }

        // 그 출금 전송은 대사의 출금 대조에서 일치한다.
        val transfer = jdbc.queryForObject(
            "SELECT id FROM chain_transfer WHERE direction = 'WITHDRAWAL' AND tx_hash = ? AND status = 'CONFIRMED'", Long::class.java, w.txHash,
        )!!
        val date = moveToFreshDate(emptyList(), listOf(transfer))
        val run = reconcile(date)
        assertThat(runMismatches(run.id)).isEmpty()
        assertThat(run.matchedCount).isEqualTo(run.targetCount)
    }

    // ---- 도우미 ----

    private fun newPayment(amount: Long): PaymentSnapshot =
        payments.create(merchant, Ulid.next(), CreatePaymentCommand("RECON-" + Ulid.next(), BigInteger.valueOf(amount)))

    private fun deposit(p: PaymentSnapshot, amount: Long) = anvil.mint(token, p.depositAddress, BigInteger.valueOf(amount))

    /** 실시간 불일치 등록을 건너뛴 채 입금을 확정까지 처리한다. */
    private fun realtimeSkipped(block: () -> Unit) {
        ReconFaults.skipRealtime = true
        try {
            block()
            anvil.mine(CONFIRMATIONS)
            process()
        } finally {
            ReconFaults.skipRealtime = false
        }
    }

    /** 스캔을 따라잡고, outbox를 모두 발행하고, payment-matcher와 sweep-requester가 끝까지 처리할 때까지 기다린다. */
    private fun process() {
        catchUp()
        while (relay.relayOnce() > 0) Unit
        awaitConsumerIdle("payment-matcher", Topics.CHAIN_TRANSFER)
        while (relay.relayOnce() > 0) Unit
        awaitConsumerIdle("sweep-requester", Topics.PAYMENT, Topics.RECON)
    }

    /** 스캐너가 꺼져 있던 것처럼, 그 사이 블록을 읽지 않고 커서만 [block]으로 옮긴다. */
    private fun skipScannerTo(block: Long) {
        val header = anvil.rpc("eth_getBlockByNumber", AnvilNode.hex(block), false)
        jdbc.update(
            "INSERT INTO scanned_block (block_number, block_hash, parent_hash) VALUES (?, ?, ?) " +
                "ON DUPLICATE KEY UPDATE block_hash = VALUES(block_hash), parent_hash = VALUES(parent_hash)",
            block, header["hash"].asText().lowercase(), header["parentHash"].asText().lowercase(),
        )
        jdbc.update("UPDATE scan_cursor SET last_block_number = ?", block)
    }

    /** TestToken의 balanceOf 저장 슬롯(매핑, 1번 슬롯)에 직접 값을 써서 Transfer 이벤트 없이 잔액을 바꾼다. */
    private fun setTokenBalance(owner: String, amount: BigInteger) {
        val slot = Numeric.toHexString(Hash.sha3(Numeric.hexStringToByteArray(AnvilNode.word(owner) + AnvilNode.word(BigInteger.ONE))))
        anvil.rpc("anvil_setStorageAt", token, slot, "0x" + AnvilNode.word(amount))
    }

    /**
     * 이 테스트의 결제와 전송 시각(감지 시각과 블록 시각)을 같은 차이만큼 옮겨 새 기준일 정오(KST) 무렵으로 만든다. 만료 시각과의 앞뒤는 그대로다.
     * 오늘은 기준일로 쓸 수 없고(지난 날만 허용), 다른 테스트와 날짜가 겹치지 않게 한다.
     */
    private fun moveToFreshDate(ps: List<PaymentSnapshot>, transferIds: List<Long> = emptyList()): LocalDate {
        val (date) = freshDates()
        val delta = kst(date).epochSecond - Instant.now().epochSecond
        ps.forEach { p ->
            jdbc.update(
                """
                UPDATE payment SET created_at = TIMESTAMPADD(SECOND, ?, created_at), expires_at = TIMESTAMPADD(SECOND, ?, expires_at),
                       approved_at = TIMESTAMPADD(SECOND, ?, approved_at), updated_at = TIMESTAMPADD(SECOND, ?, updated_at)
                 WHERE id = ?
                """.trimIndent(),
                delta, delta, delta, delta, p.id,
            )
            jdbc.update(
                "UPDATE chain_transfer SET created_at = TIMESTAMPADD(SECOND, ?, created_at), block_timestamp = TIMESTAMPADD(SECOND, ?, block_timestamp) WHERE to_address = ?",
                delta, delta, p.depositAddress,
            )
        }
        transferIds.forEach {
            jdbc.update(
                "UPDATE chain_transfer SET created_at = TIMESTAMPADD(SECOND, ?, created_at), block_timestamp = TIMESTAMPADD(SECOND, ?, block_timestamp) WHERE id = ?",
                delta, delta, it,
            )
        }
        return date
    }

    /** 정산 명세 행만 넣는다. 정산 Job은 지급 출금을 만들어 다른 체인 테스트의 출금 워커가 보낼 수 있어 돌리지 않는다. */
    private fun itemize(p: PaymentSnapshot) {
        jdbc.update(
            "INSERT INTO settlement_item (settlement_id, item_type, item_id, amount, fee_amount) SELECT 0, 'PAYMENT', id, amount, fee_amount FROM payment WHERE id = ?",
            p.id,
        )
    }

    private fun reconcile(date: LocalDate, rerun: Boolean = false): ReconRunView {
        val r = launcher.launch("reconciliationJob", date.toString(), BatchTrigger.MANUAL, rerun) as BatchRunResult.Executed
        assertThat(r.status).isEqualTo(BatchStatus.COMPLETED)
        return recon.findRuns(date).last()
    }

    /** 마지막 대사가 남긴 합계 비교(REC-06) 로그의 내용. */
    private fun compared(output: CapturedOutput): String =
        output.out.lines().last { "수탁 자산 잔액이 원장" in it }.substringAfter("수탁 자산")

    /** 합계 비교 로그의 값. diff는 비교가 판정하는 입금 주소 쪽 차이, vaultDiff는 수탁 지갑 쪽 차이다. */
    private data class Compared(val onchain: BigInteger, val underpaid: BigInteger, val diff: BigInteger, val vaultDiff: BigInteger)

    private fun comparedValues(output: CapturedOutput): Compared {
        val line = compared(output)
        fun value(vararg names: String) =
            names.firstNotNullOfOrNull { Regex("(?:^| )$it=(-?\\d+)").find(line)?.groupValues?.get(1)?.toBigInteger() }
        val onchain = value("입금주소합", "deposit")!!
        val underpaid = value("과소입금", "underpaid") ?: BigInteger.ZERO
        // 일치 로그는 원장 값을 따로 적지 않는다.
        val depositLedger = value("CUSTODY_DEPOSIT") ?: (onchain - underpaid)
        val vault = value("수탁지갑", "vault")!!
        return Compared(onchain, underpaid, onchain - underpaid - depositLedger, vault - (value("CUSTODY_VAULT") ?: vault))
    }

    private fun sweepIdOf(p: PaymentSnapshot): Long =
        jdbc.queryForObject("SELECT id FROM sweep WHERE payment_id = ? AND status = 'CONFIRMED'", Long::class.java, p.id)!!

    /** 정산 지급 출금을 요청하고 정산 ID를 돌려준다. */
    private fun requestPayout(amount: Long): Long = tx {
        jdbc.update(
            """
            INSERT INTO settlement (merchant_id, settle_date, approved_amount, refunded_amount, fee_amount, carry_in_amount, payout_amount, status, created_at, updated_at)
            VALUES (?, '2001-01-01', ?, 0, 0, 0, ?, 'CONFIRMED', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
            """.trimIndent(),
            merchant.id, amount, amount,
        )
        val id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long::class.java)!!
        ledger.record(Journals.settlementConfirmed(id, merchant.id, BigInteger.valueOf(amount)))
        withdrawals.request(WithdrawalSource.SETTLEMENT, id, randomAddress(), BigInteger.valueOf(amount))
        id
    }

    private fun status(p: PaymentSnapshot): String = jdbc.queryForObject("SELECT status FROM payment WHERE id = ?", String::class.java, p.id)!!

    private fun runMismatches(runId: Long): List<MismatchView> =
        jdbc.queryForList("SELECT id FROM recon_mismatch WHERE recon_run_id = ?", Long::class.java, runId).map { mismatches.find(it)!! }

    private fun mismatchesOf(p: PaymentSnapshot): List<MismatchView> =
        jdbc.queryForList("SELECT id FROM recon_mismatch WHERE payment_id = ?", Long::class.java, p.id).map { mismatches.find(it)!! }

    /** 자산 계정의 차변 − 대변을 주어진 원인(ref_type, ref_id)의 분개로만 더한다. */
    private fun ledgerNet(account: LedgerAccount, refs: List<Pair<String, Long>>): BigInteger = refs.sumOf { (type, id) ->
        jdbc.queryForObject(
            """
            SELECT COALESCE(SUM(CASE e.side WHEN 'DR' THEN e.amount ELSE -e.amount END), 0)
              FROM ledger_entry e JOIN ledger_txn t ON t.id = e.txn_id
             WHERE t.ref_type = ? AND t.ref_id = ? AND e.account_code = ?
            """.trimIndent(),
            java.math.BigDecimal::class.java, type, id, account.name,
        )!!.toBigIntegerExact()
    }

    private fun suspense(mismatchId: Long): BigInteger = jdbc.queryForObject(
        """
        SELECT COALESCE(SUM(e.amount), 0) FROM ledger_entry e JOIN ledger_txn t ON t.id = e.txn_id
         WHERE t.txn_type = 'SUSPENSE_RECEIVED' AND t.ref_type = 'MISMATCH' AND t.ref_id = ? AND e.account_code = 'SUSPENSE'
        """.trimIndent(),
        java.math.BigDecimal::class.java, mismatchId,
    )!!.toBigIntegerExact()
}
