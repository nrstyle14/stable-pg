package io.stablepg.chain.scanner

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.stablepg.common.config.StablePgProperties
import org.springframework.stereotype.Component
import java.util.concurrent.atomic.AtomicLong

/**
 * 체인 처리 지연 지표(CHN-08): 최신 블록 번호 − 스캔 커서.
 * 스캐너가 멈춰도 지연이 늘어나는 것을 보이도록, 최신 블록은 스캔과 별도로 [refresh]가 주기적으로 읽는다.
 * 아직 관측한 값이 없으면 NaN이다.
 */
@Component
class ScanLagMonitor internal constructor(
    registry: MeterRegistry,
    private val rpc: ChainRpcClient,
    private val store: ScanStore,
    private val properties: StablePgProperties,
) {
    private val head = AtomicLong(UNKNOWN)
    private val cursor = AtomicLong(UNKNOWN)

    init {
        Gauge.builder(METRIC, this) { it.lagBlocks()?.toDouble() ?: Double.NaN }
            .description("체인 최신 블록과 스캔 커서의 차이(블록 수)")
            .baseUnit("blocks")
            .register(registry)
    }

    /** 노드의 최신 블록과 DB의 커서를 다시 읽는다. */
    fun refresh() {
        val latest = rpc.blockNumber()
        store.cursor(properties.chain.id)?.let { observe(latest, it) } ?: head.set(latest)
    }

    internal fun observe(latestBlock: Long, cursorBlock: Long) {
        head.accumulateAndGet(latestBlock) { old, new -> if (old == UNKNOWN) new else maxOf(old, new) }
        cursor.set(cursorBlock)
    }

    fun lagBlocks(): Long? {
        val h = head.get()
        val c = cursor.get()
        if (h == UNKNOWN || c == UNKNOWN) return null
        return maxOf(0, h - c)
    }

    companion object {
        const val METRIC = "stablepg.chain.scan.lag"
        private const val UNKNOWN = -1L
    }
}
