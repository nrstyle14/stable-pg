package io.stablepg.stat

import io.stablepg.admin.AdminAccess
import io.stablepg.admin.AdminRole
import io.stablepg.chain.scanner.ScanLagMonitor
import io.stablepg.reconciliation.MismatchService
import io.stablepg.settlement.SettlementService
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Clock
import java.time.LocalDate

/** 하루 거래. 승인은 승인된 날, 환불은 전송이 확정된 날에 센다. 거래가 없는 날도 0으로 낸다. */
data class DashboardDay(
    val date: LocalDate, val approvedCount: Long, val approvedAmount: String, val refundedCount: Long, val refundedAmount: String,
)

data class DashboardMismatch(val type: String, val count: Long)

/** chainLagBlocks와 secondsSinceScan은 아직 관측하지 못했으면 null이다. */
data class DashboardSummary(
    val days: List<DashboardDay>, val unresolvedMismatches: List<DashboardMismatch>,
    val pendingSettlementCount: Long, val pendingSettlementAmount: String, val chainLagBlocks: Long?, val secondsSinceScan: Long?,
)

/**
 * 대시보드 요약(ADM-10). 일 거래액은 집계 테이블에서 오늘(KST)부터 [DAYS]일을 최근 날짜부터 낸다. 오늘 값은 이벤트로 증분 갱신되고,
 * 전날까지는 dailyStatJob이 원장 기준으로 확정한다.
 */
@RestController
@AdminAccess(AdminRole.OPERATOR)
internal class DashboardAdminController(
    private val stats: DailyStatStore,
    private val mismatches: MismatchService,
    private val settlements: SettlementService,
    private val scanLag: ScanLagMonitor,
    private val clock: Clock,
) {

    @GetMapping("/admin/v1/dashboard/summary")
    fun summary(): DashboardSummary {
        val today = LocalDate.ofInstant(clock.instant(), DefaultDailyStatService.KST)
        val pending = settlements.pendingPayout()
        return DashboardSummary(
            days = (0L until DAYS).map { today.minusDays(it) }.map { date ->
                val t = stats.sum(date)
                DashboardDay(date, t.approvedCount, t.approvedAmount.toString(), t.refundedCount, t.refundedAmount.toString())
            },
            unresolvedMismatches = mismatches.countUnresolved().map { (type, count) -> DashboardMismatch(type.name, count) }.sortedBy { it.type },
            pendingSettlementCount = pending.count,
            pendingSettlementAmount = pending.amount.toString(),
            chainLagBlocks = scanLag.lagBlocks(),
            secondsSinceScan = scanLag.secondsSinceScan()?.toLong(),
        )
    }

    companion object {
        private const val DAYS = 7L
    }
}
