package io.stablepg.common.config

import org.springframework.boot.context.properties.ConfigurationProperties
import java.math.BigInteger

/**
 * 개발지시서 3장의 설정을 묶은 타입이 있는 설정 클래스.
 * application.yml이 3장의 환경 변수 이름을 이 클래스의 속성으로 옮긴다.
 *
 * DEPOSIT_SEED, VAULT_PRIVATE_KEY, RELAYER_PRIVATE_KEY는 여기에 넣지 않는다.
 * 3장은 이 값을 읽는 모듈을 하나로 정하므로, 그 모듈(서명 모듈, 출금 워커, 수집 워커)이 해당 WP에서 직접 읽는다.
 * 여기서는 기동 시 값이 있는지만 확인한다(Settings.REQUIRED).
 *
 * 주소는 소문자로 정규화한다.
 */
@ConfigurationProperties(prefix = "stablepg")
data class StablePgProperties(
    val chain: Chain,
    val token: Token,
    val deposit: Deposit,
    val vault: Vault,
    val sweep: Sweep,
    val payment: Payment,
    val refundApproval: RefundApproval,
    val signing: Signing,
    val admin: Admin,
    val db: Db,
    val kafka: Kafka,
) {
    data class Chain(
        val id: Long,
        val rpcUrl: Secret,
        val rpcUrlFallback: Secret,
        val confirmations: Int,
        val scanBatchBlocks: Int,
    )

    data class Token(val address: String, val decimals: Int) {
        val normalizedAddress: String get() = address.lowercase()
    }

    data class Deposit(val xpub: String)

    data class Vault(val address: String) {
        val normalizedAddress: String get() = address.lowercase()
    }

    data class Sweep(val delegateAddress: String) {
        val normalizedDelegateAddress: String get() = delegateAddress.lowercase()
    }

    data class Payment(val expireMinutes: Long)

    data class RefundApproval(val amount: BigInteger, val count: Int, val windowMinutes: Long)

    data class Signing(val secretKek: Secret)

    data class Admin(val jwtSecret: Secret)

    data class Db(val url: String, val user: String, val password: Secret)

    data class Kafka(val bootstrapServers: String)
}
