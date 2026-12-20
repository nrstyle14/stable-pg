package io.stablepg.ledger

import io.stablepg.common.insertRows
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * 합성 데이터(설계 9.7) 전용 분개 쓰기. 지난 시각으로 여러 묶음을 한 번에 기록한다. 실제 거래는 [LedgerService.record]로만 기록한다.
 * 차대 균형은 [Journal]이 만들어질 때 검사하고, 중복은 유일 제약이 막는다. 중복이면 예외로 청크 전체를 되돌린다.
 */
interface LedgerSampleWriter {
    fun recordAll(journals: List<Pair<Journal, Instant>>)
}

@Service
internal class JdbcLedgerSampleWriter(private val jdbc: JdbcTemplate) : LedgerSampleWriter {
    @Transactional(propagation = Propagation.MANDATORY)
    override fun recordAll(journals: List<Pair<Journal, Instant>>) {
        val ids = jdbc.insertRows(
            "ledger_txn",
            "txn_type, ref_type, ref_id, attempt, created_at",
            journals.map { (j, at) -> listOf(j.type.name, j.refType.name, j.refId, j.attempt, utc(at)) },
        )
        jdbc.insertRows(
            "ledger_entry",
            "txn_id, account_code, merchant_id, side, amount, created_at",
            journals.zip(ids).flatMap { (entry, txnId) ->
                val (j, at) = entry
                j.lines.map { listOf(txnId, it.account.name, it.merchantId, it.side.name, it.amount.toBigDecimal(), utc(at)) }
            },
        )
    }

    private fun utc(i: Instant) = LocalDateTime.ofInstant(i, ZoneOffset.UTC)
}
