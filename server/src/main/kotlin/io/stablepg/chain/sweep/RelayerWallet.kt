package io.stablepg.chain.sweep

import io.stablepg.common.config.StablePgProperties
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component
import org.web3j.crypto.AccessListObject
import org.web3j.crypto.AuthorizationTuple
import org.web3j.crypto.Credentials
import org.web3j.crypto.Hash
import org.web3j.crypto.RawTransaction
import org.web3j.crypto.TransactionEncoder
import org.web3j.utils.Numeric
import java.math.BigInteger

/** 서명한 트랜잭션. 해시는 소문자 0x 문자열이다. */
internal data class SignedTransaction(val raw: String, val hash: String)

/** 수집 트랜잭션 하나에 필요한 값. */
internal data class SweepCall(
    val depositAddress: String,
    val token: String,
    val nonce: BigInteger,
    val gasLimit: BigInteger,
    val maxPriorityFeePerGas: BigInteger,
    val maxFeePerGas: BigInteger,
    /** 아직 위임하지 않은 주소면 위임 서명. 이미 위임한 주소면 null(CHN-15). */
    val authorization: AuthorizationTuple?,
)

/**
 * 릴레이어 지갑(설계 8.4 3단계, CHN-11). 수집 트랜잭션을 서명하고 가스비를 낸다.
 * RELAYER_PRIVATE_KEY는 32바이트 개인키를 16진수로 적은 값이다. 값은 로그와 예외 메시지에 남기지 않는다.
 * 서명하는 트랜잭션은 입금 주소의 수집 함수 호출 하나뿐이다.
 */
@Component
internal class RelayerWallet(environment: Environment, properties: StablePgProperties) {
    private val chainId = properties.chain.id
    private val credentials: Credentials

    init {
        val hex = environment.getProperty(KEY_ENV)?.trim()?.removePrefix("0x").orEmpty()
        require(KEY.matches(hex)) { "$KEY_ENV 는 32바이트 개인키를 16진수로 적은 값이어야 합니다" }
        credentials = Credentials.create(hex)
    }

    val address: String = credentials.address.lowercase()

    fun signSweep(call: SweepCall): SignedTransaction {
        val data = SWEEP_SELECTOR + call.token.lowercase().removePrefix("0x").padStart(64, '0')
        val raw = if (call.authorization != null) {
            RawTransaction.createTransaction(
                chainId, call.nonce, call.maxPriorityFeePerGas, call.maxFeePerGas, call.gasLimit,
                call.depositAddress, BigInteger.ZERO, data, emptyList<AccessListObject>(), listOf(call.authorization),
            )
        } else {
            RawTransaction.createTransaction(
                chainId, call.nonce, call.gasLimit, call.depositAddress, BigInteger.ZERO, data,
                call.maxPriorityFeePerGas, call.maxFeePerGas,
            )
        }
        val signed = TransactionEncoder.signMessage(raw, credentials)
        return SignedTransaction(Numeric.toHexString(signed), Numeric.toHexString(Hash.sha3(signed)).lowercase())
    }

    companion object {
        private const val KEY_ENV = "RELAYER_PRIVATE_KEY"
        private val KEY = Regex("^[0-9a-fA-F]{64}$")
        /** sweep(address) */
        const val SWEEP_SELECTOR = "0x01681a62"
    }
}
