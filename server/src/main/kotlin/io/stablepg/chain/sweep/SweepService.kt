package io.stablepg.chain.sweep

import io.stablepg.ledger.Journals
import io.stablepg.ledger.LedgerService
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.support.GeneratedKeyHolder
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigInteger
import java.sql.Statement
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/**
 * 수집 상태(CHN-14). 전이는 이 표로만 한다.
 *
 * - REQUESTED → SENT: 릴레이어가 수집 트랜잭션을 서명해 해시를 남겼다.
 * - REQUESTED → FAILED: 보낼 수 없다(입금 주소 잔액이 없거나, 입금 주소에 다른 코드가 있다).
 * - SENT → CONFIRMED: 스캐너가 SWEEP 전송을 확정했다.
 * - SENT → REQUESTED: 노드가 트랜잭션을 거부했거나 트랜잭션이 사라졌다. 다시 보낸다.
 * - SENT → FAILED: 트랜잭션이 블록에 들어갔지만 실패했다.
 */
enum class SweepStatus {
    REQUESTED, SENT, CONFIRMED, FAILED;

    fun canTransitionTo(to: SweepStatus): Boolean = to in TRANSITIONS.getValue(this)

    companion object {
        private val TRANSITIONS: Map<SweepStatus, Set<SweepStatus>> = mapOf(
            REQUESTED to setOf(SENT, FAILED),
            SENT to setOf(CONFIRMED, REQUESTED, FAILED),
            CONFIRMED to emptySet(),
            FAILED to emptySet(),
        )
    }
}

/** 수집 공개 서비스. 수집 요청(sweep-requester)과 수집 확정(블록 스캐너)이 쓴다. */
interface SweepService {
    /** 수집 요청을 REQUESTED로 만든다(설계 8.4 1단계). 호출자의 트랜잭션 안에서 부른다. 만든 sweep.id를 돌려준다. */
    fun request(paymentId: Long, depositAddress: String, expectedAmount: BigInteger): Long

    /**
     * SWEEP 전송이 확정됐다(설계 8.4 4단계). 같은 입금 주소, 같은 해시의 SENT 수집을 CONFIRMED로 바꾸고,
     * 실제 수집 전송액으로 SWEEP_CONFIRMED를 분개한다. 호출자의 트랜잭션 안에서 부른다.
     * 바꾼 수집이 없으면 false.
     */
    fun confirm(depositAddress: String, txHash: String, sweptAmount: BigInteger): Boolean

    /**
     * 주소별로 upToBlock 이하 블록에 들어간 수집 전송(무효화되지 않은 SWEEP 전송)의 합계. 대사(설계 9.5의 5번)가 쓴다.
     * 수집 상태가 아니라 전송의 블록으로 자른다. 고정 블록 뒤에 확정된 수집을 빼면 그 블록의 잔액과 어긋나기 때문이다.
     * 수집이 없는 주소는 빠진다.
     */
    fun sweptTotals(addresses: Collection<String>, upToBlock: Long): Map<String, BigInteger>

    /** 주소별로 upToBlock 이하 블록에 들어간 마지막 수집 전송(무효화되지 않은 SWEEP 전송)의 블록. 수집이 없는 주소는 빠진다. */
    fun lastSweptBlocks(addresses: Collection<String>, upToBlock: Long): Map<String, Long>

    /**
     * afterBlock 시점에 아직 수집되지 않았던 주소를 주소마다 한 건씩, 수집 ID 순서로 afterId 다음부터 limit건. 대사(설계 9.5의 5번)가 쓴다.
     * 지금 확정되지 않은(REQUESTED, SENT, FAILED) 수집과, 확정됐지만 수집 전송이 afterBlock보다 뒤 블록에 든 수집이다.
     * 읽는 도중 수집이 확정돼도 대상에서 빠지지 않는다.
     */
    fun findOutstanding(afterBlock: Long, afterId: Long, limit: Int): List<OutstandingSweep>

    /** 전송(입금 주소, 해시)에 해당하는 수집의 ID. */
    fun findIds(transfers: Collection<Pair<String, String>>): Set<Long>
}

/** 수집이 끝나지 않았던 입금 주소. 주소는 소문자다. unconfirmed는 지금도 확정되지 않은 수집이 있는지다. */
data class OutstandingSweep(val id: Long, val paymentId: Long, val depositAddress: String, val unconfirmed: Boolean)

@Service
internal class DefaultSweepService(
    private val store: SweepStore,
    private val ledger: LedgerService,
) : SweepService {
    private val log = LoggerFactory.getLogger(javaClass)

    @Transactional(propagation = Propagation.MANDATORY)
    override fun request(paymentId: Long, depositAddress: String, expectedAmount: BigInteger): Long {
        require(expectedAmount.signum() > 0) { "수집 예상액은 0보다 커야 합니다" }
        return store.insert(paymentId, depositAddress.lowercase(), expectedAmount)
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun confirm(depositAddress: String, txHash: String, sweptAmount: BigInteger): Boolean {
        val sweep = store.lockByTxHash(depositAddress.lowercase(), txHash.lowercase())
        if (sweep == null || sweep.status != SweepStatus.SENT) {
            log.warn("확정된 SWEEP 전송에 맞는 전송 중 수집이 없습니다: txHash={} status={}", txHash, sweep?.status)
            return false
        }
        if (!store.changeStatus(sweep.id, SweepStatus.SENT, SweepStatus.CONFIRMED, amount = sweptAmount)) return false
        ledger.record(Journals.sweepConfirmed(sweep.id, sweptAmount))
        return true
    }

    override fun sweptTotals(addresses: Collection<String>, upToBlock: Long): Map<String, BigInteger> =
        store.sweptTotals(addresses.map { it.lowercase() }, upToBlock)

    override fun lastSweptBlocks(addresses: Collection<String>, upToBlock: Long): Map<String, Long> =
        store.lastSweptBlocks(addresses.map { it.lowercase() }, upToBlock)

    override fun findOutstanding(afterBlock: Long, afterId: Long, limit: Int): List<OutstandingSweep> = store.findOutstanding(afterBlock, afterId, limit)

    override fun findIds(transfers: Collection<Pair<String, String>>): Set<Long> = store.findIds(transfers)
}

internal data class SweepRow(
    val id: Long,
    val paymentId: Long,
    val depositAddress: String,
    val amount: BigInteger,
    val txHash: String?,
    val status: SweepStatus,
    val updatedAt: Instant,
)

@Component
internal class SweepStore(private val jdbc: JdbcTemplate, private val clock: Clock) {

    fun insert(paymentId: Long, depositAddress: String, amount: BigInteger): Long {
        val now = now()
        val keys = GeneratedKeyHolder()
        jdbc.update({ c ->
            c.prepareStatement(
                "INSERT INTO sweep (payment_id, deposit_address, amount, status, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
                Statement.RETURN_GENERATED_KEYS,
            ).apply {
                setLong(1, paymentId)
                setString(2, depositAddress)
                setBigDecimal(3, amount.toBigDecimal())
                setString(4, SweepStatus.REQUESTED.name)
                setObject(5, now)
                setObject(6, now)
            }
        }, keys)
        return keys.key!!.toLong()
    }

    /** sweep.tx_hash에는 인덱스가 없으므로 ix_sweep_address로 좁힌 뒤 해시를 비교한다. 잠금도 그 주소의 행에만 걸린다. */
    fun lockByTxHash(depositAddress: String, txHash: String): SweepRow? =
        jdbc.query("$SELECT WHERE deposit_address = ? AND tx_hash = ? ORDER BY id LIMIT 1 FOR UPDATE", ::map, depositAddress, txHash).firstOrNull()

    fun lock(id: Long): SweepRow? = jdbc.query("$SELECT WHERE id = ? FOR UPDATE", ::map, id).firstOrNull()

    fun find(id: Long): SweepRow? = jdbc.query("$SELECT WHERE id = ?", ::map, id).firstOrNull()

    /** ix_sweep_status를 탄다. */
    // ix_sweep_address
    /** ix_sweep_address로 수집을 찾고 해시로 전송(uk_transfer_log)을 붙인다. chain_transfer에는 from_address 인덱스가 없다. */
    fun sweptTotals(addresses: List<String>, upToBlock: Long): Map<String, BigInteger> {
        if (addresses.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, BigInteger>()
        jdbc.query(
            """
            SELECT s.deposit_address, SUM(t.amount) AS total
              FROM (SELECT DISTINCT deposit_address, tx_hash FROM sweep
                     WHERE deposit_address IN (${addresses.joinToString(",") { "?" }}) AND tx_hash IS NOT NULL) s
              JOIN chain_transfer t ON t.tx_hash = s.tx_hash AND t.from_address = s.deposit_address
             WHERE t.direction = 'SWEEP' AND t.status <> 'ORPHANED' AND t.block_number <= ?
             GROUP BY s.deposit_address
            """.trimIndent(),
            { rs -> result[rs.getString("deposit_address").lowercase()] = rs.getBigDecimal("total").toBigIntegerExact() },
            *addresses.toTypedArray(), upToBlock,
        )
        return result
    }

    /** [sweptTotals]와 같은 방법으로 찾는다. */
    fun lastSweptBlocks(addresses: List<String>, upToBlock: Long): Map<String, Long> {
        if (addresses.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, Long>()
        jdbc.query(
            """
            SELECT s.deposit_address, MAX(t.block_number) AS last_block
              FROM sweep s
              JOIN chain_transfer t ON t.tx_hash = s.tx_hash AND t.from_address = s.deposit_address
             WHERE s.deposit_address IN (${addresses.joinToString(",") { "?" }})
               AND t.direction = 'SWEEP' AND t.status <> 'ORPHANED' AND t.block_number <= ?
             GROUP BY s.deposit_address
            """.trimIndent(),
            { rs -> result[rs.getString("deposit_address").lowercase()] = rs.getLong("last_block") },
            *addresses.toTypedArray(), upToBlock,
        )
        return result
    }

    /** 확정되지 않은 수집은 ix_sweep_status, 확정된 전송은 ix_transfer_confirm과 ix_sweep_address로 찾는다. */
    fun findOutstanding(afterBlock: Long, afterId: Long, limit: Int): List<OutstandingSweep> = jdbc.query(
        """
        SELECT MIN(id) AS id, payment_id, deposit_address, MAX(unconfirmed) AS unconfirmed
          FROM (SELECT id, payment_id, deposit_address, 1 AS unconfirmed FROM sweep WHERE status IN ('REQUESTED', 'SENT', 'FAILED')
                UNION ALL
                SELECT s.id, s.payment_id, s.deposit_address, 0 FROM chain_transfer t
                  JOIN sweep s ON s.deposit_address = t.from_address AND s.tx_hash = t.tx_hash
                 WHERE t.status = 'CONFIRMED' AND t.direction = 'SWEEP' AND t.block_number > ?) u
         GROUP BY payment_id, deposit_address
        HAVING MIN(id) > ?
         ORDER BY MIN(id)
         LIMIT ?
        """.trimIndent(),
        { rs, _ ->
            OutstandingSweep(rs.getLong("id"), rs.getLong("payment_id"), rs.getString("deposit_address").lowercase(), rs.getInt("unconfirmed") == 1)
        },
        afterBlock, afterId, limit,
    )

    /** ix_sweep_address로 좁힌 뒤 해시를 비교한다. */
    fun findIds(transfers: Collection<Pair<String, String>>): Set<Long> {
        if (transfers.isEmpty()) return emptySet()
        val keys = transfers.map { (address, hash) -> address.lowercase() to hash.lowercase() }.toSet()
        val addresses = keys.map { it.first }.distinct()
        return jdbc.query(
            "SELECT id, deposit_address, tx_hash FROM sweep WHERE deposit_address IN (${addresses.joinToString(",") { "?" }}) AND tx_hash IS NOT NULL",
            { rs, _ -> rs.getLong("id") to (rs.getString("deposit_address").lowercase() to rs.getString("tx_hash").lowercase()) },
            *addresses.toTypedArray(),
        ).filter { it.second in keys }.map { it.first }.toSet()
    }

    fun findByStatus(status: SweepStatus, limit: Int): List<SweepRow> =
        jdbc.query("$SELECT WHERE status = ? ORDER BY id LIMIT ?", ::map, status.name, limit)

    /**
     * 조건부 상태 변경. 영향 행이 0이면 다른 처리가 먼저 바꾼 것이다.
     * [txHash]는 SENT로 갈 때 채우고, SENT에서 REQUESTED로 되돌릴 때 비운다. [amount]가 있으면 금액도 바꾼다.
     */
    fun changeStatus(
        id: Long,
        from: SweepStatus,
        to: SweepStatus,
        txHash: String? = null,
        amount: BigInteger? = null,
    ): Boolean {
        check(from.canTransitionTo(to)) { "수집 상태를 $from 에서 $to (으)로 바꿀 수 없습니다" }
        val hash = when {
            to == SweepStatus.SENT -> requireNotNull(txHash) { "SENT에는 트랜잭션 해시가 필요합니다" }
            to == SweepStatus.REQUESTED -> null
            else -> UNCHANGED
        }
        val sql = buildString {
            append("UPDATE sweep SET status = ?, updated_at = ?")
            if (hash != UNCHANGED) append(", tx_hash = ?")
            if (amount != null) append(", amount = ?")
            append(" WHERE id = ? AND status = ?")
        }
        val args = buildList<Any?> {
            add(to.name)
            add(now())
            if (hash != UNCHANGED) add(hash)
            if (amount != null) add(amount.toBigDecimal())
            add(id)
            add(from.name)
        }
        return jdbc.update(sql, *args.toTypedArray()) == 1
    }

    private fun map(rs: java.sql.ResultSet, @Suppress("UNUSED_PARAMETER") row: Int) = SweepRow(
        id = rs.getLong("id"),
        paymentId = rs.getLong("payment_id"),
        depositAddress = rs.getString("deposit_address"),
        amount = rs.getBigDecimal("amount").toBigIntegerExact(),
        txHash = rs.getString("tx_hash"),
        status = SweepStatus.valueOf(rs.getString("status")),
        updatedAt = rs.getObject("updated_at", LocalDateTime::class.java).toInstant(ZoneOffset.UTC),
    )

    private fun now(): LocalDateTime = LocalDateTime.ofInstant(Instant.now(clock).truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC)

    companion object {
        private const val SELECT = "SELECT id, payment_id, deposit_address, amount, tx_hash, status, updated_at FROM sweep"
        private const val UNCHANGED = "\u0000unchanged"
    }
}
