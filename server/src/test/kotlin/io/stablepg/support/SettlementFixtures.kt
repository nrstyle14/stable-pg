package io.stablepg.support

import io.stablepg.common.Ulid
import io.stablepg.ledger.Journals
import io.stablepg.ledger.LedgerService
import io.stablepg.merchant.MerchantService
import io.stablepg.merchant.NewMerchant
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicLong

/**
 * 정산 테스트 데이터. 승인 결제와 완료 환불을 SQL로 넣고, 승인·환불이 실제로 남기는 분개(PAYMENT_APPROVED, REFUND_ACCEPTED,
 * REFUND_COMPLETED)를 원장 서비스로 같이 기록한다. 승인·환불 흐름 자체는 WP-08, WP-11 테스트가 검증한다.
 * 수수료는 설계 5.3대로 계산한다. 파생 인덱스는 실제 할당(결제 ID)과 겹치지 않게 음수로 둔다.
 */
class SettlementFixtures(
    private val jdbc: JdbcTemplate,
    private val ledger: LedgerService,
    private val merchants: MerchantService,
    transactionManager: PlatformTransactionManager,
) {
    private val tx = TransactionTemplate(transactionManager)

    data class Pay(val id: Long, val merchantId: Long, val amount: BigInteger, val fee: BigInteger)

    fun merchant(feeBps: Int, hold: Boolean = false, address: String = randomAddress()): Long {
        val id = merchants.register(NewMerchant("정산 가맹점", feeBps, address)).merchant.id
        if (hold) jdbc.update("UPDATE merchant SET settlement_hold = 1 WHERE id = ?", id)
        return id
    }

    fun feeRate(merchantId: Long): Int = jdbc.queryForObject("SELECT fee_rate_bps FROM merchant WHERE id = ?", Int::class.java, merchantId)!!

    /** 승인 결제 하나. approvedAt은 UTC 순간이다. */
    fun approved(merchantId: Long, amount: Long, approvedAt: Instant): Pay = approvedMany(merchantId, List(1) { amount }, approvedAt).single()

    /** 같은 시각에 승인된 결제 여러 건. 다중 행 삽입으로 넣는다. */
    fun approvedMany(merchantId: Long, amounts: List<Long>, approvedAt: Instant): List<Pay> = tx.execute {
        val bps = feeRate(merchantId)
        val at = utc(approvedAt)
        val keys = amounts.map { Ulid.next() }
        amounts.indices.chunked(500).forEach { idx ->
            val sql = "INSERT INTO payment (payment_key, merchant_id, order_no, amount, fee_amount, deposit_address, derivation_index, status, " +
                "idempotency_key, request_hash, expires_at, approved_at, created_at, updated_at) VALUES " +
                idx.joinToString(",") { "(?, ?, ?, ?, ?, ?, ?, 'APPROVED', ?, ?, ?, ?, ?, ?)" }
            val args = idx.flatMap { i ->
                val amount = BigInteger.valueOf(amounts[i])
                listOf(keys[i], merchantId, "ORD-${keys[i]}", amount.toBigDecimal(), fee(amount, bps).toBigDecimal(), randomAddress(),
                    -ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE), keys[i], hex(32), at, at, at, at)
            }
            jdbc.update(sql, *args.toTypedArray())
        }
        val ids = jdbc.queryForList(
            "SELECT id FROM payment WHERE payment_key IN (${keys.joinToString(",") { "?" }}) ORDER BY id", Long::class.java, *keys.toTypedArray(),
        )
        ids.zip(amounts).map { (id, amount) ->
            val a = BigInteger.valueOf(amount)
            val f = fee(a, bps)
            ledger.record(Journals.paymentApproved(id, merchantId, a, f))
            Pay(id, merchantId, a, f)
        }
    }!!

    /** 완료된 환불 하나. 환급 수수료는 F × R ÷ A(버림), 전액 환불이면 남은 수수료 전부다. */
    fun refunded(payment: Pay, amount: Long, completedAt: Instant): Long = tx.execute {
        val r = BigInteger.valueOf(amount)
        val f = if (r == payment.amount) payment.fee else payment.fee * r / payment.amount
        val key = Ulid.next()
        val at = utc(completedAt)
        jdbc.update(
            """
            INSERT INTO refund (refund_key, payment_id, merchant_id, amount, fee_refund, to_address, status, idempotency_key, requested_by,
                                completed_at, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, 'COMPLETED', ?, 'MERCHANT', ?, ?, ?)
            """.trimIndent(),
            key, payment.id, payment.merchantId, r.toBigDecimal(), f.toBigDecimal(), randomAddress(), key, at, at, at,
        )
        val id = jdbc.queryForObject("SELECT id FROM refund WHERE refund_key = ?", Long::class.java, key)!!
        ledger.record(Journals.refundAccepted(id, payment.merchantId, r, f))
        ledger.record(Journals.refundCompleted(id, r))
        id
    }!!

    companion object {
        private val KST: ZoneId = ZoneId.of("Asia/Seoul")
        private val dates = AtomicLong(ThreadLocalRandom.current().nextLong(0, 3000))

        /** 다른 테스트와 겹치지 않는 지난 기준일. 테스트마다 새 날짜를 받는다(전날 이월을 보려면 연속 3일). */
        fun freshDates(count: Int = 1): List<LocalDate> {
            val start = dates.getAndAdd(count.toLong() + 1)
            return (0 until count).map { LocalDate.of(2001, 1, 1).plusDays(start + it) }
        }

        /** 기준일의 KST 시각을 UTC 순간으로. */
        fun kst(date: LocalDate, time: LocalTime = LocalTime.NOON): Instant = date.atTime(time).atZone(KST).toInstant()

        fun fee(amount: BigInteger, bps: Int): BigInteger = amount * BigInteger.valueOf(bps.toLong()) / BigInteger.valueOf(10_000)

        fun randomAddress(): String = "0x" + hex(20)

        private fun hex(bytes: Int) = ByteArray(bytes).also(ThreadLocalRandom.current()::nextBytes).joinToString("") { "%02x".format(it) }

        private fun utc(instant: Instant): LocalDateTime = LocalDateTime.ofInstant(instant, ZoneOffset.UTC)
    }
}
