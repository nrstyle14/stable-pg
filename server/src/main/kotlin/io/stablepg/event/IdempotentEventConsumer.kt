package io.stablepg.event

import com.fasterxml.jackson.databind.ObjectMapper
import io.stablepg.common.trace.LogContext
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.slf4j.LoggerFactory
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.kafka.support.Acknowledgment
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/** 멱등 컨슈머가 쓰는 공용 부품. 컨슈머마다 따로 만들지 않도록 빈으로 둔다. */
@Component
class EventConsumerSupport(
    private val jdbc: JdbcTemplate,
    internal val mapper: ObjectMapper,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    internal val tx = TransactionTemplate(transactionManager)

    /** processed_event에 (컨슈머 그룹, eventId)를 넣는다. 이미 있으면 false. 호출자의 트랜잭션 안에서 부른다. */
    internal fun markProcessed(consumerGroup: String, eventId: String): Boolean = try {
        jdbc.update(
            "INSERT INTO processed_event (consumer_group, event_id, processed_at) VALUES (?, ?, ?)",
            consumerGroup,
            eventId,
            LocalDateTime.ofInstant(Instant.now(clock).truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC),
        )
        true
    } catch (e: DuplicateKeyException) {
        false
    }
}

/**
 * 멱등 컨슈머 기반(EVT-03, 설계 7.4).
 *
 * 하위 클래스는 @KafkaListener 메서드에서 [consume]을 부르고, [handle]에 업무 처리를 쓴다.
 * 리스너의 groupId와 생성자의 consumerGroup은 같은 값을 쓴다.
 *
 * - processed_event 기록과 [handle]은 한 트랜잭션이다. 유일 제약 위반이면 이미 처리한 이벤트로 보고 건너뛴다.
 * - 오프셋은 그 트랜잭션이 커밋된 뒤 수동으로 커밋한다.
 * - [handle]이 예외를 던지면 트랜잭션이 롤백되고 예외가 오류 처리기로 넘어가 재시도·DLQ 경로를 탄다.
 */
abstract class IdempotentEventConsumer(
    protected val consumerGroup: String,
    private val support: EventConsumerSupport,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    init {
        require(consumerGroup.isNotBlank() && consumerGroup.length <= 50) { "컨슈머 그룹은 1~50자여야 합니다" }
    }

    /** 레코드 하나를 처리한다. 처리했으면 true, 이미 처리한 이벤트라 건너뛰었으면 false. */
    fun consume(record: ConsumerRecord<String, String>, ack: Acknowledgment): Boolean {
        val event = EventEnvelope.parse(record.value(), support.mapper)
        return LogContext.trace(event.eventId) {
            // 결제 토픽의 키는 paymentKey다. 전송 이벤트는 처리하면서 결제를 찾은 컨슈머가 붙인다.
            if (record.topic() == Topics.PAYMENT) LogContext.setPaymentKey(event.aggregateKey)
            apply(event, ack)
        }
    }

    private fun apply(event: EventEnvelope, ack: Acknowledgment): Boolean {
        val applied = support.tx.execute {
            if (!support.markProcessed(consumerGroup, event.eventId)) {
                false
            } else {
                handle(event)
                true
            }
        }!!
        if (applied) {
            log.info("이벤트 처리: group={} type={}", consumerGroup, event.type)
        } else {
            log.info("이미 처리한 이벤트를 건너뜁니다: group={} eventId={} type={}", consumerGroup, event.eventId, event.type)
        }
        ack.acknowledge()
        return applied
    }

    /** 업무 처리. [consume]의 트랜잭션 안에서 불린다. 트랜잭션 안이므로 RPC, Kafka, HTTP를 부르지 않는다. */
    protected abstract fun handle(event: EventEnvelope)
}
