package io.stablepg.event

import com.fasterxml.jackson.databind.ObjectMapper
import io.stablepg.admin.AdminAccountService
import io.stablepg.admin.AdminPrincipal
import io.stablepg.admin.AdminRole
import io.stablepg.admin.AuditLogService
import io.stablepg.common.Ulid
import io.stablepg.common.error.StablePgException
import io.stablepg.merchant.MerchantService
import io.stablepg.merchant.NewMerchant
import io.stablepg.payment.CreatePaymentCommand
import io.stablepg.payment.PaymentService
import io.stablepg.payment.PaymentStatus
import io.stablepg.payment.PaymentStatusService
import io.stablepg.payment.Actor
import io.stablepg.support.AdminApi
import io.stablepg.support.IntegrationTestSupport
import org.apache.kafka.clients.admin.AdminClient
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.AlterConfigOp
import org.apache.kafka.clients.admin.ConfigEntry
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.config.ConfigResource
import org.apache.kafka.common.serialization.StringDeserializer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.doCallRealMethod
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.ArgumentMatchers.anyList
import org.mockito.ArgumentMatchers.any
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.kafka.core.ConsumerFactory
import org.springframework.kafka.core.KafkaAdmin
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.support.KafkaHeaders
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigInteger
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture

// 끝나면 컨텍스트를 닫아 테스트 컨슈머를 멈춘다. 남겨 두면 뒤이은 체인 테스트의 이벤트마다 분개를 남겨 대사 테스트의 원장 잔액에 섞인다.
@DirtiesContext
@Import(TestLedgerConsumerConfig::class)
class EventPipelineIntegrationTest : IntegrationTestSupport() {

    @Autowired lateinit var recorder: EventRecorder
    @Autowired internal lateinit var relay: OutboxRelay
    @MockitoSpyBean internal lateinit var outboxStore: OutboxStore
    @Autowired lateinit var consumer: TestLedgerConsumer
    @Autowired lateinit var kafkaTemplate: KafkaTemplate<String, String>
    @Autowired lateinit var kafkaAdmin: KafkaAdmin
    @Autowired lateinit var mapper: ObjectMapper
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var transactionManager: PlatformTransactionManager
    @Autowired lateinit var merchants: MerchantService
    @Autowired internal lateinit var payments: PaymentService
    @Autowired lateinit var statusService: PaymentStatusService

    @Autowired lateinit var rest: TestRestTemplate
    @Autowired lateinit var accounts: AdminAccountService
    @Autowired lateinit var consumerFactory: ConsumerFactory<String, String>
    @Autowired lateinit var audit: AuditLogService

    private val tx by lazy { TransactionTemplate(transactionManager) }

    /**
     * 다른 테스트 클래스(체인 테스트 등)가 남긴 미발행 outbox 행은 이 클래스의 검증 대상이 아니다.
     * 그대로 두면 drainOutbox가 함께 발행하고 테스트 컨슈머가 분개를 남겨, 뒤이은 원장 테스트의 잔액 변화량과 섞인다.
     */
    @BeforeEach
    fun isolateOutbox() {
        consumer.awaitReady()
        jdbc.update("UPDATE outbox_event SET published_at = UTC_TIMESTAMP(6) WHERE published_at IS NULL")
    }

    @Test
    fun `TC-EVT-01 상태 변경 트랜잭션이 중간에 실패하면 상태는 그대로이고 outbox 행도 남지 않는다`() {
        val merchant = merchants.register(NewMerchant("이벤트 가맹점", 100, "0x" + "c3".repeat(20))).merchant
        val payment = payments.create(merchant, Ulid.next(), CreatePaymentCommand("EVT01-" + Ulid.next(), BigInteger.valueOf(25_000_000)))
        var eventId: String? = null

        assertThatThrownBy {
            tx.executeWithoutResult {
                assertThat(statusService.changeStatus(payment.id, PaymentStatus.REQUESTED, PaymentStatus.CANCELED, "TC-EVT-01", Actor.System)).isTrue()
                eventId = recorder.record(EventType.PAYMENT_CANCELED, payment.paymentKey, mapOf("merchantId" to merchant.id))
                throw IllegalStateException("상태 변경 뒤 실패")
            }
        }.isInstanceOf(IllegalStateException::class.java)

        assertThat(eventId).isNotNull()
        assertThat(jdbc.queryForObject("SELECT status FROM payment WHERE id = ?", String::class.java, payment.id)).isEqualTo("REQUESTED")
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payment_status_history WHERE payment_id = ?", Int::class.java, payment.id)).isEqualTo(1)
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE event_id = ?", Int::class.java, eventId)).isZero()
    }

    @Test
    fun `TC-EVT-01 트랜잭션 밖에서는 이벤트를 기록할 수 없다`() {
        assertThatThrownBy { recorder.record(EventType.PAYMENT_CANCELED, "key", mapOf("a" to 1)) }
            .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException::class.java)
    }

    @Test
    fun `TC-EVT-02 발행 직후 published_at 갱신 전에 중단되면 다시 발행되고 컨슈머 반영은 1회다`() {
        val eventId = tx.execute { recorder.record(EventType.TRANSFER_CONFIRMED, "0x" + "d4".repeat(20), mapOf("amount" to "1000000")) }!!

        doThrow(IllegalStateException("published_at 갱신 전 중단")).`when`(outboxStore).markPublished(anyList(), any(Instant::class.java) ?: Instant.EPOCH)
        // @Repository의 예외 변환을 거쳐 나오므로 원인 메시지로 확인한다.
        assertThatThrownBy { relay.relayOnce() }.hasRootCauseMessage("published_at 갱신 전 중단")
        assertThat(publishedAt(eventId)).isNull()

        doCallRealMethod().`when`(outboxStore).markPublished(anyList(), any(Instant::class.java) ?: Instant.EPOCH)
        drainOutbox()
        assertThat(publishedAt(eventId)).isNotNull()

        await("두 번 발행된 이벤트를 두 번 받음") { consumer.deliveriesOf(eventId).size >= 2 }
        await("반영 기록") { processedCount(eventId) == 1 }
        assertThat(consumer.deliveriesOf(eventId)).hasSize(2)
        assertThat(consumer.appliedRefs[eventId]).hasSize(1)
        assertThat(journalCount(consumer.appliedRefs.getValue(eventId))).isEqualTo(1)
    }

    @Test
    fun `TC-EVT-03 같은 eventId의 입금 확정 이벤트를 3회 발행하면 분개 1묶음과 processed_event 1행만 남는다`() {
        val eventId = UUID.randomUUID().toString()
        val address = "0x" + "e5".repeat(20)
        val json = EventEnvelope.of(eventId, EventType.TRANSFER_CONFIRMED, Instant.now(), address, mapper.valueToTree(mapOf("amount" to "1000000"))).toJson(mapper)
        repeat(3) { kafkaTemplate.send(ProducerRecord(Topics.CHAIN_TRANSFER, address, json)).get() }

        await("3회 수신") { consumer.deliveriesOf(eventId).size >= 3 }
        assertThat(consumer.deliveriesOf(eventId)).hasSize(3)
        assertThat(processedCount(eventId)).isEqualTo(1)
        assertThat(consumer.appliedRefs[eventId]).hasSize(1)
        assertThat(journalCount(consumer.appliedRefs.getValue(eventId))).isEqualTo(1)
    }

    @Test
    fun `TC-EVT-04 한 결제의 승인과 환불 이벤트는 같은 파티션에 발행 순서대로 수신된다`() {
        // 같은 Kafka를 쓰는 업무 컨슈머(sweep-requester, webhook-sender)도 이 이벤트를 받으므로 실제 결제와 가맹점을 가리키게 한다.
        val merchant = merchants.register(NewMerchant("순서 가맹점", 100, "0x" + "c4".repeat(20))).merchant
        val paymentKey = payments.create(merchant, Ulid.next(), CreatePaymentCommand("EVT04-" + Ulid.next(), BigInteger.valueOf(25_000_000))).paymentKey
        val approved = tx.execute {
            recorder.record(EventType.PAYMENT_APPROVED, paymentKey, mapOf("merchantId" to merchant.id, "paymentKey" to paymentKey, "amount" to "25000000"))
        }!!
        val refund = tx.execute { recorder.record(EventType.REFUND_ACCEPTED, paymentKey, mapOf("refundAmount" to "1000000")) }!!
        drainOutbox()

        await("두 이벤트 수신") { consumer.deliveriesOf(approved).isNotEmpty() && consumer.deliveriesOf(refund).isNotEmpty() }
        val a = consumer.deliveriesOf(approved).first()
        val r = consumer.deliveriesOf(refund).first()
        assertThat(a.topic).isEqualTo(Topics.PAYMENT)
        assertThat(r.topic).isEqualTo(Topics.PAYMENT)
        assertThat(r.partition).isEqualTo(a.partition)
        assertThat(r.offset).isGreaterThan(a.offset)
        assertThat(consumer.deliveries.indexOf(r)).isGreaterThan(consumer.deliveries.indexOf(a))
    }

    @Test
    fun `TC-EVT-05 항상 실패하는 이벤트는 3회 재시도 후 DLQ에 1건 가고 뒤따르는 이벤트는 정상 처리된다`() {
        val paymentKey = Ulid.next()
        // 업무 컨슈머가 처리하지 않는 유형을 써서, DLQ에는 테스트 컨슈머가 보낸 1건만 남게 한다.
        val failing = tx.execute { recorder.record(EventType.PAYMENT_CANCELED, paymentKey, mapOf("fail" to true)) }!!
        val following = tx.execute { recorder.record(EventType.PAYMENT_CANCELED, paymentKey, mapOf("fail" to false)) }!!
        drainOutbox()

        await("뒤따르는 이벤트 반영", Duration.ofSeconds(90)) { processedCount(following) == 1 }

        // 최초 1회와 재시도 3회
        assertThat(consumer.deliveriesOf(failing)).hasSize(4)
        assertThat(processedCount(failing)).isZero()
        assertThat(consumer.appliedRefs[following]).hasSize(1)

        val failedPartition = consumer.deliveriesOf(failing).first().partition
        val dlq = readAll(Topics.dlqOf(Topics.PAYMENT)).filter { it.value().contains(failing) }
        assertThat(dlq).hasSize(1)
        assertThat(dlq.single().partition()).isEqualTo(failedPartition)
        assertThat(dlq.single().key()).isEqualTo(paymentKey)

        // 실패 레코드와 뒤 레코드의 오프셋이 모두 커밋되어 다시 받지 않는다.
        val followingOffset = consumer.deliveriesOf(following).single().offset
        await("오프셋 커밋") { committedOffset(TopicPartition(Topics.PAYMENT, failedPartition)) == followingOffset + 1 }
    }

    @Test
    fun `EVT-05 DLQ 토픽은 30일 보관하고, 이미 다른 값으로 만들어진 토픽도 기동할 때 맞춘다`() {
        val dlq = Topics.ALL.map { ConfigResource(ConfigResource.Type.TOPIC, Topics.dlqOf(it)) }
        val source = ConfigResource(ConfigResource.Type.TOPIC, Topics.PAYMENT)
        val thirtyDays = Duration.ofDays(30).toMillis().toString()
        AdminClient.create(mapOf(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to kafka.bootstrapServers)).use { client ->
            fun retention(r: ConfigResource) = client.describeConfigs(listOf(r)).all().get().getValue(r).get("retention.ms")
            dlq.forEach { assertThat(retention(it).value()).isEqualTo(thirtyDays) }
            assertThat(retention(source).isDefault).isTrue()

            // 이 설정이 생기기 전에 만들어진 토픽처럼 되돌린 뒤 다시 초기화한다.
            val old = AlterConfigOp(ConfigEntry("retention.ms", Duration.ofDays(7).toMillis().toString()), AlterConfigOp.OpType.SET)
            client.incrementalAlterConfigs(mapOf(dlq.first() to listOf(old))).all().get()
            await("보관 기간 되돌림") { retention(dlq.first()).value() != thirtyDays }
            assertThat(kafkaAdmin.initialize()).isTrue()
            await("보관 기간 맞춤") { retention(dlq.first()).value() == thirtyDays }
        }
    }

    @Test
    fun `TC-EVT-06 DLQ의 이벤트를 원인을 고친 뒤 재처리하면 같은 eventId로 다시 처리되어 반영 1회이고 목록에서 빠진다`() {
        val api = AdminApi(rest, accounts)
        val admin = api.newAdmin(AdminRole.OPERATOR)
        fun listed(id: String) = api.read(api.get(admin.token, "/admin/v1/dlq?limit=200"))["items"].filter { it["eventId"].asText() == id }

        val paymentKey = Ulid.next()
        val eventId = tx.execute {
            recorder.record(EventType.PAYMENT_CANCELED, paymentKey, mapOf("memo" to "dlq")).also { consumer.broken += it }
        }!!
        // 본문을 읽을 수 없는 레코드도 목록에는 나온다. 재처리할 eventId가 없다. 업무 컨슈머가 다시 실패하지 않게 DLQ에 바로 넣는다.
        val unreadable = "not-json-" + Ulid.next()
        kafkaTemplate.send(ProducerRecord(Topics.dlqOf(Topics.PAYMENT), paymentKey, unreadable)).get()
        drainOutbox()
        await("DLQ 목록에 표시", Duration.ofSeconds(90)) { listed(eventId).isNotEmpty() }

        val item = listed(eventId).single()
        assertThat(item["type"].asText()).isEqualTo("payment.canceled")
        assertThat(item["topic"].asText()).isEqualTo(Topics.PAYMENT)
        assertThat(item["aggregateKey"].asText()).isEqualTo(paymentKey)
        assertThat(item["consumerGroup"].asText()).isEqualTo(TestLedgerConsumer.GROUP)
        assertThat(item["error"].asText()).startsWith("IllegalStateException: 테스트 컨슈머가 의도적으로 실패합니다")
        val items = api.read(api.get(admin.token, "/admin/v1/dlq?limit=200"))["items"]
        assertThat(items.single { it["body"].asText() == unreadable }["eventId"].isNull).isTrue()

        // 커서로 한 건씩 넘겨도 빠지거나 겹치지 않는다.
        val paged = mutableListOf<String>()
        var cursor = ""
        do {
            val page = api.read(api.get(admin.token, "/admin/v1/dlq?limit=1&cursor=$cursor"))
            page["items"].forEach { paged += it["position"].asText() }
            cursor = page["nextCursor"].asText("null")
        } while (cursor != "null")
        // 그 사이 다른 테스트의 컨슈머가 DLQ에 새로 보낸 레코드는 뺀다.
        assertThat(paged).doesNotHaveDuplicates()
        val known = items.map { it["position"].asText() }
        assertThat(paged.filter { it in known }).containsExactlyElementsOf(known)

        // 원인을 고친 뒤 재처리한다.
        assertThat(processedCount(eventId)).isZero()
        val before = consumer.deliveriesOf(eventId).size
        consumer.broken -= eventId
        val response = api.post(admin.token, "/admin/v1/dlq/$eventId/reprocess")
        assertThat(response.statusCode.value()).isEqualTo(200)
        assertThat(api.read(response)["topic"].asText()).isEqualTo(Topics.PAYMENT)

        await("재처리 반영") { processedCount(eventId) == 1 }
        assertThat(consumer.deliveriesOf(eventId)).hasSize(before + 1)
        assertThat(consumer.deliveriesOf(eventId).map { it.partition }.distinct()).hasSize(1)
        assertThat(consumer.appliedRefs[eventId]).hasSize(1)
        assertThat(journalCount(consumer.appliedRefs.getValue(eventId))).isEqualTo(1)
        assertThat(listed(eventId)).isEmpty()

        // 이미 처리한 이벤트는 다시 재처리할 수 없다.
        assertThat(api.post(admin.token, "/admin/v1/dlq/$eventId/reprocess").statusCode.value()).isEqualTo(404)
        val audited = jdbc.queryForMap("SELECT target_type, target_id, after_json FROM audit_log WHERE actor_id = ? AND action = 'DLQ_REPROCESS'", admin.id)
        assertThat(audited["target_type"]).isEqualTo("EVENT")
        assertThat(audited["target_id"]).isEqualTo(jdbc.queryForObject("SELECT id FROM outbox_event WHERE event_id = ?", Long::class.java, eventId))
        assertThat(audited["after_json"].toString()).contains(eventId, TestLedgerConsumer.GROUP)
    }

    @Test
    fun `TC-EVT-06 재처리 발행의 결과를 받지 못해도 누가 무엇을 재처리했는지 감사 로그에 남는다`() {
        val session = AdminApi(rest, accounts).newAdmin(AdminRole.OPERATOR)
        val admin = AdminPrincipal(session.id, session.loginId, AdminRole.OPERATOR)
        val eventId = UUID.randomUUID().toString()
        val key = Ulid.next()
        val body = EventEnvelope.of(eventId, EventType.PAYMENT_CANCELED, Instant.now(), key, mapper.createObjectNode()).toJson(mapper)
        val dead = ProducerRecord(Topics.dlqOf(Topics.PAYMENT), key, body)
        dead.headers().add(KafkaHeaders.DLT_ORIGINAL_CONSUMER_GROUP, TestLedgerConsumer.GROUP.toByteArray())
        kafkaTemplate.send(dead).get()

        @Suppress("UNCHECKED_CAST")
        val broken = mock(KafkaTemplate::class.java) { CompletableFuture.failedFuture<Any>(org.apache.kafka.common.errors.TimeoutException("응답 없음")) }
            as KafkaTemplate<String, String>
        val service = DeadLetterService(consumerFactory, broken, jdbc, mapper, audit, transactionManager)

        assertThatThrownBy { service.reprocess(eventId, admin) }
            .isInstanceOf(StablePgException::class.java).hasMessageContaining("확인할 수 없습니다")
        val after = jdbc.queryForObject("SELECT after_json FROM audit_log WHERE actor_id = ? AND action = 'DLQ_REPROCESS'", String::class.java, admin.id)
        assertThat(after).contains(eventId, TestLedgerConsumer.GROUP)
    }

    private fun drainOutbox() {
        while (relay.relayOnce() > 0) Unit
    }

    private fun publishedAt(eventId: String): Any? =
        jdbc.queryForObject("SELECT published_at FROM outbox_event WHERE event_id = ?", Any::class.java, eventId)

    private fun processedCount(eventId: String): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM processed_event WHERE consumer_group = ? AND event_id = ?",
        Int::class.java,
        TestLedgerConsumer.GROUP,
        eventId,
    )!!

    private fun journalCount(refIds: List<Long>): Int = refIds.sumOf {
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM ledger_txn WHERE txn_type = 'SUSPENSE_RECEIVED' AND ref_type = 'MISMATCH' AND ref_id = ?",
            Int::class.java,
            it,
        )!!
    }

    private fun readAll(topic: String): List<org.apache.kafka.clients.consumer.ConsumerRecord<String, String>> {
        val props = mapOf(
            ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG to kafka.bootstrapServers,
            ConsumerConfig.GROUP_ID_CONFIG to "dlq-reader-" + UUID.randomUUID(),
            ConsumerConfig.AUTO_OFFSET_RESET_CONFIG to "earliest",
        )
        KafkaConsumer(props, StringDeserializer(), StringDeserializer()).use { c ->
            c.subscribe(listOf(topic))
            val out = mutableListOf<org.apache.kafka.clients.consumer.ConsumerRecord<String, String>>()
            val deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos()
            while (System.nanoTime() < deadline) {
                c.poll(Duration.ofMillis(500)).forEach { out += it }
                if (out.isNotEmpty() && c.assignment().isNotEmpty()) {
                    val end = c.endOffsets(c.assignment())
                    if (c.assignment().all { c.position(it) >= end.getValue(it) }) break
                }
            }
            return out
        }
    }

    private fun committedOffset(tp: TopicPartition): Long? =
        AdminClient.create(mapOf(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to kafka.bootstrapServers)).use { admin ->
            admin.listConsumerGroupOffsets(TestLedgerConsumer.GROUP).partitionsToOffsetAndMetadata().get()[tp]?.offset()
        }

    private fun await(what: String, timeout: Duration = Duration.ofSeconds(30), condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(200)
        }
        throw AssertionError("시간 안에 충족되지 않았습니다: $what")
    }
}
