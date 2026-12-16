package io.stablepg.settlement

import io.stablepg.batch.BatchJobLauncher
import io.stablepg.batch.BatchRunResult
import io.stablepg.batch.BatchTrigger
import io.stablepg.common.config.Settings
import io.stablepg.ledger.LedgerService
import io.stablepg.merchant.MerchantService
import io.stablepg.support.IntegrationTestSupport
import io.stablepg.support.SettlementFixtures
import io.stablepg.support.SettlementFixtures.Companion.freshDates
import io.stablepg.support.SettlementFixtures.Companion.kst
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.batch.core.BatchStatus
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import java.io.File
import java.time.LocalDate
import java.util.concurrent.TimeUnit

/**
 * TC-NFR-09. 정산 Job을 별도 JVM 프로세스에서 실행하다 수집 청크가 커밋된 뒤 SIGKILL로 죽인다.
 * 이 프로세스에서 멈춘 실행을 정리하고 같은 기준일로 다시 실행해, 중단 없이 실행한 같은 조건의 기준일과 결과를 비교한다.
 * 자식 프로세스에는 테스트가 만든 설정을 환경 변수로 넘긴다. 실제 키가 아니다.
 */
class SettlementCrashRecoveryTest : IntegrationTestSupport() {

    @Autowired lateinit var launcher: BatchJobLauncher
    @Autowired lateinit var settlements: SettlementService
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var ledger: LedgerService
    @Autowired lateinit var merchants: MerchantService
    @Autowired lateinit var transactionManager: PlatformTransactionManager

    @Test
    fun `TC-NFR-09 정산 Job 실행 중 프로세스를 강제 종료하고 재시작하면 정산 건수와 금액이 중단 없이 실행한 결과와 같다`() {
        val fx = SettlementFixtures(jdbc, ledger, merchants, transactionManager)
        val (crashDate, controlDate) = freshDates(2)
        val amounts = (1..2_300).map { 2_000_000L + it * 13 }
        val crashed = (1..3).map { fx.merchant(feeBps = 90 + it * 10) }
        val control = (1..3).map { fx.merchant(feeBps = 90 + it * 10) }
        crashed.forEach { m -> fx.approvedMany(m, amounts, kst(crashDate)).take(5).forEach { fx.refunded(it, 1_000_000, kst(crashDate)) } }
        control.forEach { m -> fx.approvedMany(m, amounts, kst(controlDate)).take(5).forEach { fx.refunded(it, 1_000_000, kst(controlDate)) } }

        val child = startChild(crashDate)
        try {
            awaitCommittedChunk(crashDate, child)
        } finally {
            child.destroyForcibly()
            child.waitFor(30, TimeUnit.SECONDS)
        }
        val committed = itemCount(crashDate)
        assertThat(committed).isGreaterThan(0).isLessThan(3 * 2_305)

        // 죽은 프로세스의 실행은 진행 중으로 남아 새 실행을 막는다. 정리하면 같은 JobInstance로 재시작된다.
        assertThat(launch(crashDate)).isInstanceOf(BatchRunResult.Rejected::class.java)
        assertThat(failStale(crashDate)).isNotEmpty()
        val restarted = launch(crashDate) as BatchRunResult.Executed
        assertThat(restarted.status).isEqualTo(BatchStatus.COMPLETED)
        assertThat(instances(crashDate)).isEqualTo(1)

        assertThat((launch(controlDate) as BatchRunResult.Executed).status).isEqualTo(BatchStatus.COMPLETED)

        val actual = crashed.map { summary(it, crashDate) }
        val expected = control.map { summary(it, controlDate) }
        assertThat(actual).isEqualTo(expected)
        assertThat(actual).allSatisfy { assertThat(it.items).isEqualTo(2_305) }
    }

    data class Summary(val items: Int, val approved: String, val refunded: String, val fee: String, val payout: String, val status: SettlementStatus, val journals: Int, val withdrawals: Int)

    private fun summary(merchantId: Long, date: LocalDate): Summary {
        val s = settlements.findByDate(date, 0, 10_000).single { it.merchantId == merchantId }
        return Summary(
            items = jdbc.queryForObject("SELECT COUNT(*) FROM settlement_item WHERE settlement_id = ?", Int::class.java, s.id)!!,
            approved = s.approvedAmount.toString(),
            refunded = s.refundedAmount.toString(),
            fee = s.feeAmount.toString(),
            payout = s.payoutAmount.toString(),
            status = s.status,
            journals = jdbc.queryForObject("SELECT COUNT(*) FROM ledger_txn WHERE txn_type = 'SETTLEMENT_CONFIRMED' AND ref_id = ?", Int::class.java, s.id)!!,
            withdrawals = jdbc.queryForObject("SELECT COUNT(*) FROM withdrawal WHERE source_type = 'SETTLEMENT' AND source_id = ?", Int::class.java, s.id)!!,
        )
    }

    /** 이 테스트 JVM의 클래스패스로 애플리케이션을 하나 더 띄워 정산 Job을 실행한다. */
    private fun startChild(date: LocalDate): Process {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val command = listOf(
            java,
            "-Duser.timezone=UTC",
            "-Dserver.port=0",
            "-Dstablepg.test.crash.settle-date=$date",
            "-Dstablepg.test.crash.write-delay-ms=1500",
            "-Dstablepg.outbox.relay-enabled=false",
            "-Dstablepg.scanner.enabled=false",
            "-Dstablepg.sweep-worker.enabled=false",
            "-Dstablepg.withdrawal-worker.enabled=false",
            "-Dstablepg.webhook-worker.enabled=false",
            "-Dstablepg.batch.scheduler-enabled=false",
            "-Dstablepg.consumers.auto-startup=false",
            "-cp", System.getProperty("java.class.path"),
            "io.stablepg.StablePgApplicationKt",
        )
        val log = File.createTempFile("settlement-crash-child", ".log").apply { deleteOnExit() }
        return ProcessBuilder(command)
            .redirectErrorStream(true)
            .redirectOutput(log)
            .also { pb -> childEnv().forEach { (k, v) -> pb.environment()[k] = v } }
            .start()
    }

    /** 부모가 시스템 속성으로 넣은 필수 설정을 자식에게 환경 변수로 넘긴다. */
    private fun childEnv(): Map<String, String> =
        (Settings.REQUIRED + listOf("SIGNING_SECRET_KEK", "DEPOSIT_SEED", "TOKEN_DECIMALS"))
            .mapNotNull { key -> System.getProperty(key)?.let { key to it } }.toMap()

    /** 자식의 수집 파티션이 청크를 하나 이상 커밋할 때까지 기다린다. */
    private fun awaitCommittedChunk(date: LocalDate, child: Process) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120)
        while (System.nanoTime() < deadline) {
            check(child.isAlive) { "자식 프로세스가 먼저 끝났습니다: exit=${child.exitValue()}" }
            val commits = jdbc.queryForObject(
                """
                SELECT COALESCE(SUM(s.COMMIT_COUNT), 0) FROM BATCH_STEP_EXECUTION s
                  JOIN BATCH_JOB_EXECUTION_PARAMS p ON p.JOB_EXECUTION_ID = s.JOB_EXECUTION_ID
                 WHERE p.PARAMETER_NAME = 'settleDate' AND p.PARAMETER_VALUE = ? AND s.STEP_NAME LIKE 'collectPaymentWorker%'
                """.trimIndent(),
                Long::class.java, date.toString(),
            )!!
            if (commits > 0) return
            Thread.sleep(50)
        }
        throw AssertionError("자식 프로세스가 시간 안에 수집 청크를 커밋하지 못했습니다")
    }

    /** 죽은 프로세스의 DB 연결이 끊겨 잠금이 풀릴 때까지 잠깐 걸릴 수 있다. */
    private fun failStale(date: LocalDate): List<Long> {
        repeat(100) {
            try {
                return launcher.failStale("settlementJob", date.toString())
            } catch (e: IllegalStateException) {
                Thread.sleep(100)
            }
        }
        throw AssertionError("멈춘 실행을 정리하지 못했습니다")
    }

    private fun launch(date: LocalDate): BatchRunResult = launcher.launch("settlementJob", date.toString(), BatchTrigger.MANUAL)

    private fun itemCount(date: LocalDate): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM settlement_item i JOIN settlement s ON s.id = i.settlement_id WHERE s.settle_date = ?", Int::class.java, date,
    )!!

    private fun instances(date: LocalDate): Int = jdbc.queryForObject(
        "SELECT COUNT(DISTINCT e.JOB_INSTANCE_ID) FROM BATCH_JOB_EXECUTION e JOIN BATCH_JOB_EXECUTION_PARAMS p ON p.JOB_EXECUTION_ID = e.JOB_EXECUTION_ID WHERE p.PARAMETER_NAME = 'settleDate' AND p.PARAMETER_VALUE = ?",
        Int::class.java, date.toString(),
    )!!
}
