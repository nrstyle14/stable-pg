package io.stablepg.batch

import io.stablepg.chain.scanner.ChainRpcClient
import io.stablepg.chain.scanner.ReconTransfer
import io.stablepg.common.config.StablePgProperties
import io.stablepg.payment.SettlementPayment
import io.stablepg.reconciliation.BalanceTargetPage
import io.stablepg.reconciliation.ReconProcessing
import org.slf4j.LoggerFactory
import org.springframework.batch.core.Job
import org.springframework.batch.core.Step
import org.springframework.batch.core.configuration.annotation.StepScope
import org.springframework.batch.core.job.builder.JobBuilder
import org.springframework.batch.core.repository.JobRepository
import org.springframework.batch.core.step.builder.StepBuilder
import org.springframework.batch.core.step.tasklet.Tasklet
import org.springframework.batch.item.ItemStreamReader
import org.springframework.batch.item.ItemWriter
import org.springframework.batch.repeat.RepeatStatus
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.interceptor.DefaultTransactionAttribute
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigInteger
import java.time.LocalDate

/**
 * reconciliationJob(설계 9.5, REC-01~06, CHN-04). 기준일 reconDate(KST)의 원장, 온체인 전송, 정산을 대조한다.
 *
 * 1. openRunStep: recon_run을 만들고, 잔액 확인에 쓸 블록(스캐너가 처리를 마친 블록)을 고정해 Job 실행 컨텍스트에 둔다.
 *    재시작하면 같은 recon_run과 같은 블록을 이어 쓴다.
 * 2. depositMatchStep, 3. ledgerToChainStep, 4. withdrawalMatchStep: 청크 1000.
 * 5. balanceCheckStep: 200개 주소씩 온체인 잔액을 조회한다. RPC를 트랜잭션 밖에서 부르려고 태스크릿을 트랜잭션 없이 돌리고,
 *    판정과 기록만 페이지마다 트랜잭션으로 묶는다.
 * 6. settlementCoverageStep: 청크 1000.
 * 7. closeRunStep: 종료 시각을 기록한다. 건수와 금액은 2~6번이 청크마다 recon_run에 더한다.
 *
 * 불일치는 (type, dedup_key) 유일 제약으로 등록하므로 다시 실행해도 같은 불일치가 늘지 않는다. 불일치를 해결 처리하지 않는다.
 */
@Configuration
internal class ReconciliationJobConfig {
    private val log = LoggerFactory.getLogger(javaClass)

    @Bean
    fun reconciliationJobDefinition(reconciliationJob: Job) = BatchJobDefinition(reconciliationJob, RECON_DATE, BaseParameterType.DATE)

    @Bean
    fun reconciliationJob(
        jobRepository: JobRepository,
        openRunStep: Step,
        depositMatchStep: Step,
        ledgerToChainStep: Step,
        withdrawalMatchStep: Step,
        balanceCheckStep: Step,
        settlementCoverageStep: Step,
        closeRunStep: Step,
    ): Job = JobBuilder(JOB_NAME, jobRepository)
        .start(openRunStep)
        .next(depositMatchStep)
        .next(ledgerToChainStep)
        .next(withdrawalMatchStep)
        .next(balanceCheckStep)
        .next(settlementCoverageStep)
        .next(closeRunStep)
        .build()

    // ---- 1. openRunStep ----

    @Bean
    fun openRunStep(jobRepository: JobRepository, transactionManager: PlatformTransactionManager, recon: ReconProcessing): Step =
        StepBuilder("openRunStep", jobRepository).tasklet({ _, chunk ->
            val jobContext = chunk.stepContext.stepExecution.jobExecution.executionContext
            if (!jobContext.containsKey(RUN_ID)) {
                val date = LocalDate.parse(chunk.stepContext.jobParameters[RECON_DATE].toString())
                val pinned = checkNotNull(recon.scannedBlock()) { "스캐너가 아직 블록을 처리하지 않아 잔액 확인 블록을 고정할 수 없습니다" }
                jobContext.putLong(RUN_ID, recon.openRun(date))
                jobContext.putLong(PINNED_BLOCK, pinned)
            }
            RepeatStatus.FINISHED
        }, transactionManager).build()

    // ---- 2. depositMatchStep ----

    @Bean
    fun depositMatchStep(
        jobRepository: JobRepository,
        transactionManager: PlatformTransactionManager,
        depositReader: ItemStreamReader<ReconTransfer>,
        depositWriter: ItemWriter<ReconTransfer>,
    ): Step = StepBuilder("depositMatchStep", jobRepository)
        .chunk<ReconTransfer, ReconTransfer>(CHUNK, transactionManager)
        .reader(depositReader).writer(depositWriter).build()

    @Bean
    @StepScope
    fun depositReader(@Value("#{jobParameters['$RECON_DATE']}") date: String, recon: ReconProcessing): ItemStreamReader<ReconTransfer> =
        KeysetPageReader("deposit", CHUNK, ReconTransfer::id) { afterId, limit -> recon.findDeposits(LocalDate.parse(date), afterId, limit) }

    @Bean
    @StepScope
    fun depositWriter(@Value("#{jobExecutionContext['$RUN_ID']}") runId: Long, recon: ReconProcessing): ItemWriter<ReconTransfer> =
        ItemWriter { chunk -> recon.checkDeposits(runId, chunk.items) }

    // ---- 3. ledgerToChainStep ----

    @Bean
    fun ledgerToChainStep(
        jobRepository: JobRepository,
        transactionManager: PlatformTransactionManager,
        approvalReader: ItemStreamReader<SettlementPayment>,
        approvalWriter: ItemWriter<SettlementPayment>,
    ): Step = StepBuilder("ledgerToChainStep", jobRepository)
        .chunk<SettlementPayment, SettlementPayment>(CHUNK, transactionManager)
        .reader(approvalReader).writer(approvalWriter).build()

    @Bean
    @StepScope
    fun approvalReader(@Value("#{jobParameters['$RECON_DATE']}") date: String, recon: ReconProcessing): ItemStreamReader<SettlementPayment> =
        KeysetPageReader("approval", CHUNK, SettlementPayment::id) { afterId, limit -> recon.findApprovals(LocalDate.parse(date), afterId, limit) }

    @Bean
    @StepScope
    fun approvalWriter(@Value("#{jobExecutionContext['$RUN_ID']}") runId: Long, recon: ReconProcessing): ItemWriter<SettlementPayment> =
        ItemWriter { chunk -> recon.checkApprovals(runId, chunk.items) }

    // ---- 4. withdrawalMatchStep ----

    @Bean
    fun withdrawalMatchStep(
        jobRepository: JobRepository,
        transactionManager: PlatformTransactionManager,
        withdrawalTransferReader: ItemStreamReader<ReconTransfer>,
        withdrawalTransferWriter: ItemWriter<ReconTransfer>,
    ): Step = StepBuilder("withdrawalMatchStep", jobRepository)
        .chunk<ReconTransfer, ReconTransfer>(CHUNK, transactionManager)
        .reader(withdrawalTransferReader).writer(withdrawalTransferWriter).build()

    @Bean
    @StepScope
    fun withdrawalTransferReader(@Value("#{jobParameters['$RECON_DATE']}") date: String, recon: ReconProcessing): ItemStreamReader<ReconTransfer> =
        KeysetPageReader("withdrawal", CHUNK, ReconTransfer::id) { afterId, limit -> recon.findWithdrawals(LocalDate.parse(date), afterId, limit) }

    @Bean
    @StepScope
    fun withdrawalTransferWriter(@Value("#{jobExecutionContext['$RUN_ID']}") runId: Long, recon: ReconProcessing): ItemWriter<ReconTransfer> =
        ItemWriter { chunk -> recon.checkWithdrawals(runId, chunk.items) }

    // ---- 5. balanceCheckStep ----

    @Bean
    fun balanceCheckStep(
        jobRepository: JobRepository,
        transactionManager: PlatformTransactionManager,
        balanceCheckTasklet: Tasklet,
    ): Step = StepBuilder("balanceCheckStep", jobRepository)
        .tasklet(balanceCheckTasklet, transactionManager)
        // 온체인 잔액 조회(RPC)를 트랜잭션 밖에서 하려고 스텝 트랜잭션을 쓰지 않는다. 기록은 태스크릿이 페이지마다 트랜잭션으로 묶는다.
        .transactionAttribute(DefaultTransactionAttribute(TransactionDefinition.PROPAGATION_NOT_SUPPORTED))
        .build()

    /**
     * 한 번 실행에 주소 200개를 처리하고 CONTINUABLE을 돌려준다. 진행 위치(구간, 마지막 ID)와 온체인 합계는 스텝 실행 컨텍스트에 둔다.
     * 구간 0은 기준일에 만든 결제의 입금 주소, 구간 1은 수집이 확정되지 않은 입금 주소, 구간 2는 수탁 지갑과 합계 비교다.
     * 합계 비교(REC-06)는 등록할 불일치 유형이 없어 결과를 로그로 남긴다.
     * 원장은 컨펌 수를 채운 전송만 반영하므로 합계 비교에는 고정 블록보다 컨펌 수만큼 앞선 블록의 잔액을 쓴다. 두 블록 사이에
     * 수집한 전송이 있는 입금 주소만 다시 읽는다. 그 밖의 주소는 고정 블록의 잔액을 써서, 방금 등록한 미감지 입금이 원장과 어긋나지 않게 한다.
     */
    @Bean
    @StepScope
    fun balanceCheckTasklet(
        @Value("#{jobParameters['$RECON_DATE']}") dateText: String,
        @Value("#{jobExecutionContext['$RUN_ID']}") runId: Long,
        @Value("#{jobExecutionContext['$PINNED_BLOCK']}") pinnedBlock: Long,
        recon: ReconProcessing,
        rpc: ChainRpcClient,
        properties: StablePgProperties,
        transactionManager: PlatformTransactionManager,
    ): Tasklet {
        val date = LocalDate.parse(dateText)
        val tx = TransactionTemplate(transactionManager)
        val token = properties.token.normalizedAddress
        val confirmedBlock = maxOf(0L, pinnedBlock - properties.chain.confirmations)
        return Tasklet { _, chunk ->
            val context = chunk.stepContext.stepExecution.executionContext
            val phase = context.getInt(PHASE, 0)
            val lastId = context.getLong(LAST_ID, 0L)
            val onchainTotal = BigInteger(context.getString(ONCHAIN_DEPOSIT, "0"))
            if (phase == 2) {
                val vault = rpc.tokenBalanceAt(token, properties.vault.normalizedAddress, confirmedBlock)
                val (deposit, vaultLedger) = recon.custodyBalances()
                if (onchainTotal == deposit && vault == vaultLedger) {
                    log.info("수탁 자산 잔액이 원장과 일치합니다: block={} deposit={} vault={}", confirmedBlock, deposit, vault)
                } else {
                    log.error(
                        "수탁 자산 잔액이 원장과 다릅니다(REC-06): block={} 입금주소합={} CUSTODY_DEPOSIT={} 수탁지갑={} CUSTODY_VAULT={}",
                        confirmedBlock, onchainTotal, deposit, vault, vaultLedger,
                    )
                }
                return@Tasklet RepeatStatus.FINISHED
            }
            val page: BalanceTargetPage =
                if (phase == 0) recon.recentTargets(date, lastId, BALANCE_PAGE) else recon.unsweptTargets(date, lastId, BALANCE_PAGE)
            val targets = page.targets.distinctBy { it.address }
            val balances = targets.associate { it.address to rpc.tokenBalanceAt(token, it.address, pinnedBlock) }
            if (targets.isNotEmpty()) tx.executeWithoutResult { recon.checkBalances(runId, date, pinnedBlock, targets, balances) }
            val moved = recon.movedAddresses(balances.keys.toList(), confirmedBlock, pinnedBlock)
            val confirmed = balances.map { (address, balance) -> if (address in moved) rpc.tokenBalanceAt(token, address, confirmedBlock) else balance }
            context.putString(ONCHAIN_DEPOSIT, confirmed.fold(onchainTotal, BigInteger::add).toString())
            if (page.exhausted) {
                context.putInt(PHASE, phase + 1)
                context.putLong(LAST_ID, 0L)
            } else {
                context.putLong(LAST_ID, page.nextId)
            }
            RepeatStatus.CONTINUABLE
        }
    }

    // ---- 6. settlementCoverageStep ----

    @Bean
    fun settlementCoverageStep(
        jobRepository: JobRepository,
        transactionManager: PlatformTransactionManager,
        coverageReader: ItemStreamReader<SettlementPayment>,
        coverageWriter: ItemWriter<SettlementPayment>,
    ): Step = StepBuilder("settlementCoverageStep", jobRepository)
        .chunk<SettlementPayment, SettlementPayment>(CHUNK, transactionManager)
        .reader(coverageReader).writer(coverageWriter).build()

    @Bean
    @StepScope
    fun coverageReader(@Value("#{jobParameters['$RECON_DATE']}") date: String, recon: ReconProcessing): ItemStreamReader<SettlementPayment> =
        KeysetPageReader("coverage", CHUNK, SettlementPayment::id) { afterId, limit -> recon.findApprovals(LocalDate.parse(date), afterId, limit) }

    @Bean
    @StepScope
    fun coverageWriter(@Value("#{jobExecutionContext['$RUN_ID']}") runId: Long, recon: ReconProcessing): ItemWriter<SettlementPayment> =
        ItemWriter { chunk -> recon.checkSettlementCoverage(runId, chunk.items) }

    // ---- 7. closeRunStep ----

    @Bean
    fun closeRunStep(jobRepository: JobRepository, transactionManager: PlatformTransactionManager, recon: ReconProcessing): Step =
        StepBuilder("closeRunStep", jobRepository).tasklet({ _, chunk ->
            recon.finishRun(chunk.stepContext.stepExecution.jobExecution.executionContext.getLong(RUN_ID))
            RepeatStatus.FINISHED
        }, transactionManager).build()

    companion object {
        const val JOB_NAME = "reconciliationJob"
        const val RECON_DATE = "reconDate"
        const val RUN_ID = "reconRunId"
        const val PINNED_BLOCK = "pinnedBlock"
        private const val CHUNK = 1000
        private const val BALANCE_PAGE = 200
        private const val PHASE = "balance.phase"
        private const val LAST_ID = "balance.lastId"
        private const val ONCHAIN_DEPOSIT = "balance.onchainDeposit"
    }
}
