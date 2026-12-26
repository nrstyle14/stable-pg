package io.stablepg.chain.scanner

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/** 확정된 전송 중 출금 워커가 대조하는 값. 주소는 소문자다. */
data class ConfirmedTransfer(val transferId: Long, val toAddress: String, val amount: BigInteger)

/**
 * chain_transfer를 다루는 공개 서비스. payment-matcher가 결제 매칭 연결에, 출금 워커가 출금 확정 확인에 쓴다.
 * chain_transfer.payment_id는 그 전송으로 입금이 감지·승인된 결제를 가리킨다.
 * 불일치로 처리한 입금은 연결하지 않고 불일치 행(chain_transfer_id)으로 추적한다.
 */
interface ChainTransferService {
    /** 전송의 현재 상태. 없으면 null. */
    fun statusOf(transferId: Long): TransferStatus?

    /** 전송에 연결된 결제 ID. 없으면 null. */
    fun paymentOf(transferId: Long): Long?

    /** 이 결제에 연결된, 무효화되지 않은 다른 전송이 있는지. */
    fun hasOtherMatchedTransfer(paymentId: Long, transferId: Long): Boolean

    /** 연결이 비어 있을 때만 결제를 연결한다. 연결했으면 true. */
    fun linkPayment(transferId: Long, paymentId: Long): Boolean

    /** 이 결제에 연결된 경우에만 연결을 끊는다. 끊었으면 true. */
    fun unlinkPayment(transferId: Long, paymentId: Long): Boolean

    /** 이 트랜잭션의 CONFIRMED 상태 WITHDRAWAL 전송. 없으면 null. 한 트랜잭션에 여러 건이면 예외를 던진다. */
    fun confirmedWithdrawal(txHash: String): ConfirmedTransfer?

    /** 트랜잭션 해시의 전송에 연결된 결제 ID(백오피스 결제 검색, DB 설계 9.3). uk_transfer_log를 탄다. */
    fun paymentIdsByTxHash(txHash: String): List<Long>

    /** 전송이 들어간 블록의 블록 시각. 블록 시각 컬럼을 넣기 전에 저장한 전송이면 null이다. */
    fun blockTime(transferId: Long): Instant?

    /**
     * 이 입금 주소에, 블록 시각이 before보다 이른 무효화되지 않은 DEPOSIT 전송 중 결제에 연결되지 않았고 minAmount 이상인 것이 있는지.
     * 만료 Job이 입금 매칭이 아직 처리하지 않은 만료 전 입금을 앞질러 결제를 만료하지 않게 하는 확인이다(설계 9.3). ix_transfer_to를 탄다.
     */
    fun hasUnmatchedDepositBefore(toAddress: String, minAmount: BigInteger, before: Instant): Boolean
}

@Service
internal class JdbcChainTransferService(private val jdbc: JdbcTemplate) : ChainTransferService {

    override fun statusOf(transferId: Long): TransferStatus? = jdbc.query(
        "SELECT status FROM chain_transfer WHERE id = ?", { rs, _ -> TransferStatus.valueOf(rs.getString(1)) }, transferId,
    ).firstOrNull()

    override fun paymentIdsByTxHash(txHash: String): List<Long> = jdbc.queryForList(
        "SELECT DISTINCT payment_id FROM chain_transfer WHERE tx_hash = ? AND payment_id IS NOT NULL", Long::class.java, txHash.lowercase(),
    )

    override fun blockTime(transferId: Long): Instant? = jdbc.query(
        "SELECT block_timestamp FROM chain_transfer WHERE id = ?",
        { rs, _ -> rs.getTimestamp(1)?.toLocalDateTime()?.toInstant(ZoneOffset.UTC) },
        transferId,
    ).firstOrNull()

    override fun hasUnmatchedDepositBefore(toAddress: String, minAmount: BigInteger, before: Instant): Boolean = jdbc.queryForObject(
        "SELECT COUNT(*) FROM chain_transfer WHERE to_address = ? AND direction = 'DEPOSIT' AND status <> 'ORPHANED' " +
            "AND payment_id IS NULL AND amount >= ? AND block_timestamp < ?",
        Int::class.java,
        toAddress.lowercase(), minAmount.toBigDecimal(), LocalDateTime.ofInstant(before, ZoneOffset.UTC),
    )!! > 0

    override fun paymentOf(transferId: Long): Long? = jdbc.query(
        "SELECT payment_id FROM chain_transfer WHERE id = ?",
        { rs, _ -> rs.getLong(1).takeUnless { rs.wasNull() } },
        transferId,
    ).firstOrNull()

    override fun hasOtherMatchedTransfer(paymentId: Long, transferId: Long): Boolean = jdbc.queryForObject(
        "SELECT COUNT(*) FROM chain_transfer WHERE payment_id = ? AND id <> ? AND status <> 'ORPHANED'",
        Int::class.java,
        paymentId,
        transferId,
    )!! > 0

    @Transactional(propagation = Propagation.MANDATORY)
    override fun linkPayment(transferId: Long, paymentId: Long): Boolean =
        jdbc.update("UPDATE chain_transfer SET payment_id = ? WHERE id = ? AND payment_id IS NULL", paymentId, transferId) == 1

    @Transactional(propagation = Propagation.MANDATORY)
    override fun unlinkPayment(transferId: Long, paymentId: Long): Boolean =
        jdbc.update("UPDATE chain_transfer SET payment_id = NULL WHERE id = ? AND payment_id = ?", transferId, paymentId) == 1

    // uk_transfer_log(tx_hash, log_index)의 앞부분을 탄다.
    override fun confirmedWithdrawal(txHash: String): ConfirmedTransfer? {
        val rows = jdbc.query(
            "SELECT id, to_address, amount FROM chain_transfer WHERE tx_hash = ? AND direction = 'WITHDRAWAL' AND status = 'CONFIRMED'",
            { rs, _ -> ConfirmedTransfer(rs.getLong("id"), rs.getString("to_address").lowercase(), rs.getBigDecimal("amount").toBigIntegerExact()) },
            txHash.lowercase(),
        )
        check(rows.size <= 1) { "한 출금 트랜잭션에 WITHDRAWAL 전송이 여러 건입니다: $txHash" }
        return rows.firstOrNull()
    }
}
