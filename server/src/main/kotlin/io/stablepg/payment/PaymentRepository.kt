package io.stablepg.payment

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.Instant

internal interface PaymentRepository : JpaRepository<Payment, Long> {

    fun findByMerchantIdAndPaymentKey(merchantId: Long, paymentKey: String): Payment?

    fun findByMerchantIdAndOrderNo(merchantId: Long, orderNo: String): Payment?

    fun findByMerchantIdAndIdempotencyKey(merchantId: Long, idempotencyKey: String): Payment?

    fun existsByMerchantIdAndOrderNo(merchantId: Long, orderNo: String): Boolean

    /**
     * 현재 상태가 from일 때만 to로 바꾼다. 바뀐 행 수를 돌려준다.
     * 갱신 뒤 영속성 컨텍스트를 비워, 같은 트랜잭션에서 다시 읽을 때 바뀐 상태가 보이게 한다.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Payment p set p.status = :to, p.updatedAt = :now where p.id = :id and p.status = :from")
    fun updateStatusIf(
        @Param("id") id: Long,
        @Param("from") from: PaymentStatus,
        @Param("to") to: PaymentStatus,
        @Param("now") now: Instant,
    ): Int
}

internal interface PaymentStatusHistoryRepository : JpaRepository<PaymentStatusHistory, Long>
