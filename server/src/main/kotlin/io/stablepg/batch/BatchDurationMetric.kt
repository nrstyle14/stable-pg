package io.stablepg.batch

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.TimeGauge
import io.stablepg.common.metrics.RefreshedMetric
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit

/**
 * Job별 마지막 실행의 처리 시간 지표. 진행 중이면 지금까지 걸린 시간이다. 실행한 적이 없으면 NaN이다.
 * 하루 한 번 도는 Job은 프로세스 안의 누적 지표로는 재시작할 때마다 값을 잃으므로 실행 이력(배치 메타 테이블)에서 읽는다.
 */
@Component
internal class BatchDurationMetric(registry: MeterRegistry, launcher: BatchJobLauncher, private val jdbc: JdbcTemplate) : RefreshedMetric {
    @Volatile private var seconds: Map<String, Double> = emptyMap()

    init {
        launcher.jobNames.forEach { job ->
            TimeGauge.builder(METRIC, this, TimeUnit.SECONDS) { it.seconds[job] ?: Double.NaN }
                .description("마지막 배치 실행의 처리 시간")
                .tag("batch.job", job) // job은 Prometheus가 수집 대상 이름으로 쓰는 라벨이라 피한다.
                .register(registry)
        }
    }

    override fun refresh() {
        // Spring Batch는 시작·종료 시각을 JVM 시간대의 현지 시각으로 쓴다. 같은 기준으로 잰다.
        val now = LocalDateTime.now()
        seconds = jdbc.query(
            "SELECT l.JOB_NAME, e.START_TIME, e.END_TIME FROM BATCH_JOB_EXECUTION e JOIN (" +
                "SELECT i.JOB_NAME, MAX(x.JOB_EXECUTION_ID) AS ID FROM BATCH_JOB_INSTANCE i " +
                "JOIN BATCH_JOB_EXECUTION x ON x.JOB_INSTANCE_ID = i.JOB_INSTANCE_ID WHERE x.START_TIME IS NOT NULL GROUP BY i.JOB_NAME" +
                ") l ON l.ID = e.JOB_EXECUTION_ID",
        ) { rs, _ ->
            val start = rs.getObject("START_TIME", LocalDateTime::class.java)
            val end = rs.getObject("END_TIME", LocalDateTime::class.java) ?: now
            rs.getString("JOB_NAME") to Duration.between(start, end).toMillis() / 1000.0
        }.toMap()
    }

    override fun clear() {
        seconds = emptyMap()
    }

    companion object {
        const val METRIC = "stablepg.batch.last.duration"
    }
}
