package io.stablepg.ledger

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigInteger

class FeeCalculatorTest {

    @Test
    fun `TC-LED-07 금액 333에 100bps를 적용하면 수수료는 3이다`() {
        assertThat(FeeCalculator.fee(big(333), 100)).isEqualTo(big(3))
    }

    @Test
    fun `TC-LED-07 승인액 100, 수수료 1에서 33을 환불하면 환급 수수료는 0이다`() {
        assertThat(FeeCalculator.refundFee(big(100), big(1), big(33), big(0), big(0))).isEqualTo(big(0))
    }

    @Test
    fun `TC-LED-07 마지막 환불에서 잔여 수수료 전액을 환급한다`() {
        val approved = big(100)
        val fee = big(1)
        var refunded = BigInteger.ZERO
        var feeRefunded = BigInteger.ZERO
        val refundFees = listOf(33L, 33L, 34L).map { amount ->
            val f = FeeCalculator.refundFee(approved, fee, big(amount), refunded, feeRefunded)
            refunded += big(amount)
            feeRefunded += f
            f
        }

        assertThat(refundFees).containsExactly(big(0), big(0), big(1))
        assertThat(feeRefunded).isEqualTo(fee)
    }

    @Test
    fun `TC-LED-07 한 번에 전액 환불하면 수수료 전액을 환급한다`() {
        assertThat(FeeCalculator.refundFee(big(333), big(3), big(333), big(0), big(0))).isEqualTo(big(3))
    }

    @Test
    fun `TC-LED-07 나누어 떨어지지 않는 부분 환불은 소수점 이하를 버린다`() {
        // 25 × 999 ÷ 1000 = 24.975 → 24
        assertThat(FeeCalculator.refundFee(big(1000), big(25), big(999), big(0), big(0))).isEqualTo(big(24))
        // 9999 × 150 ÷ 10000 = 149.985 → 149
        assertThat(FeeCalculator.fee(big(9999), 150)).isEqualTo(big(149))
    }

    @Test
    fun `TC-LED-07 누적 환불액이 승인액을 넘으면 거부한다`() {
        assertThatThrownBy { FeeCalculator.refundFee(big(100), big(1), big(60), big(50), big(0)) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `TC-LED-07 토큰 최소 단위의 큰 금액도 정확히 계산한다`() {
        val amount = BigInteger("123456789012345678901234567890")
        assertThat(FeeCalculator.fee(amount, 100)).isEqualTo(BigInteger("1234567890123456789012345678"))
    }

    private fun big(value: Long) = BigInteger.valueOf(value)
}
