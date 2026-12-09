package io.stablepg.chain.sweep

import io.stablepg.chain.address.DepositAddressService
import io.stablepg.common.config.StablePgProperties
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component
import org.web3j.crypto.AuthorizationTuple
import org.web3j.crypto.Bip32ECKeyPair
import org.web3j.crypto.Keys
import java.math.BigInteger

/**
 * 서명 모듈(설계 8.3, CHN-13). 입금 주소 개인키를 다루는 곳은 여기뿐이고, 하는 일은 EIP-7702 위임 서명 하나다.
 *
 * - 위임 대상은 설정한 수집 컨트랙트(SWEEP_DELEGATE_ADDRESS), 체인은 설정한 CHAIN_ID로 고정한다. 호출자가 바꿀 수 없다.
 * - 임의 메시지나 트랜잭션에는 서명하지 않는다.
 */
interface DelegationSigner {
    /**
     * 파생 번호 [derivationIndex]의 입금 주소 키로 수집 컨트랙트 위임에 서명한다.
     * 파생한 주소가 [depositAddress]와 다르면 서명하지 않고 예외를 던진다.
     * [authorityNonce]는 입금 주소의 현재 nonce다.
     */
    fun authorize(derivationIndex: Long, depositAddress: String, authorityNonce: BigInteger): AuthorizationTuple
}

/**
 * DEPOSIT_SEED에서 BIP-32로 키를 파생한다. 경로는 m/44'/60'/0'/0/{파생 번호}로,
 * 결제 API가 DEPOSIT_XPUB(m/44'/60'/0'/0 수준의 공개키)로 계산하는 주소와 같다.
 *
 * DEPOSIT_SEED는 BIP-32 시드 바이트(16~64바이트)를 16진수로 적은 값이다. 니모닉이 아니다.
 * 기동할 때 파생 번호 0의 주소를 DEPOSIT_XPUB에서 계산한 주소와 비교해, 시드와 확장 공개키가 짝이 맞지 않으면 기동을 멈춘다.
 * 시드 값과 개인키는 로그와 예외 메시지에 남기지 않는다.
 */
@Component
internal class SeedDelegationSigner(
    environment: Environment,
    properties: StablePgProperties,
    addresses: DepositAddressService,
) : DelegationSigner {
    private val chainId: Long = properties.chain.id
    private val delegate: String = properties.sweep.normalizedDelegateAddress
    private val externalChain: Bip32ECKeyPair

    init {
        require(ADDRESS.matches(delegate)) { "SWEEP_DELEGATE_ADDRESS가 올바른 주소가 아닙니다" }
        val seed = parseSeed(environment.getProperty(SEED_ENV))
        try {
            externalChain = Bip32ECKeyPair.deriveKeyPair(Bip32ECKeyPair.generateKeyPair(seed), EXTERNAL_CHAIN_PATH)
        } finally {
            seed.fill(0)
        }
        check(addressOf(child(0)) == addresses.addressOf(0)) {
            "$SEED_ENV 에서 파생한 입금 주소가 DEPOSIT_XPUB의 주소와 다릅니다. 두 설정이 같은 지갑의 것인지 확인하세요"
        }
    }

    override fun authorize(derivationIndex: Long, depositAddress: String, authorityNonce: BigInteger): AuthorizationTuple {
        require(authorityNonce.signum() >= 0) { "nonce는 음수일 수 없습니다" }
        val key = child(derivationIndex)
        check(addressOf(key) == depositAddress.lowercase()) { "파생 번호 $derivationIndex 의 주소가 수집 대상 주소와 다릅니다" }
        return AuthorizationTuple.from(chainId, delegate, authorityNonce, key)
    }

    private fun child(index: Long): Bip32ECKeyPair {
        require(index in 0 until HARDENED_START) { "파생 번호는 0 이상 2^31 미만이어야 합니다: $index" }
        return Bip32ECKeyPair.deriveKeyPair(externalChain, intArrayOf(index.toInt()))
    }

    private fun addressOf(key: Bip32ECKeyPair): String = "0x" + Keys.getAddress(key.publicKey).lowercase()

    companion object {
        /** 시드 설정 이름. [SigningModuleSettings]와 같은 값이다. */
        private val SEED_ENV = SigningModuleSettings.REQUIRED_ENV.single()
        private const val HARDENED_START = 1L shl 31
        private val HARDENED = Bip32ECKeyPair.HARDENED_BIT
        /** m/44'/60'/0'/0 */
        private val EXTERNAL_CHAIN_PATH = intArrayOf(44 or HARDENED, 60 or HARDENED, 0 or HARDENED, 0)
        private val ADDRESS = Regex("^0x[0-9a-f]{40}$")
        private val HEX = Regex("^[0-9a-fA-F]+$")

        internal fun parseSeed(value: String?): ByteArray {
            val hex = value?.trim()?.removePrefix("0x").orEmpty()
            require(hex.length % 2 == 0 && HEX.matches(hex) && hex.length / 2 in 16..64) {
                "$SEED_ENV 는 16~64바이트 시드를 16진수로 적은 값이어야 합니다"
            }
            return ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
    }
}
