package io.stablepg.batch

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.stablepg.common.metrics.RefreshedMetric
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import java.time.LocalDateTime

/**
 * 멈춘 배치 실행 건수 지표(설계 9.2, 10.3). Job별로, 시작한 지 stablepg.metrics.batch-stalled-minutes보다 오래 진행 중(STARTING, STARTED)인
 * 실행 수다. 프로세스가 실행 중에 죽으면 실행이 진행 중으로 남으므로(9.2) 이 값이 오른다. 더 새로운 실행이 생겨도 사라지지 않는다.
 * 한 건도 없으면 0, 모르면 NaN이다.
 */
@Component
internal class BatchStalledMetric(
    registry: MeterRegistry,
    launcher: BatchJobLauncher,
    private val jdbc: JdbcTemplate,
    @Value("\${stablepg.metrics.batch-stalled-minutes}") private val stalledMinutes: Long,
) : RefreshedMetric {
    @Volatile private var counts: Map<String, Long>? = null

    init {
        require(stalledMinutes > 0) { "stablepg.metrics.batch-stalled-minutes는 양수여야 합니다" }
        launcher.jobNames.forEach { job ->
            Gauge.builder(METRIC, this) { m -> m.counts?.let { (it[job] ?: 0L).toDouble() } ?: Double.NaN }
                .description("오래 진행 중으로 남은 배치 실행 건수")
                .baseUnit("executions")
                .tag("batch.job", job) // job은 Prometheus가 수집 대상 이름으로 쓰는 라벨이라 피한다.
                .register(registry)
        }
    }

    override fun refresh() {
        // Spring Batch는 시작 시각을 JVM 시간대의 현지 시각으로 쓴다. 같은 기준으로 잰다.
        val before = LocalDateTime.now().minusMinutes(stalledMinutes)
        counts = jdbc.query(
            "SELECT i.JOB_NAME, COUNT(*) FROM BATCH_JOB_EXECUTION e JOIN BATCH_JOB_INSTANCE i ON i.JOB_INSTANCE_ID = e.JOB_INSTANCE_ID " +
                "WHERE e.STATUS IN ('STARTING', 'STARTED') AND e.START_TIME < ? GROUP BY i.JOB_NAME",
            { rs, _ -> rs.getString(1) to rs.getLong(2) },
            before,
        ).toMap()
    }

    override fun clear() {
        counts = null
    }

    companion object {
        const val METRIC = "stablepg.batch.stalled"
    }
}
