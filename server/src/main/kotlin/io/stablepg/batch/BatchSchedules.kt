package io.stablepg.batch

import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Instant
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
}

/** 배치 스케줄러. stablepg.batch.scheduler-enabled=false면 띄우지 않는다. 시각은 KST다. */
@Component
@ConditionalOnProperty(name = ["stablepg.batch.scheduler-enabled"], havingValue = "true", matchIfMissing = true)
internal class BatchScheduler(private val schedules: BatchSchedules, private val historyCleaner: BatchHistoryCleaner) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(cron = "0 * * * * *", zone = "Asia/Seoul")
    fun paymentExpire() {
        try {
            schedules.expirePayments()
        } catch (e: Exception) {
            log.warn("결제 만료 배치 실행 실패: {}", e.toString())
        }
    }

    /** 오래된 배치 실행 이력 정리. 만료 Job과 겹치지 않게 매시 30분 15초에 돈다. */
    @Scheduled(cron = "15 30 * * * *", zone = "Asia/Seoul")
    fun purgeHistory() {
        try {
            historyCleaner.purge()
        } catch (e: Exception) {
            log.warn("배치 실행 이력 정리 실패: {}", e.toString())
        }
    }
}
