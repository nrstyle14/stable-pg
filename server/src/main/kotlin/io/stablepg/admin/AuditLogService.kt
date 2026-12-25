package io.stablepg.admin

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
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

/** audit_log.target_type. */
enum class AuditTarget { PAYMENT, REFUND, APPROVAL, MISMATCH, SETTLEMENT, MERCHANT, BATCH, WITHDRAWAL, EVENT }

data class AuditLogView(
    val id: Long,
    val actorId: Long,
    val action: String,
    val targetType: String,
    val targetId: Long,
    val beforeJson: String?,
    val afterJson: String?,
    val createdAt: Instant,
)

/**
 * 감사 로그(ADM-11). 백오피스의 변경 작업마다 1행을 그 변경과 같은 트랜잭션에 남긴다. 조회 요청은 남기지 않는다.
 * 변경 전후 값에는 비밀값(비밀번호, API 키 평문, 서명 비밀키)을 넣지 않는다. 호출자가 넘기는 값 중 [SECRET_KEYS]에 든 이름은 중첩된 맵, 목록, 객체 안에서도 지운다.
 */
@Service
class AuditLogService internal constructor(
    private val jdbc: JdbcTemplate,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) {

    @Transactional(propagation = Propagation.MANDATORY)
    fun record(actor: AdminPrincipal, action: String, target: AuditTarget, targetId: Long, before: Map<String, Any?>?, after: Map<String, Any?>?) {
        jdbc.update(
            "INSERT INTO audit_log (actor_id, action, target_type, target_id, before_json, after_json, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
            actor.id, action, target.name, targetId, before?.let(::json), after?.let(::json),
            LocalDateTime.ofInstant(Instant.now(clock).truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC),
        )
    }

    /** 감사 로그를 최신순으로. 대상 유형·대상 ID·수행자로 거른다. beforeId보다 작은 ID부터 limit건. */
    @Transactional(readOnly = true)
    fun search(targetType: AuditTarget?, targetId: Long?, actorId: Long?, beforeId: Long?, limit: Int): List<AuditLogView> {
        val where = mutableListOf<String>()
        val args = mutableListOf<Any>()
        targetType?.let { where += "target_type = ?"; args += it.name }
        targetId?.let { where += "target_id = ?"; args += it }
        actorId?.let { where += "actor_id = ?"; args += it }
        beforeId?.let { where += "id < ?"; args += it }
        val sql = "SELECT id, actor_id, action, target_type, target_id, before_json, after_json, created_at FROM audit_log" +
            (if (where.isEmpty()) "" else " WHERE " + where.joinToString(" AND ")) + " ORDER BY id DESC LIMIT ?"
        return jdbc.query(sql, ::map, *(args + limit).toTypedArray())
    }

    private fun json(values: Map<String, Any?>): String =
        mapper.writeValueAsString(mapper.valueToTree<JsonNode>(values).also(::removeSecrets))

    private fun removeSecrets(node: JsonNode) {
        if (node is ObjectNode) node.remove(SECRET_KEYS)
        node.forEach(::removeSecrets)
    }

    private fun map(rs: ResultSet, @Suppress("UNUSED_PARAMETER") row: Int) = AuditLogView(
        id = rs.getLong("id"),
        actorId = rs.getLong("actor_id"),
        action = rs.getString("action"),
        targetType = rs.getString("target_type"),
        targetId = rs.getLong("target_id"),
        beforeJson = rs.getString("before_json"),
        afterJson = rs.getString("after_json"),
        createdAt = rs.getObject("created_at", LocalDateTime::class.java).toInstant(ZoneOffset.UTC),
    )

    companion object {
        val SECRET_KEYS = setOf("password", "passwordHash", "apiKey", "apiKeyHash", "signingSecret", "token")
    }
}
