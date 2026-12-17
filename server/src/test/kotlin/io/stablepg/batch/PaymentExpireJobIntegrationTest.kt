package io.stablepg.batch

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.stablepg.chain.scanner.ChainTransferService
import io.stablepg.common.Ulid
import io.stablepg.event.EventRecorder
import io.stablepg.ledger.LedgerQueryService
import io.stablepg.ledger.LedgerService
import io.stablepg.merchant.MerchantService
import io.stablepg.merchant.NewMerchant
import io.stablepg.payment.DepositMatcher
import io.stablepg.payment.DepositTransfer
import io.stablepg.payment.PaymentLockRepository
import io.stablepg.payment.PaymentStatusService
import io.stablepg.reconciliation.MismatchService
import io.stablepg.support.IntegrationTestSupport
import io.stablepg.support.SignedApiClient
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.batch.core.BatchStatus
import org.springframework.batch.core.JobParametersBuilder
import org.springframework.batch.core.StepExecution
import org.springframework.batch.core.repository.JobRepository
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigInteger
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * 배치 실행 진입점과 paymentExpireJob(설계 9.2·9.3). DB는 다른 테스트와 공유하므로 검증은 이 테스트가 만든 결제로 한정한다.
 */
class PaymentExpireJobIntegrationTest : IntegrationTestSupport() {

    @Autowired lateinit var launcher: BatchJobLauncher
    @Autowired lateinit var schedules: BatchSchedules
    @Autowired lateinit var rest: TestRestTemplate
    @Autowired lateinit var merchants: MerchantService
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var transactionManager: PlatformTransactionManager
    @Autowired lateinit var dataSource: DataSource
    @Autowired lateinit var jobRepository: JobRepository
    @Autowired lateinit var historyCleaner: BatchHistoryCleaner

    // TC-NFR-03에서 입금 쪽을 직접 실행하려고 DepositMatcher의 협력 객체를 받는다.
    @Autowired internal lateinit var locks: PaymentLockRepository
    @Autowired lateinit var statusService: PaymentStatusService
    @Autowired lateinit var transfers: ChainTransferService
    @Autowired lateinit var ledger: LedgerService
    @Autowired lateinit var ledgerQuery: LedgerQueryService
    @Autowired lateinit var mismatches: MismatchService
    @Autowired internal lateinit var reverter: io.stablepg.payment.PaymentReverter
    @Autowired lateinit var events: EventRecorder

    private val json = jacksonObjectMapper()
    private lateinit var api: SignedApiClient

    @BeforeEach
    fun setUp() {
        api = SignedApiClient(rest, merchants.register(NewMerchant("만료 가맹점", 100, "0x" + "f6".repeat(20))))
    }

    @Test
    fun `TC-PAY-14 만료 시각이 지난 뒤 만료 Job을 실행하면 EXPIRED, payment_expired 이벤트 1건`() {
        val expired = newPayment(expiredAgoSeconds = 60)
        val notYet = newPayment(expiredAgoSeconds = -600)

        val result = launch(now())

        assertThat(result).isInstanceOf(BatchRunResult.Executed::class.java)
        assertThat((result as BatchRunResult.Executed).status).isEqualTo(BatchStatus.COMPLETED)
        assertThat(status(expired)).isEqualTo("EXPIRED")
        assertThat(history(expired)).containsExactly("null>REQUESTED|MERCHANT", "REQUESTED>EXPIRED|SYSTEM")
        assertThat(outbox("payment.expired", expired.key)).isEqualTo(1)
        assertThat(status(notYet)).isEqualTo("REQUESTED")
        assertThat(outbox("payment.expired", notYet.key)).isZero()
    }

    @Test
    fun `만료 시각과 기준 시각이 같으면 만료다(입금 매칭의 판정과 같다)`() {
        val runAt = now()
        val p = newPayment(expiredAgoSeconds = 0)
        jdbc.update("UPDATE payment SET expires_at = ? WHERE id = ?", utc(runAt), p.id)

        launch(runAt)

        assertThat(status(p)).isEqualTo("EXPIRED")
    }

    @Test
    fun `TC-BAT-05 만료 Job을 연속으로 두 번 실행하면 두 번째 실행의 처리 건수 0, 이력과 이벤트 중복 없음`() {
        val payments = (1..3).map { newPayment(expiredAgoSeconds = 60) }

        val first = launch(now()) as BatchRunResult.Executed
        Thread.sleep(5)
        val second = launch(now()) as BatchRunResult.Executed

        assertThat(first.writeCount).isGreaterThanOrEqualTo(3)
        assertThat(second.status).isEqualTo(BatchStatus.COMPLETED)
        assertThat(second.readCount).isZero()
        assertThat(second.writeCount).isZero()
        payments.forEach {
            assertThat(history(it)).containsExactly("null>REQUESTED|MERCHANT", "REQUESTED>EXPIRED|SYSTEM")
            assertThat(outbox("payment.expired", it.key)).isEqualTo(1)
        }
    }

    @Test
    fun `같은 기준 시각을 rerun으로 다시 실행하면 새 JobInstance로 실행되고 결과는 같다`() {
        val p = newPayment(expiredAgoSeconds = 60)
        val runAt = now()
        launch(runAt)

        val again = launcher.launch(PaymentExpireJobConfig.JOB_NAME, runAt.toString(), BatchTrigger.MANUAL)
        assertThat(again).isInstanceOf(BatchRunResult.Rejected::class.java)

        val rerun = launcher.launch(PaymentExpireJobConfig.JOB_NAME, runAt.toString(), BatchTrigger.MANUAL, rerun = true)
        assertThat((rerun as BatchRunResult.Executed).status).isEqualTo(BatchStatus.COMPLETED)
        assertThat(instances(runAt)).isEqualTo(2)
        assertThat(history(p)).hasSize(2)
        assertThat(outbox("payment.expired", p.key)).isEqualTo(1)
    }

    @Test
    fun `기준 시각은 표기가 달라도 같은 JobInstance이고, 미래 시각은 받지 않는다`() {
        val runAt = now()
        launch(runAt)

        val kst = runAt.atOffset(ZoneOffset.ofHours(9)).toString()
        assertThat(launcher.launch(PaymentExpireJobConfig.JOB_NAME, kst, BatchTrigger.MANUAL))
            .isInstanceOf(BatchRunResult.Rejected::class.java)
        assertThat(instances(runAt)).isEqualTo(1)

        assertThatThrownBy { launch(Instant.now().plusSeconds(3600)) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `TC-BAT-03 같은 Job을 같은 기준 시각으로 동시에 두 번 실행하면 하나만 실행하고 다른 하나는 거부한다`() {
        repeat(5) {
            val p = newPayment(expiredAgoSeconds = 60)
            val runAt = now()

            val results = concurrently(2) { launch(runAt) }

            assertThat(results.filterIsInstance<BatchRunResult.Executed>()).hasSize(1)
            assertThat(results.filterIsInstance<BatchRunResult.Rejected>()).hasSize(1)
            assertThat(executions(runAt)).isEqualTo(1)
            assertThat(history(p)).hasSize(2)
            assertThat(outbox("payment.expired", p.key)).isEqualTo(1)
        }
    }

    @Test
    fun `TC-BAT-03 같은 기준 시각의 rerun 두 개를 동시에 실행해도 결과 데이터는 한 번만 쓰인다`() {
        val p = newPayment(expiredAgoSeconds = 60)
        val runAt = now()
        launch(runAt)

        val results = concurrently(2) {
            launcher.launch(PaymentExpireJobConfig.JOB_NAME, runAt.toString(), BatchTrigger.MANUAL, rerun = true)
        }

        // 겹치면 하나는 거부되고, 겹치지 않으면 둘 다 새 JobInstance로 실행된다. 어느 쪽이든 결과는 같다.
        assertThat(results.filterIsInstance<BatchRunResult.Executed>()).isNotEmpty
        assertThat(history(p)).hasSize(2)
        assertThat(outbox("payment.expired", p.key)).isEqualTo(1)
    }

    @Test
    fun `다른 서버가 같은 기준 시각으로 실행 중이면 rerun도 거부하고, 끝나면 실행한다`() {
        val p = newPayment(expiredAgoSeconds = 60)
        val runAt = now()
        val name = BatchLock.lockName(PaymentExpireJobConfig.JOB_NAME, runAt.toString())

        // 다른 서버 프로세스를 대신해 별도 DB 연결이 같은 잠금을 쥔다.
        dataSource.connection.use { other ->
            assertThat(lockQuery(other, "SELECT GET_LOCK(?, 0)", name)).isEqualTo(1)

            assertThat(launch(runAt)).isInstanceOf(BatchRunResult.Rejected::class.java)
            val rerun = launcher.launch(PaymentExpireJobConfig.JOB_NAME, runAt.toString(), BatchTrigger.MANUAL, rerun = true)
            assertThat(rerun).isInstanceOf(BatchRunResult.Rejected::class.java)
            assertThat(instances(runAt)).isZero()
            assertThat(status(p)).isEqualTo("REQUESTED")

            assertThat(lockQuery(other, "SELECT RELEASE_LOCK(?)", name)).isEqualTo(1)
        }

        assertThat((launch(runAt) as BatchRunResult.Executed).status).isEqualTo(BatchStatus.COMPLETED)
        assertThat(status(p)).isEqualTo("EXPIRED")
    }

    @Test
    fun `프로세스가 죽어 멈춘 실행은 새 실행을 막고, 정리하면 같은 JobInstance가 실패한 스텝부터 재시작된다`() {
        val p = newPayment(expiredAgoSeconds = 60)
        val runAt = now()
        // 실행 도중 프로세스가 죽은 상태: 실행과 스텝이 진행 중으로 남고 잠금은 연결과 함께 풀렸다.
        val stale = jobRepository.createJobExecution(
            PaymentExpireJobConfig.JOB_NAME,
            JobParametersBuilder()
                .addString(PaymentExpireJobConfig.RUN_AT, runAt.toString(), true)
                .addString(BatchJobLauncher.TRIGGER, BatchTrigger.SCHEDULE.name, false)
                .toJobParameters(),
        )
        jobRepository.add(StepExecution("expireStep", stale).apply { status = BatchStatus.STARTED })

        val blocked = launch(runAt)
        assertThat(blocked).isInstanceOf(BatchRunResult.Rejected::class.java)
        assertThat((blocked as BatchRunResult.Rejected).reason).contains("중단된 실행")

        assertThat(launcher.failStale(PaymentExpireJobConfig.JOB_NAME, runAt.toString())).containsExactly(stale.id)
        assertThat(executionStatus(stale.id)).isEqualTo("FAILED")
        assertThat(stepStatuses(stale.id)).containsExactly("FAILED")

        val restarted = launch(runAt) as BatchRunResult.Executed
        assertThat(restarted.status).isEqualTo(BatchStatus.COMPLETED)
        assertThat(instances(runAt)).isEqualTo(1) // 새 JobInstance가 아니라 재시작이다
        assertThat(executions(runAt)).isEqualTo(2)
        assertThat(stepStatuses(restarted.executionId)).containsExactly("COMPLETED")
        assertThat(status(p)).isEqualTo("EXPIRED")
        assertThat(outbox("payment.expired", p.key)).isEqualTo(1)
    }

    @Test
    fun `실행 중인 기준 시각은 멈춘 실행으로 정리하지 않는다`() {
        val runAt = now()
        val name = BatchLock.lockName(PaymentExpireJobConfig.JOB_NAME, runAt.toString())
        dataSource.connection.use { other ->
            assertThat(lockQuery(other, "SELECT GET_LOCK(?, 0)", name)).isEqualTo(1)
            assertThatThrownBy { launcher.failStale(PaymentExpireJobConfig.JOB_NAME, runAt.toString()) }
                .isInstanceOf(IllegalStateException::class.java)
            lockQuery(other, "SELECT RELEASE_LOCK(?)", name)
        }
    }

    @Test
    fun `보관 기간이 지난 만료 Job 실행 이력은 지우고, 최근 이력과 끝나지 않은 실행은 남긴다`() {
        val old = now().minusSeconds(120)
        val recent = now().minusSeconds(60)
        val oldId = (launch(old) as BatchRunResult.Executed).executionId
        launch(recent)
        val staleAt = now()
        val stale = jobRepository.createJobExecution(
            PaymentExpireJobConfig.JOB_NAME,
            JobParametersBuilder().addString(PaymentExpireJobConfig.RUN_AT, staleAt.toString(), true).toJobParameters(),
        )
        // 보관 기간(7일)보다 오래전에 끝난 것으로 만든다. 끝나지 않은 실행은 시작 시각만 옛날로 둔다.
        jdbc.update("UPDATE BATCH_JOB_EXECUTION SET START_TIME = ?, END_TIME = ? WHERE JOB_EXECUTION_ID = ?", utc(now().minus(9, ChronoUnit.DAYS)), utc(now().minus(8, ChronoUnit.DAYS)), oldId)
        jdbc.update("UPDATE BATCH_JOB_EXECUTION SET CREATE_TIME = ? WHERE JOB_EXECUTION_ID = ?", utc(now().minus(9, ChronoUnit.DAYS)), stale.id)

        assertThat(historyCleaner.purge()).isGreaterThanOrEqualTo(1)

        assertThat(instances(old)).isZero()
        assertThat(count("SELECT COUNT(*) FROM BATCH_JOB_EXECUTION WHERE JOB_EXECUTION_ID = ?", oldId)).isZero()
        assertThat(count("SELECT COUNT(*) FROM BATCH_JOB_EXECUTION_PARAMS WHERE JOB_EXECUTION_ID = ?", oldId)).isZero()
        assertThat(count("SELECT COUNT(*) FROM BATCH_JOB_EXECUTION_CONTEXT WHERE JOB_EXECUTION_ID = ?", oldId)).isZero()
        assertThat(count("SELECT COUNT(*) FROM BATCH_STEP_EXECUTION WHERE JOB_EXECUTION_ID = ?", oldId)).isZero()
        assertThat(instances(recent)).isEqualTo(1)
        assertThat(instances(staleAt)).isEqualTo(1)
    }

    @Test
    fun `TC-BAT-04 같은 조건에서 스케줄 경로와 수동 실행 경로로 각각 실행하면 결과 데이터가 같고 실행 이력에 둘 다 기록된다`() {
        // 두 경로에 같은 조건의 결제 묶음을 하나씩 준비한다. 완료된 기준 시각은 다시 실행되지 않으므로 기준 시각은 경로마다 다르다.
        val bySchedule = (1..3).map { newPayment(expiredAgoSeconds = 180) }
        val scheduled = schedules.expirePayments() as BatchRunResult.Executed
        val byManual = (1..3).map { newPayment(expiredAgoSeconds = 180) }
        val manual = launch(now()) as BatchRunResult.Executed

        assertThat(scheduled.status).isEqualTo(BatchStatus.COMPLETED)
        assertThat(manual.status).isEqualTo(BatchStatus.COMPLETED)
        assertThat(bySchedule.map(::outcome)).isEqualTo(byManual.map(::outcome))
        assertThat(bySchedule.map(::outcome).distinct()).containsExactly(Outcome("EXPIRED", listOf("null>REQUESTED|MERCHANT", "REQUESTED>EXPIRED|SYSTEM"), 1))

        assertThat(trigger(scheduled.executionId)).isEqualTo("SCHEDULE")
        assertThat(trigger(manual.executionId)).isEqualTo("MANUAL")
        assertThat(jobName(scheduled.executionId)).isEqualTo(jobName(manual.executionId)).isEqualTo("paymentExpireJob")
    }

    @Test
    fun `TC-NFR-03 만료 처리와 입금 감지를 같은 결제에 동시에 실행해도 매번 최종 상태가 하나이고, 만료가 이기면 지연 입금 불일치 등록`() {
        var expiredWins = 0
        var depositWins = 0
        repeat(100) { i ->
            val p = newPayment(expiredAgoSeconds = 1)
            val transfer = insertConfirmedDeposit(p)
            // 입금 쪽은 만료 직전에 입금을 본 것처럼 만료 전 시각의 시계로 판정한다. 만료 Job은 현재 시각을 기준으로 한다.
            val matcher = DepositMatcher(
                locks, statusService, transfers, ledger, ledgerQuery, mismatches, merchants, events, reverter, jdbc,
                Clock.fixed(p.expiresAt.minusSeconds(1), ZoneOffset.UTC),
            )
            val runAt = now()

            // Job 한 번은 기동 비용 때문에 100~200ms 걸리고 라이터는 끝 무렵에 돈다. 입금 쪽 시작을 0~200ms에 고르게 흩어
            // 두 쪽이 결제 행을 두고 실제로 겨루게 한다.
            val depositDelayMs = (i * 2L) % 200
            val results = concurrently(2) { side ->
                if (side == 0) {
                    launch(runAt)
                } else {
                    Thread.sleep(depositDelayMs)
                    TransactionTemplate(transactionManager).execute { matcher.onConfirmed(transfer) }
                }
            }
            val expireResult = results[0] as BatchRunResult.Executed
            assertThat(expireResult.status).describedAs("반복 $i").isEqualTo(BatchStatus.COMPLETED)

            val finalStatus = status(p)
            val late = lateDeposits(p)
            when (finalStatus) {
                "EXPIRED" -> {
                    expiredWins++
                    assertThat(history(p)).describedAs("반복 $i").containsExactly("null>REQUESTED|MERCHANT", "REQUESTED>EXPIRED|SYSTEM")
                    assertThat(outbox("payment.expired", p.key)).describedAs("반복 $i").isEqualTo(1)
                    assertThat(late).describedAs("반복 $i").isEqualTo(1)
                    assertThat(journal("PAYMENT_APPROVED", "PAYMENT", p.id)).describedAs("반복 $i").isZero()
                    assertThat(transfers.paymentOf(transfer.transferId)).describedAs("반복 $i").isNull()
                }
                "APPROVED" -> {
                    depositWins++
                    assertThat(history(p)).describedAs("반복 $i")
                        .containsExactly("null>REQUESTED|MERCHANT", "REQUESTED>DETECTED|SYSTEM", "DETECTED>APPROVED|SYSTEM")
                    assertThat(outbox("payment.expired", p.key)).describedAs("반복 $i").isZero()
                    assertThat(late).describedAs("반복 $i").isZero()
                    assertThat(journal("PAYMENT_APPROVED", "PAYMENT", p.id)).describedAs("반복 $i").isEqualTo(1)
                    assertThat(transfers.paymentOf(transfer.transferId)).describedAs("반복 $i").isEqualTo(p.id)
                }
                else -> throw AssertionError("반복 $i: 예상하지 못한 최종 상태 $finalStatus")
            }
        }
        println("TC-NFR-03 만료 승리 $expiredWins 회, 입금 승리 $depositWins 회")
        assertThat(expiredWins + depositWins).isEqualTo(100)
        // 한쪽만 이겼다면 경합이 일어나지 않은 것이다.
        assertThat(expiredWins).isPositive()
        assertThat(depositWins).isPositive()
    }

    // ---- 도우미 ----

    private data class P(val id: Long, val key: String, val depositAddress: String, val amount: BigInteger, val expiresAt: Instant)

    private data class Outcome(val status: String, val history: List<String>, val expiredEvents: Int)

    private fun outcome(p: P) = Outcome(status(p), history(p), outbox("payment.expired", p.key))

    /** 결제를 만들고 expires_at을 지금보다 expiredAgoSeconds초 이전으로 옮긴다. 음수면 미래다. */
    private fun newPayment(expiredAgoSeconds: Long): P {
        val body = json.readTree(
            api.post(
                "/api/v1/payments",
                """{"orderNo":"ORD-${Ulid.next()}","amount":"1000000"}""",
                mapOf("Idempotency-Key" to Ulid.next()),
            ).body,
        )
        val key = body["paymentKey"].asText()
        val expiresAt = Instant.now().minusSeconds(expiredAgoSeconds).truncatedTo(ChronoUnit.MILLIS)
        jdbc.update("UPDATE payment SET expires_at = ? WHERE payment_key = ?", utc(expiresAt), key)
        val id = jdbc.queryForObject("SELECT id FROM payment WHERE payment_key = ?", Long::class.java, key)!!
        return P(id, key, body["depositAddress"].asText(), BigInteger.valueOf(1_000_000), expiresAt)
    }

    /** 스캐너가 확정한 것과 같은 입금 전송 행. */
    private fun insertConfirmedDeposit(p: P): DepositTransfer {
        val hash = "0x" + Ulid.next().lowercase().padEnd(64, '0')
        jdbc.update(
            """
            INSERT INTO chain_transfer (tx_hash, log_index, block_number, block_hash, from_address, to_address, amount, direction, status, created_at)
            VALUES (?, 0, 1, ?, ?, ?, ?, 'DEPOSIT', 'CONFIRMED', UTC_TIMESTAMP(6))
            """.trimIndent(),
            hash, hash, "0x" + "ab".repeat(20), p.depositAddress, p.amount.toBigDecimal(),
        )
        val id = jdbc.queryForObject("SELECT id FROM chain_transfer WHERE tx_hash = ? AND log_index = 0", Long::class.java, hash)!!
        return DepositTransfer(id, hash, p.depositAddress, p.amount)
    }

    private fun launch(runAt: Instant): BatchRunResult =
        launcher.launch(PaymentExpireJobConfig.JOB_NAME, runAt.toString(), BatchTrigger.MANUAL)

    private fun now(): Instant = Instant.now().truncatedTo(ChronoUnit.MILLIS)

    private fun <T> concurrently(n: Int, block: (Int) -> T): List<T> {
        val pool = Executors.newFixedThreadPool(n)
        val ready = CountDownLatch(n)
        val go = CountDownLatch(1)
        val futures = (0 until n).map { side -> pool.submit<T> { ready.countDown(); go.await(); block(side) } }
        ready.await()
        go.countDown()
        return futures.map { it.get(60, TimeUnit.SECONDS) }.also { pool.shutdown() }
    }

    private fun status(p: P): String = jdbc.queryForObject("SELECT status FROM payment WHERE id = ?", String::class.java, p.id)!!

    private fun history(p: P): List<String> = jdbc.queryForList(
        "SELECT CONCAT(COALESCE(from_status, 'null'), '>', to_status, '|', actor) FROM payment_status_history WHERE payment_id = ? ORDER BY id",
        String::class.java, p.id,
    )

    private fun outbox(type: String, paymentKey: String): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM outbox_event WHERE event_type = ? AND aggregate_key = ?", Int::class.java, type, paymentKey,
    )!!

    private fun lateDeposits(p: P): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM recon_mismatch WHERE payment_id = ? AND type = 'LATE_DEPOSIT'", Int::class.java, p.id,
    )!!

    private fun journal(type: String, refType: String, refId: Long): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM ledger_txn WHERE txn_type = ? AND ref_type = ? AND ref_id = ?", Int::class.java, type, refType, refId,
    )!!

    private fun instances(runAt: Instant): Int = jdbc.queryForObject(
        """
        SELECT COUNT(DISTINCT e.JOB_INSTANCE_ID) FROM BATCH_JOB_EXECUTION e
          JOIN BATCH_JOB_EXECUTION_PARAMS p ON p.JOB_EXECUTION_ID = e.JOB_EXECUTION_ID
         WHERE p.PARAMETER_NAME = 'runAt' AND p.PARAMETER_VALUE = ?
        """.trimIndent(),
        Int::class.java, runAt.toString(),
    )!!

    private fun executions(runAt: Instant): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM BATCH_JOB_EXECUTION_PARAMS WHERE PARAMETER_NAME = 'runAt' AND PARAMETER_VALUE = ?",
        Int::class.java, runAt.toString(),
    )!!

    private fun trigger(executionId: Long): String = jdbc.queryForObject(
        "SELECT PARAMETER_VALUE FROM BATCH_JOB_EXECUTION_PARAMS WHERE JOB_EXECUTION_ID = ? AND PARAMETER_NAME = 'trigger'",
        String::class.java, executionId,
    )!!

    private fun jobName(executionId: Long): String = jdbc.queryForObject(
        "SELECT i.JOB_NAME FROM BATCH_JOB_EXECUTION e JOIN BATCH_JOB_INSTANCE i ON i.JOB_INSTANCE_ID = e.JOB_INSTANCE_ID WHERE e.JOB_EXECUTION_ID = ?",
        String::class.java, executionId,
    )!!

    private fun lockQuery(connection: java.sql.Connection, sql: String, name: String): Int =
        connection.prepareStatement(sql).use { st ->
            st.setString(1, name)
            st.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
        }

    private fun count(sql: String, vararg args: Any): Int = jdbc.queryForObject(sql, Int::class.java, *args)!!

    private fun executionStatus(executionId: Long): String =
        jdbc.queryForObject("SELECT STATUS FROM BATCH_JOB_EXECUTION WHERE JOB_EXECUTION_ID = ?", String::class.java, executionId)!!

    private fun stepStatuses(executionId: Long): List<String> =
        jdbc.queryForList("SELECT STATUS FROM BATCH_STEP_EXECUTION WHERE JOB_EXECUTION_ID = ? ORDER BY STEP_EXECUTION_ID", String::class.java, executionId)

    private fun utc(instant: Instant) = java.time.LocalDateTime.ofInstant(instant, ZoneOffset.UTC)
}
