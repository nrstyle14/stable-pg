package io.stablepg.payment

import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * 결제 상태 변경의 공개 서비스. 입금 감지·승인(WP-08), 만료(WP-12), 환불(WP-11)이 이 서비스로 상태를 바꾼다.
 *
 * 1. 전이 표(요구사항 3.1)에 없는 전이는 [InvalidPaymentTransitionException]을 던진다.
 * 2. 현재 상태가 from일 때만 갱신한다. 다른 트랜잭션이 먼저 상태를 바꿨으면 아무것도 바꾸지 않고 false를 돌려준다(설계 10장).
 * 3. 갱신했으면 같은 트랜잭션에서 payment_status_history에 한 행을 남긴다(PAY-14).
 *
 * 호출자의 트랜잭션에 참여한다. 갱신 뒤 영속성 컨텍스트를 비우므로, 호출자가 들고 있던 엔티티는 다시 읽어야 한다.
 */
interface PaymentStatusService {
    fun changeStatus(paymentId: Long, from: PaymentStatus, to: PaymentStatus, reason: String, actor: Actor): Boolean
}

@Service
internal class DefaultPaymentStatusService(
    private val payments: PaymentRepository,
    private val histories: PaymentStatusHistoryRepository,
    private val clock: Clock,
) : PaymentStatusService {

    @Transactional
    override fun changeStatus(paymentId: Long, from: PaymentStatus, to: PaymentStatus, reason: String, actor: Actor): Boolean {
        require(reason.isNotBlank() && reason.length <= 200) { "상태 변경 원인은 1~200자여야 합니다" }
        from.transitionTo(to)
        val now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS)
        if (payments.updateStatusIf(paymentId, from, to, now) == 0) return false
        histories.save(PaymentStatusHistory(paymentId, from, to, reason, actor.value, now))
        return true
    }

    /** 결제를 만들 때의 첫 이력(없음 → REQUESTED). 결제 생성 트랜잭션 안에서 부른다. */
    fun recordCreated(paymentId: Long, actor: Actor, now: Instant) {
        histories.save(PaymentStatusHistory(paymentId, null, PaymentStatus.REQUESTED, "결제 생성", actor.value, now))
    }
}
