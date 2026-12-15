package io.stablepg.merchant

import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query

internal interface MerchantRepository : JpaRepository<Merchant, Long> {
    fun findByApiKeyHash(apiKeyHash: String): Merchant?

    @Query(value = "SELECT id FROM merchant WHERE id = ?1 FOR UPDATE", nativeQuery = true)
    fun lockById(id: Long): Long?

    fun findAllByIdGreaterThanOrderByIdAsc(id: Long, pageable: Pageable): List<Merchant>
}
