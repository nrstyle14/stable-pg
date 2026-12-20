package io.stablepg.tools

import java.sql.Connection
import java.sql.DriverManager
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.system.exitProcess

/**
 * DB 설계 9.2의 조회가 의도한 인덱스를 타는지 확인한다(NFR-09, TC-NFR-06).
 * 코드가 쓰는 조회를 그대로 옮겨 EXPLAIN의 인덱스와 예상 행 수, 같은 조회를 이어서 세 번 실행한 시간을 표로 낸다.
 * ix_refund_status는 쓰는 조회가 아직 없어 빠져 있다.
 * 잠금 읽기(FOR UPDATE)도 그대로 실행하고 조회마다 롤백한다.
 *
 * 환경 변수: DB_URL, DB_USER, DB_PASSWORD
 */
fun main() {
    DriverManager.getConnection(env("DB_URL"), env("DB_USER"), env("DB_PASSWORD")).use { c ->
        c.autoCommit = false
        val sample = Sample(c)
        println("| 인덱스 | 조회 | 실행 계획의 인덱스 | 접근 | 예상 행 | 읽은 결과 | 1·2·3회 시간(ms) |")
        println("| --- | --- | --- | --- | --- | --- | --- |")
        val missed = queries(sample).filterNot { check(c, it) }
        if (missed.isNotEmpty()) {
            println("의도한 인덱스를 타지 않은 조회: ${missed.joinToString { it.name }}")
            exitProcess(1)
        }
    }
}

private fun env(name: String): String = System.getenv(name)?.takeIf { it.isNotBlank() } ?: error("환경 변수 $name 이 필요합니다")

private class Query(val index: String, val name: String, val sql: String, vararg val args: Any)

private class Plan(val key: String?, val type: String?, val rows: Long)

/** 조회 조건에 쓸 실제 값. 환불이 있는 결제 하나와 그 가맹점, 승인 날짜를 고른다. */
private class Sample(c: Connection) {
    val refundId: Long
    val paymentId: Long
    val merchantId: Long
    val address: String
    val day: LocalDateTime
    val txHash: String
    val settleDate: LocalDate
    val settlementId: Long

    /** 정산 파티션 하나 분량의 가맹점. 파티션 기본값이 4라서 앞쪽 4분의 1을 쓴다. */
    val partition: List<Long>

    init {
        val mid = c.one("SELECT (MIN(id) + MAX(id)) DIV 2 FROM refund") as Number
        val r = c.row("SELECT id, payment_id, merchant_id, completed_at FROM refund WHERE id >= ? ORDER BY id LIMIT 1", mid.toLong())
        refundId = (r[0] as Number).toLong()
        paymentId = (r[1] as Number).toLong()
        merchantId = (r[2] as Number).toLong()
        address = c.one("SELECT deposit_address FROM payment WHERE id = ?", paymentId) as String
        // KST 하루의 시작을 UTC로
        day = (r[3] as LocalDateTime).plusHours(9).toLocalDate().atStartOfDay().minusHours(9)
        txHash = c.one("SELECT tx_hash FROM withdrawal WHERE source_type = 'REFUND' AND source_id = ?", refundId) as String
        settleDate = (c.one("SELECT MAX(settle_date) FROM settlement") as java.sql.Date?)?.toLocalDate() ?: day.plusHours(9).toLocalDate()
        settlementId = (c.one("SELECT COALESCE(MIN(id), 0) FROM settlement WHERE settle_date = ?", settleDate) as Number).toLong()
        val merchants = c.prepareStatement("SELECT id FROM merchant ORDER BY id").use { st ->
            st.executeQuery().use { rs -> generateSequence { if (rs.next()) rs.getLong(1) else null }.toList() }
        }
        partition = merchants.take((merchants.size + 3) / 4)
    }
}

private fun queries(s: Sample): List<Query> {
    val end = s.day.plusDays(1)
    val paymentColumns = "id, payment_key, merchant_id, order_no, amount, fee_amount, refund_reserved, status, deposit_address, expires_at, approved_at, created_at"
    val transferColumns = "id, tx_hash, log_index, block_number, block_hash, from_address, to_address, amount, direction, status"
    return listOf(
        Query(
            "ix_payment_expire", "만료 대상",
            "SELECT p.id, p.payment_key FROM (SELECT id FROM payment FORCE INDEX (ix_payment_expire) WHERE status = 'REQUESTED' AND expires_at <= ? AND id > ? ORDER BY id LIMIT ?) page JOIN payment p ON p.id = page.id ORDER BY p.id",
            LocalDateTime.now(java.time.ZoneOffset.UTC), 0L, 1000,
        ),
        Query(
            "ix_payment_settle", "결제가 있는 가맹점(파티션 1개)",
            "SELECT DISTINCT merchant_id FROM payment FORCE INDEX (ix_payment_settle) WHERE merchant_id BETWEEN ? AND ?", s.partition.first(), s.partition.last(),
        ),
        Query(
            "ix_payment_settle", "정산 결제 수집(파티션 1개)",
            "SELECT p.id, p.merchant_id, p.amount, p.fee_amount FROM (SELECT id FROM payment FORCE INDEX (ix_payment_settle) WHERE merchant_id IN (${s.partition.joinToString(",") { "?" }}) AND approved_at >= ? AND approved_at < ? AND id > ? ORDER BY id LIMIT ?) page JOIN payment p ON p.id = page.id ORDER BY p.id",
            *s.partition.toTypedArray(), s.day, end, 0L, 1000,
        ),
        Query(
            "ix_payment_settle", "승인 가맹점 목록",
            "SELECT merchant_id, MIN(approved_at) FROM payment FORCE INDEX (ix_payment_settle) WHERE approved_at >= ? AND approved_at < ? GROUP BY merchant_id", s.day, end,
        ),
        Query(
            "ix_payment_search", "백오피스 결제 검색(가맹점, 기간)",
            "SELECT $paymentColumns FROM payment WHERE merchant_id = ? AND created_at >= ? AND created_at < ? ORDER BY created_at DESC, id DESC LIMIT ?",
            s.merchantId, s.day, end, 51,
        ),
        Query("ix_history_payment", "결제 상태 이력", "SELECT from_status, to_status, reason, actor, created_at FROM payment_status_history WHERE payment_id = ? ORDER BY id", s.paymentId),
        Query("ix_refund_payment", "결제의 환불", "SELECT refund_key, amount, status, created_at, completed_at FROM refund WHERE payment_id = ? ORDER BY id", s.paymentId),
        Query(
            "ix_refund_settle", "정산 환불 수집(가맹점 1곳)",
            "SELECT id, merchant_id, amount, fee_refund FROM refund FORCE INDEX (ix_refund_settle) WHERE merchant_id BETWEEN ? AND ? AND completed_at >= ? AND completed_at < ? AND status = 'COMPLETED' AND id > ? ORDER BY id LIMIT ?",
            s.merchantId, s.merchantId, s.day, end, 0L, 1000,
        ),
        Query("ix_refund_control", "최근 환불 접수 건수", "SELECT COUNT(*) FROM refund WHERE merchant_id = ? AND created_at >= ?", s.merchantId, end.minusHours(1)),
        Query(
            "ix_transfer_to", "주소별 입금 합계",
            "SELECT to_address, SUM(amount) AS total FROM chain_transfer WHERE to_address IN (?) AND direction = 'DEPOSIT' AND status <> 'ORPHANED' AND block_number <= ? GROUP BY to_address",
            s.address, Long.MAX_VALUE,
        ),
        Query(
            "ix_transfer_confirm", "컨펌 확정 대상",
            "SELECT $transferColumns FROM chain_transfer WHERE status = 'DETECTED' AND block_number <= ? ORDER BY block_number, id LIMIT ? FOR UPDATE", Long.MAX_VALUE, 500,
        ),
        Query(
            "ix_transfer_confirm", "리오그 무효화 대상",
            "SELECT $transferColumns FROM chain_transfer WHERE status IN ('DETECTED','CONFIRMED') AND block_number > ? ORDER BY block_number, id FOR UPDATE",
            -3L, // 합성 전송의 블록 번호는 음수이고 마지막 블록이 -1이다. 마지막 두 블록을 고른다.
        ),
        Query("ix_transfer_payment", "결제의 온체인 전송", "SELECT $transferColumns FROM chain_transfer WHERE payment_id = ? ORDER BY id", s.paymentId),
        Query("ix_sweep_status", "수집 워커", "SELECT id, payment_id, deposit_address, amount, tx_hash, status, updated_at FROM sweep WHERE status = ? ORDER BY id LIMIT ?", "REQUESTED", 100),
        Query("ix_withdrawal_status", "출금 워커", "SELECT id, source_type, source_id, to_address, amount, nonce, tx_hash, status FROM withdrawal WHERE status = ? ORDER BY id LIMIT ?", "SENT", 100),
        Query("ix_withdrawal_tx", "해시로 출금 찾기", "SELECT id, source_type, source_id, to_address, amount, nonce, tx_hash, status FROM withdrawal WHERE tx_hash = ?", s.txHash),
        Query("ix_ledger_ref", "결제의 분개 묶음", "SELECT id, txn_type, ref_type, ref_id, attempt, created_at FROM ledger_txn WHERE ref_type = ? AND ref_id IN (?) ORDER BY id", "PAYMENT", s.paymentId),
        Query(
            "ix_entry_txn", "분개 행",
            "SELECT txn_id, account_code, merchant_id, side, amount FROM ledger_entry WHERE txn_id IN (SELECT id FROM ledger_txn WHERE ref_type = 'PAYMENT' AND ref_id = ?) ORDER BY id", s.paymentId,
        ),
        Query(
            "ix_entry_account", "집계 검증(하루 승인 합계)",
            "SELECT COUNT(*) AS cnt, COALESCE(SUM(e.amount), 0) AS total FROM ledger_entry e JOIN ledger_txn t ON t.id = e.txn_id WHERE e.account_code = ? AND e.merchant_id IS NULL AND e.side = ? AND e.created_at >= ? AND e.created_at < ? AND t.txn_type = 'PAYMENT_APPROVED' AND NOT EXISTS (SELECT 1 FROM ledger_txn r WHERE r.txn_type = 'PAYMENT_REVERTED' AND r.ref_type = t.ref_type AND r.ref_id = t.ref_id AND r.attempt = t.attempt)",
            "CUSTODY_DEPOSIT", "DR", s.day, end,
        ),
        Query("ix_entry_account", "가맹점 미정산 잔액", "SELECT side, SUM(amount) FROM ledger_entry WHERE account_code = ? AND merchant_id = ? GROUP BY side", "MERCHANT_PAYABLE", s.merchantId),
        Query("ix_settlement_date", "정산 목록", "SELECT id, merchant_id, settle_date, payout_amount, status FROM settlement WHERE settle_date = ? AND id > ? ORDER BY id LIMIT ?", s.settleDate, 0L, 51),
        Query(
            "ix_item_settlement", "정산 명세",
            "SELECT id, settlement_id, item_type, item_id, amount, fee_amount FROM settlement_item WHERE settlement_id = ? AND id > ? ORDER BY id LIMIT ?",
            s.settlementId, 0L, 1000,
        ),
        Query("ix_mismatch_queue", "불일치 큐(상태)", "SELECT id, recon_run_id, type, dedup_key, merchant_id, payment_id, chain_transfer_id, diff_amount, status, assignee, resolution_type, resolution_note, resolved_at, created_at FROM recon_mismatch WHERE id > ? AND status IN (?) ORDER BY id LIMIT ?", 0L, "OPEN", 51),
        Query("ix_mismatch_merchant", "가맹점 불일치", "SELECT id, recon_run_id, type, dedup_key, merchant_id, payment_id, chain_transfer_id, diff_amount, status, assignee, resolution_type, resolution_note, resolved_at, created_at FROM recon_mismatch WHERE id > ? AND status IN (?) AND merchant_id = ? ORDER BY id LIMIT ?", 0L, "OPEN", s.merchantId, 51),
        Query(
            "ix_webhook_retry", "웹훅 발송 대상",
            "SELECT id, merchant_id, event_id, url, attempt FROM webhook_delivery WHERE status = 'PENDING' AND next_retry_at <= ? ORDER BY next_retry_at LIMIT ? FOR UPDATE SKIP LOCKED",
            LocalDateTime.now(java.time.ZoneOffset.UTC), 100,
        ),
        Query(
            "ix_approval_queue", "승인 대기 목록",
            "SELECT id, action_type, target_type, target_id, payload, status, requested_by, decided_by, decided_at, created_at FROM approval_request WHERE status = 'PENDING' AND id > ? ORDER BY id LIMIT ?", 0L, 51,
        ),
        Query(
            "ix_outbox_relay", "Outbox 릴레이",
            "SELECT id, event_id, event_type, aggregate_key, payload, created_at FROM outbox_event WHERE published_at IS NULL ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED", 100,
        ),
    )
}

private fun check(c: Connection, q: Query): Boolean {
    val plans = c.prepareStatement("EXPLAIN " + q.sql).use { st ->
        q.args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
        st.executeQuery().use { rs -> generateSequence { if (rs.next()) Plan(rs.getString("key"), rs.getString("type"), rs.getLong("rows")) else null }.toList() }
    }
    val hit = plans.firstOrNull { q.index in it.key.orEmpty().split(',') } // index_merge는 쉼표로 이어 준다
    var rows = 0
    val times = (1..3).map {
        val start = System.nanoTime()
        c.prepareStatement(q.sql).use { st ->
            q.args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
            st.executeQuery().use { rs -> rows = 0; while (rs.next()) rows++ }
        }
        (System.nanoTime() - start) / 1e6
    }.also { c.rollback() }
    val shown = hit ?: plans.first()
    println("| ${q.index} | ${q.name} | ${plans.joinToString(", ") { it.key ?: "없음" }} | ${shown.type} | ${shown.rows} | $rows | ${times.joinToString(" / ") { "%.1f".format(it) }} |")
    return hit != null
}

private fun Connection.one(sql: String, vararg args: Any): Any? = row(sql, *args)[0]

private fun Connection.row(sql: String, vararg args: Any): List<Any?> = prepareStatement(sql).use { st ->
    args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
    st.executeQuery().use { rs ->
        check(rs.next()) { "표본 데이터가 없습니다: $sql" }
        (1..rs.metaData.columnCount).map { i -> rs.getObject(i).let { if (it is java.sql.Timestamp) it.toLocalDateTime() else it } }
    }
}
