package io.stablepg.chain.scanner

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigInteger

class TransferClassificationTest {
    private val deposit = "0x" + "11".repeat(20)
    private val vault = "0x" + "aa".repeat(20)
    private val other = "0x" + "22".repeat(20)

    private fun log(from: String, to: String) = TransferLog("0x" + "0".repeat(64), 0, 1, "0x" + "1".repeat(64), from, to, BigInteger.ONE, false)

    @Test
    fun `수신이 입금 주소면 DEPOSIT, 입금 주소에서 수탁 지갑이면 SWEEP, 수탁 지갑에서 나가면 WITHDRAWAL`() {
        assertThat(classify(log(other, deposit), setOf(deposit), vault)).isEqualTo(TransferDirection.DEPOSIT)
        assertThat(classify(log(deposit, vault), setOf(deposit), vault)).isEqualTo(TransferDirection.SWEEP)
        assertThat(classify(log(vault, other), setOf(deposit), vault)).isEqualTo(TransferDirection.WITHDRAWAL)
    }

    @Test
    fun `어느 쪽에도 해당하지 않으면 분류하지 않는다`() {
        assertThat(classify(log(other, other), setOf(deposit), vault)).isNull()
        assertThat(classify(log(deposit, other), setOf(deposit), vault)).isNull()
        assertThat(classify(log(other, vault), setOf(deposit), vault)).isNull()
    }

    @Test
    fun `전송 상태 전이 표`() {
        assertThat(TransferStatus.DETECTED.transitionTo(TransferStatus.CONFIRMED)).isEqualTo(TransferStatus.CONFIRMED)
        assertThat(TransferStatus.CONFIRMED.canTransitionTo(TransferStatus.ORPHANED)).isTrue()
        assertThat(TransferStatus.ORPHANED.canTransitionTo(TransferStatus.DETECTED)).isTrue()
        assertThatThrownBy { TransferStatus.CONFIRMED.transitionTo(TransferStatus.DETECTED) }
            .isInstanceOf(InvalidTransferTransitionException::class.java)
        assertThatThrownBy { TransferStatus.ORPHANED.transitionTo(TransferStatus.CONFIRMED) }
            .isInstanceOf(InvalidTransferTransitionException::class.java)
    }
}
