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
import io.stablepg.ledger.Side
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
import org.springframework.transaction.annotation.Isolation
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

/**
 * 잔액 확인(설계 9.5의 5번) 대상 입금 주소와 그 결제. totalOnly면 미감지 입금은 확인하지 않고 합계 비교(REC-06)에만 넣는다.
 * 지금은 수집이 끝났지만 마감 블록에서는 잔액이 남아 있던 주소다.
 */
data class BalanceTarget(val address: String, val payment: ReconPayment, val totalOnly: Boolean = false)

/** 마감 블록까지의 수탁 자산 원장 잔액. */
data class CustodyBalances(val deposit: BigInteger, val vault: BigInteger)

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

    /**
     * 5. balanceCheckStep 대상: 수집이 확정되지 않았거나 마감 블록 뒤에 수집된 입금 주소.
     * 기준일에 만든 결제의 주소는 [recentTargets]에서 이미 봤으므로 뺀다.
     */
    fun unsweptTargets(reconDate: LocalDate, cutoffBlock: Long, afterId: Long, limit: Int): BalanceTargetPage

    /**
     * 5. balanceCheckStep. 고정 블록의 온체인 잔액(onchain)을 이벤트로 수집한 합계와 비교한다(CHN-04).
     * 기대 잔액 = 고정 블록 이하의 DEPOSIT 전송 합 − 확정된 수집액 + 앞서 등록한 미감지 입금. 남는 만큼 미감지 입금으로 등록하고 SUSPENSE_RECEIVED를 기록한다.
     */
    fun checkBalances(runId: Long, reconDate: LocalDate, pinnedBlock: Long, targets: List<BalanceTarget>, onchain: Map<String, BigInteger>)

    /** 6. settlementCoverageStep */
    fun checkSettlementCoverage(runId: Long, approvals: List<SettlementPayment>)

    /**
     * REC-06 비교에 쓰는 입금 주소 잔액 합. 고정 블록의 온체인 잔액(onchain)에서 마감 블록 뒤, 고정 블록까지 들어온 입금을 빼고 나간 수집을 더해
     * 마감 블록의 잔액으로 되돌린다. 미감지 입금은 전송 기록이 없어 그대로 남고, 원장에도 등록한 분개가 그대로 남는다.
     */
    fun depositTotalAt(cutoffBlock: Long, pinnedBlock: Long, onchain: Map<String, BigInteger>): BigInteger

    /** REC-06 비교에 쓰는 수탁 지갑 잔액. 고정 블록의 온체인 잔액을 [depositTotalAt]과 같은 방법으로 마감 블록으로 되돌린다. */
    fun vaultBalanceAt(cutoffBlock: Long, pinnedBlock: Long, onchain: BigInteger): BigInteger

    /**
     * REC-06 비교에 쓰는 원장 잔액. 현재 잔액에서 마감 블록 뒤의 전송이 만든 분개를 뺀다.
     * 분개 시각이 아니라 전송이 든 블록으로 자른다. 분개는 컨펌 뒤에 기록돼 시각으로는 블록과 맞출 수 없다.
     */
    fun custodyBalancesAt(cutoffBlock: Long): CustodyBalances

    /**
     * 마감 블록까지 확정된 과소 입금 중, 마감 블록에서 이 주소들에 남아 있던 금액.
     * 과소 입금은 불일치로 등록만 하고 분개하지 않으므로, 입금 주소 합에는 있고 CUSTODY_DEPOSIT에는 없다. REC-06 비교는 이 금액을 뺀다.
     */
    fun underpaidRemaining(cutoffBlock: Long, targets: List<BalanceTarget>): BigInteger

    /**
     * 마감 블록까지 확정된 과소 입금 중, 마감 블록까지 수집된 금액. 기준일과 관계없이 모두 더한다.
     * 수집 분개는 주소의 잔액 전부로 기록하므로, 분개한 적 없는 이 금액만큼 CUSTODY_DEPOSIT이 계속 더 줄어 있다.
     */
    fun underpaidSwept(cutoffBlock: Long): BigInteger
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

    override fun unsweptTargets(reconDate: LocalDate, cutoffBlock: Long, afterId: Long, limit: Int): BalanceTargetPage {
        val (from, to) = day(reconDate)
        val page = sweeps.findOutstanding(cutoffBlock, afterId, limit)
        val unconfirmed = page.filter { it.unconfirmed }.map { it.depositAddress }.toSet()
        val byAddress = payments.findByDepositAddresses(page.map { it.depositAddress }.toSet())
        val targets = byAddress.values
            .filter { it.createdAt.isBefore(from) || !it.createdAt.isBefore(to) }
            .map { BalanceTarget(it.depositAddress, it, totalOnly = it.depositAddress.lowercase() !in unconfirmed) }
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

    override fun depositTotalAt(cutoffBlock: Long, pinnedBlock: Long, onchain: Map<String, BigInteger>): BigInteger {
        val addresses = onchain.keys
        fun net(totals: (Long) -> Map<String, BigInteger>) =
            totals(pinnedBlock).values.fold(BigInteger.ZERO, BigInteger::add) - totals(cutoffBlock).values.fold(BigInteger.ZERO, BigInteger::add)
        val deposited = net { chain.depositTotals(addresses, it) }
        val swept = net { sweeps.sweptTotals(addresses, it) }
        return onchain.values.fold(BigInteger.ZERO, BigInteger::add) - deposited + swept
    }

    override fun vaultBalanceAt(cutoffBlock: Long, pinnedBlock: Long, onchain: BigInteger): BigInteger =
        onchain - chain.vaultNet(cutoffBlock, pinnedBlock)

    // 잔액과 뺄 분개를 같은 스냅샷에서 읽는다. 기본 격리 수준(READ COMMITTED)이면 두 조회 사이에 확정된 전송이 한쪽에만 들어간다.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    override fun custodyBalancesAt(cutoffBlock: Long): CustodyBalances {
        var deposit = ledger.balance(LedgerAccount.CUSTODY_DEPOSIT)
        var vault = ledger.balance(LedgerAccount.CUSTODY_VAULT)
        // 한 원인의 분개를 두 번 빼지 않는다. 한 결제나 수집에 전송이 여러 건 걸려 있을 수 있다.
        val seen = mutableSetOf<Pair<String, Long>>()
        fun subtract(refType: String, ids: Collection<Long>, types: Set<JournalType>, seenKey: String = refType) {
            val fresh = ids.toSet().filter { seen.add(seenKey to it) }
            val names = types.map { it.name }.toSet()
            ledgerQuery.journals(refType, fresh).filter { it.txnType in names }.flatMap { it.entries }.forEach { e ->
                val amount = if (e.side == Side.DR.name) e.amount else -e.amount
                if (e.account == LedgerAccount.CUSTODY_DEPOSIT.name) deposit -= amount
                if (e.account == LedgerAccount.CUSTODY_VAULT.name) vault -= amount
            }
        }
        var lastId = 0L
        while (true) {
            val page = chain.findConfirmedAfterBlock(cutoffBlock, lastId, CUTOFF_PAGE)
            if (page.isEmpty()) break
            val byDirection = page.groupBy { it.direction }
            val received = byDirection[TransferDirection.DEPOSIT].orEmpty()
            // 되돌린 뒤 다시 승인된 결제는 이전 승인과 되돌림이 상쇄되므로 결제의 분개를 모두 더해 뺀다.
            subtract("PAYMENT", received.mapNotNull { it.paymentId }, setOf(JournalType.PAYMENT_APPROVED, JournalType.PAYMENT_REVERTED))
            val suspended = mismatches.findIdsByKeys(TRANSFER_TYPES, received.map { MismatchService.transferKey(it.id) })
            subtract("MISMATCH", suspended, setOf(JournalType.SUSPENSE_RECEIVED), "SUSPENSE")
            subtract("SWEEP", sweeps.findIds(byDirection[TransferDirection.SWEEP].orEmpty().map { it.fromAddress to it.txHash }), setOf(JournalType.SWEEP_CONFIRMED))
            val sent = withdrawals.findByTxHashes(byDirection[TransferDirection.WITHDRAWAL].orEmpty().map { it.txHash }).groupBy({ it.source }, { it.sourceId })
            subtract("REFUND", sent[WithdrawalSource.REFUND].orEmpty(), setOf(JournalType.REFUND_COMPLETED))
            subtract("SETTLEMENT", sent[WithdrawalSource.SETTLEMENT].orEmpty(), setOf(JournalType.PAYOUT_COMPLETED))
            subtract("MISMATCH", sent[WithdrawalSource.MISMATCH].orEmpty(), setOf(JournalType.SUSPENSE_REFUND_COMPLETED), "SUSPENSE_REFUND")
            lastId = page.last().id
        }
        return CustodyBalances(deposit, vault)
    }

    override fun underpaidRemaining(cutoffBlock: Long, targets: List<BalanceTarget>): BigInteger =
        underpaidAt(cutoffBlock, mismatches.findByPayments(targets.map { it.payment.id }, MismatchType.UNDERPAYMENT)).first

    override fun underpaidSwept(cutoffBlock: Long): BigInteger {
        var total = BigInteger.ZERO
        var lastId = 0L
        while (true) {
            val page = mismatches.search(listOf(MismatchType.UNDERPAYMENT), emptyList(), null, lastId, CUTOFF_PAGE)
            if (page.isEmpty()) return total
            total += underpaidAt(cutoffBlock, page).second
            lastId = page.last().id
        }
    }

    /**
     * 과소 입금 불일치의 입금액을 마감 블록에서 (주소에 남은 금액, 수집된 금액)으로 나눈다. 해결된 불일치도 돈은 그대로이므로 센다.
     * diff_amount는 모자란 금액이라 쓰지 않고 전송액을 쓴다.
     */
    private fun underpaidAt(cutoffBlock: Long, underpayments: List<MismatchView>): Pair<BigInteger, BigInteger> {
        val transfers = chain.findByIds(underpayments.mapNotNull { it.chainTransferId })
            .filter { it.status == TransferStatus.CONFIRMED && it.blockNumber <= cutoffBlock }
        val lastSwept = sweeps.lastSweptBlocks(transfers.map { it.toAddress }.toSet(), cutoffBlock)
        val (swept, remaining) = transfers.partition { t -> lastSwept[t.toAddress]?.let { it >= t.blockNumber } ?: false }
        return remaining.sumOf { it.amount } to swept.sumOf { it.amount }
    }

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
        private const val CUTOFF_PAGE = 1000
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
