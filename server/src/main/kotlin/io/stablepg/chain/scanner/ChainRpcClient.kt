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
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** 블록 헤더 중 스캐너가 쓰는 값. 해시는 소문자다. timestamp는 블록 시각이며, 블록 시각 컬럼을 넣기 전에 저장한 블록은 null이다. */
data class BlockHeader(val number: Long, val hash: String, val parentHash: String, val timestamp: Instant?)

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
open class ChainRpcException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** 노드가 응답했지만 요청을 거부했다(JSON-RPC error). 엔드포인트 장애가 아니다. */
class ChainRpcRejectedException(message: String) : ChainRpcException(message)

/** 트랜잭션 영수증 중 워커가 쓰는 값. */
data class TxReceipt(val succeeded: Boolean, val blockNumber: Long)

/** 스캐너(WP-07)와 수집 워커(WP-09)가 쓰는 체인 RPC 인터페이스. 구현은 재시도와 보조 엔드포인트 전환을 맡는다. */
interface ChainRpcClient {
    fun blockNumber(): Long

    /** 블록이 없으면 null. */
    fun block(number: Long): BlockHeader?

    /** token 컨트랙트의 Transfer 로그를 [fromBlock, toBlock] 구간에서 조회한다. */
    fun transferLogs(token: String, fromBlock: Long, toBlock: Long): List<TransferLog>

    // 아래는 수집 워커(WP-09)가 쓴다.

    /** 주소의 코드. 코드가 없으면 "0x". 소문자다. EIP-7702 위임 주소는 0xef0100 뒤에 위임 대상 주소가 붙는다. */
    fun code(address: String): String

    /** 주소의 nonce. pending이면 멤풀에 있는 트랜잭션까지 센다. */
    fun transactionCount(address: String, pending: Boolean): BigInteger

    /** owner의 ERC-20 잔액(최신 블록). */
    fun tokenBalance(token: String, owner: String): BigInteger

    /** 블록 번호 시점의 ERC-20 잔액. 대사가 잔액 조회 시점을 고정할 때 쓴다(설계 9.5의 5번). */
    fun tokenBalanceAt(token: String, owner: String, blockNumber: Long): BigInteger

    /** EIP-1559 수수료 추정값. */
    fun gasFees(): GasFees

    /**
     * 서명된 트랜잭션을 보낸다. 노드가 거부하면 재시도하지 않고 [ChainRpcRejectedException]을 던진다.
     * 이미 받은 트랜잭션이거나 nonce가 지난 경우도 거부로 오므로, 호출자는 [transactionKnown]으로 확인한다.
     */
    fun sendRawTransaction(rawTransaction: String)

    /** from이 to에 data를 보낼 때의 가스 추정값. 실행이 되돌려지면 재시도하지 않고 [ChainRpcRejectedException]을 던진다. */
    fun estimateGas(from: String, to: String, data: String): BigInteger

    /** 노드가 이 트랜잭션을 알고 있는지(멤풀이나 블록에 있는지). */
    fun transactionKnown(txHash: String): Boolean

    /** 영수증의 성공 여부. 아직 블록에 들어가지 않았으면 null. */
    fun receiptSucceeded(txHash: String): Boolean? = receipt(txHash)?.succeeded

    /** 영수증. 아직 블록에 들어가지 않았으면 null. */
    fun receipt(txHash: String): TxReceipt?
}

/** EIP-1559 수수료. 단위는 wei다. */
data class GasFees(val maxPriorityFeePerGas: BigInteger, val maxFeePerGas: BigInteger)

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
            timestamp = Instant.ofEpochSecond(hexToLong(result["timestamp"].asText())),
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

    override fun code(address: String): String = call("eth_getCode", listOf(address.lowercase(), "latest")).asText().lowercase()

    override fun transactionCount(address: String, pending: Boolean): BigInteger =
        hexToBig(call("eth_getTransactionCount", listOf(address.lowercase(), if (pending) "pending" else "latest")).asText())

    override fun tokenBalance(token: String, owner: String): BigInteger = balanceOf(token, owner, "latest")

    override fun tokenBalanceAt(token: String, owner: String, blockNumber: Long): BigInteger {
        require(blockNumber >= 0) { "블록 번호는 음수일 수 없습니다" }
        return balanceOf(token, owner, toHex(blockNumber))
    }

    private fun balanceOf(token: String, owner: String, block: String): BigInteger {
        val data = BALANCE_OF_SELECTOR + owner.lowercase().removePrefix("0x").padStart(64, '0')
        val result = call("eth_call", listOf(mapOf("to" to token.lowercase(), "data" to data), block)).asText().removePrefix("0x")
        return if (result.isEmpty()) BigInteger.ZERO else BigInteger(result, 16)
    }

    /** 최대 수수료는 최신 블록 기본 수수료의 두 배에 우선 수수료를 더한 값이다. 기본 수수료가 두 배로 올라도 블록에 들어간다. */
    override fun gasFees(): GasFees {
        val priority = hexToBig(call("eth_maxPriorityFeePerGas", emptyList<Any>()).asText())
        val baseFee = call("eth_getBlockByNumber", listOf("latest", false))["baseFeePerGas"]?.asText()?.let(::hexToBig) ?: BigInteger.ZERO
        return GasFees(priority, baseFee.shiftLeft(1) + priority)
    }

    override fun sendRawTransaction(rawTransaction: String) {
        call("eth_sendRawTransaction", listOf(rawTransaction), retryOnRejection = false)
    }

    override fun estimateGas(from: String, to: String, data: String): BigInteger =
        hexToBig(call("eth_estimateGas", listOf(mapOf("from" to from.lowercase(), "to" to to.lowercase(), "data" to data)), retryOnRejection = false).asText())

    override fun transactionKnown(txHash: String): Boolean = !call("eth_getTransactionByHash", listOf(txHash.lowercase())).isNull

    override fun receipt(txHash: String): TxReceipt? {
        val receipt = call("eth_getTransactionReceipt", listOf(txHash.lowercase()))
        if (receipt.isNull) return null
        return TxReceipt(receipt["status"]?.asText() == "0x1", hexToLong(receipt["blockNumber"].asText()))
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

    /**
     * [retryOnRejection]이 false면 노드의 거부 응답(JSON-RPC error)은 재시도하지 않고 바로 던지며,
     * 엔드포인트 장애로 세지도 않는다. 트랜잭션 전송처럼 다시 보내도 결과가 같은 거부에 쓴다.
     */
    private fun call(method: String, params: List<Any>, retryOnRejection: Boolean = true): JsonNode {
        var backoff = policy.initialBackoff
        var lastError: Exception? = null
        repeat(policy.maxAttempts) { attempt ->
            val index = current.get()
            try {
                val result = send(endpoints[index], method, params)
                consecutiveFailures.set(0)
                return result
            } catch (e: ChainRpcRejectedException) {
                if (!retryOnRejection) {
                    consecutiveFailures.set(0)
                    throw e
                }
                lastError = e
                onFailure(index, method, attempt, e)
                if (attempt + 1 < policy.maxAttempts) {
                    Thread.sleep(backoff.toMillis())
                    backoff = minOf(backoff.multipliedBy(2), policy.maxBackoff)
                }
            } catch (e: Exception) {
                if (e is InterruptedException) Thread.currentThread().interrupt()
                lastError = e
                onFailure(index, method, attempt, e)
                if (attempt + 1 < policy.maxAttempts) {
                    Thread.sleep(backoff.toMillis())
                    backoff = minOf(backoff.multipliedBy(2), policy.maxBackoff)
                }
            }
        }
        throw ChainRpcException("RPC 호출이 ${policy.maxAttempts}회 실패했습니다: $method", lastError)
    }

    private fun onFailure(index: Int, method: String, attempt: Int, e: Exception) {
        val failures = consecutiveFailures.incrementAndGet()
        log.warn("RPC 호출 실패: endpoint={} method={} attempt={} cause={}", label(index), method, attempt + 1, e.javaClass.simpleName)
        if (failures >= policy.switchAfterFailures && endpoints.size > 1) {
            val next = (index + 1) % endpoints.size
            if (current.compareAndSet(index, next)) {
                consecutiveFailures.set(0)
                log.warn("RPC 엔드포인트 전환: {} -> {}", label(index), label(next))
            }
        }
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
        json["error"]?.takeIf { !it.isNull }?.let { throw ChainRpcRejectedException("JSON-RPC 오류 ${it["code"]}: ${it["message"]?.asText()}") }
        return json["result"] ?: throw ChainRpcException("result가 없는 응답")
    }

    private fun label(index: Int) = if (index == 0) "주" else "보조"

    companion object {
        /** keccak256("Transfer(address,address,uint256)") */
        const val TRANSFER_TOPIC = "0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef"

        fun toHex(n: Long): String = "0x" + java.lang.Long.toHexString(n)

        fun hexToLong(hex: String): Long = java.lang.Long.parseLong(hex.removePrefix("0x"), 16)

        fun hexToBig(hex: String): BigInteger = hex.removePrefix("0x").let { if (it.isEmpty()) BigInteger.ZERO else BigInteger(it, 16) }

        /** balanceOf(address) */
        private const val BALANCE_OF_SELECTOR = "0x70a08231"

        private fun topicToAddress(topic: String): String = "0x" + topic.removePrefix("0x").takeLast(40).lowercase()
    }
}

@Configuration
internal class ChainRpcConfig {
    @Bean
    fun chainRpcClient(properties: StablePgProperties, mapper: ObjectMapper): ChainRpcClient =
        JsonRpcChainClient(listOf(properties.chain.rpcUrl.reveal(), properties.chain.rpcUrlFallback.reveal()), mapper)
}
