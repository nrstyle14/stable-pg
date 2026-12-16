package io.stablepg.webhook

import com.fasterxml.jackson.databind.ObjectMapper
import io.stablepg.event.EventEnvelope
import io.stablepg.event.EventType

/**
 * 가맹점에 보내는 웹훅 본문(설계 6.3). eventId, type, occurredAt과 유형별 주요 본문(payload)으로 이루어진다.
 * payload에는 설계 6.3 표의 항목만 넣는다. 가맹점 ID, 수수료처럼 내부에서만 쓰는 항목은 보내지 않는다.
 * 같은 이벤트면 재시도해도 본문이 한 바이트도 달라지지 않는다.
 */
internal object WebhookMessage {
    private val FIELDS: Map<EventType, List<String>> = mapOf(
        EventType.PAYMENT_APPROVED to listOf("paymentKey", "orderNo", "amount", "txHash", "approvedAt"),
        EventType.PAYMENT_EXPIRED to listOf("paymentKey", "orderNo"),
        EventType.REFUND_COMPLETED to listOf("refundKey", "paymentKey", "amount", "txHash"),
        EventType.REFUND_FAILED to listOf("refundKey", "paymentKey", "amount"),
        EventType.SETTLEMENT_PAID to listOf("settlementId", "settleDate", "payoutAmount", "txHash"),
    )

    /** 웹훅으로 알리는 이벤트인지. */
    fun supports(type: EventType): Boolean = type in FIELDS

    fun body(event: EventEnvelope, mapper: ObjectMapper): ByteArray {
        val fields = FIELDS[event.eventType()] ?: throw IllegalArgumentException("웹훅으로 보내지 않는 이벤트입니다: ${event.type}")
        return mapper.writeValueAsBytes(
            linkedMapOf(
                "eventId" to event.eventId,
                "type" to event.type,
                "occurredAt" to event.occurredAt,
                "payload" to fields.filter(event.payload::has).associateWith(event.payload::get),
            ),
        )
    }
}
