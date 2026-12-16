package io.stablepg.reconciliation

import io.stablepg.admin.AdminAccess
import io.stablepg.admin.AdminPage
import io.stablepg.admin.AdminPaging
import io.stablepg.admin.AdminPrincipal
import io.stablepg.admin.AdminRole
import io.stablepg.admin.AuditLogService
import io.stablepg.admin.AuditTarget
import io.stablepg.common.error.ErrorCode
import io.stablepg.common.error.StablePgException
import io.stablepg.payment.PaymentKeyDirectory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

data class AdminMismatch(
    val id: Long,
    val type: String,
    val merchantId: Long?,
    val paymentId: Long?,
    val paymentKey: String?,
    val chainTransferId: Long?,
    val diffAmount: String,
    val status: String,
    val assignee: String?,
    val resolutionType: String?,
    val resolutionNote: String?,
    val resolvedAt: Instant?,
    val createdAt: Instant,
) {
    companion object {
        fun of(m: MismatchView, paymentKeys: Map<Long, String>) = AdminMismatch(
            m.id, m.type.name, m.merchantId, m.paymentId, m.paymentId?.let(paymentKeys::get), m.chainTransferId, m.diffAmount.toString(), m.status.name,
            m.assignee, m.resolutionType?.name, m.resolutionNote, m.resolvedAt, m.createdAt,
        )
    }
}

/** 담당자 지정 본문. assignee를 비우면 요청한 운영자(ADMIN:{id})를 담당자로 둔다. */
data class AssignMismatchRequest(val assignee: String?)

data class ResolveMismatchRequest(val resolutionType: String?, val note: String?, val refundAddress: String?)

/** 불일치 담당자 지정과 해결(ADM-05). 상태 변경·분개와 감사 로그를 한 트랜잭션에 넣는다. */
@Service
internal class MismatchAdminService(
    private val mismatches: MismatchService,
    private val resolution: MismatchResolutionService,
    private val audit: AuditLogService,
    private val paymentKeys: PaymentKeyDirectory,
) {

    fun views(rows: List<MismatchView>): List<AdminMismatch> {
        val keys = paymentKeys.findKeys(rows.mapNotNull { it.paymentId })
        return rows.map { AdminMismatch.of(it, keys) }
    }

    @Transactional
    fun assign(id: Long, request: AssignMismatchRequest, admin: AdminPrincipal): AdminMismatch {
        val assignee = request.assignee?.trim()?.takeIf { it.isNotEmpty() } ?: admin.actor
        if (assignee.length > 50) throw AdminPaging.invalid("assignee: 50자 이하여야 합니다.")
        val before = load(id)
        val after = translate { resolution.assign(id, assignee) }
        audit.record(
            admin, "MISMATCH_ASSIGN", AuditTarget.MISMATCH, id,
            mapOf("status" to before.status.name, "assignee" to before.assignee),
            mapOf("status" to after.status.name, "assignee" to after.assignee),
        )
        return views(listOf(after)).single()
    }

    @Transactional
    fun resolve(id: Long, request: ResolveMismatchRequest, admin: AdminPrincipal): AdminMismatch {
        val type = request.resolutionType?.let { runCatching { ResolutionType.valueOf(it) }.getOrNull() }
            ?: throw AdminPaging.invalid("resolutionType: ${ResolutionType.entries.joinToString()} 중 하나여야 합니다.")
        val note = request.note?.trim()?.takeIf { it.isNotEmpty() } ?: throw AdminPaging.invalid("note: 사유를 적어야 합니다.")
        if (note.length > 500) throw AdminPaging.invalid("note: 500자 이하여야 합니다.")
        if (type == ResolutionType.REFUND && (request.refundAddress == null || !ADDRESS.matches(request.refundAddress))) {
            throw AdminPaging.invalid("refundAddress: REFUND는 0x로 시작하는 40자리 16진수 주소가 필요합니다.")
        }
        val before = load(id)
        val after = translate { resolution.resolve(id, ResolveMismatchCommand(type, note, request.refundAddress)) }
        audit.record(
            admin, "MISMATCH_RESOLVE", AuditTarget.MISMATCH, id,
            mapOf("status" to before.status.name),
            mapOf(
                "status" to after.status.name,
                "resolutionType" to type.name,
                "resolutionNote" to note,
                "refundAddress" to request.refundAddress?.lowercase(),
            ),
        )
        return views(listOf(after)).single()
    }

    private fun load(id: Long) = mismatches.find(id) ?: throw AdminPaging.notFound("불일치를 찾을 수 없습니다.")

    /** 유형에 맞지 않는 조치나 지금 상태에서 할 수 없는 조치는 409로 돌려준다. */
    private fun <T> translate(block: () -> T): T = try {
        block()
    } catch (e: MismatchResolutionException) {
        throw StablePgException(ErrorCode.INVALID_STATUS, e.message ?: ErrorCode.INVALID_STATUS.defaultMessage)
    }

    companion object {
        private val ADDRESS = Regex("^0x[0-9a-fA-F]{40}$")
    }
}

@RestController
@AdminAccess(AdminRole.OPERATOR)
internal class MismatchAdminController(
    private val mismatches: MismatchService,
    private val admin: MismatchAdminService,
) {

    /** 불일치 목록. status를 주지 않으면 해결되지 않은 건(OPEN, INVESTIGATING)만 보인다. type·status는 쉼표로 여러 개를 줄 수 있다. */
    @GetMapping("/admin/v1/mismatches")
    fun list(
        @RequestParam(required = false) type: List<String>?,
        @RequestParam(required = false) status: List<String>?,
        @RequestParam(required = false) merchantId: Long?,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) limit: Int?,
    ): AdminPage<AdminMismatch> {
        val size = AdminPaging.limit(limit)
        val types = type.orEmpty().map { runCatching { MismatchType.valueOf(it) }.getOrElse { _ -> throw AdminPaging.invalid("type 값이 올바르지 않습니다: $it") } }
        val statuses = status?.map { runCatching { MismatchStatus.valueOf(it) }.getOrElse { _ -> throw AdminPaging.invalid("status 값이 올바르지 않습니다: $it") } }
            ?: listOf(MismatchStatus.OPEN, MismatchStatus.INVESTIGATING)
        val rows = mismatches.search(types, statuses, merchantId, AdminPaging.idCursor(cursor) ?: 0, size + 1)
        val page = AdminPaging.page(rows, size) { it.id.toString() }
        return AdminPage(admin.views(page.items), page.nextCursor)
    }

    @PostMapping("/admin/v1/mismatches/{id}/assign")
    fun assign(principal: AdminPrincipal, @PathVariable id: Long, @RequestBody(required = false) request: AssignMismatchRequest?): AdminMismatch =
        admin.assign(id, request ?: AssignMismatchRequest(null), principal)

    @PostMapping("/admin/v1/mismatches/{id}/resolve")
    fun resolve(principal: AdminPrincipal, @PathVariable id: Long, @RequestBody request: ResolveMismatchRequest): AdminMismatch =
        admin.resolve(id, request, principal)
}
