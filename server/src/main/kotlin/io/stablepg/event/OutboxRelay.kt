package io.stablepg.event

import com.fasterxml.jackson.databind.ObjectMapper
import org.apache.kafka.clients.producer.ProducerRecord
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Repository
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit

/** 발행할 outbox 행. */
internal data class OutboxRow(
    val id: Long,
    val eventId: String,
    val eventType: String,
    val aggregateKey: String,
    val payload: String,
    val createdAt: Instant,
)

/** outbox_event 저장소. 릴레이가 쓴다. */
@Repository
internal class OutboxStore(private val jdbc: JdbcTemplate) {

    /** 발행되지 않은 행을 id 순으로 잠금 조회한다. 다른 릴레이가 잠근 행은 건너뛴다(설계 7.3의 2단계). */
    fun lockUnpublished(limit: Int): List<OutboxRow> = jdbc.query(
        "SELECT id, event_id, event_type, aggregate_key, payload, created_at FROM outbox_event " +
            "WHERE published_at IS NULL ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED",
        { rs, _ ->
            OutboxRow(
                id = rs.getLong("id"),
                eventId = rs.getString("event_id"),
                eventType = rs.getString("event_type"),
                aggregateKey = rs.getString("aggregate_key"),
                payload = rs.getString("payload"),
                createdAt = rs.getObject("created_at", LocalDateTime::class.java).toInstant(ZoneOffset.UTC),
            )
        },
        limit,
    )

    /** 발행에 성공한 행에만 published_at을 채운다(3단계). */
    fun markPublished(ids: List<Long>, publishedAt: Instant) {
        if (ids.isEmpty()) return
        jdbc.batchUpdate(
            "UPDATE outbox_event SET published_at = ? WHERE id = ? AND published_at IS NULL",
            ids.map { arrayOf<Any>(LocalDateTime.ofInstant(publishedAt, ZoneOffset.UTC), it) },
        )
    }
}

/**
 * Outbox 릴레이(설계 7.3). 한 번 실행할 때마다:
 * 1. 미발행 행을 id 순으로 잠금 조회한다(FOR UPDATE SKIP LOCKED).
 * 2. id 순서대로 하나씩 Kafka에 동기 발행한다. 실패하면 거기서 멈춰 뒤 행이 앞 행보다 먼저 나가지 않게 한다.
 * 3. 발행에 성공한 행만 published_at을 채우고 커밋한다.
 *
 * 발행 뒤 갱신 전에 중단되면 트랜잭션이 롤백되어 같은 이벤트가 다음 실행에서 다시 발행된다. 중복은 컨슈머가 걸러 낸다.
 * outbox 행 잠금을 잡은 트랜잭션 안에서 Kafka를 호출하는 것은 설계 7.3을 따른 예외다. 이 트랜잭션은 업무 상태를 잠그지 않는다.
 */
@Component
internal class OutboxRelay(
    private val store: OutboxStore,
    private val kafka: KafkaTemplate<String, String>,
    private val mapper: ObjectMapper,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val tx = TransactionTemplate(transactionManager)

    /** 한 번 실행하고 발행한 행 수를 돌려준다. */
    fun relayOnce(): Int = tx.execute {
        val rows = store.lockUnpublished(BATCH_SIZE)
        val published = mutableListOf<Long>()
        for (row in rows) {
            try {
                publish(row)
                published += row.id
            } catch (e: Exception) {
                log.warn("outbox 발행 실패. 다음 실행에서 이 행부터 다시 발행합니다: id={} eventId={} cause={}", row.id, row.eventId, e.toString())
                break
            }
        }
        store.markPublished(published, Instant.now(clock).truncatedTo(ChronoUnit.MICROS))
        published.size
    }!!

    private fun publish(row: OutboxRow) {
        val type = EventType.fromWireName(row.eventType)
        val envelope = EventEnvelope.of(row.eventId, type, row.createdAt, row.aggregateKey, mapper.readTree(row.payload))
        kafka.send(ProducerRecord(type.topic, row.aggregateKey, envelope.toJson(mapper))).get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    companion object {
        const val BATCH_SIZE = 100
        private const val SEND_TIMEOUT_SECONDS = 10L
    }
}

/**
 * 릴레이를 0.5초마다 실행한다. stablepg.outbox.relay-enabled=false면 띄우지 않는다.
 * 통합 테스트는 릴레이를 직접 불러 실행 시점을 정하려고 끈다.
 */
@Component
@EnableScheduling
@ConditionalOnProperty(name = ["stablepg.outbox.relay-enabled"], havingValue = "true", matchIfMissing = true)
internal class OutboxRelayScheduler(private val relay: OutboxRelay) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelay = 500)
    fun run() {
        try {
            relay.relayOnce()
        } catch (e: Exception) {
            log.warn("outbox 릴레이 실행 실패: {}", e.toString())
        }
    }
}
