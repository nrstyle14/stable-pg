package io.stablepg.chain.scanner

import io.stablepg.common.insertRows
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

data class SampleTransfer(
    val txHash: String,
    val blockNumber: Long,
    val from: String,
    val to: String,
    val amount: BigInteger,
    val direction: TransferDirection,
    val paymentId: Long?,
    val createdAt: Instant,
)

/**
 * 합성 데이터(설계 9.7) 전용 전송 쓰기. 확정된 전송만 만든다.
 * 블록 번호는 음수여야 한다. 실제 체인의 어떤 블록보다 작아야 스캐너의 컨펌 확정과 리오그 무효화 대상에 들어가지 않는다.
 */
interface TransferSampleWriter {
    fun insertConfirmed(transfers: List<SampleTransfer>)
}

@Service
internal class JdbcTransferSampleWriter(private val jdbc: JdbcTemplate) : TransferSampleWriter {
    @Transactional(propagation = Propagation.MANDATORY)
    override fun insertConfirmed(transfers: List<SampleTransfer>) {
        require(transfers.all { it.blockNumber < 0 }) { "합성 전송의 블록 번호는 음수여야 합니다" }
        jdbc.insertRows(
            "chain_transfer",
            "tx_hash, log_index, block_number, block_hash, block_timestamp, from_address, to_address, amount, direction, status, payment_id, created_at",
            transfers.map { t ->
                listOf(
                    // 블록 시각은 감지 시각과 같게 둔다.
                    t.txHash, 0, t.blockNumber, "0x" + "%064x".format(-t.blockNumber), LocalDateTime.ofInstant(t.createdAt, ZoneOffset.UTC),
                    t.from, t.to, t.amount.toBigDecimal(), t.direction.name,
                    TransferStatus.CONFIRMED.name, t.paymentId, LocalDateTime.ofInstant(t.createdAt, ZoneOffset.UTC),
                )
            },
        )
    }
}
