package io.stablepg.settlement

import io.stablepg.event.EventConsumerSupport
import io.stablepg.event.EventEnvelope
import io.stablepg.event.EventType
import io.stablepg.event.IdempotentEventConsumer
import io.stablepg.event.Topics
import io.stablepg.merchant.MerchantService
import io.stablepg.reconciliation.MismatchService
import io.stablepg.reconciliation.MismatchStatus
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.kafka.support.Acknowledgment
import org.springframework.stereotype.Component

/**
 * settlement-holder 컨슈머(설계 7.4, STL-09).
 *
 * SETTLEMENT_AUTO_HOLD가 켜져 있으면 mismatch.opened를 받았을 때 그 가맹점의 정산 보류 플래그를 켠다.
 * 이후 확정되는 정산이 HELD가 되고, 이미 확정·지급 중인 정산은 그대로다(설계 9.4).
 * - 가맹점을 모르는 불일치(미감지 입금 등)는 건너뛴다.
 * - 이벤트가 늦게 와서 그 사이 불일치가 해결됐으면 건너뛴다.
 * - 보류 해제는 자동으로 하지 않는다. 불일치를 해결한 뒤 운영자가 해제를 요청하고 승인자가 승인한다(설계 9.4).
 *
 * 플래그 변경은 processed_event 기록과 같은 트랜잭션에서 한다.
 */
@Component
internal class SettlementHolderConsumer(
    support: EventConsumerSupport,
    private val merchants: MerchantService,
    private val mismatches: MismatchService,
    @Value("\${stablepg.settlement.auto-hold}") private val autoHold: Boolean,
) : IdempotentEventConsumer(GROUP, support) {
    private val log = LoggerFactory.getLogger(javaClass)

    @KafkaListener(topics = [Topics.RECON], groupId = GROUP, autoStartup = "\${stablepg.consumers.auto-startup:true}")
    fun onMessage(record: ConsumerRecord<String, String>, ack: Acknowledgment) {
        consume(record, ack)
    }

    override fun handle(event: EventEnvelope) {
        if (!autoHold || event.eventType() != EventType.MISMATCH_OPENED) return
        val payload = event.payload
        val merchantId = payload.path("merchantId").takeIf { it.isNumber }?.asLong() ?: return
        val mismatchId = payload.required("mismatchId").asLong()
        val mismatch = mismatches.find(mismatchId) ?: throw IllegalStateException("불일치를 찾지 못했습니다: mismatchId=$mismatchId")
        if (mismatch.status !in UNRESOLVED) return
        val merchant = merchants.findById(merchantId) ?: throw IllegalStateException("가맹점을 찾지 못했습니다: merchantId=$merchantId")
        if (merchant.settlementHold) return
        merchants.setSettlementHold(merchantId, true)
        log.info("미해결 불일치로 정산을 보류했습니다: merchantId={} mismatchId={} type={}", merchantId, mismatchId, mismatch.type)
    }

    companion object {
        const val GROUP = "settlement-holder"
        private val UNRESOLVED = setOf(MismatchStatus.OPEN, MismatchStatus.INVESTIGATING)
    }
}
