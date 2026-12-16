package io.stablepg.webhook

import org.slf4j.LoggerFactory
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/**
 * webhook_delivery.status.
 * - PENDING: 보낼 차례를 기다린다. next_retry_at이 다음 전송 시각이다.
 * - DELIVERED: 가맹점이 2xx로 받았다.
 * - FAILED: 재시도 5회까지 모두 실패했다.
 */
internal enum class WebhookStatus {
    PENDING, DELIVERED, FAILED;

    /** 전이 표. DELIVERED와 FAILED는 끝 상태다. PENDING → PENDING은 재시도 예약이다. */
    fun canTransitionTo(to: WebhookStatus): Boolean = this == PENDING && to in entries
}

/** 설계 6.3의 재시도 규칙. 첫 전송이 실패하면 1분, 5분, 30분, 2시간, 6시간 뒤에 다시 보낸다. 모두 여섯 번 보낸다. */
internal object WebhookRetryPolicy {
    val INTERVALS: List<Duration> = listOf(
        Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(30), Duration.ofHours(2), Duration.ofHours(6),
    )

    /** attempt번 보내고 모두 실패했을 때 다음 전송까지의 간격. 더 보내지 않으면 null. */
    fun delayAfter(attempt: Int): Duration? = INTERVALS.getOrNull(attempt - 1)
}

/** 보낼 웹훅. attempt는 지금까지 끝난 전송 횟수다. */
internal data class WebhookDelivery(val id: Long, val merchantId: Long, val eventId: String, val url: String, val attempt: Int)

@Repository
internal class WebhookDeliveryStore(private val jdbc: JdbcTemplate, private val clock: Clock) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** 바로 보낼 발송 행을 만든다. 같은 가맹점·이벤트의 행이 이미 있으면(uk_webhook) 그대로 둔다. 호출자의 트랜잭션 안에서 부른다. */
    fun create(merchantId: Long, eventId: String, url: String) {
        val now = now()
        try {
            jdbc.update(
                "INSERT INTO webhook_delivery (merchant_id, event_id, url, status, attempt, next_retry_at, created_at) VALUES (?, ?, ?, 'PENDING', 0, ?, ?)",
                merchantId, eventId, url, now, now,
            )
        } catch (e: DuplicateKeyException) {
            log.info("이미 만든 웹훅 발송 행입니다: merchantId={} eventId={}", merchantId, eventId)
        }
    }

    /**
     * 전송 시각이 된 행을 가져오면서 next_retry_at을 lease만큼 미룬다. 커밋한 뒤 트랜잭션 밖에서 보낸다.
     * 다른 워커는 미뤄진 행을 보지 않고, 보내다 프로세스가 죽으면 lease가 지난 뒤 다시 보낸다.
     */
    @Transactional
    fun claimDue(limit: Int, lease: Duration): List<WebhookDelivery> {
        val rows = jdbc.query(
            "SELECT id, merchant_id, event_id, url, attempt FROM webhook_delivery " +
                "WHERE status = 'PENDING' AND next_retry_at <= ? ORDER BY next_retry_at LIMIT ? FOR UPDATE SKIP LOCKED",
            { rs, _ ->
                WebhookDelivery(rs.getLong("id"), rs.getLong("merchant_id"), rs.getString("event_id"), rs.getString("url"), rs.getInt("attempt"))
            },
            now(), limit,
        )
        val until = now(lease)
        jdbc.batchUpdate("UPDATE webhook_delivery SET next_retry_at = ? WHERE id = ?", rows.map { arrayOf<Any>(until, it.id) })
        return rows
    }

    /**
     * 전송 한 번의 결과를 남긴다. 가져온 뒤 다른 전송이 먼저 결과를 남겼으면 바꾸지 않는다.
     * @param retryAfter PENDING으로 둘 때 다음 전송까지의 간격
     */
    fun finish(delivery: WebhookDelivery, to: WebhookStatus, responseCode: Int?, retryAfter: Duration?): Boolean {
        check(WebhookStatus.PENDING.canTransitionTo(to))
        require((to == WebhookStatus.PENDING) == (retryAfter != null)) { "다음 전송 시각은 PENDING에만 둔다" }
        return jdbc.update(
            "UPDATE webhook_delivery SET status = ?, attempt = attempt + 1, last_response_code = ?, next_retry_at = ? " +
                "WHERE id = ? AND status = 'PENDING' AND attempt = ?",
            to.name, responseCode, retryAfter?.let(::now), delivery.id, delivery.attempt,
        ) == 1
    }

    private fun now(plus: Duration = Duration.ZERO): LocalDateTime =
        LocalDateTime.ofInstant(Instant.now(clock).plus(plus).truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC)
}
