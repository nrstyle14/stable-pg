package io.stablepg.reconciliation

import io.stablepg.event.EventRecorder
import io.stablepg.event.EventType
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigInteger
import java.sql.ResultSet
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/**
 * 요구사항 5.2의 불일치 유형. recon_mismatch.type에 이름 그대로 저장한다.
 * DB 설계는 "8개 유형"이라고만 하고 코드값을 정하지 않아, 유형 이름을 영문으로 옮겨 정했다.
 */
enum class MismatchType {
    UNDETECTED_DEPOSIT, // 미감지 입금
    UNDERPAYMENT, // 과소 입금
    OVERPAYMENT, // 과다 입금
    DUPLICATE_DEPOSIT, // 중복 입금
    LATE_DEPOSIT, // 지연 입금
    LOST_TRANSACTION, // 소실 트랜잭션
    WITHDRAWAL_MISMATCH, // 출금 불일치
    SETTLEMENT_MISSING, // 정산 누락
}

/**
 * 불일치 상태(REC-03). 전이는 이 표로만 한다.
 * - OPEN → INVESTIGATING: 담당자 지정
 * - INVESTIGATING → RESOLVED: 조치 유형과 사유를 기록하고 해결
 * 불일치 환불은 전송이 확정될 때까지 INVESTIGATING에 머문다.
 */
enum class MismatchStatus {
    OPEN, INVESTIGATING, RESOLVED;

    fun canTransitionTo(to: MismatchStatus): Boolean = to in TRANSITIONS.getValue(this)

    fun transitionTo(to: MismatchStatus): MismatchStatus {
        check(canTransitionTo(to)) { "불일치 상태를 $this 에서 $to 로 바꿀 수 없습니다" }
        return to
    }

    companion object {
        private val TRANSITIONS: Map<MismatchStatus, Set<MismatchStatus>> = mapOf(
            OPEN to setOf(INVESTIGATING),
            INVESTIGATING to setOf(RESOLVED),
            RESOLVED to emptySet(),
        )
    }
}

/** 조치 유형(REC-04). recon_mismatch.resolution_type에 이름 그대로 저장한다. */
enum class ResolutionType { MANUAL_MATCH, REFUND, REVERSAL, ASSIGN_TO_MERCHANT, NO_ACTION }

/** recon_mismatch 한 행. */
data class MismatchView(
    val id: Long,
    val reconRunId: Long?,
    val type: MismatchType,
    val dedupKey: String,
    val merchantId: Long?,
    val paymentId: Long?,
    val chainTransferId: Long?,
    val diffAmount: BigInteger,
    val status: MismatchStatus,
    val assignee: String?,
    val resolutionType: ResolutionType?,
    val resolutionNote: String?,
    val resolvedAt: Instant?,
    val createdAt: Instant,
)

data class NewMismatch(
    val type: MismatchType,
    /** 유형별 원인 식별자. 같은 (유형, 원인)은 한 번만 등록된다. */
    val dedupKey: String,
    val merchantId: Long?,
    val paymentId: Long?,
    val chainTransferId: Long?,
    val diffAmount: BigInteger,
)

/** 등록 결과. created가 false면 같은 원인의 불일치가 이미 있었다. */
data class RegisteredMismatch(val id: Long, val created: Boolean)

/**
 * 불일치 등록·조회 공개 서비스(REC-02). 실시간 등록 건은 recon_run_id가 비어 있다.
 *
 * dedup_key 구성 규칙(설계 9.5). 같은 원인은 실시간 경로와 대사 배치가 같은 키를 만든다.
 * - 과소·과다·중복·지연 입금, 전송이 남아 있는 소실 트랜잭션, 출금 불일치: `transfer:{chain_transfer.id}`
 * - 연결된 전송이 없는 소실 트랜잭션: `payment:{payment.id}`
 * - 미감지 입금: `address:{입금 주소}:{대사 기준일}`. 전송 로그가 없어 주소와 기준일로 식별한다.
 * - 정산 누락: `payment:{payment.id}`
 */
interface MismatchService {
    /**
     * OPEN 상태로 등록하고 mismatch.opened를 기록한다. 호출자의 트랜잭션에 참여한다.
     * (type, dedup_key) 유일 제약으로 중복 등록을 막고, 이미 있으면 기존 행을 돌려준다.
     * reconRunId는 대사 배치가 등록할 때만 넣는다.
     */
    fun open(mismatch: NewMismatch, reconRunId: Long? = null): RegisteredMismatch

    fun find(id: Long): MismatchView?

    /**
     * 백오피스 불일치 목록(ADM-05). 유형·상태·가맹점으로 거르고 ID 순으로 afterId 다음부터 limit건.
     * statuses가 비어 있으면 상태로 거르지 않는다.
     */
    fun search(types: Collection<MismatchType>, statuses: Collection<MismatchStatus>, merchantId: Long?, afterId: Long, limit: Int): List<MismatchView>

    /** 주어진 유형 중 이 dedup_key의 불일치. uk_mismatch를 유형별로 탄다. */
    fun findByKey(types: Collection<MismatchType>, dedupKey: String): MismatchView?

    /** 주어진 유형 중 이 dedup_key들의 불일치 ID. uk_mismatch를 유형별로 탄다. */
    fun findIdsByKeys(types: Collection<MismatchType>, dedupKeys: Collection<String>): List<Long>

    /** 결제에 걸린 이 유형의 불일치. ix_mismatch_payment를 탄다. */
    fun findByPayment(paymentId: Long, type: MismatchType): List<MismatchView>

    /** 결제들에 걸린 이 유형의 불일치. ix_mismatch_payment를 탄다. */
    fun findByPayments(paymentIds: Collection<Long>, type: MismatchType): List<MismatchView>

    /** 해결되지 않은(OPEN, INVESTIGATING) 불일치의 유형별 건수. 없는 유형은 빠진다. ix_mismatch_queue를 탄다. */
    fun countUnresolved(): Map<MismatchType, Long>

    /** 결제별 미감지 입금 차이 금액 합계. excludeKeyOf(paymentId)와 같은 dedup_key는 빼고 더한다. */
    fun undetectedTotals(paymentIds: Collection<Long>, excludeKeyOf: (Long) -> String): Map<Long, BigInteger>

    companion object {
        fun transferKey(transferId: Long) = "transfer:$transferId"
        fun paymentKey(paymentId: Long) = "payment:$paymentId"
        fun addressKey(address: String, reconDate: java.time.LocalDate) = "address:${address.lowercase()}:$reconDate"
    }
}

@Service
internal class JdbcMismatchService(
    private val jdbc: JdbcTemplate,
    private val named: NamedParameterJdbcTemplate,
    private val events: EventRecorder,
    private val clock: Clock,
) : MismatchService {

    @Transactional(propagation = Propagation.MANDATORY)
    override fun open(mismatch: NewMismatch, reconRunId: Long?): RegisteredMismatch {
        require(mismatch.dedupKey.isNotBlank() && mismatch.dedupKey.length <= 100) { "dedup_key는 1~100자여야 합니다" }
        require(mismatch.diffAmount.signum() >= 0) { "차이 금액은 음수일 수 없습니다" }
        val now = LocalDateTime.ofInstant(Instant.now(clock).truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC)
        try {
            jdbc.update(
                "INSERT INTO recon_mismatch (recon_run_id, type, dedup_key, merchant_id, payment_id, chain_transfer_id, diff_amount, status, created_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, 'OPEN', ?)",
                reconRunId, mismatch.type.name, mismatch.dedupKey, mismatch.merchantId, mismatch.paymentId, mismatch.chainTransferId,
                mismatch.diffAmount.toBigDecimal(), now,
            )
        } catch (e: DuplicateKeyException) {
            val existing = jdbc.queryForObject(
                "SELECT id FROM recon_mismatch WHERE type = ? AND dedup_key = ? FOR SHARE",
                Long::class.java, mismatch.type.name, mismatch.dedupKey,
            )!!
            return RegisteredMismatch(existing, created = false)
        }
        val id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long::class.java)!!
        events.record(
            EventType.MISMATCH_OPENED,
            // 설계 7.1: recon 토픽의 키는 가맹점 ID. 가맹점을 모르는 불일치는 유형 이름을 키로 쓴다.
            mismatch.merchantId?.toString() ?: mismatch.type.name,
            mapOf(
                "mismatchId" to id,
                "type" to mismatch.type.name,
                "merchantId" to mismatch.merchantId,
                "paymentId" to mismatch.paymentId,
                "chainTransferId" to mismatch.chainTransferId,
                "diffAmount" to mismatch.diffAmount.toString(),
            ),
        )
        return RegisteredMismatch(id, created = true)
    }

    override fun find(id: Long): MismatchView? = jdbc.query("$SELECT WHERE id = ?", { rs, _ -> map(rs) }, id).firstOrNull()

    @Transactional(readOnly = true)
    override fun search(types: Collection<MismatchType>, statuses: Collection<MismatchStatus>, merchantId: Long?, afterId: Long, limit: Int): List<MismatchView> {
        val where = mutableListOf("id > :afterId")
        val params = mutableMapOf<String, Any>("afterId" to afterId, "limit" to limit)
        if (types.isNotEmpty()) { where += "type IN (:types)"; params["types"] = types.map { it.name } }
        if (statuses.isNotEmpty()) { where += "status IN (:statuses)"; params["statuses"] = statuses.map { it.name } }
        merchantId?.let { where += "merchant_id = :merchantId"; params["merchantId"] = it }
        return named.query("$SELECT WHERE ${where.joinToString(" AND ")} ORDER BY id LIMIT :limit", params) { rs, _ -> map(rs) }
    }

    override fun findByKey(types: Collection<MismatchType>, dedupKey: String): MismatchView? {
        if (types.isEmpty()) return null
        return named.query(
            "$SELECT WHERE type IN (:types) AND dedup_key = :key",
            mapOf("types" to types.map { it.name }, "key" to dedupKey),
        ) { rs, _ -> map(rs) }.firstOrNull()
    }

    override fun findIdsByKeys(types: Collection<MismatchType>, dedupKeys: Collection<String>): List<Long> =
        if (types.isEmpty() || dedupKeys.isEmpty()) emptyList()
        else named.queryForList(
            "SELECT id FROM recon_mismatch WHERE type IN (:types) AND dedup_key IN (:keys)",
            mapOf("types" to types.map { it.name }, "keys" to dedupKeys), Long::class.java,
        )

    override fun findByPayment(paymentId: Long, type: MismatchType): List<MismatchView> =
        jdbc.query("$SELECT WHERE payment_id = ? AND type = ? ORDER BY id", { rs, _ -> map(rs) }, paymentId, type.name)

    override fun findByPayments(paymentIds: Collection<Long>, type: MismatchType): List<MismatchView> =
        if (paymentIds.isEmpty()) emptyList()
        else named.query("$SELECT WHERE payment_id IN (:ids) AND type = :type ORDER BY id", mapOf("ids" to paymentIds, "type" to type.name)) { rs, _ -> map(rs) }

    override fun countUnresolved(): Map<MismatchType, Long> = named.query(
        "SELECT type, COUNT(*) AS cnt FROM recon_mismatch WHERE status IN (:statuses) GROUP BY type",
        mapOf("statuses" to listOf(MismatchStatus.OPEN.name, MismatchStatus.INVESTIGATING.name)),
    ) { rs, _ -> MismatchType.valueOf(rs.getString("type")) to rs.getLong("cnt") }.toMap()

    override fun undetectedTotals(paymentIds: Collection<Long>, excludeKeyOf: (Long) -> String): Map<Long, BigInteger> {
        if (paymentIds.isEmpty()) return emptyMap()
        val result = mutableMapOf<Long, BigInteger>()
        named.query(
            "SELECT payment_id, dedup_key, diff_amount FROM recon_mismatch WHERE payment_id IN (:ids) AND type = 'UNDETECTED_DEPOSIT'",
            mapOf("ids" to paymentIds),
        ) { rs ->
            val paymentId = rs.getLong("payment_id")
            if (rs.getString("dedup_key") != excludeKeyOf(paymentId)) {
                result.merge(paymentId, rs.getBigDecimal("diff_amount").toBigIntegerExact(), BigInteger::add)
            }
        }
        return result
    }

    private fun map(rs: ResultSet) = mapMismatch(rs)

    companion object {
        const val SELECT =
            "SELECT id, recon_run_id, type, dedup_key, merchant_id, payment_id, chain_transfer_id, diff_amount, status, assignee, " +
                "resolution_type, resolution_note, resolved_at, created_at FROM recon_mismatch"

        fun mapMismatch(rs: ResultSet) = MismatchView(
            id = rs.getLong("id"),
            reconRunId = rs.getLong("recon_run_id").takeUnless { rs.wasNull() },
            type = MismatchType.valueOf(rs.getString("type")),
            dedupKey = rs.getString("dedup_key"),
            merchantId = rs.getLong("merchant_id").takeUnless { rs.wasNull() },
            paymentId = rs.getLong("payment_id").takeUnless { rs.wasNull() },
            chainTransferId = rs.getLong("chain_transfer_id").takeUnless { rs.wasNull() },
            diffAmount = rs.getBigDecimal("diff_amount").toBigIntegerExact(),
            status = MismatchStatus.valueOf(rs.getString("status")),
            assignee = rs.getString("assignee"),
            resolutionType = rs.getString("resolution_type")?.let(ResolutionType::valueOf),
            resolutionNote = rs.getString("resolution_note"),
            resolvedAt = rs.getTimestamp("resolved_at")?.toLocalDateTime()?.toInstant(ZoneOffset.UTC),
            createdAt = rs.getTimestamp("created_at").toLocalDateTime().toInstant(ZoneOffset.UTC),
        )
    }
}
