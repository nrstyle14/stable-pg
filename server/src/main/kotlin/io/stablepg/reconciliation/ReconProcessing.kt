package io.stablepg.reconciliation

import io.stablepg.chain.scanner.ChainReconService
import io.stablepg.chain.scanner.ReconTransfer
import io.stablepg.chain.scanner.TransferDirection
import io.stablepg.chain.scanner.TransferStatus
import io.stablepg.chain.sweep.SweepService
import io.stablepg.chain.withdrawal.WithdrawalService
import io.stablepg.chain.withdrawal.WithdrawalSource
import io.stablepg.chain.withdrawal.WithdrawalStatus
import io.stablepg.common.trace.LogContext
import io.stablepg.ledger.JournalType
import io.stablepg.ledger.Journals
import io.stablepg.ledger.LedgerAccount
import io.stablepg.ledger.LedgerQueryService
import io.stablepg.ledger.LedgerService
import io.stablepg.payment.PaymentKeyDirectory
import io.stablepg.payment.PaymentReconService
import io.stablepg.payment.PaymentSettlementService
import io.stablepg.payment.PaymentStatus
import io.stablepg.payment.ReconPayment
import io.stablepg.payment.SettlementPayment
import io.stablepg.settlement.SettlementService
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigInteger
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/** recon_run 한 행(REC-05). */
data class ReconRunView(
    val id: Long,
    val reconDate: LocalDate,
    val targetCount: Long,
    val matchedCount: Long,
    val mismatchCount: Long,
    val mismatchAmount: BigInteger,
    val startedAt: Instant,
    val finishedAt: Instant?,
)

/** 대사 결과 조회 공개 서비스. */
interface ReconService {
    fun findRun(id: Long): ReconRunView?

    fun findRuns(reconDate: LocalDate): List<ReconRunView>
}

/** 잔액 확인(설계 9.5의 5번) 대상 입금 주소와 그 결제. */
data class BalanceTarget(val address: String, val payment: ReconPayment)

/** 잔액 확인 대상의 한 페이지. nextId는 다음 페이지를 읽을 위치이고, 빈 페이지면 그 구간이 끝났다. */
data class BalanceTargetPage(val targets: List<BalanceTarget>, val nextId: Long, val exhausted: Boolean)

/**
 * reconciliationJob(설계 9.5)의 스텝별 처리. 배치는 이 서비스의 공개 메서드만 부른다.
 *
 * 각 check 메서드는 청크(또는 페이지) 하나를 판정해 불일치를 등록하고 recon_run 건수를 더한다. 호출자의 트랜잭션 안에서 부른다.
 * 대상 1건은 일치, 불일치, 보류 중 하나다. 보류는 실시간 처리가 아직 끝나지 않은 건(확정 처리 지연 등)이라 어느 쪽에도 세지 않는다.
 * 불일치 건수와 금액은 이번 실행이 판정한 불일치다. 실시간 경로가 먼저 등록한 같은 원인의 불일치도 센다.
 * 불일치는 자동으로 해결하지 않는다. 결제 승인이나 상태 변경도 하지 않는다.
 */
interface ReconProcessing {
    /** 기준일(KST)의 [00:00, 다음 날 00:00)을 UTC 순간으로. */
    fun day(reconDate: LocalDate): Pair<Instant, Instant>

    fun openRun(reconDate: LocalDate): Long

    fun finishRun(runId: Long)

    /** 스캐너가 처리를 마친 블록. 잔액 확인의 고정 블록이다. */
    fun scannedBlock(): Long?

    fun findDeposits(reconDate: LocalDate, afterId: Long, limit: Int): List<ReconTransfer>

    fun findWithdrawals(reconDate: LocalDate, afterId: Long, limit: Int): List<ReconTransfer>

    fun findApprovals(reconDate: LocalDate, afterId: Long, limit: Int): List<SettlementPayment>

    /** 2. depositMatchStep */
    fun checkDeposits(runId: Long, transfers: List<ReconTransfer>)

    /** 3. ledgerToChainStep */
    fun checkApprovals(runId: Long, approvals: List<SettlementPayment>)

    /** 4. withdrawalMatchStep */
    fun checkWithdrawals(runId: Long, transfers: List<ReconTransfer>)

    /** 5. balanceCheckStep 대상: 기준일에 만든 결제의 입금 주소. */
    fun recentTargets(reconDate: LocalDate, afterId: Long, limit: Int): BalanceTargetPage

    /** 5. balanceCheckStep 대상: 수집이 확정되지 않은 입금 주소. 기준일에 만든 결제의 주소는 [recentTargets]에서 이미 봤으므로 뺀다. */
    fun unsweptTargets(reconDate: LocalDate, afterId: Long, limit: Int): BalanceTargetPage

    /**
     * 5. balanceCheckStep. 고정 블록의 온체인 잔액(onchain)을 이벤트로 수집한 합계와 비교한다(CHN-04).
     * 기대 잔액 = 고정 블록 이하의 DEPOSIT 전송 합 − 확정된 수집액 + 앞서 등록한 미감지 입금. 남는 만큼 미감지 입금으로 등록하고 SUSPENSE_RECEIVED를 기록한다.
     */
    fun checkBalances(runId: Long, reconDate: LocalDate, pinnedBlock: Long, targets: List<BalanceTarget>, onchain: Map<String, BigInteger>)

    /** 6. settlementCoverageStep */
    fun checkSettlementCoverage(runId: Long, approvals: List<SettlementPayment>)

    /** 주소 가운데 fromBlock 뒤, toBlock 이하 블록에 수집한 입금이나 수집 전송이 있는 주소. REC-06 비교에서 잔액을 fromBlock으로 다시 읽을 주소다. */
    fun movedAddresses(addresses: List<String>, fromBlock: Long, toBlock: Long): Set<String>

    /** REC-06 비교에 쓰는 원장 잔액. */
    fun custodyBalances(): Pair<BigInteger, BigInteger>
}

@Service
internal class DefaultReconProcessing(
    private val runs: ReconRunStore,
    private val mismatches: MismatchService,
    private val ledger: LedgerService,
    private val ledgerQuery: LedgerQueryService,
    private val chain: ChainReconService,
    private val sweeps: SweepService,
    private val withdrawals: WithdrawalService,
    private val payments: PaymentReconService,
    private val approvals: PaymentSettlementService,
    private val settlements: SettlementService,
    private val paymentKeys: PaymentKeyDirectory,
) : ReconProcessing, ReconService {
    private val log = LoggerFactory.getLogger(javaClass)

    private fun withPaymentKey(paymentId: Long, block: () -> Unit) =
        LogContext.payment(paymentKeys.findKeys(listOf(paymentId))[paymentId], block)

    /** 판정 결과. Known은 이미 등록된 같은 원인의 불일치다. */
    private sealed interface Outcome {
        data object Matched : Outcome
        data object Pending : Outcome
        data class Found(val mismatch: NewMismatch, val suspense: Boolean) : Outcome
        data class Known(val existing: MismatchView) : Outcome
    }

    override fun day(reconDate: LocalDate): Pair<Instant, Instant> =
        reconDate.atStartOfDay(KST).toInstant() to reconDate.plusDays(1).atStartOfDay(KST).toInstant()

    @Transactional
    override fun openRun(reconDate: LocalDate): Long = runs.insert(reconDate)

    @Transactional
    override fun finishRun(runId: Long) {
        check(runs.finish(runId)) { "대사 실행이 없습니다: $runId" }
    }

    override fun scannedBlock(): Long? = chain.scannedBlock()

    override fun findDeposits(reconDate: LocalDate, afterId: Long, limit: Int): List<ReconTransfer> =
        day(reconDate).let { (from, to) -> chain.findConfirmed(TransferDirection.DEPOSIT, from, to, afterId, limit) }

    override fun findWithdrawals(reconDate: LocalDate, afterId: Long, limit: Int): List<ReconTransfer> =
        day(reconDate).let { (from, to) -> chain.findConfirmed(TransferDirection.WITHDRAWAL, from, to, afterId, limit) }

    override fun findApprovals(reconDate: LocalDate, afterId: Long, limit: Int): List<SettlementPayment> =
        day(reconDate).let { (from, to) -> approvals.findApproved(0, Long.MAX_VALUE, from, to, afterId, limit) }

    // ---- 2. depositMatchStep -------------------------------------------------------------------

    @Transactional(propagation = Propagation.MANDATORY)
    override fun checkDeposits(runId: Long, transfers: List<ReconTransfer>) {
        val byAddress = payments.findByDepositAddresses(transfers.map { it.toAddress }.toSet())
        record(runId, transfers.map { t -> checkDeposit(t, byAddress[t.toAddress]) })
    }

    /**
     * 실시간 매칭(설계 8.2, payment-matcher)과 같은 규칙으로 판정한다. 같은 전송의 불일치가 이미 있으면 그대로 센다.
     * - 연결된 결제: 되돌리지 않은 PAYMENT_APPROVED가 있으면 일치. 요청 금액보다 많이 들어왔으면 초과분이 과다 입금이다. 승인 전이면 보류.
     * - 연결되지 않은 입금: 승인·감지된 결제면 중복, 만료·취소됐거나 블록 시각이 만료 시각과 같거나 늦으면 지연, 요청 금액보다 적으면 과소 입금.
     *   블록 시각이 없는 이전 전송은 감지 시각으로 판단한다.
     *   요청 상태 결제에 요청 금액 이상이 들어왔는데 연결되지 않았으면 실시간 매칭이 아직 처리하지 않은 것으로 보고 보류한다.
     */
    private fun checkDeposit(t: ReconTransfer, p: ReconPayment?): Outcome {
        mismatches.findByKey(TRANSFER_TYPES, MismatchService.transferKey(t.id))?.let { return Outcome.Known(it) }
        if (p == null) {
            log.warn("입금 주소에 해당하는 결제가 없습니다: transfer={}", t.id)
            return Outcome.Pending
        }
        if (t.paymentId == p.id) {
            if (!ledgerQuery.hasActiveApproval(p.id)) return Outcome.Pending
            return if (t.amount > p.amount) found(MismatchType.OVERPAYMENT, t, p, t.amount - p.amount, suspense = true) else Outcome.Matched
        }
        return when {
            p.status in SETTLED || p.status == PaymentStatus.DETECTED -> found(MismatchType.DUPLICATE_DEPOSIT, t, p, t.amount, suspense = true)
            p.status == PaymentStatus.EXPIRED || p.status == PaymentStatus.CANCELED || !(t.blockTimestamp ?: t.createdAt).isBefore(p.expiresAt) ->
                found(MismatchType.LATE_DEPOSIT, t, p, t.amount, suspense = true)
            t.amount < p.amount -> found(MismatchType.UNDERPAYMENT, t, p, p.amount - t.amount, suspense = false)
            else -> Outcome.Pending
        }
    }

    private fun found(type: MismatchType, t: ReconTransfer, p: ReconPayment, diff: BigInteger, suspense: Boolean) = Outcome.Found(
        NewMismatch(type, MismatchService.transferKey(t.id), p.merchantId, p.id, t.id, diff),
        suspense,
    )

    // ---- 3. ledgerToChainStep ------------------------------------------------------------------

    @Transactional(propagation = Propagation.MANDATORY)
    override fun checkApprovals(runId: Long, approvals: List<SettlementPayment>) {
        record(runId, approvals.map(::checkApproval))
    }

    /**
     * 승인된 결제(되돌리지 않은 PAYMENT_APPROVED가 있는 결제)에 CONFIRMED 입금 전송이 연결돼 있어야 한다.
     * 감지 상태 전송만 있으면 리오그 뒤 다시 포함되는 중으로 보고 보류한다. 연결된 전송이 없거나 무효화됐으면 소실 트랜잭션이다.
     * 실시간 경로가 되돌린 결제는 approved_at이 지워져 이 대상에 들어오지 않는다.
     */
    private fun checkApproval(a: SettlementPayment): Outcome {
        if (!ledgerQuery.hasActiveApproval(a.id)) {
            withPaymentKey(a.id) { log.error("승인 시각이 있는데 승인 분개가 없는 결제입니다: payment={}", a.id) }
            return Outcome.Pending
        }
        val linked = chain.transfersOfPayment(a.id).filter { it.direction == TransferDirection.DEPOSIT }
        if (linked.any { it.status == TransferStatus.CONFIRMED }) return Outcome.Matched
        if (linked.any { it.status == TransferStatus.DETECTED }) return Outcome.Pending
        val lost = linked.lastOrNull()
        val key = lost?.let { MismatchService.transferKey(it.id) } ?: MismatchService.paymentKey(a.id)
        mismatches.findByKey(listOf(MismatchType.LOST_TRANSACTION), key)?.let { return Outcome.Known(it) }
        return Outcome.Found(NewMismatch(MismatchType.LOST_TRANSACTION, key, a.merchantId, a.id, lost?.id, a.amount), suspense = false)
    }

    // ---- 4. withdrawalMatchStep ----------------------------------------------------------------

    @Transactional(propagation = Propagation.MANDATORY)
    override fun checkWithdrawals(runId: Long, transfers: List<ReconTransfer>) {
        record(runId, transfers.map(::checkWithdrawal))
    }

    /**
     * WITHDRAWAL 전송마다 같은 해시의 출금 행이 있고, 받는 주소와 금액이 같고, 출금이 CONFIRMED이며 원천별 완료 분개가 있어야 한다.
     * 출금 행이 아직 SENT면 출금 워커가 확정을 처리하기 전이라 보류한다. 차이 금액은 금액이 다르면 그 차이, 그 밖에는 전송액이다.
     */
    private fun checkWithdrawal(t: ReconTransfer): Outcome {
        val key = MismatchService.transferKey(t.id)
        mismatches.findByKey(listOf(MismatchType.WITHDRAWAL_MISMATCH), key)?.let { return Outcome.Known(it) }
        val w = withdrawals.findByTxHash(t.txHash)
        val diff = when {
            w == null -> t.amount
            w.amount != t.amount -> (w.amount - t.amount).abs()
            w.toAddress != t.toAddress -> t.amount
            w.status == WithdrawalStatus.SENT || w.status == WithdrawalStatus.SIGNED -> return Outcome.Pending
            w.status != WithdrawalStatus.CONFIRMED || !completionRecorded(w.source, w.sourceId) -> t.amount
            else -> return Outcome.Matched
        }
        return Outcome.Found(NewMismatch(MismatchType.WITHDRAWAL_MISMATCH, key, null, null, t.id, diff), suspense = false)
    }

    private fun completionRecorded(source: WithdrawalSource, sourceId: Long): Boolean = when (source) {
        WithdrawalSource.REFUND -> ledger.count(JournalType.REFUND_COMPLETED, sourceId) > 0
        WithdrawalSource.SETTLEMENT -> ledger.count(JournalType.PAYOUT_COMPLETED, sourceId) > 0
        WithdrawalSource.MISMATCH -> ledger.count(JournalType.SUSPENSE_REFUND_COMPLETED, sourceId) > 0
    }

    // ---- 5. balanceCheckStep -------------------------------------------------------------------

    override fun recentTargets(reconDate: LocalDate, afterId: Long, limit: Int): BalanceTargetPage {
        val (from, to) = day(reconDate)
        val page = payments.findCreated(from, to, afterId, limit)
        return BalanceTargetPage(page.map { BalanceTarget(it.depositAddress, it) }, page.lastOrNull()?.id ?: afterId, page.size < limit)
    }

    override fun unsweptTargets(reconDate: LocalDate, afterId: Long, limit: Int): BalanceTargetPage {
        val (from, to) = day(reconDate)
        val page = sweeps.findUnconfirmed(afterId, limit)
        val byAddress = payments.findByDepositAddresses(page.map { it.depositAddress }.toSet())
        val targets = byAddress.values
            .filter { it.createdAt.isBefore(from) || !it.createdAt.isBefore(to) }
            .map { BalanceTarget(it.depositAddress, it) }
        return BalanceTargetPage(targets, page.lastOrNull()?.id ?: afterId, page.size < limit)
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun checkBalances(runId: Long, reconDate: LocalDate, pinnedBlock: Long, targets: List<BalanceTarget>, onchain: Map<String, BigInteger>) {
        val addresses = targets.map { it.address }
        val deposits = chain.depositTotals(addresses, pinnedBlock)
        val swept = sweeps.sweptTotals(addresses, pinnedBlock)
        val undetected = mismatches.undetectedTotals(targets.map { it.payment.id }) { paymentId ->
            MismatchService.addressKey(targets.first { it.payment.id == paymentId }.address, reconDate)
        }
        record(runId, targets.map { target ->
            val p = target.payment
            val actual = onchain.getValue(target.address)
            val expected = (deposits[target.address] ?: BigInteger.ZERO) - (swept[target.address] ?: BigInteger.ZERO) +
                (undetected[p.id] ?: BigInteger.ZERO)
            val diff = actual - expected
            when {
                diff.signum() == 0 -> Outcome.Matched
                diff.signum() > 0 -> Outcome.Found(
                    NewMismatch(MismatchType.UNDETECTED_DEPOSIT, MismatchService.addressKey(target.address, reconDate), p.merchantId, p.id, null, diff),
                    suspense = true,
                )
                else -> {
                    // 이벤트 합보다 잔액이 적다. 전송 중인 수집 등으로 생길 수 있고 정의된 불일치 유형이 없어 기록만 한다.
                    withPaymentKey(p.id) { log.warn("입금 주소 잔액이 수집한 이벤트 합보다 적습니다: payment={} block={} diff={}", p.id, pinnedBlock, diff) }
                    Outcome.Pending
                }
            }
        })
    }

    override fun movedAddresses(addresses: List<String>, fromBlock: Long, toBlock: Long): Set<String> {
        val depositsBefore = chain.depositTotals(addresses, fromBlock)
        val depositsAfter = chain.depositTotals(addresses, toBlock)
        val sweptBefore = sweeps.sweptTotals(addresses, fromBlock)
        val sweptAfter = sweeps.sweptTotals(addresses, toBlock)
        return addresses.filter { depositsBefore[it] != depositsAfter[it] || sweptBefore[it] != sweptAfter[it] }.toSet()
    }

    override fun custodyBalances(): Pair<BigInteger, BigInteger> =
        ledger.balance(LedgerAccount.CUSTODY_DEPOSIT) to ledger.balance(LedgerAccount.CUSTODY_VAULT)

    // ---- 6. settlementCoverageStep -------------------------------------------------------------

    /** 기준일에 승인된 결제가 정산 명세에 없으면 정산 누락이다. 정산 Job(01:00)이 대사(02:00)보다 먼저 같은 기준일을 처리한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun checkSettlementCoverage(runId: Long, approvals: List<SettlementPayment>) {
        val itemized = settlements.itemizedPayments(approvals.map { it.id })
        record(runId, approvals.map { a ->
            if (a.id in itemized) return@map Outcome.Matched
            val key = MismatchService.paymentKey(a.id)
            mismatches.findByKey(listOf(MismatchType.SETTLEMENT_MISSING), key)?.let { return@map Outcome.Known(it) }
            Outcome.Found(NewMismatch(MismatchType.SETTLEMENT_MISSING, key, a.merchantId, a.id, null, a.amount), suspense = false)
        })
    }

    // ---- 기록 ---------------------------------------------------------------------------------

    /** 새 불일치를 등록하고(미확인 입금 유형은 처음 등록할 때만 SUSPENSE_RECEIVED), recon_run 건수를 더한다. */
    private fun record(runId: Long, outcomes: List<Outcome>) {
        var matched = 0L
        var found = 0L
        var amount = BigInteger.ZERO
        outcomes.forEach { o ->
            when (o) {
                Outcome.Matched -> matched++
                Outcome.Pending -> Unit
                is Outcome.Known -> {
                    found++
                    amount += o.existing.diffAmount
                }
                is Outcome.Found -> {
                    val registered = mismatches.open(o.mismatch, runId)
                    if (registered.created && o.suspense) ledger.record(Journals.suspenseReceived(registered.id, o.mismatch.diffAmount))
                    found++
                    amount += o.mismatch.diffAmount
                }
            }
        }
        check(runs.addCounts(runId, outcomes.size.toLong(), matched, found, amount)) { "대사 실행이 없습니다: $runId" }
    }

    override fun findRun(id: Long): ReconRunView? = runs.find(id)

    override fun findRuns(reconDate: LocalDate): List<ReconRunView> = runs.findByDate(reconDate)

    companion object {
        private val KST: ZoneId = ZoneId.of("Asia/Seoul")
        private val SETTLED = setOf(PaymentStatus.APPROVED, PaymentStatus.PARTIAL_REFUNDED, PaymentStatus.REFUNDED)

        /** 전송 단위로 등록하는 입금 불일치 유형. 한 전송에는 이 중 하나만 생긴다. */
        private val TRANSFER_TYPES = listOf(
            MismatchType.UNDERPAYMENT, MismatchType.OVERPAYMENT, MismatchType.DUPLICATE_DEPOSIT, MismatchType.LATE_DEPOSIT,
        )
    }
}

/** recon_run 저장소. 건수는 청크 트랜잭션 안에서 더해 청크 커밋과 함께 반영된다. */
@org.springframework.stereotype.Component
internal class ReconRunStore(private val jdbc: JdbcTemplate, private val clock: Clock) {

    fun insert(reconDate: LocalDate): Long {
        jdbc.update("INSERT INTO recon_run (recon_date, started_at) VALUES (?, ?)", reconDate, now())
        return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long::class.java)!!
    }

    fun addCounts(runId: Long, target: Long, matched: Long, mismatch: Long, amount: BigInteger): Boolean = jdbc.update(
        "UPDATE recon_run SET target_count = target_count + ?, matched_count = matched_count + ?, mismatch_count = mismatch_count + ?, " +
            "mismatch_amount = mismatch_amount + ? WHERE id = ?",
        target, matched, mismatch, amount.toBigDecimal(), runId,
    ) == 1

    fun finish(runId: Long): Boolean = jdbc.update("UPDATE recon_run SET finished_at = ? WHERE id = ?", now(), runId) == 1

    fun find(id: Long): ReconRunView? = jdbc.query("$SELECT WHERE id = ?", ::map, id).firstOrNull()

    fun findByDate(reconDate: LocalDate): List<ReconRunView> = jdbc.query("$SELECT WHERE recon_date = ? ORDER BY id", ::map, reconDate)

    private fun map(rs: java.sql.ResultSet, @Suppress("UNUSED_PARAMETER") row: Int) = ReconRunView(
        id = rs.getLong("id"),
        reconDate = rs.getDate("recon_date").toLocalDate(),
        targetCount = rs.getLong("target_count"),
        matchedCount = rs.getLong("matched_count"),
        mismatchCount = rs.getLong("mismatch_count"),
        mismatchAmount = rs.getBigDecimal("mismatch_amount").toBigIntegerExact(),
        startedAt = rs.getTimestamp("started_at").toLocalDateTime().toInstant(ZoneOffset.UTC),
        finishedAt = rs.getTimestamp("finished_at")?.toLocalDateTime()?.toInstant(ZoneOffset.UTC),
    )

    private fun now() = LocalDateTime.ofInstant(Instant.now(clock).truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC)

    companion object {
        private const val SELECT =
            "SELECT id, recon_date, target_count, matched_count, mismatch_count, mismatch_amount, started_at, finished_at FROM recon_run"
    }
}
