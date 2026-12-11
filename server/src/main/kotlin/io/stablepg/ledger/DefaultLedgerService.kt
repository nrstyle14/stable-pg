package io.stablepg.ledger

import org.slf4j.LoggerFactory
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigInteger
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit

@Service
internal class DefaultLedgerService(
    private val store: LedgerStore,
    private val clock: Clock,
) : LedgerService {

    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * 중복은 ledger_txn의 (txn_type, ref_type, ref_id, attempt) 유일 제약으로 판단한다.
     * 삽입이 유일 제약에 걸리면 MySQL은 그 문장만 되돌리므로, 호출자의 트랜잭션은 그대로 커밋할 수 있다.
     */
    @Transactional
    override fun record(journal: Journal): RecordedJournal {
        val createdAt = Instant.now(clock).truncatedTo(ChronoUnit.MICROS)
        val txnId = try {
            store.insertTxn(journal.type, journal.refType, journal.refId, journal.attempt, createdAt)
        } catch (e: DuplicateKeyException) {
            val existing = store.findTxnLocking(journal.type, journal.refType, journal.refId, journal.attempt)
                ?: throw IllegalStateException("유일 제약에 걸렸으나 기존 분개를 찾지 못했습니다: $journal", e)
            log.info("이미 기록된 분개 묶음을 반환합니다: {} {}({}) txnId={}", journal.type, journal.refType, journal.refId, existing.txnId)
            return existing
        }
        store.insertEntries(txnId, journal.lines, createdAt)
        return RecordedJournal(txnId, journal.type, journal.refType, journal.refId, journal.lines, createdAt, newlyRecorded = true, attempt = journal.attempt)
    }

    @Transactional
    override fun count(type: JournalType, refId: Long): Int = store.countTxnLocking(type, type.refType, refId)

    @Transactional(readOnly = true)
    override fun merchantPayableNet(type: JournalType, refIds: Collection<Long>): BigInteger =
        refIds.chunked(1000).fold(BigInteger.ZERO) { acc, ids -> acc + store.merchantPayableNet(type, ids) }

    @Transactional(readOnly = true)
    override fun trialBalance(): TrialBalance {
        val totals = store.sumBySide()
        return TrialBalance(debitTotal = totals[Side.DR] ?: BigInteger.ZERO, creditTotal = totals[Side.CR] ?: BigInteger.ZERO)
    }

    @Transactional(readOnly = true)
    override fun balance(account: LedgerAccount, merchantId: Long?): BigInteger {
        require(merchantId == null || account.perMerchant) { "$account 은 가맹점별로 구분하지 않는 계정입니다" }
        val totals = store.sumBySide(account, merchantId)
        val debit = totals[Side.DR] ?: BigInteger.ZERO
        val credit = totals[Side.CR] ?: BigInteger.ZERO
        return when (account.nature.increaseSide) {
            Side.DR -> debit - credit
            Side.CR -> credit - debit
        }
    }
}
