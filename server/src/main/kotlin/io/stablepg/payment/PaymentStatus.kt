package io.stablepg.payment

import io.stablepg.common.error.ErrorCode
import io.stablepg.common.error.StablePgException

/** 전이 표에 없는 결제 상태 전이. API에서는 409 INVALID_PAYMENT_STATUS로 응답한다. */
class InvalidPaymentTransitionException(val from: PaymentStatus, val to: PaymentStatus) :
    StablePgException(ErrorCode.INVALID_PAYMENT_STATUS, "결제 상태를 ${from}에서 ${to}로 바꿀 수 없습니다.")

/**
 * 결제 상태와 전이 표(요구사항 3.1). 상태 전이는 이 표로만 판단한다.
 * 표에 없는 전이는 [InvalidPaymentTransitionException]을 던진다.
 */
enum class PaymentStatus {
    REQUESTED,
    DETECTED,
    APPROVED,
    PARTIAL_REFUNDED,
    REFUNDED,
    CANCELED,
    EXPIRED,
    ;

    fun canTransitionTo(next: PaymentStatus): Boolean = next in TRANSITIONS.getValue(this)

    /** 표에 있는 전이면 다음 상태를 돌려주고, 없으면 예외를 던진다. */
    fun transitionTo(next: PaymentStatus): PaymentStatus {
        if (!canTransitionTo(next)) throw InvalidPaymentTransitionException(this, next)
        return next
    }

    companion object {
        /** 요구사항 3.1의 전이 표. 키는 현재 상태, 값은 갈 수 있는 다음 상태다. */
        val TRANSITIONS: Map<PaymentStatus, Set<PaymentStatus>> = mapOf(
            REQUESTED to setOf(DETECTED, CANCELED, EXPIRED),
            DETECTED to setOf(APPROVED, REQUESTED),
            APPROVED to setOf(PARTIAL_REFUNDED, REFUNDED, REQUESTED),
            PARTIAL_REFUNDED to setOf(REFUNDED),
            REFUNDED to emptySet(),
            CANCELED to emptySet(),
            EXPIRED to emptySet(),
        )
    }
}

/** 상태 변경의 수행 주체(payment_status_history.actor). MERCHANT, SYSTEM, ADMIN:{id} 형식으로 저장한다. */
sealed class Actor(val value: String) {
    data object Merchant : Actor("MERCHANT")
    data object System : Actor("SYSTEM")
    data class Admin(val adminId: Long) : Actor("ADMIN:$adminId")

    override fun toString(): String = value
}
