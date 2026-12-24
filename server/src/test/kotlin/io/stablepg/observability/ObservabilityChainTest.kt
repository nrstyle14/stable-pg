package io.stablepg.observability

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.stablepg.admin.AdminAccountService
import io.stablepg.admin.AdminRole
import io.stablepg.batch.BatchSchedules
import io.stablepg.chain.scanner.ScanLagMonitor
import io.stablepg.chain.scanner.ScannerScheduler
import io.stablepg.chain.sweep.SweepWorker
import io.stablepg.common.Ulid
import io.stablepg.common.metrics.RefreshedMetric
import io.stablepg.common.trace.TraceIdFilter
import io.stablepg.event.EventEnvelope
import io.stablepg.event.EventType
import io.stablepg.event.OutboxRelay
import io.stablepg.event.Topics
import io.stablepg.merchant.IssuedCredentials
import io.stablepg.merchant.MerchantService
import io.stablepg.merchant.NewMerchant
import io.stablepg.reconciliation.MismatchService
import io.stablepg.reconciliation.MismatchType
import io.stablepg.reconciliation.NewMismatch
import io.stablepg.support.AdminApi
import io.stablepg.support.SignedApiClient
import io.stablepg.support.TestKeys
import io.stablepg.support.WebhookReceiver
import io.stablepg.support.WithdrawalChainSupport
import io.stablepg.webhook.WebhookWorker
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.kafka.config.KafkaListenerEndpointRegistry
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 관측성(WP-21). 로컬 EVM 노드에서 결제를 API → 스캐너 → outbox → Kafka → 컨슈머의 실제 경로로 처리하고
 * 로그와 지표 엔드포인트를 확인한다.
 */
@ExtendWith(OutputCaptureExtension::class)
class ObservabilityChainTest : WithdrawalChainSupport() {

    @Autowired lateinit var rest: TestRestTemplate
    @Autowired lateinit var merchants: MerchantService
    @Autowired lateinit var accounts: AdminAccountService
    @Autowired lateinit var mismatches: MismatchService
    @Autowired lateinit var sweepWorker: SweepWorker
    @Autowired lateinit var lagMonitor: ScanLagMonitor
    @Autowired lateinit var schedules: BatchSchedules
    @Autowired lateinit var metrics: List<RefreshedMetric>
    @Autowired lateinit var listeners: KafkaListenerEndpointRegistry
    @Autowired lateinit var kafkaTemplate: KafkaTemplate<String, String>
    @Autowired lateinit var taskScheduler: ThreadPoolTaskScheduler
    @Autowired internal lateinit var webhookWorker: WebhookWorker
    @Autowired internal lateinit var relay: OutboxRelay

    private val json = jacksonObjectMapper()

    private data class LogLine(val traceId: String, val paymentKey: String, val text: String)

    @BeforeEach
    fun setUp() {
        process()
    }

    @Test
    fun `TC-NFR-12 결제 1건의 생성부터 승인까지 API, 스캐너, 컨슈머 로그가 결제 키와 추적 ID로 이어진다`(output: CapturedOutput) {
        val api = SignedApiClient(rest, register())
        val response = api.post("/api/v1/payments", """{"orderNo":"OBS-${Ulid.next()}","amount":"$AMOUNT"}""", mapOf("Idempotency-Key" to Ulid.next()))
        val paymentKey = json.readTree(response.body)["paymentKey"].asText()
        anvil.mint(token, anvil.funder, BigInteger.valueOf(AMOUNT))
        anvil.transfer(token, anvil.funder, json.readTree(response.body)["depositAddress"].asText(), BigInteger.valueOf(AMOUNT))
        scheduledScan()
        anvil.mine(CONFIRMATIONS)
        scheduledScan()
        while (relay.relayOnce() > 0) Unit
        awaitConsumerIdle("payment-matcher", Topics.CHAIN_TRANSFER)
        assertThat(json.readTree(api.get("/api/v1/payments/$paymentKey").body)["status"].asText()).isEqualTo("APPROVED")

        // 결제 키 하나로 전 구간이 검색된다.
        val lines = lines(output).filter { it.paymentKey == paymentKey }
        val created = lines.single { "POST /api/v1/payments 201" in it.text }
        assertThat(created.traceId).isEqualTo(response.headers.getFirst(TraceIdFilter.HEADER))

        // 스캔은 실행마다 추적 ID가 다르고, 이벤트의 eventId가 그 이벤트를 처리한 컨슈머의 추적 ID다.
        val scans = listOf("transfer.detected", "transfer.confirmed").map { type ->
            val scan = lines.single { "전송 기록: type=$type" in it.text }
            assertThat(scan.traceId).hasSize(26)
            val recorded = lines.single { "이벤트 기록: type=$type" in it.text }
            assertThat(recorded.traceId).isEqualTo(scan.traceId)
            val eventId = EVENT_ID.find(recorded.text)!!.groupValues[1]
            assertThat(lines).anyMatch { it.traceId == eventId && "이벤트 처리: group=payment-matcher type=$type" in it.text }
            if (type == "transfer.confirmed") {
                assertThat(lines).anyMatch { it.traceId == eventId && "이벤트 기록: type=payment.approved" in it.text }
            }
            scan.traceId
        }
        assertThat(scans + created.traceId).doesNotHaveDuplicates()
    }

    @Test
    fun `TC-NFR-12 처리가 끝난 스레드에 이전 결제 키가 남지 않는다`(output: CapturedOutput) {
        val api = SignedApiClient(rest, register())
        val paymentKey = createPayment(api)["paymentKey"].asText()
        repeat(30) { rest.getForEntity("/no-such-path", String::class.java) }

        val others = lines(output).filter { "GET /no-such-path 404" in it.text }
        assertThat(others).hasSizeGreaterThanOrEqualTo(30).allMatch { it.paymentKey.isEmpty() }
        assertThat(lines(output)).anyMatch { it.paymentKey == paymentKey }
    }

    @Test
    fun `TC-NFR-12 경로의 결제 키가 형식에 맞지 않으면 로그에 넣지 않는다`(output: CapturedOutput) {
        val api = SignedApiClient(rest, register())
        assertThat(api.get("/api/v1/payments/forged%0Akey").statusCode.value()).isIn(400, 404)

        assertThat(lines(output)).noneMatch { "forged" in it.paymentKey }
        assertThat(output.out.lines()).noneMatch { it.startsWith("key") }
    }

    @Test
    fun `TC-NFR-11 결제, 수집, 환불, 웹훅, 로그인을 거친 실행 로그와 지표에 키와 비밀값이 없다`(output: CapturedOutput) {
        WebhookReceiver().use { receiver ->
            val issued = register(receiver.url)
            val api = SignedApiClient(rest, issued)
            val created = createPayment(api)
            val paymentKey = created["paymentKey"].asText()
            anvil.mint(token, anvil.funder, BigInteger.valueOf(AMOUNT))
            anvil.transfer(token, anvil.funder, created["depositAddress"].asText(), BigInteger.valueOf(AMOUNT))
            anvil.mine(CONFIRMATIONS)
            process()
            sweepWorker.runOnce()
            anvil.mine(CONFIRMATIONS)
            process()
            val refund = api.post("/api/v1/payments/$paymentKey/refunds", """{"amount":"1000","toAddress":"${randomAddress()}","reason":"관측성"}""", mapOf("Idempotency-Key" to Ulid.next()))
            assertThat(refund.statusCode.is2xxSuccessful).isTrue()
            newWorker().runOnce()
            awaitConsumerIdle("webhook-sender", Topics.PAYMENT)
            webhookWorker.runOnce()
            // 잘못된 서명과 없는 키로 실패하는 경로도 지난다.
            SignedApiClient(rest, IssuedCredentials(issued.merchant, issued.apiKey, "wrong")).get("/api/v1/payments/$paymentKey")
            val admin = AdminApi(rest, accounts).newAdmin(AdminRole.OPERATOR)
            refreshMetrics()

            val log = output.all
            // 이 흐름이 실제로 로그를 남겼는지 먼저 본다. 남기지 않았으면 아래 검사는 의미가 없다.
            assertThat(log).contains("수집 트랜잭션을 보냈습니다", "출금 트랜잭션을 서명했습니다", "웹훅 전송:", "서명 불일치", "POST /admin/v1/auth/login 200")

            val secrets = mapOf(
                "입금 시드" to TestKeys.seedHex,
                "릴레이어 개인키" to TestKeys.relayerKeyHex,
                "수탁 지갑 개인키" to TestKeys.vaultKeyHex,
                "API 키" to issued.apiKey,
                "서명 비밀키" to issued.signingSecret,
                "서명 비밀키 암호화 키" to System.getProperty("SIGNING_SECRET_KEK"),
                "백오피스 토큰 서명키" to System.getProperty("ADMIN_JWT_SECRET"),
                "백오피스 토큰" to admin.token,
            )
            val scraped = scrape()
            secrets.forEach { (name, value) ->
                assertThat(log.contains(value, ignoreCase = true)).describedAs("로그의 $name").isFalse()
                assertThat(scraped.contains(value, ignoreCase = true)).describedAs("지표의 $name").isFalse()
            }
            assertThat(scraped).describedAs("지표 라벨에 결제 키를 넣지 않는다").doesNotContain(paymentKey)
        }
    }

    @Test
    fun `TC-NFR-14 지표 6종이 지표 엔드포인트에 노출되고 값이 변한다`() {
        val api = SignedApiClient(rest, register())
        schedules.expirePayments()
        while (relay.relayOnce() > 0) Unit
        refreshMetrics()
        val before = samples()

        // 1. API 응답 시간
        createPayment(api)
        // 2. 체인 처리 지연
        anvil.mine(4)
        // 4. Outbox 미발행 (불일치 등록 이벤트)  6. 미해결 불일치
        openMismatch()
        // 5. 배치 처리 시간: 마지막 실행을 1시간 전에 시작해 진행 중인 것으로 바꾼다.
        val executionId = jdbc.queryForObject("SELECT MAX(JOB_EXECUTION_ID) FROM BATCH_JOB_EXECUTION e JOIN BATCH_JOB_INSTANCE i USING (JOB_INSTANCE_ID) WHERE i.JOB_NAME = 'paymentExpireJob'", Long::class.java)!!
        val endTime = jdbc.queryForObject("SELECT END_TIME FROM BATCH_JOB_EXECUTION WHERE JOB_EXECUTION_ID = ?", LocalDateTime::class.java, executionId)
        jdbc.update("UPDATE BATCH_JOB_EXECUTION SET END_TIME = START_TIME + INTERVAL 90 SECOND WHERE JOB_EXECUTION_ID = ?", executionId)
        // 3. 컨슈머 적체: payment-matcher를 멈추고 3건을 쌓는다. 컨슈머가 멈춘 동안에도 보여야 한다.
        val matcher = listeners.listenerContainers.single { it.groupId == "payment-matcher" }
        stop(matcher::stop, matcher::isRunning)
        try {
            repeat(3) { publishIgnoredTransfer() }
            refreshMetrics()
            val after = samples()

            fun change(name: String) = after.getValue(name) - before.getValue(name)
            val api201 = after.keys.single { it.startsWith("http_server_requests_seconds_count{") && """status="201"""" in it && """uri="/api/v1/payments"""" in it }
            assertThat(after.getValue(api201) - (before[api201] ?: 0.0)).isEqualTo(1.0)
            assertThat(after.keys).anyMatch { it.startsWith("http_server_requests_seconds_bucket{") && """uri="/api/v1/payments"""" in it }
            assertThat(change("stablepg_chain_scan_lag_blocks")).isEqualTo(4.0)
            assertThat(change(LAG)).isEqualTo(3.0)
            assertThat(change("stablepg_outbox_unpublished_events")).isEqualTo(1.0)
            assertThat(change("""stablepg_mismatch_unresolved{type="SETTLEMENT_MISSING"}""")).isEqualTo(1.0)
            assertThat(after.getValue("""stablepg_batch_last_duration_seconds{batch_job="paymentExpireJob"}""")).isEqualTo(90.0)
        } finally {
            jdbc.update("UPDATE BATCH_JOB_EXECUTION SET END_TIME = ? WHERE JOB_EXECUTION_ID = ?", endTime, executionId)
            matcher.start()
        }

        // 원인이 풀리면 값도 돌아온다.
        process()
        jdbc.update("UPDATE recon_mismatch SET status = 'RESOLVED' WHERE dedup_key = ?", mismatchKey)
        refreshMetrics()
        val settled = samples()
        assertThat(settled.getValue(LAG)).isZero()
        assertThat(settled.getValue("stablepg_chain_scan_lag_blocks")).isZero()
        assertThat(settled.getValue("stablepg_outbox_unpublished_events")).isZero()
        assertThat(settled.getValue("""stablepg_mismatch_unresolved{type="SETTLEMENT_MISSING"}""")).isEqualTo(before.getValue("""stablepg_mismatch_unresolved{type="SETTLEMENT_MISSING"}"""))
    }

    @Test
    fun `TC-NFR-14 오래 확정되지 않은 출금과 오래 진행 중인 배치 실행을 지표로 센다`() {
        schedules.expirePayments()
        refreshMetrics()
        val before = samples()
        val stuckSigned = """stablepg_withdrawal_stuck{status="SIGNED"}"""
        val stuckRequested = """stablepg_withdrawal_stuck{status="REQUESTED"}"""
        val stuckSent = """stablepg_withdrawal_stuck{status="SENT"}"""
        val stalled = """stablepg_batch_stalled_executions{batch_job="paymentExpireJob"}"""

        // 기준(10분)보다 오래 SIGNED, REQUESTED에 머문 출금 1건씩과 방금 SENT가 된 출금 1건.
        val sourceId = System.nanoTime()
        jdbc.update(
            "INSERT INTO withdrawal (source_type, source_id, to_address, amount, status, attempt, created_at, updated_at) VALUES " +
                "('REFUND', ?, ?, 1, 'SIGNED', 0, UTC_TIMESTAMP(6) - INTERVAL 11 MINUTE, UTC_TIMESTAMP(6) - INTERVAL 11 MINUTE), " +
                "('REFUND', ?, ?, 1, 'SENT', 1, UTC_TIMESTAMP(6) - INTERVAL 11 MINUTE, UTC_TIMESTAMP(6)), " +
                "('REFUND', ?, ?, 1, 'REQUESTED', 0, UTC_TIMESTAMP(6) - INTERVAL 11 MINUTE, UTC_TIMESTAMP(6) - INTERVAL 11 MINUTE)",
            sourceId, randomAddress(), sourceId + 1, randomAddress(), sourceId + 2, randomAddress(),
        )
        // 마지막 만료 Job 실행을 31분 전에 시작해 아직 진행 중인 것으로 바꾼다(프로세스가 실행 중에 죽은 것과 같은 상태).
        val executionId = jdbc.queryForObject("SELECT MAX(JOB_EXECUTION_ID) FROM BATCH_JOB_EXECUTION e JOIN BATCH_JOB_INSTANCE i USING (JOB_INSTANCE_ID) WHERE i.JOB_NAME = 'paymentExpireJob'", Long::class.java)!!
        val original = jdbc.queryForMap("SELECT STATUS, START_TIME, END_TIME FROM BATCH_JOB_EXECUTION WHERE JOB_EXECUTION_ID = ?", executionId)
        jdbc.update("UPDATE BATCH_JOB_EXECUTION SET STATUS = 'STARTED', START_TIME = NOW(6) - INTERVAL 31 MINUTE, END_TIME = NULL WHERE JOB_EXECUTION_ID = ?", executionId)
        try {
            refreshMetrics()
            val after = samples()
            assertThat(after.getValue(stuckSigned) - before.getValue(stuckSigned)).isEqualTo(1.0)
            assertThat(after.getValue(stuckRequested) - before.getValue(stuckRequested)).isEqualTo(1.0)
            assertThat(after.getValue(stuckSent)).isEqualTo(before.getValue(stuckSent))
            assertThat(after.getValue(stalled) - before.getValue(stalled)).isEqualTo(1.0)
        } finally {
            jdbc.update(
                "UPDATE BATCH_JOB_EXECUTION SET STATUS = ?, START_TIME = ?, END_TIME = ? WHERE JOB_EXECUTION_ID = ?",
                original["STATUS"], original["START_TIME"], original["END_TIME"], executionId,
            )
            jdbc.update("DELETE FROM withdrawal WHERE source_type = 'REFUND' AND source_id IN (?, ?, ?)", sourceId, sourceId + 1, sourceId + 2)
        }

        refreshMetrics()
        val settled = samples()
        assertThat(settled.getValue(stuckSigned)).isEqualTo(before.getValue(stuckSigned))
        assertThat(settled.getValue(stalled)).isEqualTo(before.getValue(stalled))
    }

    @Test
    fun `TC-NFR-14 지표를 읽지 못하면 오래된 값을 남기지 않는다`() {
        refreshMetrics()
        assertThat(samples()).containsKey(LAG)
        metrics.forEach { it.clear() }

        val cleared = samples()
        assertThat(cleared).doesNotContainKey(LAG)
        assertThat(cleared.getValue("stablepg_outbox_unpublished_events")).isNaN()
        assertThat(cleared.getValue("""stablepg_mismatch_unresolved{type="OVERPAYMENT"}""")).isNaN()
        assertThat(cleared.getValue("""stablepg_batch_last_duration_seconds{batch_job="paymentExpireJob"}""")).isNaN()
        assertThat(cleared.getValue("""stablepg_withdrawal_stuck{status="REQUESTED"}""")).isNaN()
        assertThat(cleared.getValue("""stablepg_withdrawal_stuck{status="SIGNED"}""")).isNaN()
        assertThat(cleared.getValue("""stablepg_batch_stalled_executions{batch_job="paymentExpireJob"}""")).isNaN()
    }

    @Test
    fun `TC-NFR-14 지표와 상태 확인은 API 포트로 열리지 않는다`() {
        listOf("/actuator", "/actuator/health", "/actuator/prometheus").forEach {
            assertThat(rest.getForEntity(it, String::class.java).statusCode.value()).describedAs(it).isEqualTo(404)
        }
    }

    // ---- 도우미 ----

    private val mismatchKey = "payment:obs-${Ulid.next()}"

    private fun register(webhookUrl: String? = null): IssuedCredentials =
        merchants.register(NewMerchant("관측성 가맹점", 100, randomAddress(), webhookUrl))

    private fun createPayment(api: SignedApiClient) = json.readTree(
        api.post("/api/v1/payments", """{"orderNo":"OBS-${Ulid.next()}","amount":"$AMOUNT"}""", mapOf("Idempotency-Key" to Ulid.next())).body,
    )

    /** 운영과 같이 공용 스케줄러에서 스캐너를 돌린다. 추적 ID는 스케줄러가 붙인다. 한 번에 5블록을 읽으므로 두 번이면 충분하다. */
    private fun scheduledScan() = repeat(2) {
        taskScheduler.schedule({ ScannerScheduler(scanner, lagMonitor).scan() }, Instant.now()).get(30, TimeUnit.SECONDS)
    }

    private fun refreshMetrics() {
        lagMonitor.refresh()
        metrics.forEach { it.refresh() }
    }

    private fun openMismatch() = tx { mismatches.open(NewMismatch(MismatchType.SETTLEMENT_MISSING, mismatchKey, null, null, null, BigInteger.ONE)) }

    /** 스캔을 따라잡고 outbox를 모두 발행한 뒤 업무 컨슈머가 처리할 때까지 기다린다. 컨슈머가 남긴 이벤트까지 두 번 돈다. */
    private fun process() = repeat(2) {
        catchUp()
        while (relay.relayOnce() > 0) Unit
        awaitConsumerIdle("payment-matcher", Topics.CHAIN_TRANSFER)
        awaitConsumerIdle("sweep-requester", Topics.PAYMENT, Topics.RECON)
    }

    /** payment-matcher가 업무 처리 없이 건너뛰는 전송 이벤트. */
    private fun publishIgnoredTransfer() {
        val event = EventEnvelope.of(UUID.randomUUID().toString(), EventType.TRANSFER_DETECTED, Instant.now(), "observability", json.readTree("""{"direction":"NONE"}"""))
        kafkaTemplate.send(Topics.CHAIN_TRANSFER, "observability", event.toJson(json)).get(10, TimeUnit.SECONDS)
    }

    private fun stop(stop: (Runnable) -> Unit, running: () -> Boolean) {
        val stopped = CountDownLatch(1)
        stop(Runnable { stopped.countDown() })
        check(stopped.await(30, TimeUnit.SECONDS) && !running()) { "컨슈머를 멈추지 못했습니다" }
    }

    private fun lines(output: CapturedOutput): List<LogLine> = output.out.lines().mapNotNull { line ->
        LOG_LINE.find(line)?.let { LogLine(it.groupValues[1], it.groupValues[2], line) }
    }

    private fun scrape(): String = rest.getForEntity(management("/actuator/prometheus"), String::class.java).also { assertThat(it.statusCode.value()).isEqualTo(200) }.body!!

    /** 시계열 이름(라벨 포함)별 값. */
    private fun samples(): Map<String, Double> = scrape().lines().filter { it.isNotBlank() && !it.startsWith("#") }
        .associate { it.substringBeforeLast(' ') to it.substringAfterLast(' ').toDouble() }

    companion object {
        private const val AMOUNT = 25_000_000L
        private const val LAG = """stablepg_consumer_lag_records{group="payment-matcher",topic="stablepg.chain.transfer"}"""
        private val LOG_LINE = Regex("""(?:INFO|WARN|ERROR) \[([^\]]*)] \[([^\]]*)]""")
        private val EVENT_ID = Regex("""eventId=([0-9a-f-]{36})""")
    }
}
