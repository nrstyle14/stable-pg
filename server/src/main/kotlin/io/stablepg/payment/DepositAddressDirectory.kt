package io.stablepg.payment

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service

/**
 * 입금 주소 조회용 공개 서비스. 블록 스캐너가 전송을 분류할 때 쓴다.
 * 결제를 찾아 매칭하는 일은 payment-matcher(WP-08)가 한다. 여기서는 주소가 발급된 입금 주소인지만 알려 준다.
 */
interface DepositAddressDirectory {
    /** 주어진 주소 중 결제에 발급된 입금 주소만 돌려준다. 주소는 소문자로 비교한다. */
    fun filterDepositAddresses(addresses: Collection<String>): Set<String>
}

@Service
internal class PaymentDepositAddressDirectory(private val jdbc: NamedParameterJdbcTemplate) : DepositAddressDirectory {

    override fun filterDepositAddresses(addresses: Collection<String>): Set<String> {
        val normalized = addresses.map { it.lowercase() }.distinct()
        if (normalized.isEmpty()) return emptySet()
        return normalized.chunked(CHUNK).flatMapTo(HashSet()) { chunk ->
            // uk_payment_address(deposit_address) 유일 인덱스를 탄다.
            jdbc.queryForList(
                "SELECT deposit_address FROM payment WHERE deposit_address IN (:addresses)",
                mapOf("addresses" to chunk),
                String::class.java,
            )
        }
    }

    companion object {
        private const val CHUNK = 500
    }
}
