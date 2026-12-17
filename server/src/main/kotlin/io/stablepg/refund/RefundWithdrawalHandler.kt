package io.stablepg.refund

import io.stablepg.chain.withdrawal.WithdrawalSource
import io.stablepg.chain.withdrawal.WithdrawalSourceHandler
import io.stablepg.chain.withdrawal.WithdrawalView
import io.stablepg.event.EventEnvelope
import io.stablepg.event.EventRecorder
import io.stablepg.event.EventType
import io.stablepg.ledger.Journals
import io.stablepg.ledger.LedgerService
import io.stablepg.payment.PaymentRefundService
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * 환불 출금의 완료·실패 처리(설계 8.5 5·6단계, PAY-11). 출금 워커가 출금 상태를 바꾸는 트랜잭션 안에서 부른다.
 *
 * - 완료: SENDING → COMPLETED, REFUND_COMPLETED 분개, 결제 상태 PARTIAL_REFUNDED 또는 REFUNDED, refund.completed.
 * - 실패: SENDING → FAILED, REFUND_FAILED 분개, 예약한 한도 되돌리기, refund.failed. 가맹점은 새 멱등키로 다시 요청할 수 있다.
 *
 * 예외를 던지면 출금 상태 변경도 함께 되돌려지고, 출금 워커가 다음 실행에서 다시 부른다.
 * 환불 요청 서비스에 기대지 않는다. 출금 서비스가 이 처리기에 기대므로 순환을 만들지 않기 위해서다.
 */
@Component
internal class RefundWithdrawalHandler(
    private val store: RefundStore,
    private val payments: PaymentRefundService,
    private val ledger: LedgerService,
    private val events: EventRecorder,
    private val clock: Clock,
) : WithdrawalSourceHandler {
    private val log = LoggerFactory.getLogger(javaClass)

    override val source = WithdrawalSource.REFUND

    override fun onCompleted(withdrawal: WithdrawalView) {
        val refund = sending(withdrawal)
        // 완료 시각을 분개 시각과 같게 둔다. 자정 경계에서 환불과 원장의 날짜가 갈리지 않게 한다(설계 9.6의 집계 검증).
        val completedAt = ledger.record(Journals.refundCompleted(refund.id, refund.amount)).createdAt
        check(store.changeStatus(refund.id, RefundStatus.SENDING, RefundStatus.COMPLETED, completedAt))

        val payment = checkNotNull(payments.findById(refund.paymentId)) { "환불의 결제가 없습니다: ${refund.paymentId}" }
        val fully = store.completedAmount(payment.id) == payment.amount
        if (!payments.markRefunded(payment.id, fully, "환불 완료 refundKey=${refund.refundKey}")) {
            // 돈은 이미 나갔으므로 환불은 완료로 둔다. 리오그로 결제가 되돌려진 경우 등이며 운영자가 확인한다.
            log.error("환불은 완료됐지만 결제 상태를 바꿀 수 없습니다: refundId={} paymentId={} status={}", refund.id, payment.id, payment.status)
        }
        events.record(
            EventType.REFUND_COMPLETED,
            payment.paymentKey,
            mapOf(
                "merchantId" to refund.merchantId,
                "refundKey" to refund.refundKey,
                "paymentKey" to payment.paymentKey,
                "amount" to refund.amount.toString(),
                "feeRefund" to refund.feeRefund.toString(),
                "txHash" to withdrawal.txHash,
                "completedAt" to EventEnvelope.display(completedAt),
            ),
        )
    }

    override fun onFailed(withdrawal: WithdrawalView) {
        val refund = sending(withdrawal)
        check(store.changeStatus(refund.id, RefundStatus.SENDING, RefundStatus.FAILED, now()))
        ledger.record(Journals.refundFailed(refund.id, refund.merchantId, refund.amount, refund.feeRefund))
        check(payments.release(refund.paymentId, refund.amount)) { "환불 한도를 되돌리지 못했습니다: refundId=${refund.id}" }

        val payment = checkNotNull(payments.findById(refund.paymentId)) { "환불의 결제가 없습니다: ${refund.paymentId}" }
        events.record(
            EventType.REFUND_FAILED,
            payment.paymentKey,
            mapOf(
                "merchantId" to refund.merchantId,
                "refundKey" to refund.refundKey,
                "paymentKey" to payment.paymentKey,
                "amount" to refund.amount.toString(),
            ),
        )
    }

    private fun sending(withdrawal: WithdrawalView): RefundRow {
        val refund = checkNotNull(store.lock(withdrawal.sourceId)) { "출금의 환불이 없습니다: ${withdrawal.sourceId}" }
        check(refund.status == RefundStatus.SENDING) { "전송 중이 아닌 환불입니다: refundId=${refund.id} status=${refund.status}" }
        check(refund.amount == withdrawal.amount && refund.toAddress == withdrawal.toAddress) { "출금과 환불의 금액·주소가 다릅니다: refundId=${refund.id}" }
        return refund
    }

    private fun now(): Instant = Instant.now(clock).truncatedTo(ChronoUnit.MICROS)
}
