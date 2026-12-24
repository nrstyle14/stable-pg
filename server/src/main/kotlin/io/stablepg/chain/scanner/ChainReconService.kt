package io.stablepg.chain.scanner

import io.stablepg.common.config.StablePgProperties
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import java.math.BigInteger
import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/** 대사가 읽는 전송 한 건. 주소와 해시는 소문자다. */
data class ReconTransfer(
    val id: Long,
    val txHash: String,
    val fromAddress: String,
    val toAddress: String,
    val amount: BigInteger,
    val direction: TransferDirection,
    val status: TransferStatus,
    val paymentId: Long?,
    val blockNumber: Long,
    /** 블록 시각. 블록 시각 컬럼을 넣기 전에 저장한 전송이면 null이다. */
    val blockTimestamp: Instant?,
    val createdAt: Instant,
)

/** 대사(설계 9.5)가 쓰는 전송 조회 공개 서비스. 모두 읽기 전용이다. */
interface ChainReconService {
    /** 스캐너가 처리를 마친 마지막 블록. 스캐너가 한 번도 돌지 않았으면 null. */
    fun scannedBlock(): Long?

    /**
     * 감지 시각(created_at)이 [from, to)인 CONFIRMED 전송을 기본키 순서로 afterId 다음부터 limit건.
     * chain_transfer에는 확정 시각이 없어 감지 시각으로 기준일을 정한다.
     */
    fun findConfirmed(direction: TransferDirection, from: Instant, to: Instant, afterId: Long, limit: Int): List<ReconTransfer>

    /** 결제에 연결된 전송 전부. ix_transfer_payment를 탄다. */
    fun transfersOfPayment(paymentId: Long): List<ReconTransfer>

    /** 기본키로 찾은 전송. */
    fun findByIds(ids: Collection<Long>): List<ReconTransfer>

    /** 주소별로, upToBlock 이하 블록에서 감지된 무효화되지 않은 DEPOSIT 전송액 합계. 전송이 없는 주소는 빠진다. */
    fun depositTotals(addresses: Collection<String>, upToBlock: Long): Map<String, BigInteger>

    /** afterBlock보다 뒤 블록에 든 CONFIRMED 전송을 기본키 순서로 afterId 다음부터 limit건. ix_transfer_confirm을 탄다. */
    fun findConfirmedAfterBlock(afterBlock: Long, afterId: Long, limit: Int): List<ReconTransfer>

    /** fromBlock보다 뒤, toBlock 이하 블록에서 수탁 지갑에 들어온 수집 − 나간 출금. 무효화된 전송은 빠진다. ix_transfer_confirm을 탄다. */
    fun vaultNet(fromBlock: Long, toBlock: Long): BigInteger
}

@Service
internal class JdbcChainReconService(
    private val jdbc: NamedParameterJdbcTemplate,
    private val store: ScanStore,
    private val properties: StablePgProperties,
) : ChainReconService {

    override fun scannedBlock(): Long? = store.cursor(properties.chain.id)

    override fun findConfirmed(direction: TransferDirection, from: Instant, to: Instant, afterId: Long, limit: Int): List<ReconTransfer> =
        jdbc.query(
            """
            $SELECT
             WHERE id > :afterId AND direction = :direction AND status = 'CONFIRMED' AND created_at >= :from AND created_at < :to
             ORDER BY id
             LIMIT :limit
            """.trimIndent(),
            mapOf("afterId" to afterId, "direction" to direction.name, "from" to utc(from), "to" to utc(to), "limit" to limit),
        ) { rs, _ -> map(rs) }

    override fun transfersOfPayment(paymentId: Long): List<ReconTransfer> =
        jdbc.query("$SELECT WHERE payment_id = :paymentId ORDER BY id", mapOf("paymentId" to paymentId)) { rs, _ -> map(rs) }

    override fun findByIds(ids: Collection<Long>): List<ReconTransfer> =
        if (ids.isEmpty()) emptyList() else jdbc.query("$SELECT WHERE id IN (:ids) ORDER BY id", mapOf("ids" to ids)) { rs, _ -> map(rs) }

    override fun depositTotals(addresses: Collection<String>, upToBlock: Long): Map<String, BigInteger> {
        if (addresses.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, BigInteger>()
        // ix_transfer_to(to_address)를 탄다.
        jdbc.query(
            """
            SELECT to_address, SUM(amount) AS total FROM chain_transfer
             WHERE to_address IN (:addresses) AND direction = 'DEPOSIT' AND status <> 'ORPHANED' AND block_number <= :upToBlock
             GROUP BY to_address
            """.trimIndent(),
            mapOf("addresses" to addresses.map { it.lowercase() }, "upToBlock" to upToBlock),
        ) { rs -> result[rs.getString("to_address").lowercase()] = rs.getBigDecimal("total").toBigIntegerExact() }
        return result
    }

    override fun findConfirmedAfterBlock(afterBlock: Long, afterId: Long, limit: Int): List<ReconTransfer> =
        jdbc.query(
            "$SELECT WHERE status = 'CONFIRMED' AND block_number > :afterBlock AND id > :afterId ORDER BY id LIMIT :limit",
            mapOf("afterBlock" to afterBlock, "afterId" to afterId, "limit" to limit),
        ) { rs, _ -> map(rs) }

    override fun vaultNet(fromBlock: Long, toBlock: Long): BigInteger =
        jdbc.queryForObject(
            """
            SELECT COALESCE(SUM(CASE direction WHEN 'SWEEP' THEN amount ELSE -amount END), 0) FROM chain_transfer
             WHERE status IN ('DETECTED', 'CONFIRMED') AND direction IN ('SWEEP', 'WITHDRAWAL')
               AND block_number > :fromBlock AND block_number <= :toBlock
            """.trimIndent(),
            mapOf("fromBlock" to fromBlock, "toBlock" to toBlock), java.math.BigDecimal::class.java,
        )!!.toBigIntegerExact()

    private fun map(rs: ResultSet) = ReconTransfer(
        id = rs.getLong("id"),
        txHash = rs.getString("tx_hash").lowercase(),
        fromAddress = rs.getString("from_address").lowercase(),
        toAddress = rs.getString("to_address").lowercase(),
        amount = rs.getBigDecimal("amount").toBigIntegerExact(),
        direction = TransferDirection.valueOf(rs.getString("direction")),
        status = TransferStatus.valueOf(rs.getString("status")),
        paymentId = rs.getLong("payment_id").takeUnless { rs.wasNull() },
        blockNumber = rs.getLong("block_number"),
        blockTimestamp = rs.getTimestamp("block_timestamp")?.toLocalDateTime()?.toInstant(ZoneOffset.UTC),
        createdAt = rs.getTimestamp("created_at").toLocalDateTime().toInstant(ZoneOffset.UTC),
    )

    private fun utc(instant: Instant) = LocalDateTime.ofInstant(instant, ZoneOffset.UTC)

    companion object {
        private const val SELECT =
            "SELECT id, tx_hash, from_address, to_address, amount, direction, status, payment_id, block_number, block_timestamp, created_at FROM chain_transfer"
    }
}
