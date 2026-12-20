package io.stablepg.webhook

import com.fasterxml.jackson.databind.ObjectMapper
import io.stablepg.common.trace.LogContext
import io.stablepg.event.RecordedEvents
import io.stablepg.event.Topics
import io.stablepg.merchant.MerchantService
import io.stablepg.merchant.WebhookUrlPolicy
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.InitializingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import org.springframework.stereotype.Component
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/**
 * 웹훅 발송 워커(설계 6.3). 한 번 실행할 때마다 전송 시각이 된 행을 가져와 트랜잭션 밖에서 동시에 보내고 결과를 남긴다.
 *
 * - 2xx면 DELIVERED다. 그 밖의 응답(리다이렉트 포함)과 연결 실패, 시간 초과는 실패로 보고 [WebhookRetryPolicy]대로 다시 보낸다.
 * - 내부 주소로는 보내지 않는다([WebhookUrlPolicy]). 막힌 주소도 전송 실패로 보고 같은 간격으로 다시 확인한다.
 * - 서명은 X-StablePG-Timestamp(Unix 초)와 본문을 이어 붙인 값의 HMAC-SHA256(소문자 16진수)이다. 보낼 때마다 새 시각으로 서명한다.
 * - 전송 뒤 결과를 남기기 전에 죽으면 같은 웹훅이 다시 나간다. 가맹점은 본문의 eventId로 중복을 거른다.
 * - 웹훅 주소에는 가맹점의 비밀값이 들어 있을 수 있어 로그에 남기지 않는다.
 */
@Component
internal class WebhookWorker(
    private val deliveries: WebhookDeliveryStore,
    private val events: RecordedEvents,
    private val merchants: MerchantService,
    private val urls: WebhookUrlPolicy,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) : DisposableBean {
    private val log = LoggerFactory.getLogger(javaClass)
    private val executor = Executors.newVirtualThreadPerTaskExecutor()
    private val http: HttpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(CONNECT_TIMEOUT)
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    /** 한 번 실행하고 보낸(시도한) 건수를 돌려준다. 묶음의 전송이 모두 끝날 때까지 기다린다. */
    fun runOnce(): Int {
        val due = deliveries.claimDue(BATCH_SIZE, LEASE)
        if (due.isEmpty()) return 0
        executor.invokeAll(due.map { traced(it) }).forEachIndexed { i, result ->
            try {
                result.get()
            } catch (e: ExecutionException) {
                // 결과를 남기지 못한 행은 PENDING으로 남아 lease가 지나면 다시 보낸다.
                log.warn("웹훅 결과를 남기지 못했습니다: deliveryId={} cause={}", due[i].id, e.cause.toString())
            }
        }
        return due.size
    }

    /** 전송은 다른 스레드에서 하므로 이번 실행의 추적 ID를 넘긴다. */
    private fun traced(d: WebhookDelivery): Callable<Unit> = Executors.callable(LogContext.inherit { deliver(d) }, Unit)

    private fun deliver(d: WebhookDelivery) {
        val event = events.find(d.eventId)
        if (event != null && event.eventType().topic == Topics.PAYMENT) LogContext.setPaymentKey(event.aggregateKey)
        if (event == null) {
            // 재시도는 9시간 안에 끝나고 이벤트는 7일 보관하므로 정상 흐름에서는 생기지 않는다. 다시 보내도 본문을 만들 수 없다.
            log.error("웹훅 본문을 만들 이벤트가 없어 실패로 끝냅니다: deliveryId={} eventId={}", d.id, d.eventId)
            deliveries.finish(d, WebhookStatus.FAILED, null, null)
            return
        }
        val code = try {
            post(d, WebhookMessage.body(event, mapper))
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            // 예외 메시지에는 주소가 들어 있을 수 있어 종류만 남긴다.
            log.info("웹훅 전송 실패: deliveryId={} cause={}", d.id, e.javaClass.simpleName)
            null
        }
        val attempt = d.attempt + 1
        if (code != null) log.info("웹훅 전송: deliveryId={} eventId={} attempt={} code={}", d.id, d.eventId, attempt, code)
        val retryAfter = WebhookRetryPolicy.delayAfter(attempt)
        when {
            code != null && code in 200..299 -> deliveries.finish(d, WebhookStatus.DELIVERED, code, null)
            retryAfter != null -> deliveries.finish(d, WebhookStatus.PENDING, code, retryAfter)
            else -> {
                deliveries.finish(d, WebhookStatus.FAILED, code, null)
                log.warn("웹훅을 {}번 보냈으나 모두 실패했습니다: deliveryId={} merchantId={} eventId={} code={}", attempt, d.id, d.merchantId, d.eventId, code)
            }
        }
    }

    private fun post(d: WebhookDelivery, body: ByteArray): Int {
        urls.checkDestination(d.url)
        val timestamp = Instant.now(clock).epochSecond.toString()
        val signature = merchants.signWebhook(d.merchantId, timestamp, body)
        val request = HttpRequest.newBuilder(URI.create(d.url))
            .timeout(RESPONSE_TIMEOUT)
            .header("Content-Type", "application/json; charset=utf-8")
            .header(HEADER_TIMESTAMP, timestamp)
            .header(HEADER_SIGNATURE, HexFormat.of().formatHex(signature))
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
            .build()
        // 응답은 상태 코드만 쓴다. 본문을 끝없이 보내는 수신 서버에 붙잡히지 않도록 헤더를 받으면 바로 닫는다.
        val response = http.send(request, HttpResponse.BodyHandlers.ofInputStream())
        response.body().close()
        return response.statusCode()
    }

    override fun destroy() {
        executor.shutdownNow()
        http.shutdownNow()
    }

    companion object {
        const val HEADER_TIMESTAMP = "X-StablePG-Timestamp"
        const val HEADER_SIGNATURE = "X-StablePG-Signature"
        const val BATCH_SIZE = 50
        private val CONNECT_TIMEOUT = Duration.ofSeconds(3)
        private val RESPONSE_TIMEOUT = Duration.ofSeconds(10)

        /** 가져온 행을 다른 워커가 다시 가져가지 않는 시간. 전송 제한 시간보다 넉넉히 길다. */
        private val LEASE = Duration.ofMinutes(2)
    }
}

/**
 * 웹훅 워커를 1초마다 실행한다. stablepg.webhook-worker.enabled=false면 띄우지 않는다.
 * 응답이 느린 수신 서버를 기다리는 동안 outbox 릴레이와 스캐너가 쓰는 공용 스케줄 풀을 붙잡지 않도록 전용 스레드에서 돌린다(EVT-06).
 * 전용 스케줄러는 빈으로 등록하지 않는다. TaskScheduler 빈이 생기면 Boot의 공용 스케줄러 설정이 물러난다.
 */
@Component
@ConditionalOnProperty(name = ["stablepg.webhook-worker.enabled"], havingValue = "true", matchIfMissing = true)
internal class WebhookScheduler(private val worker: WebhookWorker) : InitializingBean, DisposableBean {
    private val log = LoggerFactory.getLogger(javaClass)
    private val scheduler = ThreadPoolTaskScheduler().apply {
        setPoolSize(1)
        setThreadNamePrefix("webhook-worker-")
        setTaskDecorator(LogContext::newTrace)
    }

    override fun afterPropertiesSet() {
        scheduler.initialize()
        scheduler.scheduleWithFixedDelay(::run, Instant.now().plus(INTERVAL), INTERVAL)
    }

    private fun run() {
        try {
            // 밀린 건이 묶음을 가득 채우면 쉬지 않고 이어서 보낸다.
            while (worker.runOnce() == WebhookWorker.BATCH_SIZE) Unit
        } catch (e: Exception) {
            log.warn("웹훅 워커 실행 실패. 다음 실행에서 이어서 보냅니다: {}", e.toString())
        }
    }

    override fun destroy() {
        scheduler.shutdown()
    }

    companion object {
        private val INTERVAL = Duration.ofSeconds(1)
    }
}
