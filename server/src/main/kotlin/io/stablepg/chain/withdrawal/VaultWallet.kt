package io.stablepg.chain.withdrawal

import io.stablepg.chain.scanner.GasFees
import io.stablepg.common.config.StablePgProperties
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component
import org.web3j.crypto.Credentials
import org.web3j.crypto.Hash
import org.web3j.crypto.RawTransaction
import org.web3j.crypto.TransactionDecoder
import org.web3j.crypto.TransactionEncoder
import org.web3j.crypto.transaction.type.Transaction1559
import org.web3j.utils.Numeric
import java.math.BigInteger

/** 서명한 출금 트랜잭션. 해시는 소문자 0x 문자열이다. */
internal data class SignedWithdrawal(val raw: String, val hash: String)

/** 출금 트랜잭션 하나에 필요한 값. */
internal data class TransferCall(
    val to: String,
    val amount: BigInteger,
    val nonce: Long,
    val gasLimit: BigInteger,
    val maxPriorityFeePerGas: BigInteger,
    val maxFeePerGas: BigInteger,
)

/**
 * 수탁 지갑(설계 8.5). VAULT_PRIVATE_KEY는 출금 워커와 운영자의 재전송([WithdrawalResendService])만 쓴다(개발지시서 3장).
 * 값은 32바이트 개인키를 16진수로 적은 값이다. 키에서 나온 주소가 VAULT_ADDRESS와 다르면 기동하지 않는다.
 * 서명하는 트랜잭션은 토큰 컨트랙트의 transfer 호출 하나뿐이다. 값은 로그와 예외 메시지에 남기지 않는다.
 */
@Component
internal class VaultWallet(environment: Environment, properties: StablePgProperties) {
    private val chainId = properties.chain.id
    private val token = properties.token.normalizedAddress
    private val credentials: Credentials

    init {
        val hex = environment.getProperty(KEY_ENV)?.trim()?.removePrefix("0x").orEmpty()
        require(KEY.matches(hex)) { "$KEY_ENV 는 32바이트 개인키를 16진수로 적은 값이어야 합니다" }
        credentials = Credentials.create(hex)
        check(credentials.address.lowercase() == properties.vault.normalizedAddress) {
            "$KEY_ENV 의 주소가 VAULT_ADDRESS와 다릅니다"
        }
    }

    val address: String = credentials.address.lowercase()

    fun transferData(to: String, amount: BigInteger): String =
        TRANSFER_SELECTOR + to.lowercase().removePrefix("0x").padStart(64, '0') + amount.toString(16).padStart(64, '0')

    fun signTransfer(call: TransferCall): SignedWithdrawal {
        return sign(RawTransaction.createTransaction(
            chainId, BigInteger.valueOf(call.nonce), call.gasLimit, token, BigInteger.ZERO, transferData(call.to, call.amount),
            call.maxPriorityFeePerGas, call.maxFeePerGas,
        ))
    }

    /** 서명해 둔 트랜잭션의 수수료. */
    fun feesOf(raw: String): GasFees = decode(raw).let { GasFees(it.maxPriorityFeePerGas, it.maxFeePerGas) }

    /** 서명해 둔 트랜잭션에서 수수료만 바꿔 다시 서명한다. nonce, 받는 주소, 금액, 가스 한도는 그대로다. */
    fun resign(raw: String, fees: GasFees): SignedWithdrawal {
        val old = decode(raw)
        return sign(RawTransaction.createTransaction(
            chainId, old.nonce, old.gasLimit, old.to, old.value, old.data, fees.maxPriorityFeePerGas, fees.maxFeePerGas,
        ))
    }

    private fun decode(raw: String): Transaction1559 = TransactionDecoder.decode(raw).transaction as Transaction1559

    private fun sign(raw: RawTransaction): SignedWithdrawal {
        val signed = TransactionEncoder.signMessage(raw, credentials)
        return SignedWithdrawal(Numeric.toHexString(signed), Numeric.toHexString(Hash.sha3(signed)).lowercase())
    }

    companion object {
        private const val KEY_ENV = "VAULT_PRIVATE_KEY"
        private val KEY = Regex("^[0-9a-fA-F]{64}$")
        /** transfer(address,uint256) */
        private const val TRANSFER_SELECTOR = "0xa9059cbb"
    }
}
