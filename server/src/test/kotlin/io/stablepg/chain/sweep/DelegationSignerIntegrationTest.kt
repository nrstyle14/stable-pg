package io.stablepg.chain.sweep

import io.stablepg.chain.address.DepositAddressService
import io.stablepg.common.config.StablePgProperties
import io.stablepg.support.IntegrationTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.mock.env.MockEnvironment
import org.web3j.crypto.Hash
import org.web3j.crypto.Keys
import org.web3j.crypto.Sign
import org.web3j.rlp.RlpEncoder
import org.web3j.rlp.RlpList
import org.web3j.rlp.RlpString
import org.web3j.utils.Numeric
import java.math.BigInteger
import java.security.SecureRandom

/**
 * 서명 모듈(CHN-13). 위임 대상과 체인은 설정값으로 고정되고, 파생한 주소가 수집 대상과 다르면 서명하지 않는다.
 * 시드와 확장 공개키는 [io.stablepg.support.TestKeys]가 실행마다 만든 짝이다.
 */
class DelegationSignerIntegrationTest : IntegrationTestSupport() {

    @Autowired lateinit var signer: DelegationSigner
    @Autowired lateinit var addresses: DepositAddressService
    @Autowired lateinit var properties: StablePgProperties

    @Test
    fun `위임 서명은 입금 주소 키로 설정한 수집 컨트랙트와 체인에 대해서만 만든다`() {
        val index = 7L
        val address = addresses.addressOf(index)
        val auth = signer.authorize(index, address, BigInteger.ZERO)

        assertThat(auth.chainId).isEqualTo(BigInteger.valueOf(properties.chain.id))
        assertThat(auth.address.lowercase()).isEqualTo(properties.sweep.normalizedDelegateAddress)
        assertThat(auth.nonce).isZero()

        // EIP-7702 위임 서명 해시: keccak256(0x05 || rlp([chainId, address, nonce]))
        val message = byteArrayOf(0x05) + RlpEncoder.encode(
            RlpList(RlpString.create(auth.chainId), RlpString.create(Numeric.hexStringToByteArray(auth.address)), RlpString.create(auth.nonce)),
        )
        val signature = Sign.SignatureData(
            (auth.yParity.toInt() + 27).toByte(),
            Numeric.toBytesPadded(auth.r, 32),
            Numeric.toBytesPadded(auth.s, 32),
        )
        val recovered = "0x" + Keys.getAddress(Sign.signedMessageHashToKey(Hash.sha3(message), signature))
        assertThat(recovered).isEqualTo(address)
    }

    @Test
    fun `파생한 주소가 수집 대상 주소와 다르면 서명하지 않는다`() {
        assertThatThrownBy { signer.authorize(7, addresses.addressOf(8), BigInteger.ZERO) }
            .isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { signer.authorize(-1, addresses.addressOf(0), BigInteger.ZERO) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `시드와 DEPOSIT_XPUB가 다른 지갑이면 기동하지 않는다`() {
        val otherSeed = ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        val environment = MockEnvironment().withProperty("DEPOSIT_SEED", otherSeed)

        assertThatThrownBy { SeedDelegationSigner(environment, properties, addresses) }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageNotContaining(otherSeed)
    }

    @Test
    fun `시드 형식이 틀리면 값을 드러내지 않고 기동하지 않는다`() {
        listOf("", "zz", "00".repeat(15), "00".repeat(65)).forEach { bad ->
            assertThatThrownBy { SeedDelegationSigner(MockEnvironment().withProperty("DEPOSIT_SEED", bad), properties, addresses) }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageNotContaining(bad.ifEmpty { "\u0000" })
        }
    }
}
