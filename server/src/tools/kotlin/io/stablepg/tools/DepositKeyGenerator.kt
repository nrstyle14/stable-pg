package io.stablepg.tools

import io.stablepg.chain.address.ExtendedPublicKey
import org.web3j.crypto.Bip32ECKeyPair
import org.web3j.crypto.Keys
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * 입금 주소용 키 짝 생성기(설계 8.3).
 *
 * - DEPOSIT_SEED: 무작위 32바이트 BIP-32 시드의 16진수. 니모닉이 아니다. 서명 모듈만 읽는다.
 * - DEPOSIT_XPUB: 그 시드의 m/44'/60'/0'/0 확장 공개키(xpub). 결제 API가 이것으로 입금 주소를 계산한다.
 *
 * 테스트넷·로컬 전용이다. 운영 수준의 키 관리(HSM, MPC)는 범위 밖이다.
 */
object DepositKeys {
    private val HARDENED = Bip32ECKeyPair.HARDENED_BIT
    private val EXTERNAL_CHAIN = intArrayOf(44 or HARDENED, 60 or HARDENED, 0 or HARDENED, 0)

    data class Pair(val seedHex: String, val xpub: String)

    fun generate(random: SecureRandom = SecureRandom()): Pair {
        val seed = ByteArray(32).also(random::nextBytes)
        try {
            val external = Bip32ECKeyPair.deriveKeyPair(Bip32ECKeyPair.generateKeyPair(seed), EXTERNAL_CHAIN)
            val xpub = serializePublic(external)
            // 애플리케이션과 같은 방법으로 짝을 확인한다: 시드에서 파생한 0번 주소와 xpub에서 계산한 0번 주소가 같아야 한다.
            val fromSeed = "0x" + Keys.getAddress(Bip32ECKeyPair.deriveKeyPair(external, intArrayOf(0)).publicKey).lowercase()
            check(fromSeed == ExtendedPublicKey.parse(xpub).deriveChild(0).ethereumAddress()) { "시드와 확장 공개키의 짝이 맞지 않습니다" }
            return Pair(seed.joinToString("") { "%02x".format(it) }, xpub)
        } finally {
            seed.fill(0)
        }
    }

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
}

/** 새 키 짝을 .env에 붙여 넣을 형식으로 표준 출력에 한 번만 쓴다. 파일에는 저장하지 않는다. */
fun main() {
    val keys = DepositKeys.generate()
    System.err.println("# 테스트넷·로컬 전용 입금 주소 키입니다. 아래 두 줄을 .env에만 넣고, 저장소·로그·채팅에 남기지 마세요.")
    println("DEPOSIT_SEED=${keys.seedHex}")
    println("DEPOSIT_XPUB=${keys.xpub}")
}
