package io.stablepg.settlement

import io.stablepg.admin.AdminAccess
import io.stablepg.admin.AdminPage
import io.stablepg.admin.AdminPaging
import io.stablepg.admin.AdminPrincipal
import io.stablepg.admin.AdminRole
import io.stablepg.admin.ApprovalAction
import io.stablepg.admin.ApprovalService
import io.stablepg.admin.AuditLogService
import io.stablepg.admin.AuditTarget
import io.stablepg.common.error.ErrorCode
import io.stablepg.common.error.StablePgException
import io.stablepg.merchant.MerchantService
import io.stablepg.payment.PaymentKeyDirectory
import io.stablepg.refund.RefundSettlementService
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDate
import java.time.format.DateTimeParseException

data class AdminSettlement(
    val id: Long,
    val merchantId: Long,
    val settleDate: LocalDate,
    val approvedAmount: String,
    val refundedAmount: String,
    val feeAmount: String,
    val carryInAmount: String,
    val payoutAmount: String,
    val status: String,
) {
    companion object {
        fun of(s: SettlementView) = AdminSettlement(
            s.id, s.merchantId, s.settleDate, s.approvedAmount.toString(), s.refundedAmount.toString(), s.feeAmount.toString(),
            s.carryInAmount.toString(), s.payoutAmount.toString(), s.status.name,
        )
    }
}

/** 정산 명세 한 건. paymentKey는 결제 명세면 그 결제, 환불 명세면 원 결제다. */
data class AdminSettlementItem(
    val id: Long, val itemType: String, val itemId: Long, val paymentKey: String?, val amount: String, val feeAmount: String,
)

data class AdminSettlementDetail(val settlement: AdminSettlement, val items: AdminPage<AdminSettlementItem>)

/** 승인이 필요한 요청을 접수했을 때의 응답. */
data class ApprovalRequested(val approvalId: Long, val status: String = "PENDING")

/**
 * 백오피스 정산 변경(ADM-06, STL-08). 변경과 감사 로그를 한 트랜잭션에 넣는다.
 * 보류는 가맹점 단위 플래그다. 이미 확정·지급 중인 정산은 그대로 두고, 이후 확정되는 정산부터 HELD가 된다.
 */
@Service
internal class SettlementAdminService(
    private val settlements: SettlementService,
    private val merchants: MerchantService,
    private val approvals: ApprovalService,
    private val audit: AuditLogService,
) {

    @Transactional
    fun hold(settlementId: Long, admin: AdminPrincipal): AdminSettlement {
        val s = settlements.find(settlementId) ?: throw AdminPaging.notFound("정산을 찾을 수 없습니다.")
        val before = merchants.findById(s.merchantId)!!.settlementHold
        merchants.setSettlementHold(s.merchantId, true)
        audit.record(
            admin, "SETTLEMENT_HOLD", AuditTarget.SETTLEMENT, settlementId,
            mapOf("merchantId" to s.merchantId, "settlementHold" to before, "status" to s.status.name),
            mapOf("merchantId" to s.merchantId, "settlementHold" to true, "status" to s.status.name),
        )
        return AdminSettlement.of(s)
    }

    /** 보류 해제 요청. HELD 정산만 받는다. 승인되면 [SettlementService.release]가 적용한다. */
    @Transactional
    fun requestRelease(settlementId: Long, admin: AdminPrincipal): ApprovalRequested {
        val s = settlements.find(settlementId) ?: throw AdminPaging.notFound("정산을 찾을 수 없습니다.")
        if (s.status != SettlementStatus.HELD) throw StablePgException(ErrorCode.INVALID_STATUS, "보류 중인 정산만 해제를 요청할 수 있습니다: ${s.status}")
        val approvalId = approvals.request(
            ApprovalAction.SETTLEMENT_RELEASE, settlementId,
            mapOf("merchantId" to s.merchantId, "settleDate" to s.settleDate.toString(), "payoutAmount" to s.payoutAmount.toString()),
            admin.id,
        )
        audit.record(
            admin, "SETTLEMENT_RELEASE_REQUEST", AuditTarget.SETTLEMENT, settlementId,
            mapOf("status" to s.status.name), mapOf("status" to s.status.name, "approvalId" to approvalId),
        )
        return ApprovalRequested(approvalId)
    }

    @Transactional
    fun retryPayout(settlementId: Long, admin: AdminPrincipal): AdminSettlement {
        val s = settlements.find(settlementId) ?: throw AdminPaging.notFound("정산을 찾을 수 없습니다.")
        val retried = settlements.retryPayout(settlementId)
        audit.record(
            admin, "SETTLEMENT_RETRY_PAYOUT", AuditTarget.SETTLEMENT, settlementId,
            mapOf("status" to s.status.name), mapOf("status" to retried.status.name),
        )
        return AdminSettlement.of(retried)
    }
}

@RestController
@AdminAccess(AdminRole.OPERATOR)
internal class SettlementAdminController(
    private val settlements: SettlementService,
    private val admin: SettlementAdminService,
    private val refunds: RefundSettlementService,
    private val paymentKeys: PaymentKeyDirectory,
) {

    @GetMapping("/admin/v1/settlements")
    fun list(
        @RequestParam(required = false) settleDate: String?,
        @RequestParam(required = false) merchantId: Long?,
        @RequestParam(required = false) status: String?,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) limit: Int?,
    ): AdminPage<AdminSettlement> {
        val size = AdminPaging.limit(limit)
        val date = settleDate?.let {
            try { LocalDate.parse(it) } catch (e: DateTimeParseException) { throw AdminPaging.invalid("settleDate: yyyy-MM-dd 형식이어야 합니다.") }
        }
        val st = status?.let { runCatching { SettlementStatus.valueOf(it) }.getOrElse { throw AdminPaging.invalid("status 값이 올바르지 않습니다: $status") } }
        val rows = settlements.search(date, merchantId, st, AdminPaging.idCursor(cursor) ?: 0, size + 1)
        val page = AdminPaging.page(rows, size) { it.id.toString() }
        return AdminPage(page.items.map(AdminSettlement::of), page.nextCursor)
    }

    /** 정산 상세와 명세. 명세는 itemCursor·limit으로 넘긴다. */
    @GetMapping("/admin/v1/settlements/{id}")
    fun detail(
        @PathVariable id: Long,
        @RequestParam(required = false) itemCursor: String?,
        @RequestParam(required = false) limit: Int?,
    ): AdminSettlementDetail {
        val s = settlements.find(id) ?: throw AdminPaging.notFound("정산을 찾을 수 없습니다.")
        val size = AdminPaging.limit(limit)
        val items = AdminPaging.page(settlements.items(id, AdminPaging.idCursor(itemCursor) ?: 0, size + 1), size) { it.id.toString() }
        return AdminSettlementDetail(AdminSettlement.of(s), AdminPage(withPaymentKeys(items.items), items.nextCursor))
    }

    private fun withPaymentKeys(items: List<SettlementItemView>): List<AdminSettlementItem> {
        val paymentOfRefund = refunds.findPaymentIds(items.filter { it.itemType == SettlementItemType.REFUND }.map { it.itemId })
        val paymentIds = items.associate { it.id to if (it.itemType == SettlementItemType.REFUND) paymentOfRefund[it.itemId] else it.itemId }
        val keys = paymentKeys.findKeys(paymentIds.values.filterNotNull())
        return items.map {
            AdminSettlementItem(it.id, it.itemType.name, it.itemId, paymentIds[it.id]?.let(keys::get), it.amount.toString(), it.feeAmount.toString())
        }
    }

    @PostMapping("/admin/v1/settlements/{id}/hold")
    fun hold(principal: AdminPrincipal, @PathVariable id: Long): AdminSettlement = admin.hold(id, principal)

    @PostMapping("/admin/v1/settlements/{id}/release")
    fun release(principal: AdminPrincipal, @PathVariable id: Long): ApprovalRequested = admin.requestRelease(id, principal)

    @PostMapping("/admin/v1/settlements/{id}/retry-payout")
    fun retryPayout(principal: AdminPrincipal, @PathVariable id: Long): AdminSettlement = admin.retryPayout(id, principal)
}
