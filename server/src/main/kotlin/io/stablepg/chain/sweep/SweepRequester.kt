package io.stablepg.chain.sweep

import io.stablepg.event.EventConsumerSupport
import io.stablepg.event.EventEnvelope
import io.stablepg.event.EventType
import io.stablepg.event.IdempotentEventConsumer
import io.stablepg.event.Topics
import io.stablepg.payment.DepositAddressDirectory
import io.stablepg.reconciliation.MismatchType
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.slf4j.LoggerFactory
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.kafka.support.Acknowledgment
import org.springframework.stereotype.Component
import java.math.BigInteger

/**
 * sweep-requester 컨슈머(설계 7.4, 8.4 1단계).
 *
 * - payment.approved: 승인된 결제의 입금 주소를 수집 요청한다(CHN-11).
 * - mismatch.opened: 수집 후 다시 들어온 입금(중복·지연 입금 불일치)의 입금 주소를 수집 요청한다(CHN-15).
 *   과다 입금은 승인과 같은 입금이라 승인 수집이 함께 옮기고, 과소 입금은 결제가 아직 입금 대기라 요청하지 않는다.
 *
 * 수집 요청은 processed_event 기록과 같은 트랜잭션에서 만든다. 같은 이벤트를 다시 받아도 요청은 하나다.
 */
@Component
internal class SweepRequesterConsumer(
    support: EventConsumerSupport,
    private val sweeps: SweepService,
    private val deposits: DepositAddressDirectory,
) : IdempotentEventConsumer(GROUP, support) {
    private val log = LoggerFactory.getLogger(javaClass)

    @KafkaListener(topics = [Topics.PAYMENT, Topics.RECON], groupId = GROUP, autoStartup = "\${stablepg.consumers.auto-startup:true}")
    fun onMessage(record: ConsumerRecord<String, String>, ack: Acknowledgment) {
        consume(record, ack)
    }

    override fun handle(event: EventEnvelope) {
        val payload = event.payload
        when (event.eventType()) {
            EventType.PAYMENT_APPROVED -> {
                val paymentKey = payload.required("paymentKey").asText()
                val account = deposits.findByPaymentKey(paymentKey)
                    ?: throw IllegalStateException("승인된 결제를 찾지 못했습니다: paymentKey=$paymentKey")
                sweeps.request(account.paymentId, account.depositAddress, BigInteger(payload.required("amount").asText()))
            }
            EventType.MISMATCH_OPENED -> {
                if (payload.path("type").asText() !in RESWEEP_TYPES) return
                val paymentId = payload.path("paymentId").takeIf { it.isNumber }?.asLong() ?: return
                val account = deposits.findByPaymentId(paymentId)
                    ?: throw IllegalStateException("불일치의 결제를 찾지 못했습니다: paymentId=$paymentId")
                sweeps.request(account.paymentId, account.depositAddress, BigInteger(payload.required("diffAmount").asText()))
                log.info("다시 들어온 입금의 수집을 요청했습니다: mismatchId={} paymentId={}", payload.path("mismatchId").asLong(), paymentId)
            }
            else -> Unit
        }
    }

    companion object {
        const val GROUP = "sweep-requester"

        /** 수집 후 다시 들어온 입금으로 보는 불일치 유형. */
        private val RESWEEP_TYPES = setOf(MismatchType.DUPLICATE_DEPOSIT.name, MismatchType.LATE_DEPOSIT.name)
    }
}
