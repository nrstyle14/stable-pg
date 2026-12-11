package io.stablepg.support

import org.web3j.crypto.Bip32ECKeyPair
import org.web3j.crypto.Credentials
import org.web3j.crypto.Keys
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.MessageDigest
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
    private val HARDENED = Bip32ECKeyPair.HARDENED_BIT

    private val seed: ByteArray = ByteArray(32).also(random::nextBytes)
    val seedHex: String = seed.toHex()

    private val externalChain: Bip32ECKeyPair =
        Bip32ECKeyPair.deriveKeyPair(Bip32ECKeyPair.generateKeyPair(seed), intArrayOf(44 or HARDENED, 60 or HARDENED, 0 or HARDENED, 0))
    val xpub: String = serializePublic(externalChain)

    private val relayer: Credentials = Credentials.create(Keys.createEcKeyPair(random))
    val relayerKeyHex: String = relayer.ecKeyPair.privateKey.toString(16).padStart(64, '0')
    val relayerAddress: String = relayer.address.lowercase()

    private val vault: Credentials = Credentials.create(Keys.createEcKeyPair(random))
    val vaultKeyHex: String = vault.ecKeyPair.privateKey.toString(16).padStart(64, '0')
    val vaultAddress: String = vault.address.lowercase()

    /** BIP-32 직렬화(xpub). 버전, 깊이, 부모 지문, 자식 번호, 체인 코드, 압축 공개키를 Base58Check로 적는다. */
    private fun serializePublic(key: Bip32ECKeyPair): String {
        val body = ByteBuffer.allocate(78)
            .putInt(0x0488B21E)
            .put(key.depth.toByte())
            .putInt(key.parentFingerprint)
            .putInt(key.childNumber)
            .put(key.chainCode)
            .put(key.publicKeyPoint.getEncoded(true))
            .array()
        val sha = MessageDigest.getInstance("SHA-256")
        val checksum = sha.digest(sha.digest(body)).copyOfRange(0, 4)
        return base58(body + checksum)
    }

    private fun base58(bytes: ByteArray): String {
        val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        var n = BigInteger(1, bytes)
        val out = StringBuilder()
        val base = BigInteger.valueOf(58)
        while (n.signum() > 0) {
            val (q, r) = n.divideAndRemainder(base)
            out.append(alphabet[r.toInt()])
            n = q
        }
        bytes.takeWhile { it.toInt() == 0 }.forEach { _ -> out.append('1') }
        return out.reverse().toString()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
