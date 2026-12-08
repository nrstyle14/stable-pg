package io.stablepg.chain.scanner

import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * 스캐너와 지연 지표를 주기적으로 실행한다. stablepg.scanner.enabled=false면 띄우지 않는다.
 * 스케줄러 스레드 하나에서 fixedDelay로 돌므로 한 인스턴스 안에서 스캔이 겹치지 않는다.
 * 스캐너는 단일 인스턴스로 배포한다(설계 8.1). 두 인스턴스가 떠도 커서 조건부 갱신으로 같은 구간을 두 번 반영하지 않는다.
 */
@Component
@ConditionalOnProperty(name = ["stablepg.scanner.enabled"], havingValue = "true", matchIfMissing = true)
internal class ScannerScheduler(private val scanner: BlockScanner, private val lag: ScanLagMonitor) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelay = 1_000, initialDelay = 1_000)
    fun scan() {
        try {
            val outcome = scanner.scanOnce()
            if (outcome !is ScanOutcome.UpToDate) log.debug("스캔 결과: {}", outcome)
        } catch (e: ReorgTooDeepException) {
            log.error("스캐너가 리오그를 자동 처리하지 못했습니다: {}", e.message)
        } catch (e: Exception) {
            log.warn("스캔 실행 실패. 다음 실행에서 커서부터 이어서 수집합니다: {}", e.toString())
        }
    }

    @Scheduled(fixedDelay = 5_000, initialDelay = 1_000)
    fun refreshLag() {
        try {
            lag.refresh()
        } catch (e: Exception) {
            log.warn("체인 처리 지연 지표 갱신 실패: {}", e.toString())
        }
    }
}
