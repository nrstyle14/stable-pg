package io.stablepg.refund

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.support.GeneratedKeyHolder
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.BigInteger
import java.sql.ResultSet
import java.sql.Statement
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/** refund 한 행. 주소는 소문자다. */
internal data class RefundRow(
    val id: Long,
    val refundKey: String,
    val paymentId: Long,
    val merchantId: Long,
    val amount: BigInteger,
    val feeRefund: BigInteger,
    val toAddress: String,
    val reason: String?,
    val status: RefundStatus,
    val idempotencyKey: String,
    val createdAt: Instant,
    val completedAt: Instant?,
)

internal data class NewRefund(
    val refundKey: String,
    val paymentId: Long,
    val merchantId: Long,
    val amount: BigInteger,
    val feeRefund: BigInteger,
    val toAddress: String,
    val reason: String?,
    val status: RefundStatus,
    val idempotencyKey: String,
    val requestedBy: String,
)

@Component
internal class RefundStore(private val jdbc: JdbcTemplate) {

    /** uk_refund_idem 위반이면 DataIntegrityViolationException(DuplicateKeyException)이 난다. */
    fun insert(r: NewRefund, now: Instant): Long {
        val keys = GeneratedKeyHolder()
        jdbc.update({ c ->
            c.prepareStatement(
                """
                INSERT INTO refund (refund_key, payment_id, merchant_id, amount, fee_refund, to_address, reason, status,
                                    idempotency_key, requested_by, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
                Statement.RETURN_GENERATED_KEYS,
            ).apply {
                setString(1, r.refundKey)
                setLong(2, r.paymentId)
                setLong(3, r.merchantId)
                setBigDecimal(4, r.amount.toBigDecimal())
                setBigDecimal(5, r.feeRefund.toBigDecimal())
                setString(6, r.toAddress)
                setString(7, r.reason)
                setString(8, r.status.name)
                setString(9, r.idempotencyKey)
                setString(10, r.requestedBy)
                setObject(11, utc(now))
                setObject(12, utc(now))
            }
        }, keys)
        return keys.key!!.toLong()
    }

    fun find(id: Long): RefundRow? = jdbc.query("$SELECT WHERE id = ?", ::map, id).firstOrNull()

    fun lock(id: Long): RefundRow? = jdbc.query("$SELECT WHERE id = ? FOR UPDATE", ::map, id).firstOrNull()

    /** uk_refund_key를 탄다. 다른 가맹점의 환불은 없는 것으로 본다. */
    fun findByKey(merchantId: Long, refundKey: String): RefundRow? =
        jdbc.query("$SELECT WHERE refund_key = ? AND merchant_id = ?", ::map, refundKey, merchantId).firstOrNull()

    /** uk_refund_idem을 탄다. */
    fun findByIdempotencyKey(merchantId: Long, idempotencyKey: String): RefundRow? =
        jdbc.query("$SELECT WHERE merchant_id = ? AND idempotency_key = ?", ::map, merchantId, idempotencyKey).firstOrNull()

    /**
     * 한도를 차지한 환불의 환급 수수료 합계. 결제 행을 잠근 뒤 잠금 읽기로 최신 값을 본다.
     * 반복 읽기 스냅샷은 그 사이 커밋된 같은 결제의 환불을 못 볼 수 있다. ix_refund_payment를 탄다.
     */
    fun holdingFeeRefund(paymentId: Long): BigInteger = sum("fee_refund", paymentId, RefundStatus.HOLDING)

    /** 완료된 환불의 합계. 잠금 읽기다. */
    fun completedAmount(paymentId: Long): BigInteger = sum("amount", paymentId, setOf(RefundStatus.COMPLETED))

    /** 조건부 상태 변경. 영향 행이 0이면 다른 처리가 먼저 바꾼 것이다. */
    fun changeStatus(id: Long, from: RefundStatus, to: RefundStatus, now: Instant): Boolean {
        from.transitionTo(to)
        val completedAt = if (to == RefundStatus.COMPLETED) utc(now) else null
        return jdbc.update(
            "UPDATE refund SET status = ?, completed_at = COALESCE(?, completed_at), updated_at = ? WHERE id = ? AND status = ?",
            to.name, completedAt, utc(now), id, from.name,
        ) == 1
    }

    /** 승인 대기 환불을 승인자 표기와 함께 SENDING으로 바꾼다. */
    fun approve(id: Long, approvedBy: String, now: Instant): Boolean {
        RefundStatus.PENDING_APPROVAL.transitionTo(RefundStatus.SENDING)
        return jdbc.update(
            "UPDATE refund SET status = ?, approved_by = ?, updated_at = ? WHERE id = ? AND status = ?",
            RefundStatus.SENDING.name, approvedBy, utc(now), id, RefundStatus.PENDING_APPROVAL.name,
        ) == 1
    }

    /**
     * 가맹점이 since 이후 접수한 환불 건수(PAY-10의 반복 건수 기준). 상태와 관계없이 센다.
     * uk_refund_idem(merchant_id, ...)의 가맹점 구간을 읽고 접수 시각으로 거른다.
     */
    fun countSince(merchantId: Long, since: Instant): Int =
        jdbc.queryForObject("SELECT COUNT(*) FROM refund WHERE merchant_id = ? AND created_at >= ?", Int::class.java, merchantId, utc(since))!!

    private fun sum(column: String, paymentId: Long, statuses: Set<RefundStatus>): BigInteger {
        val placeholders = statuses.joinToString(",") { "?" }
        val amounts = jdbc.query(
            "SELECT $column FROM refund WHERE payment_id = ? AND status IN ($placeholders) FOR SHARE",
            { rs, _ -> rs.getBigDecimal(1) },
            paymentId, *statuses.map { it.name }.toTypedArray(),
        )
        return amounts.fold(BigDecimal.ZERO, BigDecimal::add).toBigIntegerExact()
    }

    private fun map(rs: ResultSet, @Suppress("UNUSED_PARAMETER") row: Int) = RefundRow(
        id = rs.getLong("id"),
        refundKey = rs.getString("refund_key"),
        paymentId = rs.getLong("payment_id"),
        merchantId = rs.getLong("merchant_id"),
        amount = rs.getBigDecimal("amount").toBigIntegerExact(),
        feeRefund = rs.getBigDecimal("fee_refund").toBigIntegerExact(),
        toAddress = rs.getString("to_address"),
        reason = rs.getString("reason"),
        status = RefundStatus.valueOf(rs.getString("status")),
        idempotencyKey = rs.getString("idempotency_key"),
        createdAt = rs.getObject("created_at", LocalDateTime::class.java).toInstant(ZoneOffset.UTC),
        completedAt = rs.getObject("completed_at", LocalDateTime::class.java)?.toInstant(ZoneOffset.UTC),
    )

    private fun utc(instant: Instant): LocalDateTime = LocalDateTime.ofInstant(instant, ZoneOffset.UTC)

    companion object {
        private const val SELECT =
            "SELECT id, refund_key, payment_id, merchant_id, amount, fee_refund, to_address, reason, status, idempotency_key, created_at, completed_at FROM refund"
    }
}
