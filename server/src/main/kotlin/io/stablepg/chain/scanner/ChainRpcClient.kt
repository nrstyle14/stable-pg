package io.stablepg.chain.scanner

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.stablepg.common.config.StablePgProperties
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.math.BigInteger
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** 블록 헤더 중 스캐너가 쓰는 값. 해시는 소문자다. */
data class BlockHeader(val number: Long, val hash: String, val parentHash: String)

/** ERC-20 Transfer 로그. 주소와 해시는 소문자다. */
data class TransferLog(
    val txHash: String,
    val logIndex: Int,
    val blockNumber: Long,
    val blockHash: String,
    val from: String,
    val to: String,
    val amount: BigInteger,
    val removed: Boolean,
)

/** 모든 엔드포인트에서 재시도를 다 써도 실패한 RPC 호출. */
class ChainRpcException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** 스캐너가 쓰는 체인 조회 인터페이스(WP-07). 구현은 재시도와 보조 엔드포인트 전환을 맡는다. */
interface ChainRpcClient {
    fun blockNumber(): Long

    /** 블록이 없으면 null. */
    fun block(number: Long): BlockHeader?

    /** token 컨트랙트의 Transfer 로그를 [fromBlock, toBlock] 구간에서 조회한다. */
    fun transferLogs(token: String, fromBlock: Long, toBlock: Long): List<TransferLog>
}

/**
 * 재시도 규칙(설계 8.6, CHN-05).
 * 실패하면 initialBackoff부터 두 배씩, maxBackoff까지 늘려 가며 기다린다.
 * 한 엔드포인트에서 연속 switchAfterFailures번 실패하면 다른 엔드포인트로 바꾼다.
 * 호출 하나가 maxAttempts번 실패하면 예외를 던진다.
 */
data class RpcRetryPolicy(
    val initialBackoff: Duration = Duration.ofMillis(200),
    val maxBackoff: Duration = Duration.ofSeconds(2),
    val switchAfterFailures: Int = 3,
    val maxAttempts: Int = 6,
    val requestTimeout: Duration = Duration.ofSeconds(10),
) {
    init {
        require(switchAfterFailures >= 1 && maxAttempts >= 1)
    }
}

/**
 * JSON-RPC over HTTP 구현. 엔드포인트 URL에는 API 키가 들어 있을 수 있으므로 로그에는 "주"/"보조"로만 남긴다.
 * HTTP 오류, 연결 오류, 시간 초과, JSON-RPC error 응답을 모두 실패로 본다.
 */
class JsonRpcChainClient(
    private val endpoints: List<String>,
    private val mapper: ObjectMapper,
    private val policy: RpcRetryPolicy = RpcRetryPolicy(),
) : ChainRpcClient {
    private val log = LoggerFactory.getLogger(javaClass)
    private val http: HttpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build()
    private val current = AtomicInteger(0)
    private val consecutiveFailures = AtomicInteger(0)
    private val ids = AtomicLong()

    init {
        require(endpoints.isNotEmpty() && endpoints.all { it.isNotBlank() }) { "RPC 엔드포인트가 비어 있습니다" }
    }

    /** 지금 쓰는 엔드포인트 순번. 0이 주 엔드포인트다. */
    val activeEndpointIndex: Int get() = current.get()

    override fun blockNumber(): Long = hexToLong(call("eth_blockNumber", emptyList<Any>()).asText())

    override fun block(number: Long): BlockHeader? {
        val result = call("eth_getBlockByNumber", listOf(toHex(number), false))
        if (result.isNull) return null
        return BlockHeader(
            number = hexToLong(result["number"].asText()),
            hash = result["hash"].asText().lowercase(),
            parentHash = result["parentHash"].asText().lowercase(),
        )
    }

    override fun transferLogs(token: String, fromBlock: Long, toBlock: Long): List<TransferLog> {
        val filter = mapOf(
            "address" to token.lowercase(),
            "fromBlock" to toHex(fromBlock),
            "toBlock" to toHex(toBlock),
            "topics" to listOf(TRANSFER_TOPIC),
        )
        return call("eth_getLogs", listOf(filter)).mapNotNull(::parseTransfer)
    }

    private fun parseTransfer(node: JsonNode): TransferLog? {
        val topics = node["topics"]
        // ERC-20 Transfer는 from, to가 인덱스 토픽이고 금액이 data다. 형태가 다르면 건너뛴다.
        if (topics == null || topics.size() != 3) return null
        val data = node["data"].asText().removePrefix("0x")
        if (data.length != 64) return null
        return TransferLog(
            txHash = node["transactionHash"].asText().lowercase(),
            logIndex = hexToLong(node["logIndex"].asText()).toInt(),
            blockNumber = hexToLong(node["blockNumber"].asText()),
            blockHash = node["blockHash"].asText().lowercase(),
            from = topicToAddress(topics[1].asText()),
            to = topicToAddress(topics[2].asText()),
            amount = BigInteger(data, 16),
            removed = node["removed"]?.asBoolean(false) ?: false,
        )
    }

    private fun call(method: String, params: List<Any>): JsonNode {
        var backoff = policy.initialBackoff
        var lastError: Exception? = null
        repeat(policy.maxAttempts) { attempt ->
            val index = current.get()
            try {
                val result = send(endpoints[index], method, params)
                consecutiveFailures.set(0)
                return result
            } catch (e: Exception) {
                if (e is InterruptedException) Thread.currentThread().interrupt()
                lastError = e
                val failures = consecutiveFailures.incrementAndGet()
                log.warn("RPC 호출 실패: endpoint={} method={} attempt={} cause={}", label(index), method, attempt + 1, e.javaClass.simpleName)
                if (failures >= policy.switchAfterFailures && endpoints.size > 1) {
                    val next = (index + 1) % endpoints.size
                    if (current.compareAndSet(index, next)) {
                        consecutiveFailures.set(0)
                        log.warn("RPC 엔드포인트 전환: {} -> {}", label(index), label(next))
                    }
                }
                if (attempt + 1 < policy.maxAttempts) {
                    Thread.sleep(backoff.toMillis())
                    backoff = minOf(backoff.multipliedBy(2), policy.maxBackoff)
                }
            }
        }
        throw ChainRpcException("RPC 호출이 ${policy.maxAttempts}회 실패했습니다: $method", lastError)
    }

    private fun send(url: String, method: String, params: List<Any>): JsonNode {
        val body = mapper.writeValueAsString(mapOf("jsonrpc" to "2.0", "id" to ids.incrementAndGet(), "method" to method, "params" to params))
        val request = HttpRequest.newBuilder(URI.create(url))
            .timeout(policy.requestTimeout)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() !in 200..299) throw ChainRpcException("HTTP ${response.statusCode()}")
        val json = mapper.readTree(response.body())
        json["error"]?.takeIf { !it.isNull }?.let { throw ChainRpcException("JSON-RPC 오류 ${it["code"]}: ${it["message"]?.asText()}") }
        return json["result"] ?: throw ChainRpcException("result가 없는 응답")
    }

    private fun label(index: Int) = if (index == 0) "주" else "보조"

    companion object {
        /** keccak256("Transfer(address,address,uint256)") */
        const val TRANSFER_TOPIC = "0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef"

        fun toHex(n: Long): String = "0x" + java.lang.Long.toHexString(n)

        fun hexToLong(hex: String): Long = java.lang.Long.parseLong(hex.removePrefix("0x"), 16)

        private fun topicToAddress(topic: String): String = "0x" + topic.removePrefix("0x").takeLast(40).lowercase()
    }
}

@Configuration
internal class ChainRpcConfig {
    @Bean
    fun chainRpcClient(properties: StablePgProperties, mapper: ObjectMapper): ChainRpcClient =
        JsonRpcChainClient(listOf(properties.chain.rpcUrl.reveal(), properties.chain.rpcUrlFallback.reveal()), mapper)
}
