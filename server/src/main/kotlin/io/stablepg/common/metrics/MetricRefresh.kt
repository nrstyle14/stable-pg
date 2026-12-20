package io.stablepg.common.metrics

import io.stablepg.common.trace.LogContext
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.InitializingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant

/** DB나 Kafka를 읽어야 알 수 있는 지표(NFR-15). 수집기가 부를 때 읽지 않고 [MetricRefreshScheduler]가 주기적으로 읽어 둔다. */
interface RefreshedMetric {
    /** 값을 다시 읽는다. 실패하면 예외를 던진다. */
    fun refresh()

    /** 값을 알 수 없게 됐다. 오래된 값을 지금 값처럼 보이지 않도록 지운다. */
    fun clear()
}

/**
 * 지표를 10초마다 다시 읽는다. stablepg.metrics.refresh-enabled=false면 띄우지 않는다.
 * Kafka나 DB가 응답하지 않을 때 릴레이와 스캐너의 공용 스케줄 풀을 붙잡지 않도록 전용 스레드에서 돌린다.
 * 전용 스케줄러는 빈으로 등록하지 않는다. TaskScheduler 빈이 생기면 Boot의 공용 스케줄러 설정이 물러난다.
 */
@Component
@ConditionalOnProperty(name = ["stablepg.metrics.refresh-enabled"], havingValue = "true", matchIfMissing = true)
internal class MetricRefreshScheduler(private val metrics: List<RefreshedMetric>) : InitializingBean, DisposableBean {
    private val log = LoggerFactory.getLogger(javaClass)
    private val failing = HashSet<RefreshedMetric>()
    private val scheduler = ThreadPoolTaskScheduler().apply {
        setPoolSize(1)
        setThreadNamePrefix("metrics-")
        setTaskDecorator(LogContext::newTrace)
    }

    override fun afterPropertiesSet() {
        scheduler.initialize()
        scheduler.scheduleWithFixedDelay(::refreshAll, Instant.now().plus(INTERVAL), INTERVAL)
    }

    /** 하나가 실패해도 나머지는 갱신한다. 장애가 이어지는 동안 같은 경고를 반복하지 않는다. */
    internal fun refreshAll() = metrics.forEach { metric ->
        try {
            metric.refresh()
            if (failing.remove(metric)) log.info("지표 갱신 복구: {}", metric.javaClass.simpleName)
        } catch (e: Exception) {
            metric.clear()
            if (failing.add(metric)) log.warn("지표 갱신 실패: {} cause={}", metric.javaClass.simpleName, e.toString())
        }
    }

    override fun destroy() = scheduler.shutdown()

    companion object {
        private val INTERVAL = Duration.ofSeconds(10)
    }
}
