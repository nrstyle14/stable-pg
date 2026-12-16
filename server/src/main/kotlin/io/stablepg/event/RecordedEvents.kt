package io.stablepg.event

import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import java.time.LocalDateTime
import java.time.ZoneOffset

/** 기록된 이벤트를 eventId로 다시 읽는 공개 서비스. 같은 eventId면 언제 읽어도 발행한 것과 같은 내용이다. */
interface RecordedEvents {
    /** 없거나 보관 기간(발행 후 7일, 설계 7.3)이 지나 정리됐으면 null. */
    fun find(eventId: String): EventEnvelope?
}

@Service
internal class OutboxRecordedEvents(private val jdbc: JdbcTemplate, private val mapper: ObjectMapper) : RecordedEvents {

    override fun find(eventId: String): EventEnvelope? = jdbc.query(
        "SELECT event_id, event_type, aggregate_key, payload, created_at FROM outbox_event WHERE event_id = ?",
        { rs, _ ->
            EventEnvelope.of(
                eventId = rs.getString("event_id"),
                type = EventType.fromWireName(rs.getString("event_type")),
                occurredAt = rs.getObject("created_at", LocalDateTime::class.java).toInstant(ZoneOffset.UTC),
                aggregateKey = rs.getString("aggregate_key"),
                payload = mapper.readTree(rs.getString("payload")),
            )
        },
        eventId,
    ).firstOrNull()
}
