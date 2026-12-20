package io.stablepg.batch

import io.stablepg.common.trace.LogContext
import io.stablepg.stat.DailyStatProcessing
import org.springframework.batch.core.Job
import org.springframework.batch.core.Step
import org.springframework.batch.core.configuration.annotation.StepScope
import org.springframework.batch.core.job.builder.JobBuilder
import org.springframework.batch.core.partition.support.Partitioner
import org.springframework.batch.core.repository.JobRepository
import org.springframework.batch.core.step.builder.StepBuilder
import org.springframework.batch.core.step.tasklet.Tasklet
import org.springframework.batch.repeat.RepeatStatus
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import org.springframework.transaction.PlatformTransactionManager
import java.time.LocalDate

/**
 * dailyStatJob(설계 9.6, AGG-01, AGG-02). 기준일 statDate(KST)의 집계를 확정한다.
 *
 * 1. rebuildStep: 가맹점 ID 범위로 파티셔닝해 결제와 환불을 다시 합산하고 집계를 덮어쓴다.
 * 2. verifyStep: 집계 합계를 원장의 그날 분개 합계와 맞춰 보고, 다르면 Job을 실패시킨다.
 *
 * 검증이 실패해 원인을 고친 뒤 재시작하면 합산부터 다시 한다(allowStartIfComplete). 검증만 다시 하면 고친 값이 집계에 들어가지 않는다.
 */
@Configuration
internal class DailyStatJobConfig(@Value("\${stablepg.batch.stat-partitions}") private val partitions: Int) : DisposableBean {

    // 파티션 실행 스레드. 빈으로 두면 Spring Boot의 기본 작업 실행기가 물러나므로 이 구성 안에서만 쓰고 닫는다.
    private val partitionExecutor = ThreadPoolTaskExecutor().apply {
        corePoolSize = partitions
        maxPoolSize = partitions
        setThreadNamePrefix("daily-stat-")
        setTaskDecorator(LogContext::inherit)
        setWaitForTasksToCompleteOnShutdown(true)
        initialize()
    }

    override fun destroy() = partitionExecutor.shutdown()

    @Bean
    fun dailyStatJobDefinition(dailyStatJob: Job) = BatchJobDefinition(dailyStatJob, STAT_DATE, BaseParameterType.DATE)

    @Bean
    fun dailyStatJob(jobRepository: JobRepository, statRebuildStep: Step, statVerifyStep: Step): Job =
        JobBuilder(JOB_NAME, jobRepository).start(statRebuildStep).next(statVerifyStep).build()

    @Bean
    @StepScope
    fun statMerchantPartitioner(@Value("#{jobParameters['$STAT_DATE']}") statDate: String, stats: DailyStatProcessing): Partitioner =
        MerchantRangePartitioner(stats.merchantRange(LocalDate.parse(statDate)), partitions)

    @Bean
    fun statRebuildStep(jobRepository: JobRepository, statRebuildWorker: Step, statMerchantPartitioner: Partitioner): Step =
        StepBuilder("rebuildStep", jobRepository)
            .partitioner(statRebuildWorker.name, statMerchantPartitioner)
            .step(statRebuildWorker)
            .gridSize(partitions)
            .taskExecutor(partitionExecutor)
            .allowStartIfComplete(true)
            .build()

    @Bean
    fun statRebuildWorker(jobRepository: JobRepository, tx: PlatformTransactionManager, statRebuildTasklet: Tasklet): Step =
        StepBuilder("rebuildWorker", jobRepository).tasklet(statRebuildTasklet, tx).allowStartIfComplete(true).build()

    @Bean
    @StepScope
    fun statRebuildTasklet(
        @Value("#{jobParameters['$STAT_DATE']}") statDate: String,
        @Value("#{stepExecutionContext['${SettlementJobConfig.MERCHANT_FROM}']}") merchantFrom: Long,
        @Value("#{stepExecutionContext['${SettlementJobConfig.MERCHANT_TO}']}") merchantTo: Long,
        stats: DailyStatProcessing,
    ): Tasklet = Tasklet { contribution, _ ->
        contribution.incrementWriteCount(stats.rebuild(LocalDate.parse(statDate), merchantFrom, merchantTo).toLong())
        RepeatStatus.FINISHED
    }

    @Bean
    fun statVerifyStep(jobRepository: JobRepository, tx: PlatformTransactionManager, statVerifyTasklet: Tasklet): Step =
        StepBuilder("verifyStep", jobRepository).tasklet(statVerifyTasklet, tx).build()

    @Bean
    @StepScope
    fun statVerifyTasklet(@Value("#{jobParameters['$STAT_DATE']}") statDate: String, stats: DailyStatProcessing): Tasklet =
        Tasklet { _, _ -> stats.verify(LocalDate.parse(statDate)); RepeatStatus.FINISHED }

    companion object {
        const val JOB_NAME = "dailyStatJob"
        const val STAT_DATE = "statDate"
    }
}
