package io.stablepg.batch

import org.slf4j.LoggerFactory
import org.springframework.batch.core.explore.JobExplorer
import org.springframework.batch.core.repository.JobRepository
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * 배치 실행 이력 정리. paymentExpireJob은 1분마다 JobInstance를 하나씩 만들어 메타 테이블이 계속 커진다.
 * [BatchJobDefinition.purgeHistory]가 켜진 Job만, 실행이 모두 끝났고 마지막 종료가 보관 기간보다 오래된 JobInstance를
 * 스텝·컨텍스트·파라미터까지 함께 지운다. 진행 중이거나 멈춘 실행이 있는 JobInstance는 지우지 않는다.
 */
@Service
class BatchHistoryCleaner internal constructor(
    definitions: List<BatchJobDefinition>,
    private val jdbc: JdbcTemplate,
    private val jobExplorer: JobExplorer,
    private val jobRepository: JobRepository,
    private val clock: Clock,
    @Value("\${stablepg.batch.history-retention-days}") retentionDays: Long,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val jobNames = definitions.filter { it.purgeHistory }.map { it.job.name }
    private val retention = Duration.ofDays(retentionDays)

    init {
        require(retentionDays > 0) { "실행 이력 보관 일수는 양수여야 합니다" }
    }

    /** 보관 기간이 지난 JobInstance를 한 번에 최대 [limit]개 지우고 지운 개수를 돌려준다. */
    fun purge(limit: Int = 1000): Int {
        val cutoff = LocalDateTime.ofInstant(Instant.now(clock).minus(retention), ZoneOffset.UTC)
        var deleted = 0
        for (jobName in jobNames) {
            if (deleted >= limit) break
            candidates(jobName, cutoff, limit - deleted).forEach { id ->
                // 한 JobInstance씩 지운다. 하나가 실패해도 나머지는 다음 정리에서 다시 시도된다.
                val instance = jobExplorer.getJobInstance(id) ?: return@forEach
                jobRepository.deleteJobInstance(instance)
                deleted++
            }
        }
        if (deleted > 0) log.info("배치 실행 이력 정리: {}개 JobInstance 삭제(보관 {}일)", deleted, retention.toDays())
        return deleted
    }

    // 실행이 모두 끝났고(END_TIME 있음) 마지막 종료가 기준보다 이른 JobInstance. 진행 중 실행이 하나라도 있으면 빠진다.
    private fun candidates(jobName: String, cutoff: LocalDateTime, limit: Int): List<Long> = jdbc.queryForList(
        """
        SELECT i.JOB_INSTANCE_ID
          FROM BATCH_JOB_INSTANCE i
          JOIN BATCH_JOB_EXECUTION e ON e.JOB_INSTANCE_ID = i.JOB_INSTANCE_ID
         WHERE i.JOB_NAME = ?
         GROUP BY i.JOB_INSTANCE_ID
        HAVING SUM(e.END_TIME IS NULL) = 0 AND MAX(e.END_TIME) < ?
         ORDER BY i.JOB_INSTANCE_ID
         LIMIT ?
        """.trimIndent(),
        Long::class.java, jobName, cutoff, limit,
    )
}
