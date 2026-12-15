package io.stablepg.merchant

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.DynamicUpdate
import java.time.Instant

/**
 * merchant 테이블. API 키는 해시만, 서명 비밀키는 암호문만 담는다. 패키지 밖에는 [MerchantView]로만 내보낸다.
 * 바꾼 컬럼만 갱신한다. 모든 컬럼을 쓰면 수수료율 변경이 동시에 걸린 정산 보류나 지갑 변경을 이전 값으로 덮어쓴다.
 */
@Entity
@DynamicUpdate
@Table(name = "merchant")
internal class Merchant(
    @Column(name = "name", nullable = false, length = 100)
    var name: String,

    @Column(name = "fee_rate_bps", nullable = false)
    var feeRateBps: Int,

    @Column(name = "settlement_address", nullable = false, length = 42)
    var settlementAddress: String,

    @Column(name = "api_key_prefix", nullable = false, length = 8)
    var apiKeyPrefix: String,

    @Column(name = "api_key_hash", nullable = false, length = 64)
    var apiKeyHash: String,

    @Column(name = "signing_secret", nullable = false)
    var signingSecret: ByteArray,

    @Column(name = "webhook_url", length = 500)
    var webhookUrl: String?,

    @Column(name = "settlement_hold", nullable = false)
    var settlementHold: Boolean,

    @Column(name = "created_at", nullable = false)
    var createdAt: Instant,

    @Column(name = "updated_at", nullable = false)
    var updatedAt: Instant,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null

    fun replaceApiKey(prefix: String, hash: String, now: Instant) {
        apiKeyPrefix = prefix
        apiKeyHash = hash
        updatedAt = now
    }

    fun toView(): MerchantView = MerchantView(
        id = checkNotNull(id) { "저장되지 않은 가맹점입니다" },
        name = name,
        feeRateBps = feeRateBps,
        settlementAddress = settlementAddress,
        apiKeyPrefix = apiKeyPrefix,
        webhookUrl = webhookUrl,
        settlementHold = settlementHold,
    )

    override fun toString(): String = "Merchant(id=$id, name=$name, apiKeyPrefix=$apiKeyPrefix)"
}
