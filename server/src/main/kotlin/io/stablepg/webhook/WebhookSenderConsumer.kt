package io.stablepg.webhook

import io.stablepg.event.EventConsumerSupport
import io.stablepg.event.EventEnvelope
import io.stablepg.event.IdempotentEventConsumer
import io.stablepg.event.Topics
import io.stablepg.merchant.MerchantService
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.kafka.support.Acknowledgment
import org.springframework.stereotype.Component

/**
 * webhook-sender 컨슈머(설계 7.4). 웹훅으로 알릴 이벤트를 받으면 webhook_delivery 행만 만든다.
 * HTTP 전송은 [WebhookWorker]가 트랜잭션 밖에서 한다. 웹훅 주소가 없는 가맹점은 행을 만들지 않는다.
 * 주소는 행을 만들 때 값으로 고정한다. 이후 주소를 바꾸면 새 이벤트부터 적용된다.
 */
@Component
internal class WebhookSenderConsumer(
    support: EventConsumerSupport,
    private val merchants: MerchantService,
    private val deliveries: WebhookDeliveryStore,
) : IdempotentEventConsumer(GROUP, support) {

    @KafkaListener(topics = [Topics.PAYMENT, Topics.SETTLEMENT], groupId = GROUP, autoStartup = "\${stablepg.consumers.auto-startup:true}")
    fun onMessage(record: ConsumerRecord<String, String>, ack: Acknowledgment) {
        consume(record, ack)
    }

    override fun handle(event: EventEnvelope) {
        if (!WebhookMessage.supports(event.eventType())) return
        val merchantId = event.payload.required("merchantId").asLong()
        val merchant = merchants.findById(merchantId) ?: throw IllegalStateException("이벤트의 가맹점이 없습니다: $merchantId")
        val url = merchant.webhookUrl?.takeIf { it.isNotBlank() } ?: return
        deliveries.create(merchantId, event.eventId, url)
    }

    companion object {
        const val GROUP = "webhook-sender"
    }
}
