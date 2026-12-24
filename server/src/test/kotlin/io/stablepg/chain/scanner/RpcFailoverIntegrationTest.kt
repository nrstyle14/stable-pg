package io.stablepg.chain.scanner

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import io.stablepg.common.Ulid
import io.stablepg.common.config.StablePgProperties
import io.stablepg.chain.sweep.SweepService
import io.stablepg.event.EventRecorder
import io.stablepg.merchant.MerchantService
import io.stablepg.merchant.NewMerchant
import io.stablepg.payment.CreatePaymentCommand
import io.stablepg.payment.DepositAddressDirectory
import io.stablepg.payment.PaymentService
import io.stablepg.support.ChainTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import java.math.BigInteger
import java.net.InetSocketAddress
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class RpcFailoverIntegrationTest : ChainTestSupport() {

    @Autowired lateinit var mapper: ObjectMapper
    @Autowired internal lateinit var store: ScanStore
    @Autowired lateinit var addresses: DepositAddressDirectory
    @Autowired lateinit var sweeps: SweepService
    @Autowired lateinit var events: EventRecorder
    @Autowired lateinit var lag: ScanLagMonitor
    @Autowired lateinit var properties: StablePgProperties
    @Autowired lateinit var clock: Clock
    @Autowired lateinit var transactionManager: PlatformTransactionManager
    @Autowired lateinit var merchants: MerchantService
    @Autowired internal lateinit var payments: PaymentService
    @Autowired lateinit var jdbc: JdbcTemplate

    private val servers = mutableListOf<HttpServer>()
    private val fastPolicy = RpcRetryPolicy(initialBackoff = Duration.ofMillis(10), maxBackoff = Duration.ofMillis(40), switchAfterFailures = 3, maxAttempts = 6)

    @AfterEach
    fun stopServers() = servers.forEach { it.stop(0) }

    @Test
    fun `TC-CHN-07 주 RPC가 오류를 반환하면 재시도 후 보조 엔드포인트로 전환하고 수집을 계속한다`() {
        val primaryHits = AtomicInteger()
        val primary = stub(primaryHits, 500, """{"error":"down"}""")
        val client = JsonRpcChainClient(listOf(primary, anvil.rpcUrl), mapper, fastPolicy)
        val scanner = BlockScanner(client, store, addresses, sweeps, events, lag, properties, clock, transactionManager)

        assertThat(client.blockNumber()).isEqualTo(anvil.blockNumber())
        assertThat(primaryHits.get()).isEqualTo(3)
        assertThat(client.activeEndpointIndex).isEqualTo(1)

        catchUp(scanner)
        val merchant = merchants.register(NewMerchant("RPC 가맹점", 100, "0x" + "a7".repeat(20))).merchant
        val address = payments.create(merchant, Ulid.next(), CreatePaymentCommand("RPC-" + Ulid.next(), BigInteger.TEN)).depositAddress
        val tx = anvil.transfer(token, anvil.funder, address, BigInteger.TEN)
        catchUp(scanner)

        assertThat(jdbc.queryForObject("SELECT status FROM chain_transfer WHERE tx_hash = ?", String::class.java, tx)).isEqualTo("DETECTED")
        assertThat(primaryHits.get()).isEqualTo(3)
    }

    @Test
    fun `TC-CHN-07 JSON-RPC 오류 응답도 실패로 보고 보조 엔드포인트로 전환한다`() {
        val primaryHits = AtomicInteger()
        val primary = stub(primaryHits, 200, """{"jsonrpc":"2.0","id":1,"error":{"code":-32005,"message":"limit exceeded"}}""")
        val client = JsonRpcChainClient(listOf(primary, anvil.rpcUrl), mapper, fastPolicy)

        assertThat(client.block(0)).isNotNull()
        assertThat(primaryHits.get()).isEqualTo(3)
        assertThat(client.activeEndpointIndex).isEqualTo(1)
    }

    @Test
    fun `TC-CHN-07 두 엔드포인트가 모두 실패하면 재시도 한도 뒤 예외를 던진다`() {
        val hitsA = AtomicInteger()
        val hitsB = AtomicInteger()
        val client = JsonRpcChainClient(listOf(stub(hitsA, 503, "{}"), stub(hitsB, 503, "{}")), mapper, fastPolicy)

        assertThatThrownBy { client.blockNumber() }.isInstanceOf(ChainRpcException::class.java)
        assertThat(hitsA.get() + hitsB.get()).isEqualTo(6)
        assertThat(hitsA.get()).isEqualTo(3)
    }

    @Test
    fun `TC-NFR-07 RPC가 모두 끊기면 블록 지연은 멈춰도 스캔 경과 시간 지표는 계속 늘어난다`() {
        val now = AtomicReference(Instant.parse("2026-12-22T00:00:00Z"))
        val ticking = object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId?): Clock = this
            override fun instant(): Instant = now.get()
        }
        val registry = SimpleMeterRegistry()
        val down = JsonRpcChainClient(listOf(stub(AtomicInteger(), 503, "{}"), stub(AtomicInteger(), 503, "{}")), mapper, fastPolicy)
        val live = JsonRpcChainClient(listOf(anvil.rpcUrl), mapper, fastPolicy)
        val monitor = ScanLagMonitor(registry, down, store, properties, ticking)
        val age = { registry.get(ScanLagMonitor.AGE_METRIC).gauge().value() }
        assertThat(age()).isNaN()

        catchUp(BlockScanner(live, store, addresses, sweeps, events, monitor, properties, ticking, transactionManager))
        assertThat(age()).isZero()
        val lagBefore = monitor.lagBlocks()

        val blocked = BlockScanner(down, store, addresses, sweeps, events, monitor, properties, ticking, transactionManager)
        anvil.mine(3)
        now.set(now.get().plusSeconds(90))
        assertThatThrownBy { blocked.scanOnce() }.isInstanceOf(ChainRpcException::class.java)
        assertThatThrownBy { monitor.refresh() }.isInstanceOf(ChainRpcException::class.java)

        assertThat(monitor.lagBlocks()).isEqualTo(lagBefore)
        assertThat(age()).isEqualTo(90.0)

        catchUp(BlockScanner(live, store, addresses, sweeps, events, monitor, properties, ticking, transactionManager))
        assertThat(age()).isZero()
    }

    private fun catchUp(scanner: BlockScanner) {
        repeat(200) { if (scanner.scanOnce() is ScanOutcome.UpToDate) return }
        throw AssertionError("스캐너가 따라잡지 못했습니다")
    }

    private fun stub(hits: AtomicInteger, status: Int, body: String): String {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            hits.incrementAndGet()
            exchange.requestBody.readAllBytes()
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        servers += server
        return "http://127.0.0.1:${server.address.port}"
    }
}
