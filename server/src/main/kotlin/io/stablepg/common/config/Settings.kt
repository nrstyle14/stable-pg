package io.stablepg.common.config

import io.stablepg.chain.sweep.SigningModuleSettings
import org.springframework.core.env.PropertyResolver

/**
 * 개발지시서 3장의 환경 변수 목록. 이름은 표와 같다.
 * 값을 정하는 곳은 여기 한 곳이다. 기본값이 있는 설정은 비어 있으면 기본값을 쓰고,
 * 기본값이 없는 설정은 비어 있으면 기동을 실패시킨다.
 */
object Settings {

    /** 3장에서 기본값이 있는 설정. */
    val DEFAULTS: Map<String, String> = linkedMapOf(
        "CHAIN_ID" to "91342",
        "TOKEN_ADDRESS" to "0x1E743C166FaeeEe5b840A471a6760535AE4076B0",
        "CONFIRMATIONS" to "12",
        "SCAN_BATCH_BLOCKS" to "200",
        "PAYMENT_EXPIRE_MINUTES" to "15",
        "REFUND_APPROVAL_COUNT" to "5",
        "REFUND_APPROVAL_WINDOW_MINUTES" to "60",
        "WEBHOOK_ALLOW_INTERNAL_URL" to "false",
        "SETTLEMENT_AUTO_HOLD" to "false",
    )

    /**
     * 3장에서 기본값이 '없음'인 설정과, 기본값이 'compose 값'인 접속 정보.
     * 접속 정보는 compose가 채워 주므로 애플리케이션에서는 필수로 본다.
     * 시드 설정의 이름은 서명 모듈만 알도록 [SigningModuleSettings]에서 가져온다(TC-CHN-09).
     */
    val REQUIRED: List<String> = listOf(
        "CHAIN_RPC_URL",
        "CHAIN_RPC_URL_FALLBACK",
        "TOKEN_DECIMALS",
        "DEPOSIT_XPUB",
    ) + SigningModuleSettings.REQUIRED_ENV + listOf(
        "VAULT_ADDRESS",
        "VAULT_PRIVATE_KEY",
        "RELAYER_PRIVATE_KEY",
        "SWEEP_DELEGATE_ADDRESS",
        "REFUND_APPROVAL_AMOUNT",
        "SIGNING_SECRET_KEK",
        "ADMIN_JWT_SECRET",
        "DB_URL",
        "DB_USER",
        "DB_PASSWORD",
        "KAFKA_BOOTSTRAP_SERVERS",
    )

    /** 값이 비어 있는 필수 설정의 이름. 값 자체는 읽어서 남기지 않는다. */
    fun missing(resolver: PropertyResolver): List<String> =
        REQUIRED.filter { resolver.getProperty(it).isNullOrBlank() }

    /** 비어 있어서 기본값으로 채워야 하는 설정. */
    fun defaultsToApply(resolver: PropertyResolver): Map<String, String> =
        DEFAULTS.filterKeys { resolver.getProperty(it).isNullOrBlank() }
}
