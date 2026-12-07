package io.stablepg.ledger

import io.stablepg.ledger.LedgerAccount.CUSTODY_DEPOSIT
import io.stablepg.ledger.LedgerAccount.CUSTODY_VAULT
import io.stablepg.ledger.LedgerAccount.FEE_REVENUE
import io.stablepg.ledger.LedgerAccount.MERCHANT_PAYABLE
import io.stablepg.ledger.LedgerAccount.PAYOUT_PAYABLE
import io.stablepg.ledger.LedgerAccount.REFUND_PAYABLE
import io.stablepg.ledger.LedgerAccount.SUSPENSE
import io.stablepg.support.IntegrationTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 원장 통합 테스트. 모든 통합 테스트가 같은 DB를 쓰므로, 원인 ID와 가맹점 ID를 테스트마다 새로 뽑고
 * 계정 잔액은 실행 전후의 차이로 확인한다. 정리용 삭제 코드는 두지 않는다.
 */
class LedgerServiceIntegrationTest : IntegrationTestSupport() {

    @Autowired
    lateinit var ledger: LedgerService

    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Autowired
    lateinit var tx: TransactionTemplate

    @Test
    fun `TC-LED-04 같은 원인으로 같은 분개를 두 번 기록하면 묶음은 1개이고 두 번째 호출은 기존 묶음을 반환한다`() {
        val paymentId = nextId()
        val journal = Journals.paymentApproved(paymentId, nextId(), big(1_000_000), big(25_000))

        val first = ledger.record(journal)
        val second = ledger.record(journal)

        assertThat(first.newlyRecorded).isTrue()
        assertThat(second.newlyRecorded).isFalse()
        assertThat(second.txnId).isEqualTo(first.txnId)
        assertThat(second.createdAt).isEqualTo(first.createdAt)
        assertThat(second.lines).containsExactlyInAnyOrderElementsOf(journal.lines)
        assertThat(txnCount(JournalType.PAYMENT_APPROVED, paymentId)).isEqualTo(1)
        assertThat(entryCount(first.txnId)).isEqualTo(journal.lines.size)
    }

    @Test
    fun `TC-LED-04 호출자 트랜잭션 안에서 중복 기록을 만나도 트랜잭션은 그대로 커밋된다`() {
        val paymentId = nextId()
        val merchantId = nextId()
        val approved = Journals.paymentApproved(paymentId, merchantId, big(500_000), big(5_000))
        val original = ledger.record(approved)
        val sweepId = nextId()

        val (duplicate, sweep) = tx.execute {
            val dup = ledger.record(approved)
            val next = ledger.record(Journals.sweepConfirmed(sweepId, big(500_000)))
            dup to next
        }!!

        assertThat(duplicate.newlyRecorded).isFalse()
        assertThat(duplicate.txnId).isEqualTo(original.txnId)
        assertThat(sweep.newlyRecorded).isTrue()
        assertThat(txnCount(JournalType.PAYMENT_APPROVED, paymentId)).isEqualTo(1)
        assertThat(txnCount(JournalType.SWEEP_CONFIRMED, sweepId)).isEqualTo(1)
        assertThat(entryCount(sweep.txnId)).isEqualTo(2)
    }

    @Test
    fun `TC-LED-04 여러 스레드가 동시에 같은 분개를 기록해도 묶음은 1개다`() {
        val threads = 8
        val refundId = nextId()
        val journal = Journals.refundAccepted(refundId, nextId(), big(400_000), big(10_000))
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val futures = (1..threads).map {
                pool.submit<RecordedJournal> {
                    ready.countDown()
                    start.await()
                    tx.execute { ledger.record(journal) }!!
                }
            }
            ready.await(10, TimeUnit.SECONDS)
            start.countDown()
            val results = futures.map { it.get(30, TimeUnit.SECONDS) }

            assertThat(results.count { it.newlyRecorded }).isEqualTo(1)
            assertThat(results.map { it.txnId }.toSet()).hasSize(1)
            results.forEach { assertThat(it.lines).containsExactlyInAnyOrderElementsOf(journal.lines) }
            assertThat(txnCount(JournalType.REFUND_ACCEPTED, refundId)).isEqualTo(1)
            assertThat(entryCount(results.first().txnId)).isEqualTo(journal.lines.size)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `TC-LED-05 여러 시나리오를 실행한 뒤 전체 차변 합과 대변 합이 일치한다`() {
        val merchant = nextId()
        val before = LedgerAccount.entries.associateWith { ledger.balance(it) }

        // 결제 1 승인(A 1,000,000, 250bps) 뒤 수집
        val payment1 = nextId()
        val a1 = big(1_000_000)
        val f1 = FeeCalculator.fee(a1, 250)
        ledger.record(Journals.paymentApproved(payment1, merchant, a1, f1))
        ledger.record(Journals.sweepConfirmed(nextId(), a1))

        // 결제 2 승인 뒤 리오그로 소실
        val payment2 = nextId()
        val a2 = big(200_000)
        val f2 = FeeCalculator.fee(a2, 250)
        ledger.record(Journals.paymentApproved(payment2, merchant, a2, f2))
        ledger.record(Journals.paymentReverted(payment2, merchant, a2, f2))

        // 결제 1에 부분 환불 400,000 완료, 100,000 실패
        val refund1 = nextId()
        val r1 = big(400_000)
        val fr1 = FeeCalculator.refundFee(a1, f1, r1, BigInteger.ZERO, BigInteger.ZERO)
        ledger.record(Journals.refundAccepted(refund1, merchant, r1, fr1))
        ledger.record(Journals.refundCompleted(refund1, r1))
        val refund2 = nextId()
        val r2 = big(100_000)
        val fr2 = FeeCalculator.refundFee(a1, f1, r2, r1, fr1)
        ledger.record(Journals.refundAccepted(refund2, merchant, r2, fr2))
        ledger.record(Journals.refundFailed(refund2, merchant, r2, fr2))

        // 미확인 입금 하나는 가맹점 귀속, 하나는 환불 처리
        val mismatch1 = nextId()
        val x1 = big(300_000)
        ledger.record(Journals.suspenseReceived(mismatch1, x1))
        ledger.record(Journals.suspenseToMerchant(mismatch1, merchant, x1, FeeCalculator.fee(x1, 250)))
        val mismatch2 = nextId()
        val x2 = big(50_000)
        ledger.record(Journals.suspenseReceived(mismatch2, x2))
        ledger.record(Journals.suspenseToRefund(mismatch2, x2))

        // 정산 하나는 지급 완료, 하나는 지급 실패
        val settlement1 = nextId()
        ledger.record(Journals.settlementConfirmed(settlement1, merchant, big(500_000)))
        ledger.record(Journals.payoutCompleted(settlement1, big(500_000)))
        val settlement2 = nextId()
        ledger.record(Journals.settlementConfirmed(settlement2, merchant, big(100_000)))
        ledger.record(Journals.payoutFailed(settlement2, merchant, big(100_000)))

        val trial = ledger.trialBalance()
        assertThat(trial.balanced).isTrue()
        assertThat(trial.debitTotal).isEqualTo(trial.creditTotal).isPositive()

        val delta = LedgerAccount.entries.associateWith { ledger.balance(it) - before.getValue(it) }
        assertThat(delta).isEqualTo(
            mapOf(
                CUSTODY_DEPOSIT to big(350_000),
                CUSTODY_VAULT to big(100_000),
                MERCHANT_PAYABLE to big(377_500),
                REFUND_PAYABLE to big(50_000),
                PAYOUT_PAYABLE to big(0),
                SUSPENSE to big(0),
                FEE_REVENUE to big(22_500),
            ),
        )
        assertThat(ledger.balance(MERCHANT_PAYABLE, merchant)).isEqualTo(big(377_500))
        assertThat(ledger.balance(MERCHANT_PAYABLE, nextId())).isEqualTo(big(0))
    }

    @Test
    fun `TC-LED-05 저장된 모든 분개 묶음은 각각 차변 합과 대변 합이 같다`() {
        ledger.record(Journals.paymentApproved(nextId(), nextId(), big(333), FeeCalculator.fee(big(333), 100)))

        val unbalanced = jdbc.queryForList(
            "SELECT txn_id FROM ledger_entry GROUP BY txn_id " +
                "HAVING SUM(CASE WHEN side = 'DR' THEN amount ELSE 0 END) <> SUM(CASE WHEN side = 'CR' THEN amount ELSE 0 END)",
            Long::class.java,
        )
        assertThat(unbalanced).isEmpty()
        assertThat(ledger.trialBalance().balanced).isTrue()
    }

    private fun txnCount(type: JournalType, refId: Long): Int =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM ledger_txn WHERE txn_type = ? AND ref_type = ? AND ref_id = ?",
            Int::class.java,
            type.name, type.refType.name, refId,
        )!!

    private fun entryCount(txnId: Long): Int =
        jdbc.queryForObject("SELECT COUNT(*) FROM ledger_entry WHERE txn_id = ?", Int::class.java, txnId)!!

    private fun big(value: Long) = BigInteger.valueOf(value)

    private companion object {
        private val ids = AtomicLong(System.currentTimeMillis() * 1_000)
        fun nextId(): Long = ids.incrementAndGet()
    }
}
