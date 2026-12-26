package io.stablepg.event

import com.fasterxml.jackson.databind.ObjectMapper
import io.stablepg.admin.AdminPaging
import io.stablepg.admin.AdminPrincipal
import io.stablepg.admin.AuditLogService
import io.stablepg.admin.AuditTarget
import io.stablepg.common.error.ErrorCode
import io.stablepg.common.error.StablePgException
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.TopicPartition
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.kafka.core.ConsumerFactory
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.support.KafkaHeaders
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.util.Properties
import java.util.concurrent.TimeUnit

/**
 * DLQ에 남은 이벤트 하나. (컨슈머 그룹, eventId)마다 하나이고, 같은 이벤트가 여러 번 들어왔으면 마지막 것이다.
 * 본문을 읽을 수 없으면 eventId가 null이고 재처리할 수 없다.
 */
internal data class DeadLetter(
    val topic: String, val partition: Int, val offset: Long, val consumerGroup: String?, val eventId: String?, val type: String?,
    val key: String?, val value: String, val error: String?, val failedAt: Instant,
) {
    /** 목록 순서와 커서에 쓰는 값. DLQ 레코드마다 하나다. */
    val position get() = "${failedAt.toEpochMilli()}:$topic:$partition:$offset"
}

/**
 * DLQ 조회와 재처리(ADM-08, EVT-05).
 *
 * 따로 저장하지 않고 {토픽}.dlq를 처음부터 읽는다. 컨슈머 그룹에 들어가지 않고 오프셋도 커밋하지 않는다.
 * 목록에는 실패한 컨슈머 그룹이 아직 처리하지 못한 것만 낸다. 처리 여부는 processed_event의 (컨슈머 그룹, eventId)로 안다.
 * 그래서 재처리가 성공하면 목록에서 빠지고, 다시 실패하면 남는다. DLQ 토픽의 보관 기간이 지난 이벤트는 볼 수 없다.
 *
 * 재처리는 DLQ 레코드의 키와 본문을 그대로 원래 토픽에 다시 발행한다. 이미 처리한 컨슈머 그룹은 eventId로 걸러 낸다.
 */
@Service
internal class DeadLetterService(
    private val consumers: ConsumerFactory<String, String>,
    private val kafka: KafkaTemplate<String, String>,
    private val jdbc: JdbcTemplate,
    private val mapper: ObjectMapper,
    private val audit: AuditLogService,
    transactionManager: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val tx = TransactionTemplate(transactionManager)

    /** 최근에 실패한 것부터. */
    fun pending(): List<DeadLetter> {
        val latest = LinkedHashMap<Any, DeadLetter>()
        readAll().sortedWith(compareBy({ it.failedAt }, { it.topic }, { it.partition }, { it.offset })).forEach { d ->
            val key: Any = if (d.eventId == null) d.position else d.consumerGroup to d.eventId
            latest.remove(key)
            latest[key] = d
        }
        val processed = processed(latest.values.mapNotNull { d -> d.eventId?.let { (d.consumerGroup ?: return@mapNotNull null) to it } })
        return latest.values.filterNot { (it.consumerGroup to it.eventId) in processed }.reversed()
    }

    /** 원래 토픽으로 다시 발행한다. 처리 결과는 기다리지 않는다. 다시 발행한 토픽과, 처리하지 못했던 컨슈머 그룹을 돌려준다. */
    fun reprocess(eventId: String, admin: AdminPrincipal): AdminDlqReprocessed {
        val targets = pending().filter { it.eventId == eventId }
        val letter = targets.firstOrNull() ?: throw AdminPaging.notFound("DLQ에 처리하지 못한 이벤트가 없습니다. 이미 재처리됐는지 목록을 새로 읽으세요.")
        val groups = targets.mapNotNull { it.consumerGroup }.distinct()
        // 발행은 트랜잭션 밖에서 하므로 요청을 먼저 커밋한다. 발행 뒤에 남기면 그 사이 실패했을 때 기록 없이 재처리된다.
        // target_id는 숫자라 outbox 행 ID를 쓰고, 정리된 행이면 0이다.
        val outboxId = jdbc.queryForList("SELECT id FROM outbox_event WHERE event_id = ?", Long::class.java, eventId).firstOrNull() ?: 0L
        tx.executeWithoutResult {
            audit.record(
                admin, "DLQ_REPROCESS", AuditTarget.EVENT, outboxId, null,
                mapOf("eventId" to eventId, "type" to letter.type, "topic" to letter.topic, "consumerGroups" to groups),
            )
        }
        try {
            kafka.send(ProducerRecord(letter.topic, letter.key, letter.value)).get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (e: Exception) {
            // 응답을 받지 못했을 뿐 발행됐을 수 있다. 다시 발행해도 eventId로 한 번만 반영된다.
            log.warn("DLQ 이벤트 재발행 결과를 확인하지 못했습니다: admin={} eventId={} topic={} cause={}", admin.id, eventId, letter.topic, e.toString())
            throw StablePgException(ErrorCode.INTERNAL_ERROR, "이벤트가 다시 발행됐는지 확인할 수 없습니다. 잠시 뒤 목록을 새로 읽고, 남아 있으면 다시 시도하세요.")
        }
        log.info("운영자가 DLQ 이벤트를 다시 발행했습니다: admin={} eventId={} topic={} groups={}", admin.id, eventId, letter.topic, groups)
        return AdminDlqReprocessed(eventId, letter.topic, groups)
    }

    private fun readAll(): List<DeadLetter> {
        val timeout = Properties().apply { put(ConsumerConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, READ_TIMEOUT.toMillis().toString()) }
        consumers.createConsumer(null, "dlq-reader", null, timeout).use { c ->
            val partitions = Topics.ALL.flatMap { topic -> c.partitionsFor(Topics.dlqOf(topic)).map { TopicPartition(it.topic(), it.partition()) } }
            c.assign(partitions)
            c.seekToBeginning(partitions)
            val ends = c.endOffsets(partitions)
            val out = mutableListOf<DeadLetter>()
            val deadline = System.nanoTime() + READ_TIMEOUT.toNanos()
            while (partitions.any { c.position(it) < ends.getValue(it) }) {
                // 일부만 읽은 목록을 전부인 것처럼 보이지 않는다.
                check(System.nanoTime() < deadline) { "DLQ를 시간 안에 끝까지 읽지 못했습니다" }
                c.poll(Duration.ofMillis(200)).forEach { out += toDeadLetter(it) }
            }
            return out
        }
    }

    private fun toDeadLetter(record: ConsumerRecord<String, String>): DeadLetter {
        val event = runCatching { EventEnvelope.parse(record.value(), mapper) }.getOrNull()
        return DeadLetter(
            topic = record.topic().removeSuffix(Topics.DLQ_SUFFIX), partition = record.partition(), offset = record.offset(),
            consumerGroup = header(record, KafkaHeaders.DLT_ORIGINAL_CONSUMER_GROUP),
            eventId = event?.eventId, type = event?.type, key = record.key(), value = record.value().orEmpty(),
            // 리스너가 던진 예외는 바깥에 감싼 예외보다 원인이 쓸모 있다.
            error = (header(record, KafkaHeaders.DLT_EXCEPTION_CAUSE_FQCN) ?: header(record, KafkaHeaders.DLT_EXCEPTION_FQCN))
                ?.let {
                    val message = header(record, KafkaHeaders.DLT_EXCEPTION_MESSAGE).orEmpty().substringAfter(LISTENER_PREFIX_END)
                    "${it.substringAfterLast('.')}: $message".take(MAX_ERROR)
                },
            failedAt = Instant.ofEpochMilli(record.timestamp()),
        )
    }

    private fun header(record: ConsumerRecord<String, String>, name: String): String? =
        record.headers().lastHeader(name)?.value()?.toString(Charsets.UTF_8)

    /** 기본키(consumer_group, event_id)를 탄다. */
    private fun processed(keys: List<Pair<String, String>>): Set<Pair<String?, String?>> = keys.distinct().chunked(CHUNK).flatMap { chunk ->
        jdbc.query(
            "SELECT consumer_group, event_id FROM processed_event WHERE (consumer_group, event_id) IN (${chunk.joinToString(",") { "(?, ?)" }})",
            { rs, _ -> rs.getString(1) to rs.getString(2) },
            *chunk.flatMap { listOf(it.first, it.second) }.toTypedArray(),
        )
    }.toSet()

    companion object {
        private val READ_TIMEOUT = Duration.ofSeconds(10)
        private const val SEND_TIMEOUT_SECONDS = 10L
        /** 스프링이 원인 메시지 앞에 붙이는 리스너 메서드 이름의 끝. 길어서 정작 원인이 잘린다. */
        private const val LISTENER_PREFIX_END = "threw exception; "
        private const val MAX_ERROR = 500
        private const val CHUNK = 500
    }
}
