package io.stablepg.admin

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import io.stablepg.common.error.ErrorCode
import io.stablepg.common.error.StablePgException
import org.springframework.beans.factory.ObjectProvider
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.sql.ResultSet
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/** approval_request.action_type과 그 대상 유형. */
enum class ApprovalAction(val targetType: String) {
    REFUND("REFUND"),
    SETTLEMENT_RELEASE("SETTLEMENT"),
    SETTLEMENT_ADDRESS_CHANGE("MERCHANT"),
}

enum class ApprovalStatus { PENDING, APPROVED, REJECTED }

data class ApprovalView(
    val id: Long,
    val action: ApprovalAction,
    val targetType: String,
    val targetId: Long,
    val payload: Map<String, Any?>,
    val status: ApprovalStatus,
    val requestedBy: Long,
    val decidedBy: Long?,
    val decidedAt: Instant?,
    val createdAt: Instant,
)

/**
 * 승인이 나거나 반려됐을 때 원천에 적용하는 처리. 승인 요청을 만드는 패키지(환불, 정산, 가맹점)가 구현한다.
 * 승인·반려 트랜잭션 안에서 불린다. 예외를 던지면 승인·반려도 되돌려진다.
 */
interface ApprovalActionHandler {
    val action: ApprovalAction

    fun onApproved(request: ApprovalView, approver: AdminPrincipal)

    fun onRejected(request: ApprovalView, approver: AdminPrincipal)
}

/**
 * 승인 요청(ADM-04, PAY-10, STL-08, ADM-09).
 *
 * - 요청은 원천의 변경과 같은 트랜잭션에서 만든다. requested_by는 요청한 운영자 ID이고, 가맹점 API로 들어온 환불은 [MERCHANT_REQUESTER](0)이다.
 * - 승인·반려는 대기(PENDING) 행만 조건부 갱신으로 바꾼다(설계 10장). 동시에 두 번 승인해도 한 번만 반영된다(TC-ADM-05).
 * - 요청자와 승인자가 같으면 403 APPROVAL_SELF_NOT_ALLOWED다(TC-ADM-04).
 * - 상태를 바꾼 뒤 같은 트랜잭션에서 [ApprovalActionHandler]로 원천에 적용하고 감사 로그를 남긴다.
 */
@Service
class ApprovalService internal constructor(
    private val jdbc: JdbcTemplate,
    private val mapper: ObjectMapper,
    private val audit: AuditLogService,
    private val clock: Clock,
    // 처리기(환불 등)가 이 서비스를 다시 쓰므로 생성자 순환을 피하려고 처음 쓸 때 찾는다.
    private val handlerProvider: ObjectProvider<ApprovalActionHandler>,
) {
    private val handlers: Map<ApprovalAction, ApprovalActionHandler> by lazy { handlerProvider.orderedStream().toList().associateBy { it.action } }

    /**
     * 승인 요청을 만든다. 호출자의 트랜잭션 안에서 부른다. 같은 대상에 대기 중인 요청이 있으면
     * uk_approval_pending에 걸려 409 INVALID_STATUS다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun request(action: ApprovalAction, targetId: Long, payload: Map<String, Any?>, requestedBy: Long): Long {
        try {
            jdbc.update(
                "INSERT INTO approval_request (action_type, target_type, target_id, payload, status, requested_by, created_at) VALUES (?, ?, ?, ?, 'PENDING', ?, ?)",
                action.name, action.targetType, targetId, mapper.writeValueAsString(payload), requestedBy, now(),
            )
        } catch (e: DuplicateKeyException) {
            throw StablePgException(ErrorCode.INVALID_STATUS, "같은 대상에 대기 중인 승인 요청이 있습니다.")
        }
        return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long::class.java)!!
    }

    @Transactional(readOnly = true)
    fun find(id: Long): ApprovalView? = jdbc.query("$SELECT WHERE id = ?", ::map, id).firstOrNull()

    /** 승인 대기 목록을 오래된 순(ID 순)으로. afterId보다 큰 ID부터. ix_approval_queue(status, created_at)로 대기 행만 고른다. */
    @Transactional(readOnly = true)
    fun pending(afterId: Long, limit: Int): List<ApprovalView> =
        jdbc.query("$SELECT WHERE status = 'PENDING' AND id > ? ORDER BY id LIMIT ?", ::map, afterId, limit)

    /** 이 운영자가 올린 요청을 결과와 함께 최신순으로. beforeId보다 작은 ID부터, null이면 처음부터. 기본키를 거꾸로 읽으며 거른다. */
    @Transactional(readOnly = true)
    fun requestedBy(adminId: Long, beforeId: Long?, limit: Int): List<ApprovalView> =
        jdbc.query("$SELECT WHERE requested_by = ? AND id < ? ORDER BY id DESC LIMIT ?", ::map, adminId, beforeId ?: Long.MAX_VALUE, limit)

    @Transactional
    fun approve(id: Long, approver: AdminPrincipal): ApprovalView = decide(id, approver, ApprovalStatus.APPROVED)

    @Transactional
    fun reject(id: Long, approver: AdminPrincipal): ApprovalView = decide(id, approver, ApprovalStatus.REJECTED)

    private fun decide(id: Long, approver: AdminPrincipal, to: ApprovalStatus): ApprovalView {
        val request = find(id) ?: throw StablePgException(ErrorCode.RESOURCE_NOT_FOUND, "승인 요청을 찾을 수 없습니다.")
        if (request.requestedBy == approver.id) {
            throw StablePgException(ErrorCode.APPROVAL_SELF_NOT_ALLOWED, ErrorCode.APPROVAL_SELF_NOT_ALLOWED.defaultMessage)
        }
        val changed = jdbc.update(
            "UPDATE approval_request SET status = ?, decided_by = ?, decided_at = ? WHERE id = ? AND status = 'PENDING' AND requested_by <> ?",
            to.name, approver.id, now(), id, approver.id,
        )
        if (changed != 1) throw StablePgException(ErrorCode.APPROVAL_NOT_PENDING, ErrorCode.APPROVAL_NOT_PENDING.defaultMessage)
        val decided = find(id)!!
        val handler = handlers[request.action] ?: throw IllegalStateException("승인 처리기가 없습니다: ${request.action}")
        if (to == ApprovalStatus.APPROVED) handler.onApproved(decided, approver) else handler.onRejected(decided, approver)
        audit.record(
            approver,
            if (to == ApprovalStatus.APPROVED) "APPROVAL_APPROVE" else "APPROVAL_REJECT",
            AuditTarget.APPROVAL,
            id,
            mapOf("status" to ApprovalStatus.PENDING.name),
            mapOf(
                "status" to to.name,
                "actionType" to request.action.name,
                "targetType" to request.targetType,
                "targetId" to request.targetId,
                "payload" to request.payload,
            ),
        )
        return decided
    }

    private fun map(rs: ResultSet, @Suppress("UNUSED_PARAMETER") row: Int) = ApprovalView(
        id = rs.getLong("id"),
        action = ApprovalAction.valueOf(rs.getString("action_type")),
        targetType = rs.getString("target_type"),
        targetId = rs.getLong("target_id"),
        payload = mapper.readValue(rs.getString("payload")),
        status = ApprovalStatus.valueOf(rs.getString("status")),
        requestedBy = rs.getLong("requested_by"),
        decidedBy = rs.getLong("decided_by").takeUnless { rs.wasNull() },
        decidedAt = rs.getObject("decided_at", LocalDateTime::class.java)?.toInstant(ZoneOffset.UTC),
        createdAt = rs.getObject("created_at", LocalDateTime::class.java).toInstant(ZoneOffset.UTC),
    )

    private fun now() = LocalDateTime.ofInstant(Instant.now(clock).truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC)

    companion object {
        /** 가맹점 API로 들어온 환불의 requested_by. 운영자 ID가 아니다. */
        const val MERCHANT_REQUESTER = 0L

        private const val SELECT =
            "SELECT id, action_type, target_type, target_id, payload, status, requested_by, decided_by, decided_at, created_at FROM approval_request"
    }
}
