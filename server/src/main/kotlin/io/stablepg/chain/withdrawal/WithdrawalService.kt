package io.stablepg.chain.withdrawal

import io.stablepg.common.config.StablePgProperties
import io.stablepg.payment.DepositAddressDirectory
import org.slf4j.LoggerFactory
import org.springframework.dao.DuplicateKeyException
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

/** 출금의 원천(withdrawal.source_type). */
enum class WithdrawalSource { REFUND, SETTLEMENT, MISMATCH }

/**
 * 출금 상태(CHN-06). 전이는 이 표로만 한다.
 *
 * - REQUESTED → SIGNED: nonce를 배정하고 서명한 트랜잭션을 저장했다.
 * - SIGNED → SENT: 노드에 보냈다.
 * - SIGNED·SENT → CONFIRMED: 스캐너가 WITHDRAWAL 전송을 확정했다. 보낸 뒤 SENT로 바꾸기 전에 중단됐으면 SIGNED에서 바로 온다.
 * - SIGNED·SENT → FAILED: 실패 영수증이 컨펌 수만큼 쌓였다.
 * - SENT → SIGNED: 운영자가 같은 nonce로 수수료를 올려 다시 서명했다(CHN-07). SIGNED인 채로 다시 서명할 수도 있다.
 * - FAILED → REQUESTED: 원천이 재시도를 요청했다(정산 지급 재시도). 서명·nonce·해시를 지우고 새로 서명한다.
 */
enum class WithdrawalStatus {
    REQUESTED, SIGNED, SENT, CONFIRMED, FAILED;

    fun canTransitionTo(to: WithdrawalStatus): Boolean = to in TRANSITIONS.getValue(this)

    companion object {
        private val TRANSITIONS: Map<WithdrawalStatus, Set<WithdrawalStatus>> = mapOf(
            REQUESTED to setOf(SIGNED),
            SIGNED to setOf(SIGNED, SENT, CONFIRMED, FAILED),
            SENT to setOf(SIGNED, CONFIRMED, FAILED),
            CONFIRMED to emptySet(),
            FAILED to setOf(REQUESTED),
        )
    }
}

/** 출금 한 건. 주소와 해시는 소문자다. */
data class WithdrawalView(
    val id: Long,
    val source: WithdrawalSource,
    val sourceId: Long,
    val toAddress: String,
    val amount: BigInteger,
    val nonce: Long?,
    val txHash: String?,
    val status: WithdrawalStatus,
)

/** 오래 확정되지 않은 출금(CHN-07). updatedAt은 마지막 상태 변경 시각이고, resendCount는 수수료를 올려 재전송한 횟수다. */
internal data class StuckWithdrawal(
    val withdrawal: WithdrawalView, val attempt: Int, val resendCount: Int, val createdAt: Instant, val updatedAt: Instant,
)

/**
 * 출금 완료·실패를 원천 도메인(환불, 정산)에 알리는 인터페이스. 원천 도메인이 구현해 빈으로 등록한다.
 * 출금 상태 변경과 같은 트랜잭션에서 불리므로, 원천의 상태 변경과 분개(REFUND_COMPLETED, PAYOUT_FAILED 등)를
 * 여기서 기록하면 출금 상태와 함께 커밋되거나 함께 되돌려진다. RPC, Kafka, HTTP를 부르지 않는다.
 */
interface WithdrawalSourceHandler {
    val source: WithdrawalSource

    fun onCompleted(withdrawal: WithdrawalView)

    fun onFailed(withdrawal: WithdrawalView)
}

/** 출금 생성 공개 서비스(설계 8.5 1단계). 환불 접수와 정산 확정이 쓴다. */
interface WithdrawalService {
    /**
     * 출금을 REQUESTED로 만든다. 호출자의 트랜잭션 안에서 부른다.
     * 같은 (원천, 원천 ID)의 출금이 이미 있으면 새로 만들지 않고 기존 행을 돌려준다(CHN-06).
     * 원천 처리기가 없는 원천은 받지 않는다. 확정 시 알릴 곳이 없기 때문이다.
     * 받을 수 없는 주소면 [InvalidWithdrawalAddressException]을 던진다([checkDestination]).
     */
    fun request(source: WithdrawalSource, sourceId: Long, toAddress: String, amount: BigInteger): WithdrawalView

    /**
     * 출금 받는 주소로 쓸 수 있는지 확인하고 소문자로 돌려준다. 형식이 틀렸거나 플랫폼 주소(입금 주소, 수탁 지갑,
     * 토큰 컨트랙트, 수집 컨트랙트, 0 주소)면 [InvalidWithdrawalAddressException]을 던진다.
     * 플랫폼 주소로 보낸 출금은 스캐너가 입금이나 수집으로 분류해 원장을 어지럽히기 때문이다.
     */
    fun checkDestination(toAddress: String): String

    /** 원천의 출금. 없으면 null. */
    fun find(source: WithdrawalSource, sourceId: Long): WithdrawalView?

    /**
     * 실패한 출금을 다시 보내도록 REQUESTED로 되돌린다. 호출자의 트랜잭션 안에서 부른다.
     * 원천 1건에 출금은 1행이므로 같은 행을 다시 쓴다. 이전 서명 트랜잭션, nonce, 해시는 지우고 워커가 새로 서명한다.
     * FAILED가 아니면 [IllegalStateException]을 던진다.
     */
    fun retry(source: WithdrawalSource, sourceId: Long): WithdrawalView

    /** 이 트랜잭션 해시로 보낸 출금. 수수료를 올려 재전송하기 전의 해시로도 찾는다. 없으면 null. 대사(설계 9.5의 4번)가 쓴다. */
    fun findByTxHash(txHash: String): WithdrawalView?

    /** 이 트랜잭션 해시들로 보낸 출금. 재전송 전 해시도 찾으며, 한 출금은 한 번만 나온다. */
    fun findByTxHashes(txHashes: Collection<String>): List<WithdrawalView>
}

/** 출금 받는 주소로 쓸 수 없는 주소. */
class InvalidWithdrawalAddressException(message: String) : IllegalArgumentException(message)

@Service
internal class DefaultWithdrawalService(
    private val store: WithdrawalStore,
    handlers: List<WithdrawalSourceHandler>,
    private val depositAddresses: DepositAddressDirectory,
    private val properties: StablePgProperties,
) : WithdrawalService {
    private val log = LoggerFactory.getLogger(javaClass)
    private val sources: Set<WithdrawalSource> = handlers.map { it.source }.toSet()

    @Transactional(propagation = Propagation.MANDATORY)
    override fun request(source: WithdrawalSource, sourceId: Long, toAddress: String, amount: BigInteger): WithdrawalView {
        require(source in sources) { "출금 원천 처리기가 없는 원천입니다: $source" }
        require(amount.signum() > 0) { "출금액은 0보다 커야 합니다" }
        val to = checkDestination(toAddress)
        val existing = try {
            return store.find(store.insert(source, sourceId, to, amount))!!.also {
                log.info("출금 요청: withdrawalId={} source={} sourceId={}", it.id, source, sourceId)
            }
        } catch (e: DuplicateKeyException) {
            // 반복 읽기 격리 수준의 스냅샷에는 방금 커밋된 행이 없을 수 있어 잠금 읽기로 최신 행을 본다.
            store.findBySourceForShare(source, sourceId)!!
        }
        if (existing.toAddress != to || existing.amount != amount) {
            log.warn("같은 원천의 출금이 이미 있어 기존 출금을 돌려줍니다. 요청 값이 다릅니다: withdrawalId={} source={} sourceId={}", existing.id, source, sourceId)
        }
        return existing
    }

    override fun checkDestination(toAddress: String): String {
        val to = toAddress.lowercase()
        if (!ADDRESS.matches(to)) throw InvalidWithdrawalAddressException("출금 주소 형식이 올바르지 않습니다")
        val platform = setOf(
            ZERO_ADDRESS,
            properties.vault.normalizedAddress,
            properties.token.normalizedAddress,
            properties.sweep.normalizedDelegateAddress,
        )
        if (to in platform || depositAddresses.filterDepositAddresses(listOf(to)).isNotEmpty()) {
            throw InvalidWithdrawalAddressException("플랫폼 주소로는 출금할 수 없습니다")
        }
        return to
    }

    override fun find(source: WithdrawalSource, sourceId: Long): WithdrawalView? = store.findBySource(source, sourceId)

    @Transactional(propagation = Propagation.MANDATORY)
    override fun retry(source: WithdrawalSource, sourceId: Long): WithdrawalView {
        val withdrawal = store.findBySourceForShare(source, sourceId) ?: throw IllegalStateException("출금이 없습니다: $source $sourceId")
        check(store.resetForRetry(withdrawal.id)) { "실패한 출금만 다시 보낼 수 있습니다: withdrawalId=${withdrawal.id} status=${withdrawal.status}" }
        log.info("출금 재시도: withdrawalId={} source={} sourceId={}", withdrawal.id, source, sourceId)
        return store.find(withdrawal.id)!!
    }

    override fun findByTxHash(txHash: String): WithdrawalView? = findByTxHashes(listOf(txHash)).firstOrNull()

    override fun findByTxHashes(txHashes: Collection<String>): List<WithdrawalView> = store.findByTxHashes(txHashes.map { it.lowercase() }.distinct())

    companion object {
        private val ADDRESS = Regex("^0x[0-9a-f]{40}$")
        private const val ZERO_ADDRESS = "0x0000000000000000000000000000000000000000"
    }
}

/** 원천별 처리기 모음. 원천 하나에 처리기는 하나다. */
@Component
internal class WithdrawalSourceHandlers(handlers: List<WithdrawalSourceHandler>) {
    private val bySource: Map<WithdrawalSource, WithdrawalSourceHandler> = handlers.groupBy { it.source }.mapValues { (source, list) ->
        check(list.size == 1) { "출금 원천 $source 의 처리기가 ${list.size}개입니다" }
        list.single()
    }

    fun of(source: WithdrawalSource): WithdrawalSourceHandler =
        bySource[source] ?: throw IllegalStateException("출금 원천 처리기가 없습니다: $source")
}

@Component
internal class WithdrawalStore(private val jdbc: JdbcTemplate, private val clock: Clock) {

    fun insert(source: WithdrawalSource, sourceId: Long, toAddress: String, amount: BigInteger): Long {
        val now = now()
        val keys = GeneratedKeyHolder()
        jdbc.update({ c ->
            c.prepareStatement(
                "INSERT INTO withdrawal (source_type, source_id, to_address, amount, status, attempt, created_at, updated_at) VALUES (?, ?, ?, ?, ?, 0, ?, ?)",
                Statement.RETURN_GENERATED_KEYS,
            ).apply {
                setString(1, source.name)
                setLong(2, sourceId)
                setString(3, toAddress)
                setBigDecimal(4, amount.toBigDecimal())
                setString(5, WithdrawalStatus.REQUESTED.name)
                setObject(6, now)
                setObject(7, now)
            }
        }, keys)
        return keys.key!!.toLong()
    }

    fun find(id: Long): WithdrawalView? = jdbc.query("$SELECT WHERE id = ?", ::map, id).firstOrNull()

    fun lock(id: Long): WithdrawalView? = jdbc.query("$SELECT WHERE id = ? FOR UPDATE", ::map, id).firstOrNull()

    /** uk_withdrawal_source를 탄다. */
    fun findBySource(source: WithdrawalSource, sourceId: Long): WithdrawalView? =
        jdbc.query("$SELECT WHERE source_type = ? AND source_id = ?", ::map, source.name, sourceId).firstOrNull()

    fun findBySourceForShare(source: WithdrawalSource, sourceId: Long): WithdrawalView? =
        jdbc.query("$SELECT WHERE source_type = ? AND source_id = ? FOR SHARE", ::map, source.name, sourceId).firstOrNull()

    /** ix_withdrawal_tx와 uk_withdrawal_tx_hash를 탄다. */
    fun findByTxHashes(txHashes: List<String>): List<WithdrawalView> {
        if (txHashes.isEmpty()) return emptyList()
        val marks = txHashes.joinToString(",") { "?" }
        return jdbc.query(
            "$SELECT JOIN (SELECT id AS matched_id FROM withdrawal WHERE tx_hash IN ($marks) " +
                "UNION SELECT withdrawal_id FROM withdrawal_tx WHERE tx_hash IN ($marks)) m ON m.matched_id = id",
            ::map, *(txHashes + txHashes).toTypedArray(),
        )
    }

    /** 수수료를 올려 재전송하면서 밀려난 해시. 최근 것부터. ix_withdrawal_tx_withdrawal을 탄다. */
    fun replacedHashes(id: Long): List<String> =
        jdbc.queryForList("SELECT tx_hash FROM withdrawal_tx WHERE withdrawal_id = ? ORDER BY id DESC", String::class.java, id)

    private fun insertReplaced(id: Long, txHash: String) {
        jdbc.update("INSERT INTO withdrawal_tx (withdrawal_id, tx_hash, created_at) VALUES (?, ?, ?)", id, txHash, now())
    }

    /** 이전 트랜잭션이 블록에 들어갔다. 출금의 해시를 [minedHash]로 되돌리고, 들어가지 못한 [currentHash]도 이력에 남긴다. */
    fun restoreHash(id: Long, currentHash: String, minedHash: String) {
        insertReplaced(id, currentHash)
        jdbc.update("UPDATE withdrawal SET tx_hash = ? WHERE id = ?", minedHash, id)
    }

    /**
     * 수수료를 올린 서명으로 바꾸고 SIGNED로 둔다. 밀려난 해시는 이력에 남긴다. 호출자가 [locked] 행을 잠근 트랜잭션 안에서 부른다.
     * 전송은 워커가 한다.
     */
    fun replaceSigned(locked: WithdrawalView, rawTx: String, txHash: String) {
        insertReplaced(locked.id, locked.txHash!!)
        check(transition(locked.id, locked.status, WithdrawalStatus.SIGNED, "raw_tx = ?, tx_hash = ?", rawTx, txHash))
    }

    /** [before]보다 먼저 마지막으로 상태가 바뀐, 확정되지 않은 출금을 기본키 순서로. ix_withdrawal_status를 탄다. */
    fun findStuck(before: Instant, afterId: Long, limit: Int): List<StuckWithdrawal> = jdbc.query(
        "$SELECT_STUCK WHERE status IN ('REQUESTED', 'SIGNED', 'SENT') AND updated_at < ? AND id > ? ORDER BY id LIMIT ?",
        ::mapStuck, LocalDateTime.ofInstant(before, ZoneOffset.UTC), afterId, limit,
    )

    fun lockWithTimes(id: Long): StuckWithdrawal? = jdbc.query("$SELECT_STUCK WHERE id = ? FOR UPDATE", ::mapStuck, id).firstOrNull()

    /** ix_withdrawal_status를 탄다. */
    fun findByStatus(status: WithdrawalStatus, limit: Int): List<WithdrawalView> =
        jdbc.query("$SELECT WHERE status = ? ORDER BY id LIMIT ?", ::map, status.name, limit)

    /** 저장된 서명 트랜잭션과 그 해시. 아직 서명하지 않았으면 null. */
    fun signedTransaction(id: Long): Pair<String, String>? = jdbc.query(
        "SELECT raw_tx, tx_hash FROM withdrawal WHERE id = ? AND raw_tx IS NOT NULL", { rs, _ -> rs.getString(1) to rs.getString(2) }, id,
    ).firstOrNull()

    fun rawTransaction(id: Long): String? = jdbc.queryForObject("SELECT raw_tx FROM withdrawal WHERE id = ?", String::class.java, id)

    /**
     * 서명했지만 아직 블록에 들어가지 않은 출금의 합계. 수탁 지갑 잔액에서 미리 빼 둔다.
     * nonce는 차례대로 쓰이므로 [minedNonce](수탁 지갑의 latest nonce) 이상인 출금만 아직 블록에 없다.
     * 이미 블록에 들어간 출금은 온체인 잔액에 반영됐으므로 빼지 않는다.
     */
    fun unminedAmount(minedNonce: Long): BigInteger = jdbc.queryForObject(
        "SELECT COALESCE(SUM(amount), 0) FROM withdrawal WHERE status IN ('SIGNED', 'SENT') AND nonce >= ?",
        java.math.BigDecimal::class.java,
        minedNonce,
    )!!.toBigIntegerExact()

    /** 서명했지만 확정되지 않은 출금 중 가장 큰 nonce. 없으면 null. */
    fun maxInFlightNonce(): Long? = jdbc.query(
        "SELECT MAX(nonce) FROM withdrawal WHERE status IN ('SIGNED', 'SENT')",
        { rs, _ -> rs.getLong(1).takeUnless { rs.wasNull() } },
    ).firstOrNull()

    fun markSigned(id: Long, nonce: Long, rawTx: String, txHash: String): Boolean = transition(
        id, WithdrawalStatus.REQUESTED, WithdrawalStatus.SIGNED,
        "nonce = ?, raw_tx = ?, tx_hash = ?", nonce, rawTx, txHash,
    )

    /** 보낸 [txHash]가 아직 이 출금의 해시일 때만 SENT로 바꾼다. 보내는 사이 다시 서명했으면 SIGNED로 남아 새 트랜잭션을 보내게 된다. */
    fun markSent(id: Long, txHash: String): Boolean = tryTransition(
        id, WithdrawalStatus.SIGNED, WithdrawalStatus.SENT, "attempt = attempt + 1", " AND tx_hash = ?", emptyList(), listOf(txHash),
    )

    /** 전송 실패 한 번을 센다. updated_at은 상태가 바뀐 시각으로 남겨, 전송이 계속 실패하는 출금도 멈춘 출금 지표에 잡히게 한다. */
    fun countAttempt(id: Long) {
        jdbc.update("UPDATE withdrawal SET attempt = attempt + 1 WHERE id = ?", id)
    }

    fun changeStatus(id: Long, from: WithdrawalStatus, to: WithdrawalStatus): Boolean = transition(id, from, to, null)

    /**
     * FAILED → REQUESTED. 다시 서명하도록 nonce, 서명 트랜잭션, 해시를 지운다.
     * 밀려난 해시도 지운다. 남겨 두면 이미 실패한 트랜잭션의 영수증 때문에 새 출금이 다시 실패로 처리된다.
     */
    fun resetForRetry(id: Long): Boolean = transition(
        id, WithdrawalStatus.FAILED, WithdrawalStatus.REQUESTED, "nonce = NULL, raw_tx = NULL, tx_hash = NULL",
    ).also { reset -> if (reset) jdbc.update("DELETE FROM withdrawal_tx WHERE withdrawal_id = ?", id) }

    /** 조건부 상태 변경. 영향 행이 0이면 다른 처리가 먼저 바꾼 것이다. */
    private fun transition(id: Long, from: WithdrawalStatus, to: WithdrawalStatus, extraSet: String?, vararg extra: Any): Boolean =
        tryTransition(id, from, to, extraSet, "", extra.toList(), emptyList())

    private fun tryTransition(
        id: Long, from: WithdrawalStatus, to: WithdrawalStatus, extraSet: String?, extraWhere: String, setArgs: List<Any>, whereArgs: List<Any>,
    ): Boolean {
        check(from.canTransitionTo(to)) { "출금 상태를 $from 에서 $to (으)로 바꿀 수 없습니다" }
        val set = listOfNotNull("status = ?", "updated_at = ?", extraSet).joinToString(", ")
        val args = listOf<Any>(to.name, now()) + setArgs + listOf<Any>(id, from.name) + whereArgs
        return jdbc.update("UPDATE withdrawal SET $set WHERE id = ? AND status = ?$extraWhere", *args.toTypedArray()) == 1
    }

    private fun mapStuck(rs: java.sql.ResultSet, row: Int) = StuckWithdrawal(
        map(rs, row), rs.getInt("attempt"), rs.getInt("resend_count"),
        rs.getObject("created_at", LocalDateTime::class.java).toInstant(ZoneOffset.UTC),
        rs.getObject("updated_at", LocalDateTime::class.java).toInstant(ZoneOffset.UTC),
    )

    private fun map(rs: java.sql.ResultSet, @Suppress("UNUSED_PARAMETER") row: Int) = WithdrawalView(
        id = rs.getLong("id"),
        source = WithdrawalSource.valueOf(rs.getString("source_type")),
        sourceId = rs.getLong("source_id"),
        toAddress = rs.getString("to_address"),
        amount = rs.getBigDecimal("amount").toBigIntegerExact(),
        nonce = rs.getLong("nonce").takeUnless { rs.wasNull() },
        txHash = rs.getString("tx_hash"),
        status = WithdrawalStatus.valueOf(rs.getString("status")),
    )

    private fun now(): LocalDateTime = LocalDateTime.ofInstant(Instant.now(clock).truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC)

    companion object {
        private const val SELECT_STUCK = "SELECT id, source_type, source_id, to_address, amount, nonce, tx_hash, status, attempt, created_at, updated_at, " +
            "(SELECT COUNT(*) FROM withdrawal_tx x WHERE x.withdrawal_id = withdrawal.id) AS resend_count FROM withdrawal"
        private const val SELECT = "SELECT id, source_type, source_id, to_address, amount, nonce, tx_hash, status FROM withdrawal"
    }
}
