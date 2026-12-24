package io.stablepg.chain.scanner

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.stablepg.common.config.StablePgProperties
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

/**
 * 체인 처리 지연 지표(CHN-08, 설계 10.3).
 * - 블록 지연: 최신 블록 번호 − 스캔 커서. 스캐너가 멈춰도 지연이 늘어나는 것을 보이도록, 최신 블록은 스캔과 별도로 [refresh]가 주기적으로 읽는다.
 *   RPC가 끊기면 최신 블록을 읽지 못해 마지막 값에 머문다.
 * - 스캔 경과 시간: 마지막으로 스캔에 성공한 뒤 지난 초. RPC가 끊겨도 늘어나므로 블록 지연이 보지 못하는 장애를 잡는다.
 * 아직 관측한 값이 없으면 NaN이다.
 */
@Component
class ScanLagMonitor internal constructor(
    registry: MeterRegistry,
    private val rpc: ChainRpcClient,
    private val store: ScanStore,
    private val properties: StablePgProperties,
    private val clock: Clock,
) {
    private val head = AtomicLong(UNKNOWN)
    private val cursor = AtomicLong(UNKNOWN)
    private val lastScannedMillis = AtomicLong(UNKNOWN)

    init {
        Gauge.builder(METRIC, this) { it.lagBlocks()?.toDouble() ?: Double.NaN }
            .description("체인 최신 블록과 스캔 커서의 차이(블록 수)")
            .baseUnit("blocks")
            .register(registry)
        Gauge.builder(AGE_METRIC, this) { it.secondsSinceScan() ?: Double.NaN }
            .description("마지막으로 스캔에 성공한 뒤 지난 시간")
            .baseUnit("seconds")
            .register(registry)
    }

    /** 스캔 한 번이 노드에서 끝까지 읽고 끝났다. */
    internal fun markScanned(at: Instant) {
        lastScannedMillis.accumulateAndGet(at.toEpochMilli()) { old, new -> maxOf(old, new) }
    }

    fun secondsSinceScan(): Double? {
        val last = lastScannedMillis.get()
        if (last == UNKNOWN) return null
        return maxOf(0L, clock.millis() - last) / 1000.0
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
        const val AGE_METRIC = "stablepg.chain.scan.age"
        private const val UNKNOWN = -1L
    }
}
