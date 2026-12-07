package io.stablepg.merchant

import org.springframework.data.jpa.repository.JpaRepository

internal interface MerchantRepository : JpaRepository<Merchant, Long> {
    fun findByApiKeyHash(apiKeyHash: String): Merchant?
}
