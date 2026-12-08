package io.stablepg.event

import io.stablepg.ledger.Journals
import io.stablepg.ledger.LedgerService
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.kafka.support.Acknowledgment
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.math.BigInteger
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** 받은 레코드 하나. 재시도도 한 번씩 남는다. */
data class Delivery(val eventId: String, val type: String, val topic: String, val partition: Int, val offset: Long)

/**
 * 멱등 컨슈머 기반을 검증하는 테스트 컨슈머. 실제 업무 컨슈머가 아니다.
 *
 * 처리할 때마다 무작위 원인 번호로 미확인 입금 분개를 하나 남긴다. 원장의 (분개 이름, 원인) 유일 제약이
 * 중복을 막지 못하게 해서, 컨슈머의 중복 제거가 실패하면 분개가 두 묶음 이상 생기도록 한다.
 * payload의 fail이 true인 이벤트는 항상 실패한다.
 */
class TestLedgerConsumer(private val support: EventConsumerSupport, private val ledger: LedgerService) :
    IdempotentEventConsumer(GROUP, support) {

    val deliveries = CopyOnWriteArrayList<Delivery>()

    /** eventId별로 커밋된 처리에서 남긴 분개 원인 번호. */
    val appliedRefs = ConcurrentHashMap<String, MutableList<Long>>()

    private val random = SecureRandom()

    @KafkaListener(topics = [Topics.PAYMENT, Topics.CHAIN_TRANSFER], groupId = GROUP)
    fun onMessage(record: ConsumerRecord<String, String>, ack: Acknowledgment) {
        val event = EventEnvelope.parse(record.value(), support.mapper)
        deliveries += Delivery(event.eventId, event.type, record.topic(), record.partition(), record.offset())
        consume(record, ack)
    }

    override fun handle(event: EventEnvelope) {
        if (event.payload.path("fail").asBoolean(false)) {
            throw IllegalStateException("테스트 컨슈머가 의도적으로 실패합니다: ${event.eventId}")
        }
        val refId = random.nextLong(1, Long.MAX_VALUE)
        ledger.record(Journals.suspenseReceived(refId, BigInteger.valueOf(1_000_000)))
        TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
            override fun afterCommit() {
                appliedRefs.computeIfAbsent(event.eventId) { CopyOnWriteArrayList() }.add(refId)
            }
        })
    }

    fun deliveriesOf(eventId: String): List<Delivery> = deliveries.filter { it.eventId == eventId }

    companion object {
        const val GROUP = "test-ledger-consumer"
    }
}

@TestConfiguration
class TestLedgerConsumerConfig {
    @Bean
    fun testLedgerConsumer(support: EventConsumerSupport, ledger: LedgerService) = TestLedgerConsumer(support, ledger)
}
