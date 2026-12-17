package io.stablepg.stat

import com.fasterxml.jackson.databind.JsonNode
import io.stablepg.event.EventConsumerSupport
import io.stablepg.event.EventEnvelope
import io.stablepg.event.EventType
import io.stablepg.event.IdempotentEventConsumer
import io.stablepg.event.Topics
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.kafka.support.Acknowledgment
import org.springframework.stereotype.Component
import java.math.BigInteger
import java.time.Clock
import java.time.LocalDate
import java.time.OffsetDateTime

/**
 * stat-aggregator 컨슈머(설계 7.4, 9.6). 오늘(KST)의 집계를 결제·환불 이벤트로 증분 갱신한다.
 *
 * - payment.approved: 승인일에 건수, 금액, 수수료를 더한다.
 * - refund.completed: 완료일에 건수와 금액을 더하고 환급 수수료를 뺀다.
 * - payment.reverted: 승인일에 더했던 값을 뺀다.
 *
 * 지난 날의 이벤트는 반영하지 않는다. 지난 날은 dailyStatJob이 원장 기준으로 확정하므로, 늦게 온 이벤트(재시도, DLQ 재처리,
 * 처음 배포할 때 Kafka에 남은 과거 이벤트)를 더하면 확정한 값에 두 번 들어간다.
 */
@Component
internal class StatAggregatorConsumer(
    support: EventConsumerSupport,
    private val store: DailyStatStore,
    private val clock: Clock,
) : IdempotentEventConsumer(GROUP, support) {

    @KafkaListener(topics = [Topics.PAYMENT], groupId = GROUP, autoStartup = "\${stablepg.consumers.auto-startup:true}")
    fun onMessage(record: ConsumerRecord<String, String>, ack: Acknowledgment) {
        consume(record, ack)
    }

    override fun handle(event: EventEnvelope) {
        val p = event.payload
        when (event.eventType()) {
            EventType.PAYMENT_APPROVED -> add(
                event, "approvedAt",
                StatTotals(approvedCount = 1, approvedAmount = amount(p, "amount"), fee = amount(p, "feeAmount")),
            )
            EventType.REFUND_COMPLETED -> add(
                event, "completedAt",
                StatTotals(refundedCount = 1, refundedAmount = amount(p, "amount"), fee = -amount(p, "feeRefund")),
            )
            EventType.PAYMENT_REVERTED -> add(
                event, "approvedAt",
                StatTotals(approvedCount = -1, approvedAmount = -amount(p, "amount"), fee = -amount(p, "feeAmount")),
            )
            else -> Unit
        }
    }

    private fun add(event: EventEnvelope, timeField: String, delta: StatTotals) {
        // 업무 시각이 없는 이전 형식의 이벤트는 기록 시각으로 본다. 차이는 dailyStatJob이 바로잡는다.
        val at = event.payload.path(timeField).asText("").ifEmpty { event.occurredAt }
        val date = OffsetDateTime.parse(at).atZoneSameInstant(DefaultDailyStatService.KST).toLocalDate()
        if (date.isBefore(LocalDate.now(clock.withZone(DefaultDailyStatService.KST)))) return
        store.add(date, event.payload.required("merchantId").asLong(), delta)
    }

    /** 금액 항목. 이전 형식의 이벤트에 없는 항목은 0으로 본다. */
    private fun amount(payload: JsonNode, field: String): BigInteger = BigInteger(payload.path(field).asText("0").ifEmpty { "0" })

    companion object {
        const val GROUP = "stat-aggregator"
    }
}
