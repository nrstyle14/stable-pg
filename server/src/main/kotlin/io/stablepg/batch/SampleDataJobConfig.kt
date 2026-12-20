package io.stablepg.batch

import io.stablepg.common.trace.LogContext
import io.stablepg.payment.PaymentSampleWriter
import io.stablepg.sample.SampleDataGenerator
import io.stablepg.sample.SampleSpec
import org.slf4j.LoggerFactory
import org.springframework.batch.core.BatchStatus
import org.springframework.batch.core.Job
import org.springframework.batch.core.JobExecution
import org.springframework.batch.core.JobParametersBuilder
import org.springframework.batch.core.Step
import org.springframework.batch.core.configuration.annotation.StepScope
import org.springframework.batch.core.explore.JobExplorer
import org.springframework.batch.core.job.builder.JobBuilder
import org.springframework.batch.core.launch.JobLauncher
import org.springframework.batch.core.partition.support.Partitioner
import org.springframework.batch.core.repository.JobRepository
import org.springframework.batch.core.step.builder.StepBuilder
import org.springframework.batch.core.step.tasklet.Tasklet
import org.springframework.batch.item.ExecutionContext
import org.springframework.batch.item.ItemStreamReader
import org.springframework.batch.item.ItemWriter
import org.springframework.batch.repeat.RepeatStatus
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * sampleDataJob(설계 9.7, BAT-06). 성능 측정용 합성 거래를 만든다.
 *
 * 1. sampleMerchantStep: 합성 가맹점을 만든다.
 * 2. sampleTradeStep: 거래 번호 범위로 파티셔닝하고 청크 5000으로 결제, 전송, 분개, 환불을 다중 행 삽입한다.
 *
 * [BatchJobDefinition]으로 등록하지 않는다. 등록하면 백오피스 수동 실행으로 운영 원장에 가짜 거래를 넣을 수 있다.
 * 실행은 [SampleDataRunner](deploy/sample-data.sh)로만 한다.
 */
@Configuration
internal class SampleDataJobConfig(@Value("\${stablepg.batch.sample-partitions}") private val partitions: Int) : DisposableBean {

    // 파티션 실행 스레드. 빈으로 두면 Spring Boot의 기본 작업 실행기가 물러나므로 이 구성 안에서만 쓰고 닫는다.
    private val partitionExecutor = ThreadPoolTaskExecutor().apply {
        corePoolSize = partitions
        maxPoolSize = partitions
        setThreadNamePrefix("sample-")
        setTaskDecorator(LogContext::inherit)
        setWaitForTasksToCompleteOnShutdown(true)
        initialize()
    }

    override fun destroy() = partitionExecutor.shutdown()

    @Bean
    fun sampleDataJob(jobRepository: JobRepository, sampleMerchantStep: Step, sampleTradeStep: Step): Job =
        JobBuilder(JOB_NAME, jobRepository).start(sampleMerchantStep).next(sampleTradeStep).build()

    @Bean
    @StepScope
    fun sampleSpec(
        @Value("#{jobParameters['$COUNT']}") count: Long,
        @Value("#{jobParameters['$MERCHANT_COUNT']}") merchantCount: Long,
        @Value("#{jobParameters['$FROM_DATE']}") fromDate: String,
        @Value("#{jobParameters['$TO_DATE']}") toDate: String,
    ) = SampleSpecHolder(SampleSpec(count, merchantCount.toInt(), LocalDate.parse(fromDate), LocalDate.parse(toDate)))

    @Bean
    fun sampleMerchantStep(jobRepository: JobRepository, tx: PlatformTransactionManager, sampleMerchantTasklet: Tasklet): Step =
        StepBuilder("sampleMerchantStep", jobRepository).tasklet(sampleMerchantTasklet, tx).build()

    @Bean
    @StepScope
    fun sampleMerchantTasklet(generator: SampleDataGenerator, sampleSpec: SampleSpecHolder): Tasklet = Tasklet { _, context ->
        // 다음 스텝과 재시작이 같은 가맹점을 쓰도록 Job 실행 컨텍스트에 남긴다.
        context.stepContext.stepExecution.jobExecution.executionContext
            .putString(MERCHANT_IDS, generator.createMerchants(sampleSpec.spec.merchantCount).joinToString(","))
        RepeatStatus.FINISHED
    }

    @Bean
    @StepScope
    fun samplePartitioner(sampleSpec: SampleSpecHolder): Partitioner = Partitioner { _ ->
        val count = sampleSpec.spec.count
        (0 until partitions).associate { i ->
            "partition$i" to ExecutionContext().apply {
                putLong(INDEX_FROM, count * i / partitions)
                putLong(INDEX_TO, count * (i + 1) / partitions)
            }
        }
    }

    @Bean
    fun sampleTradeStep(jobRepository: JobRepository, sampleTradeWorker: Step, samplePartitioner: Partitioner): Step =
        StepBuilder("sampleTradeStep", jobRepository)
            .partitioner(sampleTradeWorker.name, samplePartitioner)
            .step(sampleTradeWorker)
            .gridSize(partitions)
            .taskExecutor(partitionExecutor)
            .build()

    @Bean
    fun sampleTradeWorker(
        jobRepository: JobRepository,
        tx: PlatformTransactionManager,
        sampleIndexReader: ItemStreamReader<Long>,
        sampleTradeWriter: ItemWriter<Long>,
    ): Step = StepBuilder("sampleTradeWorker", jobRepository)
        .chunk<Long, Long>(CHUNK, tx)
        .reader(sampleIndexReader)
        .writer(sampleTradeWriter)
        .build()

    /** 파티션 안의 순번(1부터)을 읽는다. 재시작하면 마지막으로 커밋한 청크 다음부터 읽는다. */
    @Bean
    @StepScope
    fun sampleIndexReader(
        @Value("#{stepExecutionContext['$INDEX_FROM']}") from: Long,
        @Value("#{stepExecutionContext['$INDEX_TO']}") to: Long,
    ): ItemStreamReader<Long> = KeysetPageReader("sampleIndex", CHUNK, { it }) { after, limit -> (after + 1..minOf(after + limit, to - from)).toList() }

    @Bean
    @StepScope
    fun sampleTradeWriter(
        @Value("#{stepExecutionContext['$INDEX_FROM']}") from: Long,
        @Value("#{jobExecutionContext['$MERCHANT_IDS']}") merchantIds: String,
        sampleSpec: SampleSpecHolder,
        generator: SampleDataGenerator,
    ): ItemWriter<Long> {
        val merchants = generator.merchants(merchantIds.split(",").map(String::toLong))
        val spec = sampleSpec.spec
        return ItemWriter { chunk -> generator.write(spec, merchants, chunk.items.map { from + it - 1 }) }
    }

    companion object {
        const val JOB_NAME = "sampleDataJob"
        const val COUNT = "count"
        const val MERCHANT_COUNT = "merchantCount"
        const val FROM_DATE = "fromDate"
        const val TO_DATE = "toDate"
        const val MERCHANT_IDS = "sampleMerchantIds"
        private const val INDEX_FROM = "indexFrom"
        private const val INDEX_TO = "indexTo"
        private const val CHUNK = 5000
    }
}

/** 스텝 범위 프록시를 만들 수 있도록 [SampleSpec]을 감싼다. */
internal open class SampleSpecHolder(open val spec: SampleSpec)

/**
 * sampleDataJob 실행. 같은 파라미터가 끝났으면 거부되고, 실패한 실행은 마지막으로 커밋한 청크 다음부터 이어서 처리한다.
 * 프로세스가 죽어 진행 중으로 남은 실행은 잠금을 잡은 뒤 실패로 끝내고 이어서 처리한다.
 */
@Component
internal class SampleDataLauncher(
    private val sampleDataJob: Job,
    private val jobLauncher: JobLauncher,
    private val jobExplorer: JobExplorer,
    private val jobRepository: JobRepository,
    private val lock: BatchLock,
    private val clock: Clock,
) {
    fun launch(spec: SampleSpec): JobExecution {
        require(spec.toDate.isBefore(LocalDate.now(clock.withZone(ZoneId.of("Asia/Seoul"))))) { "toDate는 오늘(KST)보다 이전이어야 합니다: ${spec.toDate}" }
        val parameters = JobParametersBuilder()
            .addLong(SampleDataJobConfig.COUNT, spec.count)
            .addLong(SampleDataJobConfig.MERCHANT_COUNT, spec.merchantCount.toLong())
            .addString(SampleDataJobConfig.FROM_DATE, spec.fromDate.toString())
            .addString(SampleDataJobConfig.TO_DATE, spec.toDate.toString())
            .toJobParameters()
        return lock.withLock(SampleDataJobConfig.JOB_NAME, "all", onBusy = { throw IllegalStateException("sampleDataJob이 이미 실행 중입니다") }) {
            jobExplorer.findRunningJobExecutions(SampleDataJobConfig.JOB_NAME).forEach {
                jobRepository.failStale(it, LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))
            }
            jobLauncher.run(sampleDataJob, parameters)
        }
    }
}

/**
 * 합성 데이터 생성 실행. `deploy/sample-data.sh`가 `--stablepg.sample.count=...`로 실행할 때만 동작한다.
 * 실제 API로 만든 결제가 있는 DB에는 만들지 않는다. 원장과 정산에 가짜 거래가 섞이기 때문이다.
 */
@Component
@ConditionalOnProperty("stablepg.sample.count")
internal class SampleDataRunner(
    private val launcher: SampleDataLauncher,
    private val payments: PaymentSampleWriter,
    private val environment: Environment,
) : ApplicationRunner {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun run(args: ApplicationArguments) {
        check(!payments.hasRealPayments()) { "실제 결제가 있는 DB에는 합성 데이터를 만들지 않습니다" }
        val execution = launcher.launch(
            SampleSpec(
                count = environment.getRequiredProperty("stablepg.sample.count", Long::class.java),
                merchantCount = environment.getRequiredProperty("stablepg.sample.merchant-count", Int::class.java),
                fromDate = LocalDate.parse(environment.getRequiredProperty("stablepg.sample.from-date")),
                toDate = LocalDate.parse(environment.getRequiredProperty("stablepg.sample.to-date")),
            ),
        )
        check(execution.status == BatchStatus.COMPLETED) { "합성 데이터 생성이 실패했습니다. 같은 인자로 다시 실행하면 이어서 만듭니다: ${execution.allFailureExceptions}" }
        log.warn("합성 데이터 생성 완료: executionId={} start={} end={}", execution.id, execution.startTime, execution.endTime)
    }
}
