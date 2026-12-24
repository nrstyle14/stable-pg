package io.stablepg.support

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import java.math.BigInteger
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.atomic.AtomicLong

/**
 * 테스트용 로컬 EVM 노드(anvil). 컨테이너로 띄우므로 개발 PC에 foundry가 없어도 된다.
 *
 * 개인키를 쓰지 않는다. 트랜잭션은 anvil의 잠금 해제된 개발 계정이나, anvil_impersonateAccount로
 * 서명 없이 보낼 수 있게 한 주소에서 eth_sendTransaction으로 보낸다.
 * 블록은 트랜잭션마다 하나씩 자동으로 만들어진다.
 */
class AnvilNode private constructor(private val container: GenericContainer<*>) {
    private val mapper = jacksonObjectMapper()
    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    private val ids = AtomicLong()

    val rpcUrl: String get() = "http://${container.host}:${container.getMappedPort(PORT)}"

    val chainId: Long get() = hexToLong(rpc("eth_chainId").asText())

    /** 잠금 해제된 개발 계정 중 첫 번째. 토큰 배포와 발행에 쓴다. */
    val funder: String by lazy { rpc("eth_accounts")[0].asText().lowercase() }

    fun rpc(method: String, vararg params: Any?): JsonNode {
        val body = mapper.writeValueAsString(mapOf("jsonrpc" to "2.0", "id" to ids.incrementAndGet(), "method" to method, "params" to params.toList()))
        val response = http.send(
            HttpRequest.newBuilder(URI.create(rpcUrl)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        val json = mapper.readTree(response.body())
        json["error"]?.let { throw IllegalStateException("anvil $method 실패: $it") }
        return json["result"]
    }

    fun blockNumber(): Long = hexToLong(rpc("eth_blockNumber").asText())

    fun blockHash(number: Long): String = rpc("eth_getBlockByNumber", hex(number), false)["hash"].asText().lowercase()

    fun mine(blocks: Int = 1) {
        rpc("anvil_mine", hex(blocks.toLong()))
    }

    fun snapshot(): String = rpc("evm_snapshot").asText()

    /**
     * 스냅샷으로 되돌린다. anvil은 되돌릴 때 노드 시계도 스냅샷 블록의 시각으로 돌려, 이후 블록 시각이 실제 시각보다 뒤처진다.
     * 블록 시각으로 지연 입금을 판정하므로(설계 8.6) 노드 시계를 실제 시각에 다시 맞춘다.
     */
    fun revert(snapshotId: String) {
        check(rpc("evm_revert", snapshotId).asBoolean()) { "스냅샷 되돌리기 실패" }
        rpc("anvil_setTime", System.currentTimeMillis() / 1000)
    }

    /**
     * 블록 생성자 주소를 새로 바꿔, 같은 내용이어도 다른 해시의 블록이 만들어지게 한다. 리오그 재현용.
     * 블록 시각을 앞당기는 방식은 노드 시각이 실제 시각보다 앞서 나가, 블록 시각으로 판정하는 지연 입금(설계 8.6)이 다른 테스트에서 어긋난다.
     */
    fun changeMiner() {
        rpc("anvil_setCoinbase", "0x" + java.util.UUID.randomUUID().toString().replace("-", "").padEnd(40, '0'))
    }

    /** 서명 없이 이 주소로 트랜잭션을 보낼 수 있게 하고 가스비용 ETH를 넣는다. */
    fun impersonate(address: String) {
        rpc("anvil_impersonateAccount", address)
        rpc("anvil_setBalance", address, "0x56bc75e2d63100000")
    }

    fun deploy(bytecodeHex: String): String {
        val receipt = sendAndWait(mapOf("from" to funder, "data" to "0x" + bytecodeHex.trim().removePrefix("0x")))
        return receipt["contractAddress"].asText().lowercase()
    }

    fun mint(token: String, to: String, amount: BigInteger): String =
        call(funder, token, "40c10f19" + word(to) + word(amount))

    /** from에서 to로 토큰을 보낸다. from은 개발 계정이거나 [impersonate]한 주소여야 한다. 트랜잭션 해시를 돌려준다. */
    fun transfer(token: String, from: String, to: String, amount: BigInteger, extra: Map<String, Any> = emptyMap()): String =
        call(from, token, "a9059cbb" + word(to) + word(amount), extra)

    fun nonce(address: String): Long = hexToLong(rpc("eth_getTransactionCount", address, "latest").asText())

    fun tokenBalance(token: String, owner: String): BigInteger =
        BigInteger(rpc("eth_call", mapOf("to" to token, "data" to "0x70a08231" + word(owner)), "latest").asText().removePrefix("0x"), 16)

    fun ethBalance(address: String): BigInteger = BigInteger(rpc("eth_getBalance", address, "latest").asText().removePrefix("0x"), 16)

    fun code(address: String): String = rpc("eth_getCode", address, "latest").asText().lowercase()

    /** from에서 to로 data를 호출하는 트랜잭션을 보내고 성공했는지 돌려준다. 되돌려지면 false. from은 [impersonate]한 주소여야 한다. */
    fun tryCall(from: String, to: String, data: String): Boolean = try {
        sendAndWait(mapOf("from" to from, "to" to to, "data" to "0x" + data.removePrefix("0x"), "gas" to "0x30d40"))
        true
    } catch (e: IllegalStateException) {
        false
    }

    /** 트랜잭션의 타입과 위임 목록 길이. 위임 목록이 없으면 0. */
    fun transactionShape(txHash: String): Pair<String, Int> {
        val tx = rpc("eth_getTransactionByHash", txHash)
        return tx["type"].asText() to (tx["authorizationList"]?.size() ?: 0)
    }

    private fun call(from: String, to: String, data: String, extra: Map<String, Any> = emptyMap()): String =
        sendAndWait(mapOf("from" to from, "to" to to, "data" to "0x$data") + extra)["transactionHash"].asText().lowercase()

    private fun sendAndWait(tx: Map<String, Any>): JsonNode {
        val hash = rpc("eth_sendTransaction", tx).asText()
        // anvil은 블록에 넣은 직후에도 영수증 조회가 잠깐 비어 있을 수 있어, 영수증이 나올 때까지 기다린다.
        var receipt = rpc("eth_getTransactionReceipt", hash)
        val deadline = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos()
        while (receipt.isNull && System.nanoTime() < deadline) {
            Thread.sleep(20)
            receipt = rpc("eth_getTransactionReceipt", hash)
        }
        check(!receipt.isNull && receipt["status"].asText() == "0x1") {
            val from = tx["from"].toString()
            "트랜잭션 실패: $hash receipt=${if (receipt.isNull) "없음" else receipt["status"].asText()} " +
                "nonce(latest/pending)=${rpc("eth_getTransactionCount", from, "latest").asText()}/${rpc("eth_getTransactionCount", from, "pending").asText()} " +
                "tx=${rpc("eth_getTransactionByHash", hash)}"
        }
        return receipt
    }

    companion object {
        private const val PORT = 8545
        const val IMAGE = "ghcr.io/foundry-rs/foundry:v1.7.1"

        fun start(): AnvilNode {
            val container = GenericContainer(IMAGE).apply {
                // 이미지의 진입점(sh -c) 대신 anvil을 직접 실행해 인자가 나뉘지 않게 한다.
                withCreateContainerCmdModifier { it.withEntrypoint("anvil") }
                withCommand("--host", "0.0.0.0", "--port", "$PORT")
                withExposedPorts(PORT)
                waitingFor(Wait.forLogMessage(".*Listening on 0\\.0\\.0\\.0.*", 1))
                start()
            }
            // 로그가 찍힌 뒤에도 호스트 포트 전달이 늦게 열릴 수 있어 RPC가 응답할 때까지 기다린다.
            val node = AnvilNode(container)
            val deadline = System.nanoTime() + java.time.Duration.ofSeconds(30).toNanos()
            while (true) {
                try {
                    node.rpc("eth_chainId")
                    return node
                } catch (e: java.io.IOException) {
                    if (System.nanoTime() > deadline) throw e
                    Thread.sleep(200)
                }
            }
        }

        fun hex(n: Long): String = "0x" + java.lang.Long.toHexString(n)

        fun hexToLong(h: String): Long = java.lang.Long.parseLong(h.removePrefix("0x"), 16)

        fun word(address: String): String = address.removePrefix("0x").lowercase().padStart(64, '0')

        fun word(value: BigInteger): String = value.toString(16).padStart(64, '0')
    }
}
