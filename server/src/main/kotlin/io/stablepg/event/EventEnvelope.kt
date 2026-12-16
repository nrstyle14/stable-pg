package io.stablepg.event

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 설계 7.2의 이벤트 형식. Kafka 메시지 값은 이 객체의 JSON이고, 메시지 키는 aggregateKey다.
 * occurredAt은 outbox에 기록한 시각이며 KST 오프셋(+09:00)을 붙여 쓴다.
 */
data class EventEnvelope(
    val eventId: String,
    val type: String,
    val occurredAt: String,
    val aggregateKey: String,
    val payload: JsonNode,
) {
    fun eventType(): EventType = EventType.fromWireName(type)

    fun toJson(mapper: ObjectMapper): String = mapper.writeValueAsString(this)

    companion object {
        private val DISPLAY_ZONE: ZoneId = ZoneId.of("Asia/Seoul")

        fun of(eventId: String, type: EventType, occurredAt: Instant, aggregateKey: String, payload: JsonNode) =
            EventEnvelope(
                eventId = eventId,
                type = type.wireName,
                occurredAt = display(occurredAt),
                aggregateKey = aggregateKey,
                payload = payload,
            )

        /** 이벤트에 넣는 시각 표기. KST 오프셋을 붙인다. */
        fun display(instant: Instant): String = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(instant.atZone(DISPLAY_ZONE).toOffsetDateTime())

        fun parse(json: String, mapper: ObjectMapper): EventEnvelope = mapper.readValue(json, EventEnvelope::class.java)
    }
}
