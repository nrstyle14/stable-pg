package io.stablepg.tools

import io.stablepg.chain.address.ExtendedPublicKey
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.web3j.crypto.Bip32ECKeyPair
import org.web3j.crypto.Keys

/** 입금 주소 키 생성기(deploy/generate-deposit-keys.sh). 만든 짝을 결제 API와 서명 모듈이 같은 주소로 계산해야 한다. */
class DepositKeysTest {

    @Test
    fun `TC-CHN-08 생성기가 만든 시드와 확장 공개키는 같은 파생 번호에서 같은 입금 주소를 낸다`() {
        val keys = DepositKeys.generate()

        assertThat(keys.seedHex).matches("^[0-9a-f]{64}$")
        assertThat(keys.xpub).startsWith("xpub")
        val hardened = Bip32ECKeyPair.HARDENED_BIT
        val external = Bip32ECKeyPair.deriveKeyPair(
            Bip32ECKeyPair.generateKeyPair(keys.seedHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()),
            intArrayOf(44 or hardened, 60 or hardened, 0 or hardened, 0),
        )
        val xpub = ExtendedPublicKey.parse(keys.xpub)
        listOf(0L, 1L, 12_345L).forEach { index ->
            val fromSeed = "0x" + Keys.getAddress(Bip32ECKeyPair.deriveKeyPair(external, intArrayOf(index.toInt())).publicKey).lowercase()
            assertThat(xpub.deriveChild(index).ethereumAddress()).isEqualTo(fromSeed)
        }
    }

    @Test
    fun `TC-CHN-08 생성기는 실행마다 다른 시드를 만든다`() {
        assertThat(DepositKeys.generate().seedHex).isNotEqualTo(DepositKeys.generate().seedHex)
    }
}
