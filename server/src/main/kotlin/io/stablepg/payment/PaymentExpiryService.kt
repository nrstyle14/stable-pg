package io.stablepg.payment

import io.stablepg.chain.scanner.ChainTransferService
import io.stablepg.event.EventRecorder
import io.stablepg.event.EventType
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/** 만료 대상 결제. 주소는 소문자다. */
data class ExpirablePayment(
    val id: Long,
    val paymentKey: String,
    val merchantId: Long,
    val orderNo: String,
    val depositAddress: String,
    val amount: BigInteger,
    val expiresAt: Instant,
)

/**
 * 결제 만료(PAY-07, 설계 9.3)의 공개 서비스. 배치의 paymentExpireJob이 쓴다.
 * 만료 판정은 입금 매칭과 같다: expires_at이 기준 시각과 같거나 이전이면 만료다(DepositMatcher.isLate).
 * 기준 시각은 Job이 실행 시각과 스캐너가 읽은 마지막 블록의 시각 중 이른 쪽으로 정한다.
 */
interface PaymentExpiryService {
    /**
     * 기준 시각에 만료된 REQUESTED 결제를 기본키 순서로 afterId 다음부터 limit건 돌려준다. OFFSET을 쓰지 않는다.
     * ix_payment_expire(status, expires_at)로 범위를 좁힌다.
     */
    fun findExpired(cutoff: Instant, afterId: Long, limit: Int): List<ExpirablePayment>

    /**
     * 결제가 아직 REQUESTED일 때만 EXPIRED로 바꾸고, 바꾼 경우에만 상태 이력과 payment.expired를 같은 트랜잭션에 기록한다.
     * 입금 감지가 먼저 상태를 바꿨으면 아무것도 하지 않고 false를 돌려준다(NFR-05).
     * 블록 시각이 만료 전인데 입금 매칭이 아직 처리하지 않은 입금이 있어도 만료하지 않고 false를 돌려준다. 매칭이 처리하면 승인되거나,
     * 과소 입금처럼 결제가 요청 상태로 남으면 다음 실행에서 다시 판정한다.
     */
    fun expire(payment: ExpirablePayment): Boolean
}

@Service
internal class DefaultPaymentExpiryService(
    private val jdbc: JdbcTemplate,
    private val statusService: PaymentStatusService,
    private val transfers: ChainTransferService,
    private val events: EventRecorder,
) : PaymentExpiryService {
    private val log = LoggerFactory.getLogger(javaClass)

    // 안쪽 조회는 ix_payment_expire(status, expires_at, 그리고 InnoDB가 붙이는 id)만 읽는 커버링 조회다. 정렬 대상이 인덱스 항목뿐이고
    // 페이지에 든 행만 기본키로 다시 읽는다.
    override fun findExpired(cutoff: Instant, afterId: Long, limit: Int): List<ExpirablePayment> = jdbc.query(
        """
        SELECT p.id, p.payment_key, p.merchant_id, p.order_no, p.deposit_address, p.amount, p.expires_at
          FROM (SELECT id
                  FROM payment FORCE INDEX (ix_payment_expire)
                 WHERE status = 'REQUESTED' AND expires_at <= ? AND id > ?
                 ORDER BY id
                 LIMIT ?) page
          JOIN payment p ON p.id = page.id
         ORDER BY p.id
        """.trimIndent(),
        { rs, _ ->
            ExpirablePayment(
                rs.getLong("id"), rs.getString("payment_key"), rs.getLong("merchant_id"), rs.getString("order_no"),
                rs.getString("deposit_address").lowercase(), rs.getBigDecimal("amount").toBigIntegerExact(),
                rs.getTimestamp("expires_at").toLocalDateTime().toInstant(ZoneOffset.UTC),
            )
        },
        LocalDateTime.ofInstant(cutoff, ZoneOffset.UTC), afterId, limit,
    )

    @Transactional(propagation = Propagation.MANDATORY)
    override fun expire(payment: ExpirablePayment): Boolean {
        if (transfers.hasUnmatchedDepositBefore(payment.depositAddress, payment.amount, payment.expiresAt)) {
            log.info("만료 전에 들어온 입금을 매칭이 아직 처리하지 않아 만료를 미룹니다: payment={}", payment.id)
            return false
        }
        if (!statusService.changeStatus(payment.id, PaymentStatus.REQUESTED, PaymentStatus.EXPIRED, "만료 시각 경과", Actor.System)) {
            return false
        }
        events.record(
            EventType.PAYMENT_EXPIRED,
            payment.paymentKey,
            mapOf("merchantId" to payment.merchantId, "paymentKey" to payment.paymentKey, "orderNo" to payment.orderNo),
        )
        return true
    }

}
