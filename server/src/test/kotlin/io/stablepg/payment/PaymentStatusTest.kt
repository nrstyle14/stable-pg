package io.stablepg.payment

import io.stablepg.payment.PaymentStatus.APPROVED
import io.stablepg.payment.PaymentStatus.CANCELED
import io.stablepg.payment.PaymentStatus.DETECTED
import io.stablepg.payment.PaymentStatus.EXPIRED
import io.stablepg.payment.PaymentStatus.PARTIAL_REFUNDED
import io.stablepg.payment.PaymentStatus.REFUNDED
import io.stablepg.payment.PaymentStatus.REQUESTED
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class PaymentStatusTest {

    /** 요구사항 3.1 표의 전이를 그대로 옮겨 적은 것. */
    private val allowed = setOf(
        REQUESTED to DETECTED,
        REQUESTED to CANCELED,
        REQUESTED to EXPIRED,
        DETECTED to APPROVED,
        DETECTED to REQUESTED,
        APPROVED to PARTIAL_REFUNDED,
        APPROVED to REFUNDED,
        APPROVED to REQUESTED,
        PARTIAL_REFUNDED to REFUNDED,
    )

    @Test
    fun `TC-PAY-16 전이 표는 요구사항 3_1의 전이와 정확히 같다`() {
        val table = PaymentStatus.TRANSITIONS.flatMap { (from, tos) -> tos.map { from to it } }.toSet()

        assertThat(table).isEqualTo(allowed)
        assertThat(PaymentStatus.TRANSITIONS.keys).containsExactlyInAnyOrder(*PaymentStatus.entries.toTypedArray())
    }

    @Test
    fun `TC-PAY-16 전이 표에 없는 모든 상태 쌍은 예외를 던진다`() {
        val pairs = PaymentStatus.entries.flatMap { from -> PaymentStatus.entries.map { from to it } }
        val rejected = pairs.filterNot { it in allowed }
        assertThat(rejected).hasSize(49 - allowed.size)

        rejected.forEach { (from, to) ->
            assertThat(from.canTransitionTo(to)).describedAs("$from -> $to").isFalse()
            assertThatThrownBy { from.transitionTo(to) }
                .describedAs("$from -> $to")
                .isInstanceOf(InvalidPaymentTransitionException::class.java)
        }
    }

    @Test
    fun `TC-PAY-16 전이 표에 있는 상태 쌍은 다음 상태를 돌려준다`() {
        allowed.forEach { (from, to) -> assertThat(from.transitionTo(to)).isEqualTo(to) }
    }

    @Test
    fun `TC-PAY-17 수행 주체는 MERCHANT, SYSTEM, ADMIN 아이디 형식으로 저장한다`() {
        assertThat(Actor.Merchant.value).isEqualTo("MERCHANT")
        assertThat(Actor.System.value).isEqualTo("SYSTEM")
        assertThat(Actor.Admin(42).value).isEqualTo("ADMIN:42")
    }
}
