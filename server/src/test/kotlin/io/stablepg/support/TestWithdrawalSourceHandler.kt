package io.stablepg.support

import io.stablepg.chain.withdrawal.WithdrawalSource
import io.stablepg.chain.withdrawal.WithdrawalSourceHandler
import io.stablepg.chain.withdrawal.WithdrawalView
import io.stablepg.ledger.Journals
import io.stablepg.ledger.LedgerService
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 체인 테스트용 출금 원천 처리기. 정산 도메인이 생기기 전까지 정산 지급(SETTLEMENT) 원천을 대신한다.
 * 실제 정산 처리기처럼 완료 시 PAYOUT_COMPLETED, 실패 시 PAYOUT_FAILED를 출금 상태 변경과 같은 트랜잭션에서 분개한다.
 * 정산 행은 없으므로 테스트가 원천 ID별 가맹점을 [register]로 알려 준다.
 */
@TestConfiguration
class TestWithdrawalSourceHandler(private val ledger: LedgerService) : WithdrawalSourceHandler {
    override val source = WithdrawalSource.SETTLEMENT

    private val merchants = ConcurrentHashMap<Long, Long>()

    /** 알림 기록. (원천 ID, 결과, 트랜잭션 안에서 불렸는지) */
    val notifications = CopyOnWriteArrayList<Triple<Long, String, Boolean>>()

    /** 알림을 받으면 예외를 던질 원천 ID. 원천 처리 실패가 다른 출금을 막지 않는지 볼 때 쓴다. */
    val failing: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    fun register(sourceId: Long, merchantId: Long) {
        merchants[sourceId] = merchantId
    }

    override fun onCompleted(withdrawal: WithdrawalView) {
        check(withdrawal.sourceId !in failing) { "원천 처리 실패(테스트)" }
        notifications += Triple(withdrawal.sourceId, "COMPLETED", TransactionSynchronizationManager.isActualTransactionActive())
        ledger.record(Journals.payoutCompleted(withdrawal.sourceId, withdrawal.amount))
    }

    override fun onFailed(withdrawal: WithdrawalView) {
        check(withdrawal.sourceId !in failing) { "원천 처리 실패(테스트)" }
        notifications += Triple(withdrawal.sourceId, "FAILED", TransactionSynchronizationManager.isActualTransactionActive())
        val merchantId = merchants[withdrawal.sourceId] ?: error("원천 ${withdrawal.sourceId}의 가맹점이 등록되지 않았습니다")
        ledger.record(Journals.payoutFailed(withdrawal.sourceId, merchantId, withdrawal.amount))
    }
}
