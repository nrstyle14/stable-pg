package io.stablepg.support

import io.stablepg.tools.DepositKeys
import org.web3j.crypto.Credentials
import org.web3j.crypto.Keys
import java.security.SecureRandom

/**
 * 테스트 실행마다 새로 만드는 키. 저장소와 로그에 남기지 않고, 테스트 노드 밖에서 쓰지 않는다.
 *
 * - [seedHex]: 입금 주소용 BIP-32 시드(32바이트).
 * - [xpub]: 그 시드의 m/44'/60'/0'/0 확장 공개키. 결제 API의 DEPOSIT_XPUB가 된다.
 * - [relayerKeyHex], [relayerAddress]: 릴레이어 지갑.
 * - [vaultKeyHex], [vaultAddress]: 수탁 지갑.
 */
object TestKeys {
    private val random = SecureRandom()

    /** 입금 주소 키 짝은 운영자용 생성기(deploy/generate-deposit-keys.sh)와 같은 코드로 만든다. */
    private val deposit = DepositKeys.generate(random)
    val seedHex: String = deposit.seedHex
    val xpub: String = deposit.xpub

    private val relayer: Credentials = Credentials.create(Keys.createEcKeyPair(random))
    val relayerKeyHex: String = relayer.ecKeyPair.privateKey.toString(16).padStart(64, '0')
    val relayerAddress: String = relayer.address.lowercase()

    private val vault: Credentials = Credentials.create(Keys.createEcKeyPair(random))
    val vaultKeyHex: String = vault.ecKeyPair.privateKey.toString(16).padStart(64, '0')
    val vaultAddress: String = vault.address.lowercase()
}
