package io.stablepg.payment

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service

/** 결제에 발급된 입금 주소와 그 파생 번호. 주소는 소문자다. */
data class DepositAccount(val paymentId: Long, val depositAddress: String, val derivationIndex: Long)

/**
 * 입금 주소 조회용 공개 서비스. 블록 스캐너가 전송을 분류할 때, 수집 요청과 수집 워커가 수집 대상을 찾을 때 쓴다.
 * 결제를 찾아 매칭하는 일은 payment-matcher(WP-08)가 한다. 여기서는 입금 주소 정보만 알려 준다.
 */
interface DepositAddressDirectory {
    /** 주어진 주소 중 결제에 발급된 입금 주소만 돌려준다. 주소는 소문자로 비교한다. */
    fun filterDepositAddresses(addresses: Collection<String>): Set<String> = findPaymentKeys(addresses).keys

    /** 입금 주소별 paymentKey. 입금 주소가 아닌 주소는 빠진다. */
    fun findPaymentKeys(addresses: Collection<String>): Map<String, String>

    fun findByPaymentId(paymentId: Long): DepositAccount?

    fun findByPaymentKey(paymentKey: String): DepositAccount?
}

@Service
internal class PaymentDepositAddressDirectory(private val jdbc: NamedParameterJdbcTemplate) : DepositAddressDirectory {

    override fun findPaymentKeys(addresses: Collection<String>): Map<String, String> =
        addresses.map { it.lowercase() }.distinct().chunked(CHUNK).flatMap { chunk ->
            // uk_payment_address(deposit_address) 유일 인덱스를 탄다.
            jdbc.query(
                "SELECT deposit_address, payment_key FROM payment WHERE deposit_address IN (:addresses)",
                mapOf("addresses" to chunk),
            ) { rs, _ -> rs.getString("deposit_address") to rs.getString("payment_key") }
        }.toMap()

    override fun findByPaymentId(paymentId: Long): DepositAccount? = find("id = :value", paymentId)

    // uk_payment_key(payment_key) 유일 인덱스를 탄다.
    override fun findByPaymentKey(paymentKey: String): DepositAccount? = find("payment_key = :value", paymentKey)

    private fun find(condition: String, value: Any): DepositAccount? = jdbc.query(
        "SELECT id, deposit_address, derivation_index FROM payment WHERE $condition",
        mapOf("value" to value),
    ) { rs, _ -> DepositAccount(rs.getLong("id"), rs.getString("deposit_address").lowercase(), rs.getLong("derivation_index")) }
        .firstOrNull()

    companion object {
        private const val CHUNK = 500
    }
}
