package io.stablepg.chain.address

import io.stablepg.common.config.StablePgProperties
import org.springframework.stereotype.Service

/**
 * 입금 주소 파생(설계 8.3, CHN-09). 결제 API는 확장 공개키만으로 주소를 계산한다.
 * 파생 경로는 DEPOSIT_XPUB/{파생 번호} 한 단계다. DEPOSIT_XPUB는 BIP-44 외부 체인(m/44'/60'/0'/0) 수준의 키로 본다.
 * 서명 모듈(WP-09)도 같은 경로로 위임 서명용 키를 만들어야 한다.
 */
interface DepositAddressService {
    /** 파생 번호의 입금 주소. 소문자 0x 주소다. 같은 번호는 항상 같은 주소다. */
    fun addressOf(derivationIndex: Long): String
}

@Service
internal class XpubDepositAddressService(properties: StablePgProperties) : DepositAddressService {

    private val xpub: ExtendedPublicKey = try {
        ExtendedPublicKey.parse(properties.deposit.xpub)
    } catch (e: IllegalArgumentException) {
        throw IllegalStateException("DEPOSIT_XPUB가 올바른 확장 공개키가 아닙니다: ${e.message}")
    }

    override fun addressOf(derivationIndex: Long): String = xpub.deriveChild(derivationIndex).ethereumAddress()
}
