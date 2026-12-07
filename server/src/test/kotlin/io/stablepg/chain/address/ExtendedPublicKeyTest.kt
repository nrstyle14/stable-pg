package io.stablepg.chain.address

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/**
 * 공개키 파생 검증. 기대값은 BIP-32 표준 문서의 테스트 벡터 1에 공개된 확장 공개키다.
 * 시드나 개인키는 쓰지 않고, 공개된 xpub끼리의 파생 관계만 확인한다.
 */
class ExtendedPublicKeyTest {

    @Test
    fun `TC-CHN-08 BIP-32 테스트 벡터의 공개키 파생 결과와 같다`() {
        assertDerives(M_0H, 1, M_0H_1)
        assertDerives(M_0H_1_2H, 2, M_0H_1_2H_2)
        assertDerives(M_0H_1_2H_2, 1_000_000_000, M_0H_1_2H_2_1000000000)
    }

    @Test
    fun `TC-CHN-08 공개키에서 이더리움 주소를 계산한다`() {
        // secp256k1 생성점 G의 공개키에 해당하는 주소. 널리 알려진 검증값이다.
        val g = hex("0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798")

        assertThat(ExtendedPublicKey.ethereumAddress(g)).isEqualTo("0x7e5f4552091a69125d5dfcb7b8c2659029395bdf")
    }

    @Test
    fun `TC-CHN-08 같은 확장 공개키와 파생 번호로 두 번 계산하면 같은 주소다`() {
        val first = ExtendedPublicKey.parse(M_0H).deriveChild(7).ethereumAddress()
        val second = ExtendedPublicKey.parse(M_0H).deriveChild(7).ethereumAddress()

        assertThat(first).isEqualTo(second).matches("^0x[0-9a-f]{40}$")
    }

    @Test
    fun `TC-CHN-08 파생 번호 1,000개의 주소가 모두 다르다`() {
        val xpub = ExtendedPublicKey.parse(M_0H)

        val addresses = (0L until 1_000L).map { xpub.deriveChild(it).ethereumAddress() }

        assertThat(addresses.toSet()).hasSize(1_000)
    }

    @Test
    fun `TC-CHN-09 개인 확장키, 깨진 체크섬, 강화 파생 번호는 거부한다`() {
        assertThatThrownBy { ExtendedPublicKey.parse(privateVersionPayload()) }.isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("개인 확장키")
        assertThatThrownBy { ExtendedPublicKey.parse(M_0H.dropLast(1) + "x") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { ExtendedPublicKey.parse(M_0H).deriveChild(ExtendedPublicKey.HARDENED_OFFSET) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { ExtendedPublicKey.parse(M_0H).deriveChild(-1) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    private fun assertDerives(parent: String, index: Long, expected: String) {
        val child = ExtendedPublicKey.parse(parent).deriveChild(index)
        val want = ExtendedPublicKey.parse(expected)
        assertThat(child.compressedKey).isEqualTo(want.compressedKey)
        assertThat(child.chainCode).isEqualTo(want.chainCode)
    }

    /** 개인 확장키 버전(0x0488ADE4)만 붙이고 나머지는 0인 78바이트를 Base58Check로 만든다. 실제 키가 아니다. */
    private fun privateVersionPayload(): String {
        val payload = ByteArray(78).also { b -> byteArrayOf(0x04, 0x88.toByte(), 0xAD.toByte(), 0xE4.toByte()).copyInto(b) }
        val sha = java.security.MessageDigest.getInstance("SHA-256")
        val data = payload + sha.digest(sha.digest(payload)).copyOfRange(0, 4)
        val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        var value = java.math.BigInteger(1, data)
        val sb = StringBuilder()
        val base = java.math.BigInteger.valueOf(58)
        while (value.signum() > 0) {
            val (q, r) = value.divideAndRemainder(base)
            sb.append(alphabet[r.toInt()])
            value = q
        }
        repeat(data.takeWhile { it == 0.toByte() }.size) { sb.append('1') }
        return sb.reverse().toString()
    }

    private fun hex(value: String): ByteArray = java.util.HexFormat.of().parseHex(value)

    companion object {
        // BIP-32 테스트 벡터 1의 공개 확장키
        const val M_0H = "xpub68Gmy5EdvgibQVfPdqkBBCHxA5htiqg55crXYuXoQRKfDBFA1WEjWgP6LHhwBZeNK1VTsfTFUHCdrfp1bgwQ9xv5ski8PX9rL2dZXvgGDnw"
        const val M_0H_1 = "xpub6ASuArnXKPbfEwhqN6e3mwBcDTgzisQN1wXN9BJcM47sSikHjJf3UFHKkNAWbWMiGj7Wf5uMash7SyYq527Hqck2AxYysAA7xmALppuCkwQ"
        const val M_0H_1_2H = "xpub6D4BDPcP2GT577Vvch3R8wDkScZWzQzMMUm3PWbmWvVJrZwQY4VUNgqFJPMM3No2dFDFGTsxxpG5uJh7n7epu4trkrX7x7DogT5Uv6fcLW5"
        const val M_0H_1_2H_2 = "xpub6FHa3pjLCk84BayeJxFW2SP4XRrFd1JYnxeLeU8EqN3vDfZmbqBqaGJAyiLjTAwm6ZLRQUMv1ZACTj37sR62cfN7fe5JnJ7dh8zL4fiyLHV"
        const val M_0H_1_2H_2_1000000000 = "xpub6H1LXWLaKsWFhvm6RVpEL9P4KfRZSW7abD2ttkWP3SSQvnyA8FSVqNTEcYFgJS2UaFcxupHiYkro49S8yGasTvXEYBVPamhGW6cFJodrTHy"

    }
}
