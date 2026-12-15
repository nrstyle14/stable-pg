package io.stablepg.refund

/**
 * 환불 상태(PAY-09). 전이는 이 표로만 한다.
 *
 * - REQUESTED → SENDING: 접수와 함께 한도를 예약하고 출금을 만들었다.
 * - REQUESTED → PENDING_APPROVAL → SENDING·REJECTED: 승인 통제(PAY-10) 대상. 한도만 예약하고 승인을 기다린다.
 *   승인되면 분개·출금과 함께 SENDING, 반려되면 예약을 되돌리고 REJECTED가 된다.
 * - SENDING → COMPLETED·FAILED: 출금이 확정되거나 실패 영수증으로 끝났다.
 */
enum class RefundStatus {
    REQUESTED, PENDING_APPROVAL, SENDING, COMPLETED, FAILED, REJECTED;

    fun canTransitionTo(next: RefundStatus): Boolean = next in TRANSITIONS.getValue(this)

    fun transitionTo(next: RefundStatus): RefundStatus {
        check(canTransitionTo(next)) { "환불 상태를 $this 에서 $next (으)로 바꿀 수 없습니다" }
        return next
    }

    companion object {
        private val TRANSITIONS: Map<RefundStatus, Set<RefundStatus>> = mapOf(
            REQUESTED to setOf(PENDING_APPROVAL, SENDING),
            PENDING_APPROVAL to setOf(SENDING, REJECTED),
            SENDING to setOf(COMPLETED, FAILED),
            COMPLETED to emptySet(),
            FAILED to emptySet(),
            REJECTED to emptySet(),
        )

        /** 환불 한도를 차지하는 상태. 실패·반려된 환불은 예약을 되돌렸으므로 빠진다. */
        val HOLDING: Set<RefundStatus> = setOf(REQUESTED, PENDING_APPROVAL, SENDING, COMPLETED)
    }
}
