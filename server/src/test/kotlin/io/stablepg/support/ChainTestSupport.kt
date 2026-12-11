package io.stablepg.support

import org.apache.kafka.clients.admin.AdminClient
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.OffsetSpec
import org.apache.kafka.common.TopicPartition
import org.springframework.context.annotation.Import
import org.springframework.test.context.DynamicPropertyRegistry
import java.time.Duration
import org.springframework.test.context.DynamicPropertySource

/**
 * 체인 테스트 기반. 로컬 EVM 노드(anvil)를 띄우고 테스트용 ERC-20을 배포한 뒤,
 * 애플리케이션의 RPC 엔드포인트와 토큰 주소를 그 노드로 바꾼다.
 * 컨펌 수는 3, 한 번에 읽는 블록 수는 5로 줄여 여러 구간에 걸친 수집도 확인한다.
 * 수집 컨트랙트도 배포하고 릴레이어와 수탁 지갑에 가스비용 ETH를 넣는다.
 * 출금 원천 처리기는 테스트용 [TestWithdrawalSourceHandler]를 쓴다. 모든 체인 테스트가 같은 컨텍스트를 쓰도록 여기서 등록한다.
 */
@Import(TestWithdrawalSourceHandler::class)
abstract class ChainTestSupport : IntegrationTestSupport() {
    companion object {
        const val CONFIRMATIONS = 3
        const val SCAN_BATCH_BLOCKS = 5

        val anvil: AnvilNode = AnvilNode.start()

        /** contracts/src/TestToken.sol을 컴파일한 바이트코드. 만드는 방법은 contracts/README.md에 있다. */
        val token: String = anvil.deploy(
            ChainTestSupport::class.java.getResource("/chain/TestToken.bin")!!.readText(),
        )

        /** 체인 테스트의 수탁 지갑. 키는 [TestKeys]가 실행마다 만든다. */
        val vault: String = TestKeys.vaultAddress

        /** contracts/src/SweepDelegate.sol. 수탁 지갑과 릴레이어를 생성자 인자로 고정해 배포한다. */
        val sweepDelegate: String = anvil.deploy(
            ChainTestSupport::class.java.getResource("/chain/SweepDelegate.bin")!!.readText().trim() +
                AnvilNode.word(vault) + AnvilNode.word(TestKeys.relayerAddress),
        )

        init {
            // 릴레이어가 수집 가스비를 낸다. 입금 주소에는 ETH를 넣지 않는다(CHN-11).
            anvil.rpc("anvil_setBalance", TestKeys.relayerAddress, "0x56bc75e2d63100000")
            // 수탁 지갑은 출금 가스비를 낸다.
            anvil.rpc("anvil_setBalance", TestKeys.vaultAddress, "0x56bc75e2d63100000")
        }

        @JvmStatic
        @DynamicPropertySource
        fun chainProperties(registry: DynamicPropertyRegistry) {
            registry.add("stablepg.chain.id") { anvil.chainId }
            registry.add("stablepg.chain.rpc-url") { anvil.rpcUrl }
            registry.add("stablepg.chain.rpc-url-fallback") { anvil.rpcUrl }
            registry.add("stablepg.chain.confirmations") { CONFIRMATIONS }
            registry.add("stablepg.chain.scan-batch-blocks") { SCAN_BATCH_BLOCKS }
            registry.add("stablepg.token.address") { token }
            registry.add("stablepg.sweep.delegate-address") { sweepDelegate }
            registry.add("stablepg.consumers.auto-startup") { true }
        }
    }

    /** 컨슈머 그룹이 주어진 토픽의 모든 파티션을 끝까지 처리하고 오프셋을 커밋할 때까지 기다린다. */
    protected fun awaitConsumerIdle(group: String, vararg topics: String, timeout: Duration = Duration.ofSeconds(60)) {
        AdminClient.create(mapOf(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to kafka.bootstrapServers)).use { admin ->
            val partitions = admin.describeTopics(topics.toList()).allTopicNames().get().values
                .flatMap { d -> d.partitions().map { TopicPartition(d.name(), it.partition()) } }
            val ends = admin.listOffsets(partitions.associateWith { OffsetSpec.latest() }).all().get().mapValues { it.value.offset() }
            val deadline = System.nanoTime() + timeout.toNanos()
            while (System.nanoTime() < deadline) {
                val committed = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get()
                if (partitions.all { tp -> (ends[tp] ?: 0L) == 0L || (committed[tp]?.offset() ?: -1L) >= ends.getValue(tp) }) return
                Thread.sleep(200)
            }
            throw AssertionError("$group 이(가) 시간 안에 처리하지 못했습니다")
        }
    }
}
