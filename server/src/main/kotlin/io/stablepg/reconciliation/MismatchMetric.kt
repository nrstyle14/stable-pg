package io.stablepg.reconciliation

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.stablepg.common.metrics.RefreshedMetric
import org.springframework.stereotype.Component

/** 유형별 미해결(OPEN, INVESTIGATING) 불일치 건수 지표. 한 건도 없는 유형은 0, 모르면 NaN이다. */
@Component
internal class MismatchMetric(registry: MeterRegistry, private val mismatches: MismatchService) : RefreshedMetric {
    @Volatile private var counts: Map<MismatchType, Long>? = null

    init {
        MismatchType.entries.forEach { type ->
            Gauge.builder(METRIC, this) { m -> m.counts?.let { (it[type] ?: 0L).toDouble() } ?: Double.NaN }
                .description("해결되지 않은 불일치 건수")
                .tag("type", type.name)
                .register(registry)
        }
    }

    override fun refresh() {
        counts = mismatches.countUnresolved()
    }

    override fun clear() {
        counts = null
    }

    companion object {
        const val METRIC = "stablepg.mismatch.unresolved"
    }
}
