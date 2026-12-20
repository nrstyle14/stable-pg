package io.stablepg.event

import com.fasterxml.jackson.databind.ObjectMapper
import io.stablepg.common.trace.LogContext
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * 도메인 서비스가 이벤트를 남기는 공개 인터페이스(EVT-02, 설계 7.3의 1단계).
 * 호출한 트랜잭션에 참여해 outbox_event에 한 행을 넣는다. 트랜잭션 밖에서 부르면 예외를 던진다.
 * 상태 변경이 롤백되면 이벤트도 함께 사라진다. 발행은 릴레이가 커밋 뒤에 한다.
 */
interface EventRecorder {
    /** 이벤트를 기록하고 eventId(UUID)를 돌려준다. payload는 JSON으로 바꿀 수 있는 값이어야 한다. 금액은 문자열로 넣는다. */
    fun record(type: EventType, aggregateKey: String, payload: Any): String
}

@Service
internal class OutboxEventRecorder(
    private val jdbc: JdbcTemplate,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) : EventRecorder {
    private val log = LoggerFactory.getLogger(javaClass)

    @Transactional(propagation = Propagation.MANDATORY)
    override fun record(type: EventType, aggregateKey: String, payload: Any): String {
        require(aggregateKey.isNotBlank() && aggregateKey.length <= 64) { "aggregateKey는 1~64자여야 합니다" }
        val eventId = UUID.randomUUID().toString()
        val now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS)
        jdbc.update(
            "INSERT INTO outbox_event (event_id, event_type, aggregate_key, payload, created_at) VALUES (?, ?, ?, ?, ?)",
            eventId,
            type.wireName,
            aggregateKey,
            mapper.writeValueAsString(payload),
            LocalDateTime.ofInstant(now, ZoneOffset.UTC),
        )
        logAfterCommit(type, aggregateKey, eventId)
        return eventId
    }

    /** 커밋된 이벤트만 로그에 남긴다. 컨슈머는 eventId를 추적 ID로 쓰므로 이 줄이 기록한 쪽과 처리한 쪽을 잇는다. */
    private fun logAfterCommit(type: EventType, aggregateKey: String, eventId: String) {
        val paymentKey = if (type.topic == Topics.PAYMENT) aggregateKey else LogContext.paymentKey
        TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
            override fun afterCommit() = LogContext.payment(paymentKey) {
                log.info("이벤트 기록: type={} eventId={} key={}", type.wireName, eventId, aggregateKey)
            }
        })
    }
}
