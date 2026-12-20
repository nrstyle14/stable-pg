package io.stablepg.event

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.MultiGauge
import io.micrometer.core.instrument.Tags
import io.stablepg.common.metrics.RefreshedMetric
import org.apache.kafka.clients.admin.AdminClient
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.ListConsumerGroupOffsetsSpec
import org.apache.kafka.clients.admin.OffsetSpec
import org.apache.kafka.common.TopicPartition
import org.springframework.beans.factory.DisposableBean
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.kafka.config.KafkaListenerEndpointRegistry
import org.springframework.kafka.core.KafkaAdmin
import org.springframework.stereotype.Component
import java.util.concurrent.TimeUnit

/** Outbox 미발행 건수 지표. 릴레이나 Kafka가 멈추면 쌓인다. 모르면 NaN이다. */
@Component
internal class OutboxBacklogMetric(registry: MeterRegistry, private val jdbc: JdbcTemplate) : RefreshedMetric {
    @Volatile private var unpublished = Double.NaN

    init {
        Gauge.builder(METRIC, this) { it.unpublished }
            .description("아직 Kafka로 발행하지 않은 outbox 이벤트 수")
            .baseUnit("events")
            .register(registry)
    }

    override fun refresh() {
        // ix_outbox_relay(published_at, id)를 탄다.
        unpublished = jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE published_at IS NULL", Long::class.java)!!.toDouble()
    }

    override fun clear() {
        unpublished = Double.NaN
    }

    companion object {
        const val METRIC = "stablepg.outbox.unpublished"
    }
}

/**
 * 컨슈머 적체 지표. 그룹과 토픽별로 토픽 끝 오프셋과 커밋 오프셋의 차이를 더한다.
 * 컨슈머가 스스로 내보내는 지표는 컨슈머가 멈추면 사라지므로, 브로커에 직접 물어 멈춘 동안 쌓이는 양도 보이게 한다.
 * 그룹과 토픽은 등록된 리스너에서 읽어, 컨슈머를 추가하면 따로 고치지 않아도 나온다. 모르면 시계열이 사라진다.
 */
@Component
internal class ConsumerLagMetric(
    registry: MeterRegistry,
    private val listeners: KafkaListenerEndpointRegistry,
    private val kafkaAdmin: KafkaAdmin,
) : RefreshedMetric, DisposableBean {
    private val gauge = MultiGauge.builder(METRIC)
        .description("컨슈머 그룹이 아직 처리하지 않은 이벤트 수")
        .baseUnit("records")
        .register(registry)

    private val adminDelegate = lazy {
        AdminClient.create(
            kafkaAdmin.configurationProperties + mapOf(
                AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG to TIMEOUT_MS.toInt(),
                AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG to TIMEOUT_MS.toInt(),
            ),
        )
    }
    private val admin by adminDelegate

    override fun refresh() {
        val topicsByGroup = listeners.listenerContainers
            .filter { it.groupId != null }
            .groupBy({ it.groupId!! }) { it.containerProperties.topics.orEmpty().toList() }
            .mapValues { (_, topics) -> topics.flatten().toSet() }
        if (topicsByGroup.isEmpty()) return clear()

        val partitions = admin.describeTopics(topicsByGroup.values.flatten().toSet()).allTopicNames().get(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .values.flatMap { topic -> topic.partitions().map { TopicPartition(topic.name(), it.partition()) } }
        // 커밋 오프셋을 먼저 읽는다. 끝 오프셋을 먼저 읽으면 그 사이 처리한 만큼 적체가 적게 보인다.
        val committed = admin.listConsumerGroupOffsets(topicsByGroup.keys.associateWith { ListConsumerGroupOffsetsSpec() })
            .all().get(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        val earliest = offsets(partitions, OffsetSpec.earliest())
        val latest = offsets(partitions, OffsetSpec.latest())

        val rows = topicsByGroup.flatMap { (group, topics) ->
            topics.map { topic ->
                val lag = partitions.filter { it.topic() == topic }.sumOf { partition ->
                    // 커밋한 적이 없으면 처음부터 읽는다(auto-offset-reset: earliest).
                    val position = committed[group]?.get(partition)?.offset() ?: earliest.getValue(partition)
                    maxOf(0L, latest.getValue(partition) - position)
                }
                MultiGauge.Row.of(Tags.of("group", group, "topic", topic), lag)
            }
        }
        gauge.register(rows, true)
    }

    override fun clear() = gauge.register(emptyList<MultiGauge.Row<*>>(), true)

    override fun destroy() {
        if (adminDelegate.isInitialized()) admin.close(java.time.Duration.ofSeconds(1))
    }

    private fun offsets(partitions: List<TopicPartition>, spec: OffsetSpec): Map<TopicPartition, Long> =
        admin.listOffsets(partitions.associateWith { spec }).all().get(TIMEOUT_MS, TimeUnit.MILLISECONDS).mapValues { it.value.offset() }

    companion object {
        const val METRIC = "stablepg.consumer.lag"
        private const val TIMEOUT_MS = 5_000L
    }
}
