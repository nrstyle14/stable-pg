package io.stablepg.batch

import io.stablepg.chain.scanner.ScanProgressService
import io.stablepg.payment.ExpirablePayment
import io.stablepg.payment.PaymentExpiryService
import org.slf4j.LoggerFactory
import org.springframework.batch.core.Job
import org.springframework.batch.core.Step
import org.springframework.batch.core.configuration.annotation.StepScope
import org.springframework.batch.core.job.builder.JobBuilder
import org.springframework.batch.core.repository.JobRepository
import org.springframework.batch.core.step.builder.StepBuilder
import org.springframework.batch.item.ExecutionContext
import org.springframework.batch.item.ItemStreamReader
import org.springframework.batch.item.ItemWriter
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.transaction.PlatformTransactionManager
import java.time.Instant

/**
 * paymentExpireJob(설계 9.3, PAY-07). 기준 시각에 만료된 REQUESTED 결제를 EXPIRED로 바꾼다.
 * 기준 시각은 runAt과 스캐너가 읽은 마지막 블록의 시각 중 이른 쪽이다([cutoff]). RPC 장애로 스캔이 멈추면 만료도 멈춘다.
 * expireStep은 청크 500이다. 리더는 기본키 범위로 페이지를 넘기고, 라이터는 아직 REQUESTED인 행만 바꾼다.
 *
 * 만료 대기 건이 많으면 한 번에 최대 stablepg.batch.expire-max-per-run건만 처리하고 멈춘다. 남은 건은 다음 분 실행이
 * 이어서 처리한다(runAt이 더 늦으니 남은 건이 다시 대상이 된다). 한 실행이 스케줄 스레드를 오래 잡지 않게 하려는 것이다.
 */
@Configuration
internal class PaymentExpireJobConfig {

    @Bean
    fun paymentExpireJobDefinition(paymentExpireJob: Job) =
        BatchJobDefinition(paymentExpireJob, RUN_AT, BaseParameterType.INSTANT, purgeHistory = true)

    @Bean
    fun paymentExpireJob(jobRepository: JobRepository, expireStep: Step): Job =
        JobBuilder(JOB_NAME, jobRepository).start(expireStep).build()

    @Bean
    fun expireStep(
        jobRepository: JobRepository,
        transactionManager: PlatformTransactionManager,
        expireReader: ItemStreamReader<ExpirablePayment>,
        expireWriter: ItemWriter<ExpirablePayment>,
    ): Step = StepBuilder("expireStep", jobRepository)
        .chunk<ExpirablePayment, ExpirablePayment>(CHUNK, transactionManager)
        .reader(expireReader)
        .writer(expireWriter)
        .build()

    @Bean
    @StepScope
    fun expireReader(
        @Value("#{jobParameters['$RUN_AT']}") runAt: String,
        @Value("\${stablepg.batch.expire-max-per-run}") maxPerRun: Int,
        payments: PaymentExpiryService,
        scan: ScanProgressService,
    ): ItemStreamReader<ExpirablePayment> = ExpiredPaymentReader(payments, cutoff(Instant.parse(runAt), scan.scannedUntil()), CHUNK, maxPerRun)

    @Bean
    fun expireWriter(payments: PaymentExpiryService): ItemWriter<ExpirablePayment> =
        ItemWriter { chunk -> chunk.items.forEach { payments.expire(it) } }

    companion object {
        /**
         * 만료 기준 시각(설계 9.3). 스캐너가 읽은 마지막 블록의 시각이 runAt보다 이르면 그 시각까지만 만료한다.
         * 그 뒤 블록에 만료 전 입금이 있을 수 있어서다. 스캐너가 한 번도 돌지 않았거나 블록 시각을 모르면 runAt을 쓴다.
         */
        fun cutoff(runAt: Instant, scannedUntil: Instant?): Instant =
            if (scannedUntil != null && scannedUntil.isBefore(runAt)) scannedUntil else runAt

        const val JOB_NAME = "paymentExpireJob"
        const val RUN_AT = "runAt"
        private const val CHUNK = 500
    }
}

/**
 * 기본키 범위 페이지 리더. [pageSize]건씩 기본키 순서로 가져오고, 한 실행에서 [maxPerRun]건을 넘겨주면 더 읽지 않는다.
 * 마지막으로 넘긴 결제 ID와 넘긴 건수를 ExecutionContext에 남겨, 재시작하면 그다음부터 읽고 한도도 이어서 센다(BAT-03).
 */
internal class ExpiredPaymentReader(
    private val payments: PaymentExpiryService,
    private val cutoff: Instant,
    private val pageSize: Int,
    private val maxPerRun: Int,
) : ItemStreamReader<ExpirablePayment> {
    private val log = LoggerFactory.getLogger(javaClass)
    private val buffer = ArrayDeque<ExpirablePayment>()
    private var lastReadId = 0L
    private var lastFetchedId = 0L
    private var readCount = 0
    private var fetchedCount = 0
    private var exhausted = false

    init {
        require(pageSize > 0 && maxPerRun > 0) { "페이지 크기와 실행당 한도는 양수여야 합니다" }
    }

    override fun open(executionContext: ExecutionContext) {
        lastReadId = executionContext.getLong(LAST_ID, 0L)
        lastFetchedId = lastReadId
        readCount = executionContext.getInt(READ, 0)
        fetchedCount = readCount
    }

    override fun read(): ExpirablePayment? {
        if (buffer.isEmpty() && !exhausted) fetch()
        return buffer.removeFirstOrNull()?.also {
            lastReadId = it.id
            readCount++
        }
    }

    private fun fetch() {
        val remaining = maxPerRun - fetchedCount
        if (remaining <= 0) {
            exhausted = true
            // 한도에 닿았다. 남은 건이 있는지 한 건만 확인해 알린다.
            if (payments.findExpired(cutoff, lastFetchedId, 1).isNotEmpty()) {
                log.info("결제 만료 실행당 한도 {}건에 닿았습니다. 남은 건은 다음 실행에서 처리합니다", maxPerRun)
            }
            return
        }
        val size = minOf(pageSize, remaining)
        val page = payments.findExpired(cutoff, lastFetchedId, size)
        if (page.size < size) exhausted = true
        page.lastOrNull()?.let { lastFetchedId = it.id }
        fetchedCount += page.size
        buffer.addAll(page)
    }

    override fun update(executionContext: ExecutionContext) {
        executionContext.putLong(LAST_ID, lastReadId)
        executionContext.putInt(READ, readCount)
    }

    companion object {
        private const val LAST_ID = "expire.lastId"
        private const val READ = "expire.readCount"
    }
}
