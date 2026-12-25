package io.stablepg.event

import io.stablepg.common.trace.LogContext
import com.fasterxml.jackson.databind.ObjectMapper
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.config.TopicConfig
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.kafka.config.TopicBuilder
import org.springframework.kafka.core.KafkaAdmin
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.listener.CommonErrorHandler
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer
import org.springframework.kafka.listener.DefaultErrorHandler
import org.springframework.util.backoff.BackOff
import org.springframework.util.backoff.BackOffExecution
import java.time.Duration

/**
 * 설계 7.1의 토픽과 DLQ 토픽, 설계 7.4의 재시도·DLQ 처리.
 * Spring Boot가 CommonErrorHandler 빈을 리스너 컨테이너 팩토리에 붙인다.
 */
@Configuration
class KafkaEventConfig {

    /** 토픽 4개와 각각의 DLQ. DLQ는 원본과 같은 파티션 수로 만들어 같은 파티션 번호로 보내고, 보관 기간을 따로 둔다. */
    @Bean
    fun stablePgTopics(@Value("\${stablepg.event.dlq-retention-days}") dlqRetentionDays: Long): KafkaAdmin.NewTopics {
        require(dlqRetentionDays > 0) { "stablepg.event.dlq-retention-days는 양수여야 합니다" }
        val retention = TopicConfig.RETENTION_MS_CONFIG to Duration.ofDays(dlqRetentionDays).toMillis().toString()
        return KafkaAdmin.NewTopics(
            *Topics.ALL.flatMap { listOf(topic(it), topic(Topics.dlqOf(it), mapOf(retention))) }.toTypedArray(),
        )
    }

    /**
     * 처리 실패 시 1초, 5초, 30초 뒤 다시 처리한다. 세 번 다 실패하면 {토픽}.dlq의 같은 파티션으로 보내고
     * 그 오프셋을 커밋한 뒤 다음 레코드로 넘어간다.
     */
    @Bean
    fun eventErrorHandler(kafka: KafkaTemplate<String, String>, mapper: ObjectMapper): CommonErrorHandler {
        val recoverer = DeadLetterPublishingRecoverer(kafka) { record, _ ->
            TopicPartition(Topics.dlqOf(record.topic()), record.partition())
        }
        return DefaultErrorHandler(recoverer, IntervalsBackOff(RETRY_INTERVALS_MS)).apply {
            isAckAfterHandle = true
            setRetryListeners({ record, ex, attempt ->
                // 처리 범위가 끝난 뒤에 불리므로 추적 ID를 다시 붙인다. 본문을 읽을 수 없는 레코드는 위치로만 찾는다.
                val eventId = runCatching { EventEnvelope.parse(record.value() as String, mapper).eventId }.getOrNull()
                LogContext.trace(eventId ?: "") {
                    if (record.topic() == Topics.PAYMENT && eventId != null) LogContext.setPaymentKey(record.key().toString())
                    log.warn("이벤트 처리 실패 {}회: topic={} partition={} offset={} cause={}", attempt, record.topic(), record.partition(), record.offset(), ex.toString())
                }
            })
        }
    }

    private fun topic(name: String, configs: Map<String, String> = emptyMap()): NewTopic =
        TopicBuilder.name(name).partitions(PARTITIONS).replicas(REPLICAS).configs(configs).build()

    companion object {
        private val log = LoggerFactory.getLogger(KafkaEventConfig::class.java)

        /** 토픽당 파티션 수. 설계 문서에 값이 없어 정했다. */
        const val PARTITIONS = 3
        private const val REPLICAS = 1

        /** 설계 7.4의 재시도 간격. */
        val RETRY_INTERVALS_MS: List<Long> = listOf(1_000L, 5_000L, 30_000L)
    }
}

/** 정해진 간격 목록대로 기다렸다가 다시 시도하고, 목록이 끝나면 멈추는 BackOff. */
internal class IntervalsBackOff(private val intervals: List<Long>) : BackOff {
    override fun start(): BackOffExecution {
        val iterator = intervals.iterator()
        return BackOffExecution { if (iterator.hasNext()) iterator.next() else BackOffExecution.STOP }
    }
}
