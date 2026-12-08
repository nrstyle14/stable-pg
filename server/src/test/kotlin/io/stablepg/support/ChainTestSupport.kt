package io.stablepg.support

import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

/**
 * 체인 테스트 기반. 로컬 EVM 노드(anvil)를 띄우고 테스트용 ERC-20을 배포한 뒤,
 * 애플리케이션의 RPC 엔드포인트와 토큰 주소를 그 노드로 바꾼다.
 * 컨펌 수는 3, 한 번에 읽는 블록 수는 5로 줄여 여러 구간에 걸친 수집도 확인한다.
 */
abstract class ChainTestSupport : IntegrationTestSupport() {
    companion object {
        const val CONFIRMATIONS = 3
        const val SCAN_BATCH_BLOCKS = 5

        val anvil: AnvilNode = AnvilNode.start()

        /** contracts/src/TestToken.sol을 컴파일한 바이트코드. 만드는 방법은 contracts/README.md에 있다. */
        val token: String = anvil.deploy(
            ChainTestSupport::class.java.getResource("/chain/TestToken.bin")!!.readText(),
        )

        @JvmStatic
        @DynamicPropertySource
        fun chainProperties(registry: DynamicPropertyRegistry) {
            registry.add("stablepg.chain.id") { anvil.chainId }
            registry.add("stablepg.chain.rpc-url") { anvil.rpcUrl }
            registry.add("stablepg.chain.rpc-url-fallback") { anvil.rpcUrl }
            registry.add("stablepg.chain.confirmations") { CONFIRMATIONS }
            registry.add("stablepg.chain.scan-batch-blocks") { SCAN_BATCH_BLOCKS }
            registry.add("stablepg.token.address") { token }
            registry.add("stablepg.consumers.auto-startup") { true }
        }
    }
}
