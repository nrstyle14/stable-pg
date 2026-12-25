package io.stablepg.event

import io.stablepg.ledger.Journals
import io.stablepg.ledger.LedgerService
import org.apache.kafka.clients.consumer.Consumer
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.common.TopicPartition
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.kafka.config.ContainerPostProcessor
import org.springframework.kafka.listener.AbstractMessageListenerContainer
import org.springframework.kafka.listener.ConsumerAwareRebalanceListener
import org.springframework.kafka.support.Acknowledgment
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.math.BigInteger
import java.security.SecureRandom
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 받은 레코드 하나. 재시도도 한 번씩 남는다. */
data class Delivery(val eventId: String, val type: String, val topic: String, val partition: Int, val offset: Long)

/**
 * 멱등 컨슈머 기반을 검증하는 테스트 컨슈머. 실제 업무 컨슈머가 아니다.
 *
 * 처리할 때마다 무작위 원인 번호로 미확인 입금 분개를 하나 남긴다. 원장의 (분개 이름, 원인) 유일 제약이
 * 중복을 막지 못하게 해서, 컨슈머의 중복 제거가 실패하면 분개가 두 묶음 이상 생기도록 한다.
 * payload의 fail이 true인 이벤트는 항상 실패한다.
 *
 * 같은 Kafka에는 앞서 실행된 테스트 클래스들이 발행한 이벤트가 쌓여 있다. 처음부터 읽으면 그것을 모두 처리하느라
 * 이 클래스의 이벤트가 늦게 도착하므로, 처음 파티션을 배정받을 때 끝 오프셋으로 옮기고 위치를 확정한 뒤 [awaitReady]를 연다.
 */
class TestLedgerConsumer(private val support: EventConsumerSupport, private val ledger: LedgerService) :
    IdempotentEventConsumer(GROUP, support) {

    val deliveries = CopyOnWriteArrayList<Delivery>()

    /** eventId별로 커밋된 처리에서 남긴 분개 원인 번호. */
    val appliedRefs = ConcurrentHashMap<String, MutableList<Long>>()

    /** 여기에 든 eventId는 처리에 실패한다. 빼면 원인을 고친 것과 같다(TC-EVT-06). */
    val broken: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val random = SecureRandom()

    private val ready = CountDownLatch(1)

    /** 첫 배정 때 끝 오프셋으로 옮긴다. 그 뒤 재배정은 커밋된 오프셋에서 이어 읽어야 하므로 옮기지 않는다. */
    val rebalanceListener = object : ConsumerAwareRebalanceListener {
        override fun onPartitionsAssigned(consumer: Consumer<*, *>, partitions: Collection<TopicPartition>) {
            if (ready.count == 0L || partitions.isEmpty()) return
            consumer.seekToEnd(partitions)
            // seekToEnd는 다음 poll까지 미뤄지므로 여기서 위치를 확정해, 준비 신호 뒤에 발행된 이벤트를 건너뛰지 않게 한다.
            partitions.forEach { consumer.position(it, Duration.ofSeconds(10)) }
            ready.countDown()
        }
    }

    /** 컨슈머가 파티션을 배정받고 끝 오프셋에 자리 잡을 때까지 기다린다. */
    fun awaitReady(timeout: Duration = Duration.ofSeconds(60)) {
        check(ready.await(timeout.toMillis(), TimeUnit.MILLISECONDS)) { "테스트 컨슈머가 시간 안에 파티션을 배정받지 못했습니다" }
    }

    @KafkaListener(
        topics = [Topics.PAYMENT, Topics.CHAIN_TRANSFER],
        groupId = GROUP,
        containerPostProcessor = "testLedgerConsumerContainerPostProcessor",
    )
    fun onMessage(record: ConsumerRecord<String, String>, ack: Acknowledgment) {
        val event = EventEnvelope.parse(record.value(), support.mapper)
        deliveries += Delivery(event.eventId, event.type, record.topic(), record.partition(), record.offset())
        consume(record, ack)
    }

    override fun handle(event: EventEnvelope) {
        if (event.payload.path("fail").asBoolean(false) || event.eventId in broken) {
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

    @Bean
    fun testLedgerConsumerContainerPostProcessor(consumer: ObjectProvider<TestLedgerConsumer>) =
        // 리스너 등록이 컨슈머 빈 생성 중에 이 빈을 찾으므로, 컨슈머는 컨테이너를 만들 때 늦게 꺼낸다.
        ContainerPostProcessor<String, String, AbstractMessageListenerContainer<String, String>> { container ->
            container.containerProperties.setConsumerRebalanceListener(consumer.getObject().rebalanceListener)
        }
}
