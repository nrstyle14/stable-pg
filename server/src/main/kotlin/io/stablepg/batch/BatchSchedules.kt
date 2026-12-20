package io.stablepg.batch

import io.stablepg.common.trace.LogContext
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.InitializingBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import org.springframework.scheduling.support.CronTrigger
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * 스케줄 실행 경로(설계 9.1). 스케줄러와 테스트가 이 메서드를 부르고, 실행은 수동 실행과 같은 [BatchJobLauncher]로 한다.
 */
@Service
class BatchSchedules(private val launcher: BatchJobLauncher, private val clock: Clock) {

    /** paymentExpireJob. runAt은 실행 시각을 분 단위로 자른 값이다. 같은 분에 두 번 불리면 두 번째는 거부된다. */
    fun expirePayments(): BatchRunResult = launcher.launch(
        PaymentExpireJobConfig.JOB_NAME,
        Instant.now(clock).truncatedTo(ChronoUnit.MINUTES).toString(),
        BatchTrigger.SCHEDULE,
    )

    /** reconciliationJob. reconDate는 실행 시점의 KST 전일이다. */
    fun reconcile(): BatchRunResult = launcher.launch(
        ReconciliationJobConfig.JOB_NAME,
        LocalDate.now(clock.withZone(ZoneId.of("Asia/Seoul"))).minusDays(1).toString(),
        BatchTrigger.SCHEDULE,
    )

    /** dailyStatJob. statDate는 실행 시점의 KST 전일이다. */
    fun aggregateDaily(): BatchRunResult = launcher.launch(
        DailyStatJobConfig.JOB_NAME,
        LocalDate.now(clock.withZone(ZoneId.of("Asia/Seoul"))).minusDays(1).toString(),
        BatchTrigger.SCHEDULE,
    )

    /** settlementJob. settleDate는 실행 시점의 KST 전일이다. */
    fun settle(): BatchRunResult = launcher.launch(
        SettlementJobConfig.JOB_NAME,
        LocalDate.now(clock.withZone(ZoneId.of("Asia/Seoul"))).minusDays(1).toString(),
        BatchTrigger.SCHEDULE,
    )
}

/** 배치 스케줄러가 돌릴 작업 하나. cron은 KST로 해석한다. */
internal data class BatchTask(val name: String, val cron: String, val run: () -> Unit)

/**
 * 배치 스케줄러. stablepg.batch.scheduler-enabled=false면 띄우지 않는다.
 *
 * Job 실행은 끝날 때까지 호출 스레드를 붙잡는다. outbox 릴레이, 스캐너, 워커가 쓰는 공용 스케줄 풀과 나누려고
 * 배치 작업은 전용 스케줄러에서 돌린다. 작업마다 스레드를 하나씩 두어 긴 정산이 만료 Job도 막지 않게 한다.
 * 전용 스케줄러는 빈으로 등록하지 않는다. TaskScheduler 빈이 생기면 Boot의 공용 스케줄러 설정이 물러나기 때문이다.
 */
internal class BatchScheduler(private val tasks: List<BatchTask>) : InitializingBean, DisposableBean {
    private val log = LoggerFactory.getLogger(javaClass)

    private val scheduler = ThreadPoolTaskScheduler().apply {
        setPoolSize(tasks.size)
        setThreadNamePrefix(THREAD_PREFIX)
        setTaskDecorator(LogContext::newTrace)
        setWaitForTasksToCompleteOnShutdown(false)
    }

    override fun afterPropertiesSet() {
        scheduler.initialize()
        tasks.forEach { task ->
            scheduler.schedule({ runSafely(task) }, CronTrigger(task.cron, KST))
        }
    }

    override fun destroy() {
        scheduler.shutdown()
    }

    private fun runSafely(task: BatchTask) {
        try {
            task.run()
        } catch (e: Exception) {
            log.warn("배치 작업 실행 실패: task={} cause={}", task.name, e.toString())
        }
    }

    companion object {
        const val THREAD_PREFIX = "batch-scheduler-"
        private val KST = ZoneId.of("Asia/Seoul")

        /** 운영 스케줄(설계 9.1). */
        fun defaultTasks(schedules: BatchSchedules, historyCleaner: BatchHistoryCleaner): List<BatchTask> = listOf(
            // 결제 만료. 매분 0초.
            BatchTask("paymentExpire", "0 * * * * *") { schedules.expirePayments() },
            // 정산. 매일 01:00에 전일을 정산한다.
            BatchTask("settlement", "0 0 1 * * *") { schedules.settle() },
            // 대사. 매일 02:00에 전일을 대사한다.
            BatchTask("reconciliation", "0 0 2 * * *") { schedules.reconcile() },
            // 집계 확정. 매일 02:30에 전일을 다시 합산한다.
            BatchTask("dailyStat", "0 30 2 * * *") { schedules.aggregateDaily() },
            // 오래된 배치 실행 이력 정리. 만료 Job과 겹치지 않게 매시 30분 15초.
            BatchTask("purgeHistory", "15 30 * * * *") { historyCleaner.purge() },
        )
    }
}

@Configuration
@ConditionalOnProperty(name = ["stablepg.batch.scheduler-enabled"], havingValue = "true", matchIfMissing = true)
internal class BatchSchedulerConfig {
    @Bean
    fun batchScheduler(schedules: BatchSchedules, historyCleaner: BatchHistoryCleaner) =
        BatchScheduler(BatchScheduler.defaultTasks(schedules, historyCleaner))
}
