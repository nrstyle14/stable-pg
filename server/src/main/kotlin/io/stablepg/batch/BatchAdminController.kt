package io.stablepg.batch

import io.stablepg.admin.AdminAccess
import io.stablepg.admin.AdminPage
import io.stablepg.admin.AdminPaging
import io.stablepg.admin.AdminPrincipal
import io.stablepg.admin.AdminRole
import io.stablepg.admin.AuditLogService
import io.stablepg.admin.AuditTarget
import io.stablepg.common.error.ErrorCode
import io.stablepg.common.error.StablePgException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/** 배치 실행 이력 한 건(ADM-07). 처리 건수는 스텝의 읽기·쓰기 건수 합이다. */
data class AdminBatchExecution(
    val executionId: Long,
    val jobName: String,
    val base: String?,
    val trigger: String?,
    /** 수동 실행한 운영자(ADMIN:{id}). 스케줄 실행은 null이다. */
    val requestedBy: String?,
    val status: String,
    val exitCode: String?,
    val exitMessage: String?,
    val startTime: Instant?,
    val endTime: Instant?,
    val readCount: Long,
    val writeCount: Long,
)

/** 수동 실행 본문. base는 Job의 기준값(기준일 yyyy-MM-dd 또는 기준 시각 ISO-8601)이다. rerun이면 완료된 기준값도 새로 실행한다. */
data class RunBatchRequest(val base: String?, val rerun: Boolean?)

data class AdminBatchAbandoned(val executionId: Long, val status: String)

data class AdminBatchRunResult(val executionId: Long, val status: String, val readCount: Long, val writeCount: Long)

/** Spring Batch 메타 테이블에서 실행 이력을 읽는다. 최신 실행부터. */
@Component
internal class BatchExecutionQuery(private val jdbc: JdbcTemplate, private val launcher: BatchJobLauncher) {

    fun status(executionId: Long): String? =
        jdbc.queryForList("SELECT STATUS FROM BATCH_JOB_EXECUTION WHERE JOB_EXECUTION_ID = ?", String::class.java, executionId).firstOrNull()

    fun list(jobName: String?, beforeId: Long?, limit: Int): List<AdminBatchExecution> {
        val where = mutableListOf<String>()
        val args = mutableListOf<Any>()
        jobName?.let { where += "i.JOB_NAME = ?"; args += it }
        beforeId?.let { where += "e.JOB_EXECUTION_ID < ?"; args += it }
        // 파티션 실행(이름이 '워커:partitionN')의 건수는 상위 스텝에 이미 합산돼 있어 뺀다.
        val executions = jdbc.query(
            """
            SELECT e.JOB_EXECUTION_ID, i.JOB_NAME, e.STATUS, e.EXIT_CODE, e.EXIT_MESSAGE, e.START_TIME, e.END_TIME,
                   COALESCE((SELECT SUM(s.READ_COUNT) FROM BATCH_STEP_EXECUTION s WHERE s.JOB_EXECUTION_ID = e.JOB_EXECUTION_ID AND s.STEP_NAME NOT LIKE '%:%'), 0) AS READ_COUNT,
                   COALESCE((SELECT SUM(s.WRITE_COUNT) FROM BATCH_STEP_EXECUTION s WHERE s.JOB_EXECUTION_ID = e.JOB_EXECUTION_ID AND s.STEP_NAME NOT LIKE '%:%'), 0) AS WRITE_COUNT
              FROM BATCH_JOB_EXECUTION e JOIN BATCH_JOB_INSTANCE i ON i.JOB_INSTANCE_ID = e.JOB_INSTANCE_ID
            """.trimIndent() + (if (where.isEmpty()) "" else " WHERE " + where.joinToString(" AND ")) +
                " ORDER BY e.JOB_EXECUTION_ID DESC LIMIT ?",
            { rs, _ ->
                AdminBatchExecution(
                    executionId = rs.getLong("JOB_EXECUTION_ID"),
                    jobName = rs.getString("JOB_NAME"),
                    base = null,
                    trigger = null,
                    requestedBy = null,
                    status = rs.getString("STATUS"),
                    exitCode = rs.getString("EXIT_CODE"),
                    exitMessage = rs.getString("EXIT_MESSAGE")?.take(500),
                    startTime = rs.getObject("START_TIME", LocalDateTime::class.java)?.toInstant(ZoneOffset.UTC),
                    endTime = rs.getObject("END_TIME", LocalDateTime::class.java)?.toInstant(ZoneOffset.UTC),
                    readCount = rs.getLong("READ_COUNT"),
                    writeCount = rs.getLong("WRITE_COUNT"),
                )
            },
            *(args + limit).toTypedArray(),
        )
        if (executions.isEmpty()) return executions
        val params = jdbc.query(
            "SELECT JOB_EXECUTION_ID, PARAMETER_NAME, PARAMETER_VALUE FROM BATCH_JOB_EXECUTION_PARAMS WHERE JOB_EXECUTION_ID IN (${executions.joinToString(",") { "?" }})",
            { rs, _ -> Triple(rs.getLong(1), rs.getString(2), rs.getString(3)) },
            *executions.map { it.executionId }.toTypedArray(),
        ).groupBy({ it.first }, { it.second to it.third }).mapValues { it.value.toMap() }
        return executions.map { e ->
            val p = params[e.executionId].orEmpty()
            e.copy(
                base = launcher.baseParameterOf(e.jobName)?.let(p::get),
                trigger = p[BatchJobLauncher.TRIGGER],
                requestedBy = p[BatchJobLauncher.REQUESTED_BY],
            )
        }
    }
}

/**
 * 배치 실행 이력, 수동 실행, 재시작, 멈춘 실행 정리(ADM-07).
 *
 * 수동 실행과 재시작은 동기로 실행하고 끝난 뒤 응답한다. Job은 스텝마다 자기 트랜잭션을 쓰므로 감사 로그는 실행이 끝난 뒤
 * 별도 트랜잭션에 실행 ID를 대상으로 남긴다. 그 사이에 서버가 죽어도 실행자는 실행 파라미터(requestedBy)에 남아 있다. 거부된 요청은 아무것도 바꾸지 않아 감사 로그를 남기지 않는다.
 */
@RestController
@AdminAccess(AdminRole.OPERATOR)
internal class BatchAdminController(
    private val launcher: BatchJobLauncher,
    private val query: BatchExecutionQuery,
    private val audit: AuditLogService,
    transactionManager: PlatformTransactionManager,
) {
    private val tx = TransactionTemplate(transactionManager)
    private val readCommitted = TransactionTemplate(transactionManager).apply { isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED }

    @GetMapping("/admin/v1/batch/executions")
    fun executions(
        @RequestParam(required = false) jobName: String?,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) limit: Int?,
    ): AdminPage<AdminBatchExecution> {
        val size = AdminPaging.limit(limit)
        val rows = query.list(jobName?.takeIf { it.isNotBlank() }, AdminPaging.idCursor(cursor), size + 1)
        return AdminPaging.page(rows, size) { it.executionId.toString() }
    }

    @PostMapping("/admin/v1/batch/jobs/{jobName}/run")
    fun run(principal: AdminPrincipal, @PathVariable jobName: String, @RequestBody request: RunBatchRequest): AdminBatchRunResult {
        if (jobName !in launcher.jobNames) throw AdminPaging.notFound("등록되지 않은 Job입니다: $jobName")
        val base = request.base?.trim()?.takeIf { it.isNotEmpty() } ?: throw AdminPaging.invalid("base: 기준값을 보내야 합니다.")
        val rerun = request.rerun ?: false
        val result = try {
            launcher.launch(jobName, base, BatchTrigger.MANUAL, rerun, principal.actor)
        } catch (e: IllegalArgumentException) {
            throw AdminPaging.invalid(e.message ?: "기준값이 올바르지 않습니다.")
        }
        return executed(principal, "BATCH_RUN", result, mapOf("jobName" to jobName, "base" to base, "rerun" to rerun))
    }

    @PostMapping("/admin/v1/batch/executions/{id}/restart")
    fun restart(principal: AdminPrincipal, @PathVariable id: Long): AdminBatchRunResult {
        val result = launcher.restart(id, BatchTrigger.MANUAL, principal.actor) ?: throw AdminPaging.notFound("배치 실행을 찾을 수 없습니다.")
        return executed(principal, "BATCH_RESTART", result, mapOf("restartOf" to id))
    }

    /** 프로세스가 죽어 진행 중으로 남은 실행을 FAILED로 끝낸다(설계 9.2). 실행 상태와 감사 로그를 한 트랜잭션에 넣는다. */
    @PostMapping("/admin/v1/batch/executions/{id}/abandon")
    @AdminAccess(AdminRole.APPROVER)
    fun abandon(principal: AdminPrincipal, @PathVariable id: Long): AdminBatchAbandoned = readCommitted.execute {
        val before = query.status(id) ?: throw AdminPaging.notFound("배치 실행을 찾을 수 없습니다.")
        launcher.failStaleExecution(id)
        val after = query.status(id)!!
        audit.record(principal, "BATCH_ABANDON", AuditTarget.BATCH, id, mapOf("status" to before), mapOf("status" to after))
        AdminBatchAbandoned(id, after)
    }!!

    private fun executed(principal: AdminPrincipal, action: String, result: BatchRunResult, request: Map<String, Any?>): AdminBatchRunResult {
        val executed = when (result) {
            is BatchRunResult.Rejected -> throw StablePgException(ErrorCode.INVALID_STATUS, result.reason)
            is BatchRunResult.Executed -> result
        }
        tx.executeWithoutResult {
            audit.record(principal, action, AuditTarget.BATCH, executed.executionId, null, request + mapOf("status" to executed.status.name))
        }
        return AdminBatchRunResult(executed.executionId, executed.status.name, executed.readCount, executed.writeCount)
    }
}
