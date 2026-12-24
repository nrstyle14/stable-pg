package io.stablepg.chain.scanner

import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/** 저장된 전송 행 중 상태 전이와 이벤트에 필요한 값. */
internal data class StoredTransfer(
    val id: Long,
    val txHash: String,
    val logIndex: Int,
    val blockNumber: Long,
    val blockHash: String,
    val from: String,
    val to: String,
    val amount: BigInteger,
    val direction: TransferDirection,
    val status: TransferStatus,
)

/** 다른 스캐너가 먼저 커서를 옮겨 이번 실행의 결과를 버려야 할 때. 트랜잭션을 롤백시킨다. */
internal class CursorMovedException(chainId: Long, expected: Long) :
    IllegalStateException("스캔 커서가 다른 실행에 의해 바뀌었습니다: chainId=$chainId expected=$expected")

/** scan_cursor, scanned_block, chain_transfer 저장소. 스캐너 패키지 안에서만 쓴다. */
/** 스캔 커서와 그 블록의 블록 시각. 블록 시각 컬럼을 넣기 전에 저장한 블록이면 blockTime이 null이다. */
internal data class ScanProgress(val cursor: Long, val blockTime: Instant?)

@Repository
internal class ScanStore(private val jdbc: JdbcTemplate) {

    fun cursor(chainId: Long): Long? = jdbc.query(
        "SELECT last_block_number FROM scan_cursor WHERE chain_id = ?",
        { rs, _ -> rs.getLong(1) },
        chainId,
    ).firstOrNull()

    /** 커서가 없을 때만 만든다. 이미 있으면 false. */
    fun createCursor(chainId: Long, block: Long, now: Instant): Boolean = try {
        jdbc.update("INSERT INTO scan_cursor (chain_id, last_block_number, updated_at) VALUES (?, ?, ?)", chainId, block, utc(now))
        true
    } catch (e: DuplicateKeyException) {
        false
    }

    /**
     * 커서가 expected일 때만 next로 옮긴다. 다른 실행이 먼저 옮겼으면 [CursorMovedException].
     * 스캐너는 단일 인스턴스로 돌리지만, 실수로 둘이 떠도 같은 구간을 두 번 반영하지 않게 하는 조건부 갱신이다.
     */
    fun moveCursor(chainId: Long, expected: Long, next: Long, now: Instant) {
        val updated = jdbc.update(
            "UPDATE scan_cursor SET last_block_number = ?, updated_at = ? WHERE chain_id = ? AND last_block_number = ?",
            next, utc(now), chainId, expected,
        )
        if (updated != 1) throw CursorMovedException(chainId, expected)
    }

    fun scannedBlock(number: Long): BlockHeader? = jdbc.query(
        "$SELECT_BLOCK WHERE block_number = ?",
        { rs, _ -> mapBlock(rs) },
        number,
    ).firstOrNull()

    /**
     * 커서 블록의 블록 시각. 스캐너는 이 시각 이전의 블록을 모두 읽었다.
     * 커서가 없으면 null이다.
     */
    fun progress(chainId: Long): ScanProgress? = jdbc.query(
        "SELECT c.last_block_number, b.block_timestamp FROM scan_cursor c " +
            "LEFT JOIN scanned_block b ON b.block_number = c.last_block_number WHERE c.chain_id = ?",
        { rs, _ -> ScanProgress(rs.getLong(1), rs.getTimestamp(2)?.toLocalDateTime()?.toInstant(ZoneOffset.UTC)) },
        chainId,
    ).firstOrNull()

    /** 커서 이하의 저장된 블록을 번호 내림차순으로. 리오그 공통 블록 탐색용. */
    fun scannedBlocksDescending(upTo: Long): List<BlockHeader> = jdbc.query(
        "$SELECT_BLOCK WHERE block_number <= ? ORDER BY block_number DESC",
        { rs, _ -> mapBlock(rs) },
        upTo,
    )

    fun saveBlocks(blocks: List<BlockHeader>) {
        if (blocks.isEmpty()) return
        jdbc.batchUpdate(
            "INSERT INTO scanned_block (block_number, block_hash, parent_hash, block_timestamp) VALUES (?, ?, ?, ?) " +
                "ON DUPLICATE KEY UPDATE block_hash = VALUES(block_hash), parent_hash = VALUES(parent_hash), block_timestamp = VALUES(block_timestamp)",
            blocks.map { arrayOf<Any?>(it.number, it.hash, it.parentHash, it.timestamp?.let(::utc)) },
        )
    }

    fun deleteBlocksAbove(number: Long): Int = jdbc.update("DELETE FROM scanned_block WHERE block_number > ?", number)

    fun deleteBlocksBelow(number: Long): Int = jdbc.update("DELETE FROM scanned_block WHERE block_number < ?", number)

    /** 새 전송을 넣고 id를 돌려준다. (tx_hash, log_index)가 이미 있으면 null. */
    fun insertTransfer(log: TransferLog, direction: TransferDirection, blockTime: Instant, now: Instant): Long? = try {
        jdbc.update(
            "INSERT INTO chain_transfer (tx_hash, log_index, block_number, block_hash, block_timestamp, from_address, to_address, amount, direction, status, created_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            log.txHash, log.logIndex, log.blockNumber, log.blockHash, utc(blockTime), log.from, log.to,
            log.amount.toBigDecimal(), direction.name, TransferStatus.DETECTED.name, utc(now),
        )
        jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long::class.java)
    } catch (e: DuplicateKeyException) {
        null
    }

    fun lockTransfer(txHash: String, logIndex: Int): StoredTransfer? = jdbc.query(
        "$SELECT_TRANSFER WHERE tx_hash = ? AND log_index = ? FOR UPDATE",
        { rs, _ -> mapTransfer(rs) },
        txHash, logIndex,
    ).firstOrNull()

    /** ORPHANED 행을 새 블록 정보로 DETECTED로 되살린다. 상태가 바뀌었으면 true. */
    fun reviveOrphan(id: Long, blockNumber: Long, blockHash: String, blockTime: Instant): Boolean = jdbc.update(
        "UPDATE chain_transfer SET status = ?, block_number = ?, block_hash = ?, block_timestamp = ? WHERE id = ? AND status = ?",
        TransferStatus.DETECTED.name, blockNumber, blockHash, utc(blockTime), id, TransferStatus.ORPHANED.name,
    ) == 1

    /**
     * 블록 번호가 number보다 큰, ORPHANED가 아닌 전송. 리오그 무효화 대상.
     * 상태를 하나씩 적어야 ix_transfer_confirm(status, block_number)의 범위만 읽고 잠근다. `status <> 'ORPHANED'`로 쓰면
     * 전송 테이블 전체를 읽으며 잠근다(docs/performance.md).
     */
    fun lockLiveTransfersAbove(number: Long): List<StoredTransfer> = jdbc.query(
        "$SELECT_TRANSFER WHERE status IN (${LIVE.joinToString(",") { "'${it.name}'" }}) AND block_number > ? ORDER BY block_number, id FOR UPDATE",
        { rs, _ -> mapTransfer(rs) },
        number,
    )

    /** 블록 번호가 number 이하인 DETECTED 전송. 컨펌 대상. */
    fun lockDetectedUpTo(number: Long, limit: Int): List<StoredTransfer> = jdbc.query(
        "$SELECT_TRANSFER WHERE status = 'DETECTED' AND block_number <= ? ORDER BY block_number, id LIMIT ? FOR UPDATE",
        { rs, _ -> mapTransfer(rs) },
        number, limit,
    )

    /** from 상태일 때만 to로 바꾼다. 바뀌었으면 true. */
    fun changeStatus(id: Long, from: TransferStatus, to: TransferStatus): Boolean {
        from.transitionTo(to)
        return jdbc.update("UPDATE chain_transfer SET status = ? WHERE id = ? AND status = ?", to.name, id, from.name) == 1
    }

    private fun mapTransfer(rs: java.sql.ResultSet) = StoredTransfer(
        id = rs.getLong("id"),
        txHash = rs.getString("tx_hash"),
        logIndex = rs.getInt("log_index"),
        blockNumber = rs.getLong("block_number"),
        blockHash = rs.getString("block_hash"),
        from = rs.getString("from_address"),
        to = rs.getString("to_address"),
        amount = rs.getBigDecimal("amount").toBigIntegerExact(),
        direction = TransferDirection.valueOf(rs.getString("direction")),
        status = TransferStatus.valueOf(rs.getString("status")),
    )

    private fun mapBlock(rs: java.sql.ResultSet) = BlockHeader(
        rs.getLong(1), rs.getString(2), rs.getString(3), rs.getTimestamp(4)?.toLocalDateTime()?.toInstant(ZoneOffset.UTC),
    )

    private fun utc(now: Instant) = LocalDateTime.ofInstant(now, ZoneOffset.UTC)

    companion object {
        private val LIVE = TransferStatus.entries - TransferStatus.ORPHANED
        private const val SELECT_BLOCK = "SELECT block_number, block_hash, parent_hash, block_timestamp FROM scanned_block"
        private const val SELECT_TRANSFER =
            "SELECT id, tx_hash, log_index, block_number, block_hash, from_address, to_address, amount, direction, status FROM chain_transfer"
    }
}
