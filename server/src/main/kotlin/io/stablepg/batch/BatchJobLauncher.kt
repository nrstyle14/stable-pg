package io.stablepg.batch

import io.stablepg.common.error.ErrorCode
import io.stablepg.common.error.StablePgException
import org.slf4j.LoggerFactory
import org.springframework.batch.core.BatchStatus
import org.springframework.batch.core.ExitStatus
import org.springframework.batch.core.JobExecution
import org.springframework.batch.core.Job
import org.springframework.batch.core.JobParametersBuilder
import org.springframework.batch.core.explore.JobExplorer
import org.springframework.batch.core.launch.JobLauncher
import org.springframework.batch.core.repository.JobExecutionAlreadyRunningException
import org.springframework.batch.core.repository.JobRepository
import org.springframework.batch.core.repository.JobInstanceAlreadyCompleteException
import org.springframework.batch.core.repository.JobRestartException
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit

/** 실행 경로. 실행 이력(BATCH_JOB_EXECUTION_PARAMS)에 남는 식별하지 않는 파라미터다. */
enum class BatchTrigger { SCHEDULE, MANUAL }

/** 실행 결과. */
sealed interface BatchRunResult {
    /** 실행했다. 실패했더라도 실행 이력이 남는다. */
    data class Executed(val executionId: Long, val status: BatchStatus, val readCount: Long, val writeCount: Long) : BatchRunResult

    /** 같은 Job, 같은 기준값이 진행 중이거나 이미 완료돼 실행하지 않았다. */
    data class Rejected(val reason: String) : BatchRunResult
}

/** 기준값 파라미터의 종류. 같은 값이 다른 표기로 들어와도 같은 JobInstance가 되도록 정규화한다. */
internal enum class BaseParameterType {
    /** 시각. ISO-8601 오프셋 시각 또는 순간을 받아 UTC 밀리초 단위 순간 표기로 바꾼다. 미래 시각은 받지 않는다. */
    INSTANT,

    /** 기준일. yyyy-MM-dd. 기준일의 하루는 KST 기준이다(설계 9.2). */
    DATE,
}

/**
 * Job과 그 기준값 파라미터 이름.
 * [purgeHistory]가 true인 Job만 오래된 실행 이력을 지운다([BatchHistoryCleaner]). 기준일 Job의 이력을 지우면 같은 기준일이
 * rerun 없이 다시 실행될 수 있어(BAT-05) 기준일 Job에는 켜지 않는다.
 */
internal data class BatchJobDefinition(
    val job: Job,
    val baseParameter: String,
    val type: BaseParameterType,
    val purgeHistory: Boolean = false,
)

/**
 * 배치 Job의 공통 실행 진입점(설계 9.2, BAT-05). 스케줄 실행과 수동 실행이 모두 이것을 쓴다.
 *
 * - 기준값(runAt, settleDate 등)은 식별 파라미터다. 같은 Job·같은 기준값은 같은 JobInstance라 완료 후 다시 실행되지 않고,
 *   실패한 실행은 실패한 스텝부터 재시작된다(BAT-03).
 * - rerun이면 식별 파라미터 rerun(요청 시각)을 더해 새 JobInstance로 실행한다(BAT-04). 쓰기는 모두 조건부·유일 제약 기반이라 결과가 같다.
 * - 같은 Job·같은 기준값이 진행 중이면 rerun이어도 거부한다. rerun은 JobInstance가 달라 Spring Batch가 막지 않으므로
 *   Job·기준값 단위 DB 이름 잠금([BatchLock])으로 막는다. 서버가 여러 대여도 같다.
 * - 잠금을 잡았는데 진행 중 실행이 남아 있으면 프로세스가 죽어 멈춘 실행이다. 거부하고, 운영자가 [failStale]로 정리한 뒤
 *   다시 실행하면 실패한 스텝부터 재시작된다(BAT-03).
 * - 같은 JobInstance를 만들려다 생기는 오류(진행 중, 완료됨, 인스턴스 유일 키 중복, 생성 트랜잭션 교착)는 모두 거부로 돌려준다.
 */
@Service
class BatchJobLauncher internal constructor(
    definitions: List<BatchJobDefinition>,
    private val jobLauncher: JobLauncher,
    private val jobExplorer: JobExplorer,
    private val jobRepository: JobRepository,
    private val lock: BatchLock,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val byName = definitions.associateBy { it.job.name }

    /** @param requestedBy 수동 실행한 운영자(ADMIN:{id}). 식별하지 않는 파라미터로 실행 이력에 남는다. 스케줄 실행은 null이다. */
    fun launch(jobName: String, base: String, trigger: BatchTrigger, rerun: Boolean = false, requestedBy: String? = null): BatchRunResult {
        val definition = byName[jobName] ?: throw IllegalArgumentException("등록되지 않은 Job입니다: $jobName")
        val normalized = normalize(definition.type, base)
        return lock.withLock(jobName, normalized, onBusy = { reject(jobName, normalized, "같은 기준값으로 실행 중입니다") }) {
            run(definition, normalized, trigger, if (rerun) Instant.now(clock).toEpochMilli() else null, requestedBy)
        }
    }

    /**
     * 실패한 실행 재시작(ADM-07, BAT-03). 그 실행과 같은 식별 파라미터(기준값, rerun)로 다시 실행해 같은 JobInstance가
     * 실패한 스텝부터 이어서 처리한다. 실패(FAILED)나 중지(STOPPED)된 실행만 받는다.
     *
     * @return 실행이 없으면 null
     */
    fun restart(executionId: Long, trigger: BatchTrigger, requestedBy: String? = null): BatchRunResult? {
        val execution = jobExplorer.getJobExecution(executionId) ?: return null
        val jobName = execution.jobInstance.jobName
        val definition = byName[jobName] ?: return reject(jobName, "-", "등록되지 않은 Job입니다")
        val base = execution.jobParameters.getString(definition.baseParameter) ?: return reject(jobName, "-", "기준값이 없는 실행입니다")
        if (execution.status != BatchStatus.FAILED && execution.status != BatchStatus.STOPPED) {
            return reject(jobName, base, "실패한 실행만 재시작할 수 있습니다: ${execution.status}")
        }
        val rerun = execution.jobParameters.getLong(RERUN)
        return lock.withLock(jobName, base, onBusy = { reject(jobName, base, "같은 기준값으로 실행 중입니다") }) {
            run(definition, base, trigger, rerun, requestedBy)
        }
    }

    /** 등록된 Job 이름. */
    val jobNames: Set<String> get() = byName.keys

    /** Job의 기준값 파라미터 이름. 실행 이력에 기준값을 보여 줄 때 쓴다. */
    fun baseParameterOf(jobName: String): String? = byName[jobName]?.baseParameter

    /**
     * 멈춘 실행 정리. 프로세스가 실행 중에 죽어 진행 중(STARTING·STARTED·STOPPING)으로 남은 실행과 그 스텝을 FAILED로 끝낸다.
     * 같은 잠금을 잡고 하므로, 잠금을 잡았다는 것 자체가 살아 있는 실행이 없다는 뜻이다. 잡지 못하면 실행 중이라 정리하지 않는다.
     * 정리한 뒤 같은 기준값으로 실행하면 같은 JobInstance가 실패한 스텝부터 재시작된다.
     *
     * @return 정리한 실행 ID 목록
     * @throws IllegalStateException 같은 기준값이 지금 실행 중일 때
     */
    fun failStale(jobName: String, base: String): List<Long> {
        val definition = byName[jobName] ?: throw IllegalArgumentException("등록되지 않은 Job입니다: $jobName")
        val normalized = normalize(definition.type, base)
        return lock.withLock(jobName, normalized, onBusy = { throw IllegalStateException("같은 기준값으로 실행 중이라 정리할 수 없습니다") }) {
            runningExecutions(jobName, definition.baseParameter, normalized).map { failExecution(it) }
        }
    }

    /**
     * 멈춘 실행 한 건 정리(ADM-07). [failStale]과 같은 잠금을 잡고 그 실행만 FAILED로 끝낸다. 이후 재시작할 수 있다.
     * 호출자의 트랜잭션 안에서 부르면 READ_COMMITTED여야 한다. 잠금을 잡은 뒤 실행 상태를 다시 읽기 때문이다.
     *
     * @return 정리한 실행 ID. 실행이 없으면 null
     * @throws StablePgException 지금 실행 중이거나 진행 중으로 남은 실행이 아니면 INVALID_STATUS
     */
    fun failStaleExecution(executionId: Long): Long? {
        val execution = jobExplorer.getJobExecution(executionId) ?: return null
        val jobName = execution.jobInstance.jobName
        val parameter = byName[jobName]?.baseParameter ?: throw StablePgException(ErrorCode.INVALID_STATUS, "등록되지 않은 Job의 실행입니다: $jobName")
        val base = execution.jobParameters.getString(parameter) ?: throw StablePgException(ErrorCode.INVALID_STATUS, "기준값이 없는 실행입니다.")
        return lock.withLock(jobName, base, onBusy = { throw StablePgException(ErrorCode.INVALID_STATUS, "같은 기준값으로 실행 중이라 정리할 수 없습니다.") }) {
            val stale = runningExecutions(jobName, parameter, base).find { it.id == executionId }
                ?: throw StablePgException(ErrorCode.INVALID_STATUS, "진행 중으로 남은 실행이 아닙니다.")
            failExecution(stale)
        }
    }

    private fun run(definition: BatchJobDefinition, normalized: String, trigger: BatchTrigger, rerun: Long?, requestedBy: String?): BatchRunResult {
        val jobName = definition.job.name
        if (runningExecutions(jobName, definition.baseParameter, normalized).isNotEmpty()) {
            return reject(jobName, normalized, "중단된 실행이 진행 중 상태로 남아 있습니다. 정리한 뒤 다시 실행하세요")
        }
        val parameters = JobParametersBuilder()
            .addString(definition.baseParameter, normalized, true)
            .addString(TRIGGER, trigger.name, false)
        if (rerun != null) parameters.addLong(RERUN, rerun, true)
        if (requestedBy != null) parameters.addString(REQUESTED_BY, requestedBy, false)
        val execution = try {
            jobLauncher.run(definition.job, parameters.toJobParameters())
        } catch (e: JobExecutionAlreadyRunningException) {
            return reject(jobName, normalized, "같은 기준값으로 실행 중입니다")
        } catch (e: JobInstanceAlreadyCompleteException) {
            return reject(jobName, normalized, "같은 기준값으로 이미 완료됐습니다. 다시 계산하려면 rerun으로 실행하세요")
        } catch (e: JobRestartException) {
            return reject(jobName, normalized, "재시작할 수 없는 실행입니다: ${e.message}")
        } catch (e: DataAccessException) {
            // 같은 JobInstance를 동시에 만들 때 인스턴스 유일 키 중복이나 생성 트랜잭션 교착이 난다.
            return reject(jobName, normalized, "동시에 같은 실행이 요청됐습니다: ${e.javaClass.simpleName}")
        }
        // 파티션 실행(이름이 '워커:partitionN')의 건수는 상위 스텝에 이미 합산돼 있다. 함께 더하면 두 배가 된다.
        val steps = execution.stepExecutions.filterNot { ':' in it.stepName }
        return BatchRunResult.Executed(
            executionId = execution.id,
            status = execution.status,
            readCount = steps.sumOf { it.readCount },
            writeCount = steps.sumOf { it.writeCount },
        ).also { log.info("배치 실행: job={} {}={} trigger={} rerun={} result={}", jobName, definition.baseParameter, normalized, trigger, rerun, it) }
    }

    private fun runningExecutions(jobName: String, parameter: String, value: String): List<JobExecution> =
        jobExplorer.findRunningJobExecutions(jobName).filter { it.jobParameters.getString(parameter) == value }

    private fun failExecution(execution: JobExecution): Long {
        jobRepository.failStale(execution, LocalDateTime.ofInstant(Instant.now(clock), ZoneOffset.UTC))
        log.warn("멈춘 배치 실행 정리: job={} executionId={}", execution.jobInstance.jobName, execution.id)
        return execution.id
    }

    private fun reject(jobName: String, base: String, reason: String): BatchRunResult.Rejected {
        log.info("배치 실행 거부: job={} base={} reason={}", jobName, base, reason)
        return BatchRunResult.Rejected(reason)
    }

    private fun normalize(type: BaseParameterType, value: String): String = when (type) {
        BaseParameterType.INSTANT -> {
            val instant = try {
                Instant.parse(value)
            } catch (e: Exception) {
                try {
                    OffsetDateTime.parse(value).toInstant()
                } catch (e2: Exception) {
                    throw IllegalArgumentException("기준 시각은 ISO-8601 형식이어야 합니다: $value")
                }
            }.truncatedTo(ChronoUnit.MILLIS)
            // 미래 시각으로 돌리면 아직 결제할 수 있는 건까지 처리하게 된다.
            require(!instant.isAfter(Instant.now(clock))) { "기준 시각은 현재보다 미래일 수 없습니다: $value" }
            instant.toString()
        }
        BaseParameterType.DATE -> {
            val date = try {
                LocalDate.parse(value)
            } catch (e: Exception) {
                throw IllegalArgumentException("기준일은 yyyy-MM-dd 형식이어야 합니다: $value")
            }
            // 기준일의 하루(KST)가 끝나야 그날 거래가 다 모인다.
            require(date.isBefore(LocalDate.now(clock.withZone(KST)))) { "기준일은 오늘(KST)보다 이전이어야 합니다: $value" }
            date.toString()
        }
    }

    companion object {
        private val KST = java.time.ZoneId.of("Asia/Seoul")
        const val TRIGGER = "trigger"
        const val RERUN = "rerun"
        const val REQUESTED_BY = "requestedBy"
    }
}

/** 진행 중으로 남은 실행과 그 스텝을 FAILED로 끝낸다. 실행 잠금([BatchLock])을 잡아 살아 있는 실행이 없음을 확인한 뒤에만 부른다. */
internal fun JobRepository.failStale(execution: JobExecution, now: LocalDateTime) {
    val exit = ExitStatus.FAILED.addExitDescription("멈춘 실행 정리")
    execution.stepExecutions.filter { it.status.isRunning }.forEach { step ->
        step.status = BatchStatus.FAILED
        step.exitStatus = exit
        step.setEndTime(now)
        update(step)
    }
    execution.status = BatchStatus.FAILED
    execution.exitStatus = exit
    execution.setEndTime(now)
    update(execution)
}
