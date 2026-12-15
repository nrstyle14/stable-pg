package io.stablepg.payment

import io.stablepg.admin.AdminAccess
import io.stablepg.admin.AdminPage
import io.stablepg.admin.AdminPaging
import io.stablepg.admin.AdminRole
import io.stablepg.chain.scanner.ChainReconService
import io.stablepg.chain.scanner.ChainTransferService
import io.stablepg.ledger.LedgerQueryService
import io.stablepg.refund.RefundQueryService
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeParseException

data class AdminPaymentRow(
    val paymentKey: String,
    val merchantId: Long,
    val orderNo: String,
    val amount: String,
    val feeAmount: String,
    val refundReserved: String,
    val status: String,
    val depositAddress: String,
    val expiresAt: Instant,
    val approvedAt: Instant?,
    val createdAt: Instant,
)

data class AdminPaymentHistory(val fromStatus: String?, val toStatus: String, val reason: String?, val actor: String, val createdAt: Instant)

data class AdminJournalEntry(val account: String, val merchantId: Long?, val side: String, val amount: String)

data class AdminJournal(val txnType: String, val refType: String, val refId: Long, val attempt: Int, val createdAt: Instant, val entries: List<AdminJournalEntry>)

data class AdminRefund(
    val refundKey: String,
    val amount: String,
    val feeRefund: String,
    val toAddress: String,
    val reason: String?,
    val status: String,
    val requestedBy: String,
    val approvedBy: String?,
    val createdAt: Instant,
    val completedAt: Instant?,
)

data class AdminTransfer(
    val txHash: String,
    val fromAddress: String,
    val toAddress: String,
    val amount: String,
    val direction: String,
    val status: String,
    val blockNumber: Long,
    val createdAt: Instant,
)

data class AdminPaymentDetail(
    val payment: AdminPaymentRow,
    val history: List<AdminPaymentHistory>,
    val journals: List<AdminJournal>,
    val refunds: List<AdminRefund>,
    val transfers: List<AdminTransfer>,
)

internal data class PaymentSearch(
    val from: Instant?,
    val to: Instant?,
    val merchantId: Long?,
    val status: PaymentStatus?,
    val orderNo: String?,
    val paymentIds: List<Long>?,
)

/** 백오피스 결제 조회. 다른 패키지의 내역은 각 패키지의 공개 조회 서비스로 가져온다. */
@Component
internal class PaymentAdminQuery(
    private val jdbc: JdbcTemplate,
    private val ledger: LedgerQueryService,
    private val refunds: RefundQueryService,
    private val chain: ChainReconService,
) {

    /**
     * 최신순(created_at, id 내림차순) 키셋 페이지. 가맹점을 주면 ix_payment_search를 탄다.
     * limit+1건을 읽어 다음 페이지 유무를 판단한다.
     */
    @Transactional(readOnly = true)
    fun search(q: PaymentSearch, before: Pair<Instant, Long>?, limit: Int): List<Pair<Long, AdminPaymentRow>> {
        val where = mutableListOf<String>()
        val args = mutableListOf<Any>()
        q.merchantId?.let { where += "merchant_id = ?"; args += it }
        q.from?.let { where += "created_at >= ?"; args += utc(it) }
        q.to?.let { where += "created_at < ?"; args += utc(it) }
        q.status?.let { where += "status = ?"; args += it.name }
        q.orderNo?.let { where += "order_no = ?"; args += it }
        q.paymentIds?.let { ids ->
            if (ids.isEmpty()) return emptyList()
            where += "id IN (${ids.joinToString(",") { "?" }})"; args.addAll(ids)
        }
        before?.let { (createdAt, id) ->
            where += "(created_at < ? OR (created_at = ? AND id < ?))"; args += utc(createdAt); args += utc(createdAt); args += id
        }
        val sql = "$SELECT${if (where.isEmpty()) "" else " WHERE " + where.joinToString(" AND ")} ORDER BY created_at DESC, id DESC LIMIT ?"
        return jdbc.query(sql, { rs, _ -> rs.getLong("id") to map(rs) }, *(args + (limit + 1)).toTypedArray())
    }

    @Transactional(readOnly = true)
    fun detail(paymentKey: String): AdminPaymentDetail? {
        val (id, payment) = jdbc.query("$SELECT WHERE payment_key = ?", { rs, _ -> rs.getLong("id") to map(rs) }, paymentKey).firstOrNull()
            ?: return null
        val history = jdbc.query(
            "SELECT from_status, to_status, reason, actor, created_at FROM payment_status_history WHERE payment_id = ? ORDER BY id",
            { rs, _ -> AdminPaymentHistory(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), instant(rs, "created_at")!!) },
            id,
        )
        val refundRows = refunds.detailsByPayment(id)
        val journals = (ledger.journals("PAYMENT", listOf(id)) + ledger.journals("REFUND", refundRows.map { it.id }))
            .sortedBy { it.id }
            .map { j ->
                AdminJournal(j.txnType, j.refType, j.refId, j.attempt, j.createdAt, j.entries.map { AdminJournalEntry(it.account, it.merchantId, it.side, it.amount.toString()) })
            }
        val transfers = chain.transfersOfPayment(id).map {
            AdminTransfer(it.txHash, it.fromAddress, it.toAddress, it.amount.toString(), it.direction.name, it.status.name, it.blockNumber, it.createdAt)
        }
        return AdminPaymentDetail(
            payment,
            history,
            journals,
            refundRows.map {
                AdminRefund(it.refundKey, it.amount.toString(), it.feeRefund.toString(), it.toAddress, it.reason, it.status, it.requestedBy, it.approvedBy, it.createdAt, it.completedAt)
            },
            transfers,
        )
    }

    private fun map(rs: ResultSet) = AdminPaymentRow(
        paymentKey = rs.getString("payment_key"),
        merchantId = rs.getLong("merchant_id"),
        orderNo = rs.getString("order_no"),
        amount = rs.getBigDecimal("amount").toBigIntegerExact().toString(),
        feeAmount = rs.getBigDecimal("fee_amount").toBigIntegerExact().toString(),
        refundReserved = rs.getBigDecimal("refund_reserved").toBigIntegerExact().toString(),
        status = rs.getString("status"),
        depositAddress = rs.getString("deposit_address"),
        expiresAt = instant(rs, "expires_at")!!,
        approvedAt = instant(rs, "approved_at"),
        createdAt = instant(rs, "created_at")!!,
    )

    private fun instant(rs: ResultSet, column: String) = rs.getObject(column, LocalDateTime::class.java)?.toInstant(ZoneOffset.UTC)

    private fun utc(instant: Instant) = LocalDateTime.ofInstant(instant, ZoneOffset.UTC)

    companion object {
        private const val SELECT =
            "SELECT id, payment_key, merchant_id, order_no, amount, fee_amount, refund_reserved, status, deposit_address, expires_at, approved_at, created_at FROM payment"
    }
}

/** 백오피스 결제 검색과 상세(ADM-02, ADM-03). 조회만 하므로 감사 로그를 남기지 않는다. */
@RestController
@AdminAccess(AdminRole.OPERATOR)
internal class PaymentAdminController(
    private val query: PaymentAdminQuery,
    private val transfers: ChainTransferService,
) {

    /**
     * 결제 검색. from·to는 ISO-8601 UTC 순간이고 생성 시각 [from, to) 구간이다. txHash는 그 트랜잭션의 전송에 연결된 결제만 찾는다.
     * 결과는 최신순이고, 커서는 마지막 항목의 (생성 시각, 내부 순번)이라 페이지 사이에 중복·누락이 없다.
     */
    @GetMapping("/admin/v1/payments")
    fun search(
        @RequestParam(required = false) from: String?,
        @RequestParam(required = false) to: String?,
        @RequestParam(required = false) merchantId: Long?,
        @RequestParam(required = false) status: String?,
        @RequestParam(required = false) orderNo: String?,
        @RequestParam(required = false) txHash: String?,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) limit: Int?,
    ): AdminPage<AdminPaymentRow> {
        val size = AdminPaging.limit(limit)
        val paymentIds = txHash?.takeIf { it.isNotBlank() }?.let {
            if (!TX_HASH.matches(it)) throw AdminPaging.invalid("txHash: 0x로 시작하는 64자리 16진수여야 합니다.")
            transfers.paymentIdsByTxHash(it.lowercase())
        }
        val q = PaymentSearch(
            from = from?.let { instant("from", it) },
            to = to?.let { instant("to", it) },
            merchantId = merchantId,
            status = status?.let { runCatching { PaymentStatus.valueOf(it) }.getOrElse { throw AdminPaging.invalid("status 값이 올바르지 않습니다: $status") } },
            orderNo = orderNo?.takeIf { it.isNotBlank() },
            paymentIds = paymentIds,
        )
        val rows = query.search(q, cursor?.takeIf { it.isNotBlank() }?.let(::decodeCursor), size)
        val page = AdminPaging.page(rows, size) { (id, row) -> "${row.createdAt}~$id" }
        return AdminPage(page.items.map { it.second }, page.nextCursor)
    }

    @GetMapping("/admin/v1/payments/{paymentKey}")
    fun detail(@PathVariable paymentKey: String): AdminPaymentDetail =
        query.detail(paymentKey) ?: throw AdminPaging.notFound("결제를 찾을 수 없습니다.")

    private fun decodeCursor(cursor: String): Pair<Instant, Long> {
        val parts = cursor.split('~')
        val id = parts.getOrNull(1)?.toLongOrNull()
        if (parts.size != 2 || id == null) throw AdminPaging.invalid("cursor 형식이 올바르지 않습니다.")
        return instant("cursor", parts[0]) to id
    }

    private fun instant(name: String, value: String): Instant = try {
        Instant.parse(value)
    } catch (e: DateTimeParseException) {
        throw AdminPaging.invalid("$name: ISO-8601 UTC 시각이어야 합니다(예: 2026-01-01T00:00:00Z).")
    }

    companion object {
        private val TX_HASH = Regex("^0x[0-9a-fA-F]{64}$")
    }
}
