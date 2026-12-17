package io.stablepg.ledger

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.support.GeneratedKeyHolder
import org.springframework.stereotype.Repository
import java.math.BigDecimal
import java.math.BigInteger
import java.sql.ResultSet
import java.sql.Statement
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * ledger_txn, ledger_entry 저장소. 삽입과 조회만 있다(LED-02).
 *
 * JPA 대신 JdbcTemplate을 쓴다. JPA로 삽입하다 유일 제약에 걸리면 호출자의 트랜잭션 전체가
 * 롤백 전용으로 바뀌어, 기존 묶음을 반환해도 호출자가 커밋할 수 없기 때문이다.
 * 시각은 UTC의 LocalDateTime으로 바꿔 넘겨 JVM 시간대와 무관하게 저장한다.
 */
@Repository
internal class LedgerStore(private val jdbc: JdbcTemplate) {

    fun insertTxn(type: JournalType, refType: RefType, refId: Long, attempt: Int, createdAt: Instant): Long {
        val keys = GeneratedKeyHolder()
        jdbc.update({ con ->
            con.prepareStatement(
                "INSERT INTO ledger_txn (txn_type, ref_type, ref_id, attempt, created_at) VALUES (?, ?, ?, ?, ?)",
                Statement.RETURN_GENERATED_KEYS,
            ).apply {
                setString(1, type.name)
                setString(2, refType.name)
                setLong(3, refId)
                setInt(4, attempt)
                setObject(5, toUtc(createdAt))
            }
        }, keys)
        return keys.key!!.toLong()
    }

    fun insertEntries(txnId: Long, lines: List<JournalLine>, createdAt: Instant) {
        jdbc.batchUpdate(
            "INSERT INTO ledger_entry (txn_id, account_code, merchant_id, side, amount, created_at) VALUES (?, ?, ?, ?, ?, ?)",
            lines.map { line ->
                arrayOf<Any?>(txnId, line.account.name, line.merchantId, line.side.name, BigDecimal(line.amount), toUtc(createdAt))
            },
        )
    }

    /**
     * 같은 원인의 묶음을 찾는다. 다른 트랜잭션이 방금 커밋한 행도 보이도록 잠금 읽기(FOR SHARE)를 쓴다.
     * REPEATABLE READ의 일반 SELECT는 트랜잭션 시작 때의 스냅샷을 읽어 그 행을 놓칠 수 있다.
     */
    fun findTxnLocking(type: JournalType, refType: RefType, refId: Long, attempt: Int): RecordedJournal? {
        val txn = jdbc.query(
            "SELECT id, created_at FROM ledger_txn WHERE txn_type = ? AND ref_type = ? AND ref_id = ? AND attempt = ? FOR SHARE",
            { rs, _ -> rs.getLong("id") to rs.getObject("created_at", LocalDateTime::class.java) },
            type.name, refType.name, refId, attempt,
        ).singleOrNull() ?: return null

        val lines = jdbc.query(
            "SELECT account_code, merchant_id, side, amount FROM ledger_entry WHERE txn_id = ? ORDER BY id FOR SHARE",
            { rs, _ -> toLine(rs) },
            txn.first,
        )
        return RecordedJournal(
            txnId = txn.first,
            type = type,
            refType = refType,
            refId = refId,
            lines = lines,
            createdAt = txn.second.toInstant(ZoneOffset.UTC),
            newlyRecorded = false,
            attempt = attempt,
        )
    }

    /** 같은 (분개 이름, 원인)의 묶음 수. 잠금 읽기로 다른 트랜잭션이 방금 커밋한 행도 센다. */
    fun countTxnLocking(type: JournalType, refType: RefType, refId: Long): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM ledger_txn WHERE txn_type = ? AND ref_type = ? AND ref_id = ? FOR SHARE",
        Int::class.java, type.name, refType.name, refId,
    )!!

    /** 같은 (분개 이름, 원인)의 묶음 수. 잠그지 않는다. */
    fun countTxn(type: JournalType, refId: Long): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM ledger_txn WHERE txn_type = ? AND ref_type = ? AND ref_id = ?",
        Int::class.java, type.name, type.refType.name, refId,
    )!!

    /**
     * 주어진 원인들의 분개 묶음에서 원인마다 마지막 회차의 MERCHANT_PAYABLE 행을 대변 − 차변으로 더한다. ix_ledger_ref로 원인을 찾는다.
     * 원인 ID는 호출자가 나눠 넘긴다.
     */
    fun merchantPayableNet(type: JournalType, refIds: Collection<Long>): BigInteger {
        if (refIds.isEmpty()) return BigInteger.ZERO
        val placeholders = refIds.joinToString(",") { "?" }
        return jdbc.queryForObject(
            """
            SELECT COALESCE(SUM(CASE e.side WHEN 'CR' THEN e.amount ELSE -e.amount END), 0)
              FROM ledger_txn t
              JOIN ledger_entry e ON e.txn_id = t.id
             WHERE t.ref_type = ? AND t.ref_id IN ($placeholders) AND t.txn_type = ? AND e.account_code = 'MERCHANT_PAYABLE'
               AND NOT EXISTS (SELECT 1 FROM ledger_txn n
                                WHERE n.txn_type = t.txn_type AND n.ref_type = t.ref_type AND n.ref_id = t.ref_id AND n.attempt > t.attempt)
            """.trimIndent(),
            BigDecimal::class.java,
            type.refType.name, *refIds.toTypedArray(), type.name,
        )!!.toBigIntegerExact()
    }

    /**
     * [from, to)에 기록된 PAYMENT_APPROVED 분개 중 되돌리지 않은 것의 [account] 행 수와 합계.
     * 가맹점을 구분하지 않는 계정만 받는다. ix_entry_account(account_code, merchant_id IS NULL, created_at)로 읽는다.
     */
    fun sumApproved(account: LedgerAccount, side: Side, from: Instant, to: Instant): Pair<Long, BigInteger> {
        require(!account.perMerchant)
        return countAndSum(
            """
            SELECT COUNT(*) AS cnt, COALESCE(SUM(e.amount), 0) AS total
              FROM ledger_entry e
              JOIN ledger_txn t ON t.id = e.txn_id
             WHERE e.account_code = ? AND e.merchant_id IS NULL AND e.side = ? AND e.created_at >= ? AND e.created_at < ?
               AND t.txn_type = 'PAYMENT_APPROVED'
               AND NOT EXISTS (SELECT 1 FROM ledger_txn r
                                WHERE r.txn_type = 'PAYMENT_REVERTED' AND r.ref_type = t.ref_type AND r.ref_id = t.ref_id AND r.attempt = t.attempt)
            """.trimIndent(),
            account.name, side.name, toUtc(from), toUtc(to),
        )
    }

    /** [from, to)에 기록된 REFUND_COMPLETED 분개 수와 환불액 합계. */
    fun sumRefundCompleted(from: Instant, to: Instant): Pair<Long, BigInteger> = countAndSum(
        """
        SELECT COUNT(*) AS cnt, COALESCE(SUM(e.amount), 0) AS total
          FROM ledger_entry e
          JOIN ledger_txn t ON t.id = e.txn_id
         WHERE $REFUND_COMPLETED_ENTRY
        """.trimIndent(),
        toUtc(from), toUtc(to),
    )

    /** [from, to)에 완료된 환불의 환급 수수료 합계. 같은 환불의 REFUND_ACCEPTED 분개에서 읽는다. */
    fun sumFeeRefund(from: Instant, to: Instant): BigInteger = countAndSum(
        """
        SELECT COUNT(*) AS cnt, COALESCE(SUM(f.amount), 0) AS total
          FROM ledger_entry e
          JOIN ledger_txn t ON t.id = e.txn_id
          JOIN ledger_txn a ON a.txn_type = 'REFUND_ACCEPTED' AND a.ref_type = t.ref_type AND a.ref_id = t.ref_id
          JOIN ledger_entry f ON f.txn_id = a.id AND f.account_code = 'FEE_REVENUE' AND f.side = 'DR'
         WHERE $REFUND_COMPLETED_ENTRY
        """.trimIndent(),
        toUtc(from), toUtc(to),
    ).second

    private fun countAndSum(sql: String, vararg args: Any): Pair<Long, BigInteger> =
        jdbc.queryForObject(sql, { rs, _ -> rs.getLong("cnt") to rs.getBigDecimal("total").toBigIntegerExact() }, *args)!!

    /** 전체 분개 행의 차변·대변 합계. */
    fun journals(refType: String, refIds: Collection<Long>): List<JournalView> {
        val txns = jdbc.query(
            "SELECT id, txn_type, ref_type, ref_id, attempt, created_at FROM ledger_txn WHERE ref_type = ? AND ref_id IN (${refIds.joinToString(",") { "?" }}) ORDER BY id",
            { rs, _ ->
                JournalView(
                    rs.getLong("id"), rs.getString("txn_type"), rs.getString("ref_type"), rs.getLong("ref_id"), rs.getInt("attempt"),
                    rs.getObject("created_at", java.time.LocalDateTime::class.java).toInstant(java.time.ZoneOffset.UTC), emptyList(),
                )
            },
            refType, *refIds.toTypedArray(),
        )
        if (txns.isEmpty()) return txns
        val entries = jdbc.query(
            "SELECT txn_id, account_code, merchant_id, side, amount FROM ledger_entry WHERE txn_id IN (${txns.joinToString(",") { "?" }}) ORDER BY id",
            { rs, _ ->
                rs.getLong("txn_id") to JournalEntryView(
                    rs.getString("account_code"), rs.getLong("merchant_id").takeUnless { rs.wasNull() }, rs.getString("side"),
                    rs.getBigDecimal("amount").toBigIntegerExact(),
                )
            },
            *txns.map { it.id }.toTypedArray(),
        ).groupBy({ it.first }, { it.second })
        return txns.map { it.copy(entries = entries[it.id].orEmpty()) }
    }

    fun sumBySide(): Map<Side, BigInteger> =
        sums("SELECT side, COALESCE(SUM(amount), 0) AS total FROM ledger_entry GROUP BY side")

    /** 한 계정의 차변·대변 합계. merchantId를 주면 그 가맹점 행만 더한다. */
    fun sumBySide(account: LedgerAccount, merchantId: Long?): Map<Side, BigInteger> =
        if (merchantId == null) {
            sums(
                "SELECT side, COALESCE(SUM(amount), 0) AS total FROM ledger_entry WHERE account_code = ? GROUP BY side",
                account.name,
            )
        } else {
            sums(
                "SELECT side, COALESCE(SUM(amount), 0) AS total FROM ledger_entry " +
                    "WHERE account_code = ? AND merchant_id = ? GROUP BY side",
                account.name, merchantId,
            )
        }

    private fun sums(sql: String, vararg args: Any): Map<Side, BigInteger> =
        jdbc.query(sql, { rs, _ -> Side.valueOf(rs.getString("side")) to rs.getBigDecimal("total").toBigIntegerExact() }, *args)
            .toMap()

    private fun toLine(rs: ResultSet): JournalLine {
        val merchantId = rs.getLong("merchant_id").takeUnless { rs.wasNull() }
        return JournalLine(
            account = LedgerAccount.valueOf(rs.getString("account_code")),
            side = Side.valueOf(rs.getString("side")),
            amount = rs.getBigDecimal("amount").toBigIntegerExact(),
            merchantId = merchantId,
        )
    }

    private fun toUtc(instant: Instant): LocalDateTime = LocalDateTime.ofInstant(instant, ZoneOffset.UTC)

    private companion object {
        /** 환불 완료 분개의 차변 행. 별칭은 e(ledger_entry), t(ledger_txn)이고 인자는 [from, to)다. */
        const val REFUND_COMPLETED_ENTRY = "e.account_code = 'REFUND_PAYABLE' AND e.merchant_id IS NULL AND e.side = 'DR' " +
            "AND e.created_at >= ? AND e.created_at < ? AND t.txn_type = 'REFUND_COMPLETED'"
    }
}
