package io.stablepg.chain.scanner

import io.stablepg.common.config.StablePgProperties
import io.stablepg.chain.sweep.SweepService
import io.stablepg.common.trace.LogContext
import io.stablepg.event.EventRecorder
import io.stablepg.event.EventType
import io.stablepg.payment.DepositAddressDirectory
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigInteger
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit

/** 한 번 실행한 결과. 테스트와 로그용. */
sealed interface ScanOutcome {
    /** 커서가 없어 최신 블록에서 시작점을 만들었다. */
    data class Initialized(val cursor: Long) : ScanOutcome

    /** 새 블록이 없다. confirmed는 이번에 확정한 전송 수. */
    data class UpToDate(val cursor: Long, val confirmed: Int) : ScanOutcome

    /** [fromBlock, toBlock] 구간을 수집했다. */
    data class Scanned(val fromBlock: Long, val toBlock: Long, val stored: Int, val confirmed: Int) : ScanOutcome

    /** 리오그를 처리하고 커서를 공통 블록으로 되돌렸다. 다음 실행에서 다시 수집한다. */
    data class Reorged(val fromCursor: Long, val commonBlock: Long, val orphaned: Int) : ScanOutcome

    /** 조회 도중 노드의 체인이 바뀌어 이번 구간을 버렸다. 다음 실행에서 다시 시도한다. */
    data class Retry(val reason: String) : ScanOutcome
}

/** 저장된 블록 범위 안에서 노드와 일치하는 블록을 찾지 못한 리오그. 운영자 확인이 필요하다. */
class ReorgTooDeepException(message: String) : IllegalStateException(message)

/**
 * 블록 스캐너(설계 8.1, 8.2).
 *
 * RPC 조회는 모두 트랜잭션 밖에서 끝내고, 전송 저장·Outbox 기록·커서 갱신은 한 트랜잭션으로 커밋한다.
 * 커서는 조건부 갱신으로 옮기므로, 스캐너가 실수로 둘 떠도 같은 구간을 두 번 반영하지 않는다.
 * 실행은 [ScannerScheduler]가 단일 스레드로 한다.
 */
@Service
class BlockScanner internal constructor(
    private val rpc: ChainRpcClient,
    private val store: ScanStore,
    private val addresses: DepositAddressDirectory,
    private val sweeps: SweepService,
    private val events: EventRecorder,
    private val lag: ScanLagMonitor,
    private val properties: StablePgProperties,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val tx = TransactionTemplate(transactionManager)
    private val chainId get() = properties.chain.id
    private val vault get() = properties.vault.normalizedAddress
    private val token get() = properties.token.normalizedAddress

    /** 한 번 스캔한다. 노드에서 끝까지 읽었으면(다시 시도가 아니면) 스캔 성공 시각을 지표에 남긴다. */
    fun scanOnce(): ScanOutcome = scan().also { if (it !is ScanOutcome.Retry) lag.markScanned(now()) }

    private fun scan(): ScanOutcome {
        val head = rpc.blockNumber()
        val cursor = store.cursor(chainId) ?: return initialize(head)
        lag.observe(head, cursor)

        // 8.1의 2단계. 새 블록이 없거나 노드가 커서보다 뒤처져 있어도, 겹치는 마지막 블록의 해시가 바뀌었으면 리오그다.
        if (head <= cursor) {
            val stored = store.scannedBlock(head)
            val node = rpc.block(head)
            if (stored != null && node != null && node.hash != stored.hash) return handleReorg(cursor)
            return ScanOutcome.UpToDate(cursor, confirm())
        }

        val tip = store.scannedBlock(cursor) ?: throw IllegalStateException("커서 블록 $cursor 의 해시가 scanned_block에 없습니다")
        val toBlock = minOf(head, cursor + properties.chain.scanBatchBlocks)
        val headers = (cursor + 1..toBlock).map { rpc.block(it) ?: return ScanOutcome.Retry("블록 $it 이 아직 없습니다") }
        if (headers.first().parentHash != tip.hash) return handleReorg(cursor)
        headers.zipWithNext().firstOrNull { (a, b) -> b.parentHash != a.hash }?.let { (_, b) ->
            return ScanOutcome.Retry("조회 도중 블록 ${b.number} 의 부모가 바뀌었습니다")
        }

        val hashes = headers.associate { it.number to it.hash }
        val blockTimes = headers.associate { it.number to checkNotNull(it.timestamp) { "블록 ${it.number} 의 블록 시각이 없습니다" } }
        val logs = rpc.transferLogs(token, cursor + 1, toBlock).sortedWith(compareBy({ it.blockNumber }, { it.logIndex }))
        logs.firstOrNull { it.removed || hashes[it.blockNumber] != it.blockHash }?.let {
            return ScanOutcome.Retry("로그의 블록 해시가 헤더와 다릅니다: block=${it.blockNumber}")
        }

        val paymentKeys = addresses.findPaymentKeys(logs.flatMap { listOf(it.from, it.to) })
        val classified = logs.mapNotNull { l -> classify(l, paymentKeys.keys, vault)?.let { l to it } }
            .filter { (l, _) ->
                (l.amount < MAX_AMOUNT).also { ok -> if (!ok) log.error("금액이 DECIMAL(38,0)을 넘어 저장하지 않습니다: tx={} log={}", l.txHash, l.logIndex) }
            }

        val stored = tx.execute {
            val now = now()
            store.moveCursor(chainId, cursor, toBlock, now)
            val count = classified.count { (l, direction) -> LogContext.payment(paymentKeys[partitionKeyOf(direction, l.from, l.to)]) { storeTransfer(l, direction, blockTimes.getValue(l.blockNumber), now) } }
            store.saveBlocks(headers)
            store.deleteBlocksBelow(toBlock - BLOCK_RETENTION)
            count
        }!!
        lag.observe(head, toBlock)
        return ScanOutcome.Scanned(cursor + 1, toBlock, stored, confirm())
    }

    /** 커서가 없으면 최신 블록을 시작점으로 둔다. 그 이전 블록은 수집하지 않는다. */
    private fun initialize(head: Long): ScanOutcome {
        val header = rpc.block(head) ?: return ScanOutcome.Retry("최신 블록 $head 이 없습니다")
        tx.executeWithoutResult {
            if (store.createCursor(chainId, head, now())) store.saveBlocks(listOf(header))
        }
        log.info("스캔 커서가 없어 최신 블록 {} 부터 시작합니다", head)
        lag.observe(head, head)
        return ScanOutcome.Initialized(head)
    }

    /** 전송 하나를 블록 시각과 함께 저장하고 transfer.detected를 기록한다. 이미 있으면 건너뛴다. ORPHANED였던 같은 로그는 되살린다. */
    private fun storeTransfer(l: TransferLog, direction: TransferDirection, blockTime: Instant, now: Instant): Boolean {
        val id = store.insertTransfer(l, direction, blockTime, now)
        if (id != null) {
            record(EventType.TRANSFER_DETECTED, id, l.txHash, l.logIndex, l.blockNumber, l.blockHash, l.from, l.to, l.amount, direction)
            return true
        }
        val existing = store.lockTransfer(l.txHash, l.logIndex) ?: return false
        if (existing.status != TransferStatus.ORPHANED) return false
        existing.status.transitionTo(TransferStatus.DETECTED)
        if (!store.reviveOrphan(existing.id, l.blockNumber, l.blockHash, blockTime)) return false
        log.info("리오그로 무효화된 전송이 새 블록에 다시 포함되었습니다: id={} tx={} block={}", existing.id, l.txHash, l.blockNumber)
        record(EventType.TRANSFER_DETECTED, existing.id, l.txHash, l.logIndex, l.blockNumber, l.blockHash, existing.from, existing.to, existing.amount, existing.direction)
        return true
    }

    /**
     * 8.2 리오그 처리. 저장된 블록을 뒤에서부터 노드와 비교해 마지막으로 일치하는 블록을 찾고,
     * 그 뒤 블록에서 수집한 전송을 ORPHANED로 바꾼 다음 커서를 그 블록으로 되돌린다.
     */
    private fun handleReorg(cursor: Long): ScanOutcome {
        val common = store.scannedBlocksDescending(cursor).firstOrNull { stored -> rpc.block(stored.number)?.hash == stored.hash }
            ?: throw ReorgTooDeepException("저장된 블록 범위에서 노드와 일치하는 블록을 찾지 못했습니다. 커서=$cursor. 운영자 확인이 필요합니다")
        val orphaned = tx.execute {
            store.moveCursor(chainId, cursor, common.number, now())
            val live = store.lockLiveTransfersAbove(common.number)
            val paymentKeys = addresses.findPaymentKeys(live.map { partitionKeyOf(it.direction, it.from, it.to) })
            val count = live.count { t ->
                store.changeStatus(t.id, t.status, TransferStatus.ORPHANED).also { changed ->
                    if (changed) LogContext.payment(paymentKeys[partitionKeyOf(t.direction, t.from, t.to)]) {
                        record(EventType.TRANSFER_ORPHANED, t.id, t.txHash, t.logIndex, t.blockNumber, t.blockHash, t.from, t.to, t.amount, t.direction)
                    }
                }
            }
            store.deleteBlocksAbove(common.number)
            count
        }!!
        log.warn("리오그를 처리했습니다: 커서 {} -> {}, 무효화한 전송 {}건", cursor, common.number, orphaned)
        return ScanOutcome.Reorged(cursor, common.number, orphaned)
    }

    /**
     * 8.1의 6단계. 커서(리오그 검사를 마친 마지막 블록)에서 컨펌 수만큼 뒤에 있는 DETECTED 전송을 CONFIRMED로 바꾼다.
     * 블록 b의 전송은 커서가 b + CONFIRMATIONS 이상일 때 확정한다.
     */
    private fun confirm(): Int {
        var total = 0
        while (true) {
            val confirmed = tx.execute {
                val cursor = store.cursor(chainId) ?: return@execute 0
                val detected = store.lockDetectedUpTo(cursor - properties.chain.confirmations, CONFIRM_BATCH)
                val paymentKeys = addresses.findPaymentKeys(detected.map { partitionKeyOf(it.direction, it.from, it.to) })
                detected.count { t ->
                    store.changeStatus(t.id, TransferStatus.DETECTED, TransferStatus.CONFIRMED).also { changed ->
                        if (changed) LogContext.payment(paymentKeys[partitionKeyOf(t.direction, t.from, t.to)]) {
                            record(EventType.TRANSFER_CONFIRMED, t.id, t.txHash, t.logIndex, t.blockNumber, t.blockHash, t.from, t.to, t.amount, t.direction)
                            // 설계 8.4 4단계. 수집 확정과 SWEEP_CONFIRMED 분개를 전송 확정과 같은 트랜잭션에 넣는다.
                            if (t.direction == TransferDirection.SWEEP) sweeps.confirm(t.from, t.txHash, t.amount)
                        }
                    }
                }
            }!!
            total += confirmed
            if (confirmed < CONFIRM_BATCH) return total
        }
    }

    private fun record(
        type: EventType, id: Long, txHash: String, logIndex: Int, blockNumber: Long, blockHash: String,
        from: String, to: String, amount: BigInteger, direction: TransferDirection,
    ) {
        log.info("전송 기록: type={} direction={} transferId={} txHash={} block={}", type.wireName, direction, id, txHash, blockNumber)
        events.record(
            type,
            partitionKeyOf(direction, from, to),
            mapOf(
                "transferId" to id,
                "txHash" to txHash,
                "logIndex" to logIndex,
                "blockNumber" to blockNumber,
                "blockHash" to blockHash,
                "fromAddress" to from,
                "toAddress" to to,
                "amount" to amount.toString(),
                "direction" to direction.name,
            ),
        )
    }

    private fun now(): Instant = Instant.now(clock).truncatedTo(ChronoUnit.MICROS)

    companion object {
        /** scanned_block에 남기는 블록 수. 이보다 깊은 리오그는 자동 처리하지 않는다. */
        const val BLOCK_RETENTION = 1024L
        private const val CONFIRM_BATCH = 500
        private val MAX_AMOUNT: BigInteger = BigInteger.TEN.pow(38)
    }
}
