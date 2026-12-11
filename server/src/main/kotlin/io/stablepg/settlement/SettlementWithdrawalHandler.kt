package io.stablepg.settlement

import io.stablepg.chain.withdrawal.WithdrawalSource
import io.stablepg.chain.withdrawal.WithdrawalSourceHandler
import io.stablepg.chain.withdrawal.WithdrawalView
import io.stablepg.event.EventRecorder
import io.stablepg.event.EventType
import io.stablepg.ledger.JournalType
import io.stablepg.ledger.Journals
import io.stablepg.ledger.LedgerService
import org.springframework.stereotype.Component

/**
 * 정산 지급 출금의 완료·실패 처리(설계 8.5 5·6단계, STL-07). 출금 워커가 출금 상태를 바꾸는 트랜잭션 안에서 부른다.
 *
 * - 완료: CONFIRMED·PAYOUT_REQUESTED → PAID, PAYOUT_COMPLETED 분개, settlement.paid.
 * - 실패: CONFIRMED·PAYOUT_REQUESTED → PAYOUT_FAILED, PAYOUT_FAILED 분개, settlement.payout_failed.
 *
 * 분개 회차는 지금까지 기록한 SETTLEMENT_CONFIRMED 회차 중 마지막이다. 예외를 던지면 출금 상태 변경도 되돌려지고 다음 실행에서 다시 불린다.
 */
@Component
internal class SettlementWithdrawalHandler(
    private val store: SettlementStore,
    private val ledger: LedgerService,
    private val events: EventRecorder,
) : WithdrawalSourceHandler {

    override val source = WithdrawalSource.SETTLEMENT

    override fun onCompleted(withdrawal: WithdrawalView) {
        val s = paying(withdrawal)
        val attempt = currentAttempt(s.id)
        check(store.changeStatus(s.id, s.status, SettlementStatus.PAID))
        ledger.record(Journals.payoutCompleted(s.id, s.payoutAmount, attempt))
        events.record(
            EventType.SETTLEMENT_PAID,
            s.merchantId.toString(),
            DefaultSettlementService.payload(s) + ("txHash" to checkNotNull(withdrawal.txHash)),
        )
    }

    override fun onFailed(withdrawal: WithdrawalView) {
        val s = paying(withdrawal)
        val attempt = currentAttempt(s.id)
        check(store.changeStatus(s.id, s.status, SettlementStatus.PAYOUT_FAILED))
        ledger.record(Journals.payoutFailed(s.id, s.merchantId, s.payoutAmount, attempt))
        events.record(EventType.SETTLEMENT_PAYOUT_FAILED, s.merchantId.toString(), DefaultSettlementService.payload(s))
    }

    private fun paying(withdrawal: WithdrawalView): SettlementView {
        val s = checkNotNull(store.lock(withdrawal.sourceId)) { "출금의 정산이 없습니다: ${withdrawal.sourceId}" }
        check(s.status == SettlementStatus.CONFIRMED || s.status == SettlementStatus.PAYOUT_REQUESTED) {
            "지급 중이 아닌 정산입니다: settlementId=${s.id} status=${s.status}"
        }
        check(s.payoutAmount == withdrawal.amount) { "출금과 정산의 금액이 다릅니다: settlementId=${s.id}" }
        return s
    }

    private fun currentAttempt(settlementId: Long): Int {
        val confirmed = ledger.count(JournalType.SETTLEMENT_CONFIRMED, settlementId)
        check(confirmed > 0) { "정산 확정 분개가 없습니다: settlementId=$settlementId" }
        return confirmed - 1
    }
}
