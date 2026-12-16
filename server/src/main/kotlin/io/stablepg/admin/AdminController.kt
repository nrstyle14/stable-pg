package io.stablepg.admin

import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

data class LoginRequest(val loginId: String?, val password: String?)

data class LoginResponse(val accessToken: String, val tokenType: String, val expiresAt: Instant, val adminId: Long, val loginId: String, val role: String)

data class AdminApproval(
    val id: Long,
    val actionType: String,
    val targetType: String,
    val targetId: Long,
    val payload: Map<String, Any?>,
    val status: String,
    val requestedBy: Long,
    val decidedBy: Long?,
    val decidedAt: Instant?,
    val createdAt: Instant,
) {
    companion object {
        fun of(a: ApprovalView) = AdminApproval(
            a.id, a.action.name, a.targetType, a.targetId, a.payload, a.status.name, a.requestedBy, a.decidedBy, a.decidedAt, a.createdAt,
        )
    }
}

/** 로그인(ADM-01). 로그인은 변경 작업이 아니라 감사 로그를 남기지 않는다. */
@RestController
internal class AdminAuthController(private val accounts: AdminAccountService) {

    @AdminPublic
    @PostMapping("/admin/v1/auth/login")
    fun login(@RequestBody request: LoginRequest): LoginResponse {
        val loginId = request.loginId?.takeIf { it.isNotBlank() } ?: throw AdminPaging.invalid("loginId를 보내야 합니다.")
        val password = request.password?.takeIf { it.isNotEmpty() } ?: throw AdminPaging.invalid("password를 보내야 합니다.")
        val login = accounts.login(loginId, password)
        return LoginResponse(login.token, "Bearer", login.expiresAt, login.principal.id, login.principal.loginId, login.principal.role.name)
    }
}

/** 승인 대기 목록, 승인, 반려(ADM-04). 본인 요청 조회만 운영자도 부르고 나머지는 승인자만 부른다. 승인·반려의 감사 로그는 [ApprovalService]가 같은 트랜잭션에 남긴다. */
@RestController
@AdminAccess(AdminRole.APPROVER)
internal class ApprovalController(private val approvals: ApprovalService) {

    @GetMapping("/admin/v1/approvals")
    fun pending(@RequestParam(required = false) cursor: String?, @RequestParam(required = false) limit: Int?): AdminPage<AdminApproval> {
        val size = AdminPaging.limit(limit)
        val page = AdminPaging.page(approvals.pending(AdminPaging.idCursor(cursor) ?: 0, size + 1), size) { it.id.toString() }
        return AdminPage(page.items.map(AdminApproval::of), page.nextCursor)
    }

    /** 로그인한 본인이 올린 승인 요청과 결과. 최신순이고 커서는 마지막 항목의 ID다. */
    @AdminAccess(AdminRole.OPERATOR)
    @GetMapping("/admin/v1/approvals/mine")
    fun mine(
        principal: AdminPrincipal,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) limit: Int?,
    ): AdminPage<AdminApproval> {
        val size = AdminPaging.limit(limit)
        val page = AdminPaging.page(approvals.requestedBy(principal.id, AdminPaging.idCursor(cursor), size + 1), size) { it.id.toString() }
        return AdminPage(page.items.map(AdminApproval::of), page.nextCursor)
    }

    @PostMapping("/admin/v1/approvals/{id}/approve")
    fun approve(principal: AdminPrincipal, @PathVariable id: Long): AdminApproval = AdminApproval.of(approvals.approve(id, principal))

    @PostMapping("/admin/v1/approvals/{id}/reject")
    fun reject(principal: AdminPrincipal, @PathVariable id: Long): AdminApproval = AdminApproval.of(approvals.reject(id, principal))
}

/** 감사 로그 조회(ADM-11). 승인자만 부른다. 최신순이고 커서는 마지막 항목의 ID다. */
@RestController
@AdminAccess(AdminRole.APPROVER)
internal class AuditLogController(private val audit: AuditLogService) {

    @GetMapping("/admin/v1/audit-logs")
    fun search(
        @RequestParam(required = false) targetType: String?,
        @RequestParam(required = false) targetId: Long?,
        @RequestParam(required = false) actorId: Long?,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) limit: Int?,
    ): AdminPage<AuditLogView> {
        val size = AdminPaging.limit(limit)
        val type = targetType?.let { runCatching { AuditTarget.valueOf(it) }.getOrElse { throw AdminPaging.invalid("targetType 값이 올바르지 않습니다: $targetType") } }
        return AdminPaging.page(audit.search(type, targetId, actorId, AdminPaging.idCursor(cursor), size + 1), size) { it.id.toString() }
    }
}
