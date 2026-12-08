package io.stablepg.chain.scanner

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

/**
 * chain_transfer와 결제의 매칭 연결을 다루는 공개 서비스. payment-matcher가 쓴다.
 * chain_transfer.payment_id는 그 전송으로 입금이 감지·승인된 결제를 가리킨다.
 * 불일치로 처리한 입금은 연결하지 않고 불일치 행(chain_transfer_id)으로 추적한다.
 */
interface ChainTransferService {
    /** 전송에 연결된 결제 ID. 없으면 null. */
    fun paymentOf(transferId: Long): Long?

    /** 이 결제에 연결된, 무효화되지 않은 다른 전송이 있는지. */
    fun hasOtherMatchedTransfer(paymentId: Long, transferId: Long): Boolean

    /** 연결이 비어 있을 때만 결제를 연결한다. 연결했으면 true. */
    fun linkPayment(transferId: Long, paymentId: Long): Boolean

    /** 이 결제에 연결된 경우에만 연결을 끊는다. 끊었으면 true. */
    fun unlinkPayment(transferId: Long, paymentId: Long): Boolean
}

@Service
internal class JdbcChainTransferService(private val jdbc: JdbcTemplate) : ChainTransferService {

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
}
