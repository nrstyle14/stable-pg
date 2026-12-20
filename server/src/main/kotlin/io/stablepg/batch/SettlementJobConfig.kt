package io.stablepg.batch

import io.stablepg.common.trace.LogContext
import io.stablepg.payment.SettlementPayment
import io.stablepg.refund.SettlementRefund
import io.stablepg.settlement.SettlementProcessing
import io.stablepg.settlement.SettlementView
import org.springframework.batch.core.Job
import org.springframework.batch.core.Step
import org.springframework.batch.core.configuration.annotation.StepScope
import org.springframework.batch.core.job.builder.JobBuilder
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
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import org.springframework.transaction.PlatformTransactionManager
import java.time.LocalDate

/**
 * settlementJob(설계 9.4, STL-01~07). 기준일 settleDate(KST)의 승인 결제와 완료 환불로 가맹점별 정산을 만든다.
 *
 * 1. prepareStep: 정산 행을 CALCULATED로 만든다.
 * 2. collectPaymentStep, 3. collectRefundStep: 가맹점 ID 범위로 파티셔닝하고 청크 1000으로 명세를 넣는다.
 * 4. calculateStep: 가맹점 ID 범위로 파티셔닝해 명세를 합산한다.
 * verifyStep: 4번 뒤 원장과 맞춰 보고, 다르면 Job을 실패시킨다.
 * 5. confirmStep: 청크 100으로 확정·이월·보류한다. 온체인 전송은 하지 않는다. 출금 행만 만들고 출금 워커가 보낸다.
 *
 * 실패하면 같은 settleDate로 다시 실행해 실패한 스텝과 파티션부터 재시작한다(BAT-03). 쓰기는 모두 유일 제약과 조건부 갱신이라
 * 다시 실행해도 결과가 같다(STL-05).
 */
@Configuration
internal class SettlementJobConfig(@Value("\${stablepg.batch.settlement-partitions}") private val partitions: Int) : DisposableBean {

    // 파티션 실행 스레드. 빈으로 두면 Spring Boot의 기본 작업 실행기가 물러나므로 이 구성 안에서만 쓰고 닫는다.
    private val partitionExecutor = ThreadPoolTaskExecutor().apply {
        corePoolSize = partitions
        maxPoolSize = partitions
        setThreadNamePrefix("settlement-")
        setTaskDecorator(LogContext::inherit)
        setWaitForTasksToCompleteOnShutdown(true)
        initialize()
    }

    override fun destroy() = partitionExecutor.shutdown()

    @Bean
    fun settlementJobDefinition(settlementJob: Job) = BatchJobDefinition(settlementJob, SETTLE_DATE, BaseParameterType.DATE)

    @Bean
    fun settlementJob(
        jobRepository: JobRepository,
        prepareStep: Step,
        collectPaymentStep: Step,
        collectRefundStep: Step,
        calculateStep: Step,
        verifyStep: Step,
        confirmStep: Step,
    ): Job = JobBuilder(JOB_NAME, jobRepository)
        .start(prepareStep)
        .next(collectPaymentStep)
        .next(collectRefundStep)
        .next(calculateStep)
        .next(verifyStep)
        .next(confirmStep)
        .build()

    // ---- 1. prepareStep ----

    @Bean
    fun prepareStep(jobRepository: JobRepository, tx: PlatformTransactionManager, prepareTasklet: Tasklet): Step =
        StepBuilder("prepareStep", jobRepository).tasklet(prepareTasklet, tx).build()

    @Bean
    @StepScope
    fun prepareTasklet(@Value("#{jobParameters['$SETTLE_DATE']}") settleDate: String, processing: SettlementProcessing): Tasklet =
        Tasklet { _, _ -> processing.prepare(LocalDate.parse(settleDate)); RepeatStatus.FINISHED }

    // ---- 파티셔닝 ----

    @Bean
    @StepScope
    fun merchantRangePartitioner(@Value("#{jobParameters['$SETTLE_DATE']}") settleDate: String, processing: SettlementProcessing): Partitioner =
        MerchantRangePartitioner(processing.merchantRange(LocalDate.parse(settleDate)), partitions)

    private fun partitioned(name: String, jobRepository: JobRepository, worker: Step, partitioner: Partitioner): Step =
        StepBuilder(name, jobRepository)
            .partitioner(worker.name, partitioner)
            .step(worker)
            .gridSize(partitions)
            .taskExecutor(partitionExecutor)
            .build()

    // ---- 2. collectPaymentStep ----

    @Bean
    fun collectPaymentStep(jobRepository: JobRepository, collectPaymentWorker: Step, merchantRangePartitioner: Partitioner): Step =
        partitioned("collectPaymentStep", jobRepository, collectPaymentWorker, merchantRangePartitioner)

    @Bean
    fun collectPaymentWorker(
        jobRepository: JobRepository,
        tx: PlatformTransactionManager,
        collectPaymentReader: ItemStreamReader<SettlementPayment>,
        collectPaymentWriter: ItemWriter<SettlementPayment>,
    ): Step = StepBuilder("collectPaymentWorker", jobRepository)
        .chunk<SettlementPayment, SettlementPayment>(COLLECT_CHUNK, tx)
        .reader(collectPaymentReader)
        .writer(collectPaymentWriter)
        .build()

    @Bean
    @StepScope
    fun collectPaymentReader(
        @Value("#{jobParameters['$SETTLE_DATE']}") settleDate: String,
        @Value("#{stepExecutionContext['$MERCHANT_FROM']}") merchantFrom: Long,
        @Value("#{stepExecutionContext['$MERCHANT_TO']}") merchantTo: Long,
        processing: SettlementProcessing,
    ): ItemStreamReader<SettlementPayment> {
        val date = LocalDate.parse(settleDate)
        return KeysetPageReader("collectPayment", COLLECT_CHUNK, SettlementPayment::id) { afterId, limit ->
            processing.findApprovedPayments(date, merchantFrom, merchantTo, afterId, limit)
        }
    }

    @Bean
    @StepScope
    fun collectPaymentWriter(@Value("#{jobParameters['$SETTLE_DATE']}") settleDate: String, processing: SettlementProcessing): ItemWriter<SettlementPayment> {
        val date = LocalDate.parse(settleDate)
        return ItemWriter { chunk -> processing.addPaymentItems(date, chunk.items) }
    }

    // ---- 3. collectRefundStep ----

    @Bean
    fun collectRefundStep(jobRepository: JobRepository, collectRefundWorker: Step, merchantRangePartitioner: Partitioner): Step =
        partitioned("collectRefundStep", jobRepository, collectRefundWorker, merchantRangePartitioner)

    @Bean
    fun collectRefundWorker(
        jobRepository: JobRepository,
        tx: PlatformTransactionManager,
        collectRefundReader: ItemStreamReader<SettlementRefund>,
        collectRefundWriter: ItemWriter<SettlementRefund>,
    ): Step = StepBuilder("collectRefundWorker", jobRepository)
        .chunk<SettlementRefund, SettlementRefund>(COLLECT_CHUNK, tx)
        .reader(collectRefundReader)
        .writer(collectRefundWriter)
        .build()

    @Bean
    @StepScope
    fun collectRefundReader(
        @Value("#{jobParameters['$SETTLE_DATE']}") settleDate: String,
        @Value("#{stepExecutionContext['$MERCHANT_FROM']}") merchantFrom: Long,
        @Value("#{stepExecutionContext['$MERCHANT_TO']}") merchantTo: Long,
        processing: SettlementProcessing,
    ): ItemStreamReader<SettlementRefund> {
        val date = LocalDate.parse(settleDate)
        return KeysetPageReader("collectRefund", COLLECT_CHUNK, SettlementRefund::id) { afterId, limit ->
            processing.findCompletedRefunds(date, merchantFrom, merchantTo, afterId, limit)
        }
    }

    @Bean
    @StepScope
    fun collectRefundWriter(@Value("#{jobParameters['$SETTLE_DATE']}") settleDate: String, processing: SettlementProcessing): ItemWriter<SettlementRefund> {
        val date = LocalDate.parse(settleDate)
        return ItemWriter { chunk -> processing.addRefundItems(date, chunk.items) }
    }

    // ---- 4. calculateStep ----

    @Bean
    fun calculateStep(jobRepository: JobRepository, calculateWorker: Step, merchantRangePartitioner: Partitioner): Step =
        partitioned("calculateStep", jobRepository, calculateWorker, merchantRangePartitioner)

    @Bean
    fun calculateWorker(jobRepository: JobRepository, tx: PlatformTransactionManager, calculateTasklet: Tasklet): Step =
        StepBuilder("calculateWorker", jobRepository).tasklet(calculateTasklet, tx).build()

    @Bean
    @StepScope
    fun calculateTasklet(
        @Value("#{jobParameters['$SETTLE_DATE']}") settleDate: String,
        @Value("#{stepExecutionContext['$MERCHANT_FROM']}") merchantFrom: Long,
        @Value("#{stepExecutionContext['$MERCHANT_TO']}") merchantTo: Long,
        processing: SettlementProcessing,
    ): Tasklet = Tasklet { _, _ ->
        processing.calculate(LocalDate.parse(settleDate), merchantFrom, merchantTo)
        RepeatStatus.FINISHED
    }

    // ---- 4번 뒤 검증 ----

    @Bean
    fun verifyStep(jobRepository: JobRepository, tx: PlatformTransactionManager, verifyTasklet: Tasklet): Step =
        StepBuilder("verifyStep", jobRepository).tasklet(verifyTasklet, tx).build()

    @Bean
    @StepScope
    fun verifyTasklet(@Value("#{jobParameters['$SETTLE_DATE']}") settleDate: String, processing: SettlementProcessing): Tasklet =
        Tasklet { _, _ -> processing.verify(LocalDate.parse(settleDate)); RepeatStatus.FINISHED }

    // ---- 5. confirmStep ----

    @Bean
    fun confirmStep(
        jobRepository: JobRepository,
        tx: PlatformTransactionManager,
        confirmReader: ItemStreamReader<SettlementView>,
        confirmWriter: ItemWriter<SettlementView>,
    ): Step = StepBuilder("confirmStep", jobRepository)
        .chunk<SettlementView, SettlementView>(CONFIRM_CHUNK, tx)
        .reader(confirmReader)
        .writer(confirmWriter)
        .build()

    @Bean
    @StepScope
    fun confirmReader(@Value("#{jobParameters['$SETTLE_DATE']}") settleDate: String, processing: SettlementProcessing): ItemStreamReader<SettlementView> {
        val date = LocalDate.parse(settleDate)
        return KeysetPageReader("confirm", CONFIRM_CHUNK, SettlementView::id) { afterId, limit -> processing.findCalculated(date, afterId, limit) }
    }

    @Bean
    fun confirmWriter(processing: SettlementProcessing): ItemWriter<SettlementView> =
        ItemWriter { chunk -> chunk.items.forEach { processing.confirm(it.id) } }

    companion object {
        const val JOB_NAME = "settlementJob"
        const val SETTLE_DATE = "settleDate"
        const val MERCHANT_FROM = "merchantFrom"
        const val MERCHANT_TO = "merchantTo"
        private const val COLLECT_CHUNK = 1000
        private const val CONFIRM_CHUNK = 100
    }
}

/**
 * 가맹점 ID 범위 파티셔너(BAT-02). 기준일 정산의 최소~최대 가맹점 ID를 [gridSize]개 구간으로 나눈다.
 * 정산이 없으면 빈 구간 하나를 만든다.
 */
internal class MerchantRangePartitioner(private val range: Pair<Long, Long>?, private val gridSize: Int) : Partitioner {
    init {
        require(gridSize > 0) { "파티션 수는 양수여야 합니다" }
    }

    override fun partition(requested: Int): Map<String, ExecutionContext> {
        if (range == null) return mapOf(name(0) to context(1, 0))
        val (min, max) = range
        val span = max - min + 1
        val size = (span + gridSize - 1) / gridSize
        return (0 until gridSize).mapNotNull { i ->
            val from = min + i * size
            if (from > max) return@mapNotNull null
            name(i) to context(from, minOf(max, from + size - 1))
        }.toMap()
    }

    private fun name(i: Int) = "partition$i"

    private fun context(from: Long, to: Long) = ExecutionContext().apply {
        putLong(SettlementJobConfig.MERCHANT_FROM, from)
        putLong(SettlementJobConfig.MERCHANT_TO, to)
    }
}

/**
 * 기본키 범위 페이지 리더. [fetch]로 afterId 다음부터 [pageSize]건씩 가져오고, 마지막으로 넘긴 ID를 ExecutionContext에
 * 남겨 재시작하면 그다음부터 읽는다(BAT-03). ID는 청크가 커밋될 때 함께 저장되므로, 재시작은 마지막으로 커밋한 청크 다음부터다.
 */
internal class KeysetPageReader<T : Any>(
    private val name: String,
    private val pageSize: Int,
    private val idOf: (T) -> Long,
    private val fetch: (afterId: Long, limit: Int) -> List<T>,
) : ItemStreamReader<T> {
    private val buffer = ArrayDeque<T>()
    private var lastReadId = 0L
    private var lastFetchedId = 0L
    private var exhausted = false

    override fun open(executionContext: ExecutionContext) {
        lastReadId = executionContext.getLong(key(), 0L)
        lastFetchedId = lastReadId
    }

    override fun read(): T? {
        if (buffer.isEmpty() && !exhausted) {
            val page = fetch(lastFetchedId, pageSize)
            if (page.size < pageSize) exhausted = true
            page.lastOrNull()?.let { lastFetchedId = idOf(it) }
            buffer.addAll(page)
        }
        return buffer.removeFirstOrNull()?.also { lastReadId = idOf(it) }
    }

    override fun update(executionContext: ExecutionContext) {
        executionContext.putLong(key(), lastReadId)
    }

    private fun key() = "$name.lastId"
}
