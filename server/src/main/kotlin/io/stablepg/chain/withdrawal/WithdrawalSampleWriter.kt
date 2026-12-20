package io.stablepg.chain.withdrawal

import io.stablepg.common.insertRows
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

data class SampleWithdrawal(val refundId: Long, val to: String, val amount: BigInteger, val txHash: String, val createdAt: Instant, val confirmedAt: Instant)

/** 합성 데이터(설계 9.7) 전용 출금 쓰기. 확정된 환불 출금만 만들므로 출금 워커가 보낼 것이 없다. */
interface WithdrawalSampleWriter {
    fun insertConfirmed(withdrawals: List<SampleWithdrawal>)
}

@Service
internal class JdbcWithdrawalSampleWriter(private val jdbc: JdbcTemplate) : WithdrawalSampleWriter {
    @Transactional(propagation = Propagation.MANDATORY)
    override fun insertConfirmed(withdrawals: List<SampleWithdrawal>) {
        jdbc.insertRows(
            "withdrawal",
            "source_type, source_id, to_address, amount, tx_hash, status, attempt, created_at, updated_at",
            withdrawals.map { w ->
                listOf(
                    WithdrawalSource.REFUND.name, w.refundId, w.to, w.amount.toBigDecimal(), w.txHash, WithdrawalStatus.CONFIRMED.name, 1,
                    LocalDateTime.ofInstant(w.createdAt, ZoneOffset.UTC), LocalDateTime.ofInstant(w.confirmedAt, ZoneOffset.UTC),
                )
            },
        )
    }
}
