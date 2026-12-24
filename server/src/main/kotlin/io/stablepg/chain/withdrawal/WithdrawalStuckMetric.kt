package io.stablepg.chain.withdrawal

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.stablepg.common.metrics.RefreshedMetric
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * 멈춘 출금 건수 지표(설계 8.5의 7번, 10.3). 상태별로, 마지막 상태 변경(updated_at) 뒤 stablepg.metrics.withdrawal-stuck-minutes보다
 * 오래 REQUESTED·SIGNED·SENT에 머문 출금 수다. 한 건도 없으면 0, 모르면 NaN이다.
 * REQUESTED는 수탁 지갑 잔액이 모자라 기다리거나 서명이 계속 실패하는 출금이다. 전송 실패는 updated_at을 바꾸지 않으므로 전송이 계속 실패하는 SIGNED 출금도 센다.
 */
@Component
internal class WithdrawalStuckMetric(
    registry: MeterRegistry,
    private val jdbc: JdbcTemplate,
    private val clock: Clock,
    @Value("\${stablepg.metrics.withdrawal-stuck-minutes}") stuckMinutes: Long,
) : RefreshedMetric {
    private val threshold = Duration.ofMinutes(stuckMinutes)
    @Volatile private var counts: Map<WithdrawalStatus, Long>? = null

    init {
        require(stuckMinutes > 0) { "stablepg.metrics.withdrawal-stuck-minutes는 양수여야 합니다" }
        WATCHED.forEach { status ->
            Gauge.builder(METRIC, this) { m -> m.counts?.let { (it[status] ?: 0L).toDouble() } ?: Double.NaN }
                .description("오래 확정되지 않은 출금 건수")
                .tag("status", status.name)
                .register(registry)
        }
    }

    // ix_withdrawal_status(status)로 진행 중인 출금만 읽는다.
    override fun refresh() {
        val before = LocalDateTime.ofInstant(clock.instant().minus(threshold), ZoneOffset.UTC)
        counts = jdbc.query(
            "SELECT status, COUNT(*) FROM withdrawal WHERE status IN ('REQUESTED', 'SIGNED', 'SENT') AND updated_at < ? GROUP BY status",
            { rs, _ -> WithdrawalStatus.valueOf(rs.getString(1)) to rs.getLong(2) },
            before,
        ).toMap()
    }

    override fun clear() {
        counts = null
    }

    companion object {
        const val METRIC = "stablepg.withdrawal.stuck"
        private val WATCHED = listOf(WithdrawalStatus.REQUESTED, WithdrawalStatus.SIGNED, WithdrawalStatus.SENT)
    }
}
