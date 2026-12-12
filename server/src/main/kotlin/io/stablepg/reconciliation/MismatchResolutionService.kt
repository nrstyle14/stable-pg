package io.stablepg.reconciliation

import io.stablepg.chain.scanner.ChainReconService
import io.stablepg.chain.scanner.ChainTransferService
import io.stablepg.chain.withdrawal.WithdrawalService
import io.stablepg.chain.withdrawal.WithdrawalSource
import io.stablepg.chain.withdrawal.WithdrawalSourceHandler
import io.stablepg.chain.withdrawal.WithdrawalView
import io.stablepg.event.EventRecorder
import io.stablepg.event.EventType
import io.stablepg.ledger.FeeCalculator
import io.stablepg.ledger.JournalType
import io.stablepg.ledger.Journals
import io.stablepg.ledger.LedgerService
import io.stablepg.merchant.MerchantService
import io.stablepg.payment.PaymentReconService
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/** 해결 요청. refundAddress는 REFUND에만 쓴다. */
data class ResolveMismatchCommand(val resolutionType: ResolutionType, val note: String, val refundAddress: String? = null)

/** 이 불일치 유형에 허용하지 않는 조치이거나 지금 상태에서 할 수 없는 조치. */
class MismatchResolutionException(message: String) : IllegalStateException(message)

/**
 * 불일치 상태 전이와 조치 기록(REC-03, REC-04, 설계 6.4의 assign·resolve). 대사 배치는 이 서비스를 부르지 않는다.
 *
 * 유형별로 허용하는 조치와 기록하는 분개(설계 5.2):
 * - 미감지·과다·중복·지연 입금(미확인 입금 계정에 있는 돈)
 *   - MANUAL_MATCH, ASSIGN_TO_MERCHANT: SUSPENSE_TO_MERCHANT. 수수료는 가맹점 수수료율로 계산한다.
 *   - REFUND: SUSPENSE_TO_REFUND와 불일치 환불 출금. 전송이 확정되면 해결, 실패하면 SUSPENSE_REFUND_FAILED로 되돌리고 조사 중에 남는다.
 *   - NO_ACTION: 분개 없음.
 * - 소실 트랜잭션: REVERSAL(결제가 아직 승인 상태면 PAYMENT_REVERTED와 요청 상태 복구), NO_ACTION.
 * - 과소 입금, 출금 불일치, 정산 누락: NO_ACTION. 원장에 미확인 입금으로 잡힌 돈이 없어 분개할 조치가 없다.
 */
interface MismatchResolutionService {
    /** 담당자를 지정한다. OPEN이면 INVESTIGATING으로 바꾸고, 이미 조사 중이면 담당자만 바꾼다. */
    fun assign(mismatchId: Long, assignee: String): MismatchView

    /** 조치 유형과 사유를 기록하고 해결한다. 불일치 환불은 출금을 만들고 조사 중으로 남는다. */
    fun resolve(mismatchId: Long, command: ResolveMismatchCommand): MismatchView
}

@Service
internal class DefaultMismatchResolutionService(
    private val store: MismatchStore,
    private val ledger: LedgerService,
    private val merchants: MerchantService,
    private val payments: PaymentReconService,
    private val transfers: ChainTransferService,
    private val chainRecon: ChainReconService,
    private val withdrawals: WithdrawalService,
    private val events: EventRecorder,
) : MismatchResolutionService {

    @Transactional
    override fun assign(mismatchId: Long, assignee: String): MismatchView {
        require(assignee.isNotBlank() && assignee.length <= 50) { "담당자는 1~50자여야 합니다" }
        val m = store.lock(mismatchId) ?: throw IllegalArgumentException("불일치가 없습니다: $mismatchId")
        when (m.status) {
            MismatchStatus.OPEN -> store.assign(m.id, MismatchStatus.OPEN, m.status.transitionTo(MismatchStatus.INVESTIGATING), assignee)
            MismatchStatus.INVESTIGATING -> store.assign(m.id, MismatchStatus.INVESTIGATING, MismatchStatus.INVESTIGATING, assignee)
            MismatchStatus.RESOLVED -> throw MismatchResolutionException("해결된 불일치에는 담당자를 지정할 수 없습니다: $mismatchId")
        }
        return store.find(m.id)!!
    }

    @Transactional
    override fun resolve(mismatchId: Long, command: ResolveMismatchCommand): MismatchView {
        require(command.note.isNotBlank() && command.note.length <= 500) { "조치 사유는 1~500자여야 합니다" }
        val m = store.lock(mismatchId) ?: throw IllegalArgumentException("불일치가 없습니다: $mismatchId")
        if (m.status != MismatchStatus.INVESTIGATING) throw MismatchResolutionException("조사 중인 불일치만 해결할 수 있습니다: status=${m.status}")
        if (m.resolutionType == ResolutionType.REFUND) throw MismatchResolutionException("불일치 환불 전송이 진행 중입니다: $mismatchId")
        val allowed = ALLOWED.getValue(m.type)
        if (command.resolutionType !in allowed) {
            throw MismatchResolutionException("${m.type} 불일치에는 ${command.resolutionType} 조치를 할 수 없습니다. 가능한 조치: $allowed")
        }
        when (command.resolutionType) {
            ResolutionType.MANUAL_MATCH, ResolutionType.ASSIGN_TO_MERCHANT -> {
                val merchantId = m.merchantId ?: throw MismatchResolutionException("가맹점을 특정할 수 없는 불일치입니다: $mismatchId")
                val merchant = merchants.findById(merchantId) ?: throw IllegalStateException("가맹점이 없습니다: $merchantId")
                val fee = FeeCalculator.fee(m.diffAmount, merchant.feeRateBps)
                ledger.record(Journals.suspenseToMerchant(m.id, merchantId, m.diffAmount, fee))
            }
            ResolutionType.REFUND -> return startRefund(m, command)
            ResolutionType.REVERSAL -> {
                val paymentId = m.paymentId ?: throw MismatchResolutionException("결제를 특정할 수 없는 불일치입니다: $mismatchId")
                val transfer = m.chainTransferId?.let { id -> chainRecon.transfersOfPayment(paymentId).firstOrNull { it.id == id } }
                if (payments.revertApproval(paymentId, transfer?.txHash, "소실 트랜잭션 역분개 mismatch=${m.id}")) {
                    transfer?.let { transfers.unlinkPayment(it.id, paymentId) }
                }
            }
            ResolutionType.NO_ACTION -> Unit
        }
        markResolved(m, command.resolutionType, command.note)
        return store.find(m.id)!!
    }

    /** SUSPENSE_TO_REFUND를 이번 회차로 기록하고 출금을 만든다. 실패 뒤 다시 환불하면 같은 출금 행을 같은 주소로 다시 보낸다. */
    private fun startRefund(m: MismatchView, command: ResolveMismatchCommand): MismatchView {
        val address = command.refundAddress ?: throw IllegalArgumentException("환불 받을 주소가 필요합니다")
        val to = withdrawals.checkDestination(address)
        val attempt = ledger.count(JournalType.SUSPENSE_TO_REFUND, m.id)
        ledger.record(Journals.suspenseToRefund(m.id, m.diffAmount, attempt))
        val existing = withdrawals.find(WithdrawalSource.MISMATCH, m.id)
        if (existing == null) {
            withdrawals.request(WithdrawalSource.MISMATCH, m.id, to, m.diffAmount)
        } else {
            if (existing.toAddress != to) throw MismatchResolutionException("다시 환불할 때는 처음 환불 주소로만 보낼 수 있습니다")
            withdrawals.retry(WithdrawalSource.MISMATCH, m.id)
        }
        check(store.setRefunding(m.id, command.note))
        return store.find(m.id)!!
    }

    private fun markResolved(m: MismatchView, type: ResolutionType, note: String) {
        check(store.resolve(m.id, m.status.transitionTo(MismatchStatus.RESOLVED), type, note))
        recordResolved(events, m, type)
    }

    companion object {
        private val SUSPENSE_ACTIONS = setOf(ResolutionType.MANUAL_MATCH, ResolutionType.ASSIGN_TO_MERCHANT, ResolutionType.REFUND, ResolutionType.NO_ACTION)

        val ALLOWED: Map<MismatchType, Set<ResolutionType>> = mapOf(
            MismatchType.UNDETECTED_DEPOSIT to SUSPENSE_ACTIONS,
            MismatchType.OVERPAYMENT to SUSPENSE_ACTIONS,
            MismatchType.DUPLICATE_DEPOSIT to SUSPENSE_ACTIONS,
            MismatchType.LATE_DEPOSIT to SUSPENSE_ACTIONS,
            MismatchType.LOST_TRANSACTION to setOf(ResolutionType.REVERSAL, ResolutionType.NO_ACTION),
            MismatchType.UNDERPAYMENT to setOf(ResolutionType.NO_ACTION),
            MismatchType.WITHDRAWAL_MISMATCH to setOf(ResolutionType.NO_ACTION),
            MismatchType.SETTLEMENT_MISSING to setOf(ResolutionType.NO_ACTION),
        )

        fun recordResolved(events: EventRecorder, m: MismatchView, type: ResolutionType) {
            events.record(
                EventType.MISMATCH_RESOLVED,
                m.merchantId?.toString() ?: m.type.name,
                mapOf("mismatchId" to m.id, "type" to m.type.name, "merchantId" to m.merchantId, "paymentId" to m.paymentId, "resolutionType" to type.name),
            )
        }
    }
}

/**
 * 불일치 환불 출금의 완료·실패 처리. 출금 워커가 출금 상태를 바꾸는 트랜잭션 안에서 부른다.
 * - 완료: SUSPENSE_REFUND_COMPLETED 분개, 불일치 RESOLVED, mismatch.resolved.
 * - 실패: SUSPENSE_REFUND_FAILED 분개로 미확인 입금에 되돌리고, 조치 기록을 지워 조사 중으로 남긴다.
 * 분개 회차는 지금까지 기록한 SUSPENSE_TO_REFUND 회차 중 마지막이다.
 */
@Component
internal class MismatchRefundHandler(
    private val store: MismatchStore,
    private val ledger: LedgerService,
    private val events: EventRecorder,
) : WithdrawalSourceHandler {

    override val source = WithdrawalSource.MISMATCH

    override fun onCompleted(withdrawal: WithdrawalView) {
        val m = refunding(withdrawal)
        ledger.record(Journals.suspenseRefundCompleted(m.id, m.diffAmount, currentAttempt(m.id)))
        check(store.resolve(m.id, m.status.transitionTo(MismatchStatus.RESOLVED), ResolutionType.REFUND, m.resolutionNote ?: "환불 전송 확정"))
        DefaultMismatchResolutionService.recordResolved(events, m, ResolutionType.REFUND)
    }

    override fun onFailed(withdrawal: WithdrawalView) {
        val m = refunding(withdrawal)
        ledger.record(Journals.suspenseRefundFailed(m.id, m.diffAmount, currentAttempt(m.id)))
        check(store.clearRefunding(m.id))
    }

    private fun refunding(withdrawal: WithdrawalView): MismatchView {
        val m = checkNotNull(store.lock(withdrawal.sourceId)) { "출금의 불일치가 없습니다: ${withdrawal.sourceId}" }
        check(m.status == MismatchStatus.INVESTIGATING && m.resolutionType == ResolutionType.REFUND) {
            "환불 중이 아닌 불일치입니다: mismatchId=${m.id} status=${m.status} resolution=${m.resolutionType}"
        }
        check(m.diffAmount == withdrawal.amount) { "출금과 불일치의 금액이 다릅니다: mismatchId=${m.id}" }
        return m
    }

    private fun currentAttempt(mismatchId: Long): Int {
        val started = ledger.count(JournalType.SUSPENSE_TO_REFUND, mismatchId)
        check(started > 0) { "불일치 환불 분개가 없습니다: mismatchId=$mismatchId" }
        return started - 1
    }
}

/** recon_mismatch의 상태 변경. 이 패키지 안에서만 쓴다. 모두 현재 상태를 조건으로 건다. */
@Component
internal class MismatchStore(private val jdbc: JdbcTemplate, private val clock: Clock) {

    fun find(id: Long): MismatchView? =
        jdbc.query("${JdbcMismatchService.SELECT} WHERE id = ?", { rs, _ -> JdbcMismatchService.mapMismatch(rs) }, id).firstOrNull()

    fun lock(id: Long): MismatchView? =
        jdbc.query("${JdbcMismatchService.SELECT} WHERE id = ? FOR UPDATE", { rs, _ -> JdbcMismatchService.mapMismatch(rs) }, id).firstOrNull()

    fun assign(id: Long, from: MismatchStatus, to: MismatchStatus, assignee: String): Boolean =
        jdbc.update("UPDATE recon_mismatch SET status = ?, assignee = ? WHERE id = ? AND status = ?", to.name, assignee, id, from.name) == 1

    fun setRefunding(id: Long, note: String): Boolean = jdbc.update(
        "UPDATE recon_mismatch SET resolution_type = 'REFUND', resolution_note = ? WHERE id = ? AND status = 'INVESTIGATING' AND resolution_type IS NULL",
        note, id,
    ) == 1

    fun clearRefunding(id: Long): Boolean = jdbc.update(
        "UPDATE recon_mismatch SET resolution_type = NULL, resolution_note = NULL WHERE id = ? AND status = 'INVESTIGATING' AND resolution_type = 'REFUND'",
        id,
    ) == 1

    fun resolve(id: Long, to: MismatchStatus, type: ResolutionType, note: String): Boolean = jdbc.update(
        "UPDATE recon_mismatch SET status = ?, resolution_type = ?, resolution_note = ?, resolved_at = ? WHERE id = ? AND status = 'INVESTIGATING'",
        to.name, type.name, note, now(), id,
    ) == 1

    private fun now() = LocalDateTime.ofInstant(Instant.now(clock).truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC)
}
