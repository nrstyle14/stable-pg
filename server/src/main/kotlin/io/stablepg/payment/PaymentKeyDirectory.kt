package io.stablepg.payment

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service

/** 결제의 내부 ID를 외부에 쓰는 paymentKey로 바꾸는 공개 서비스. 백오피스 응답이 결제 상세로 이어지게 할 때 쓴다. */
interface PaymentKeyDirectory {
    /** 결제 ID별 paymentKey. 없는 결제는 빠진다. */
    fun findKeys(paymentIds: Collection<Long>): Map<Long, String>
}

@Service
internal class DefaultPaymentKeyDirectory(private val jdbc: NamedParameterJdbcTemplate) : PaymentKeyDirectory {

    override fun findKeys(paymentIds: Collection<Long>): Map<Long, String> {
        if (paymentIds.isEmpty()) return emptyMap()
        return jdbc.query("SELECT id, payment_key FROM payment WHERE id IN (:ids)", mapOf("ids" to paymentIds.toSet())) { rs, _ ->
            rs.getLong("id") to rs.getString("payment_key")
        }.toMap()
    }
}
