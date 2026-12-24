package io.stablepg.chain.scanner

import io.stablepg.common.config.StablePgProperties
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.time.Instant

/** 스캐너가 어디까지 읽었는지 알려 주는 공개 서비스. 결제 만료 Job이 쓴다(설계 9.3). */
interface ScanProgressService {
    /**
     * 스캐너가 읽기를 마친 마지막 블록(커서)의 블록 시각. 이 시각까지의 블록에 든 입금은 모두 저장됐다.
     * 커서가 없거나(스캐너가 한 번도 돌지 않음) 커서 블록의 시각을 모르면 null이다.
     * 스캐너를 끈 실행(stablepg.scanner.enabled=false)에서도 null이다. 멈춘 커서를 기준으로 삼으면 만료가 영영 멈추기 때문이다.
     */
    fun scannedUntil(): Instant?
}

@Service
internal class DefaultScanProgressService(
    private val store: ScanStore,
    private val properties: StablePgProperties,
    @Value("\${stablepg.scanner.enabled:true}") private val scannerEnabled: Boolean,
) : ScanProgressService {
    override fun scannedUntil(): Instant? = if (scannerEnabled) store.progress(properties.chain.id)?.blockTime else null
}
