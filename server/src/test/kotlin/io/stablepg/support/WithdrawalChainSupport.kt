package io.stablepg.support

import io.stablepg.chain.scanner.BlockScanner
import io.stablepg.chain.scanner.ChainRpcClient
import io.stablepg.chain.scanner.ChainRpcException
import io.stablepg.chain.scanner.ChainTransferService
import io.stablepg.chain.scanner.ScanOutcome
import io.stablepg.chain.withdrawal.VaultNonceStore
import io.stablepg.chain.withdrawal.VaultWallet
import io.stablepg.chain.withdrawal.WithdrawalService
import io.stablepg.chain.withdrawal.WithdrawalSourceHandlers
import io.stablepg.chain.withdrawal.WithdrawalStore
import io.stablepg.chain.withdrawal.WithdrawalWorker
import io.stablepg.common.config.StablePgProperties
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.web3j.crypto.Hash
import org.web3j.crypto.Keys
import org.web3j.utils.Numeric
import java.math.BigInteger

/**
 * 출금 워커를 직접 돌리는 체인 테스트 기반. 워커는 테스트마다 새로 만든다.
 * 다른 테스트가 수탁 지갑 nonce를 움직였어도 새 워커가 기동 시 한 번 체인 값으로 맞추기 때문이다. 재기동도 이것으로 흉내 낸다.
 */
abstract class WithdrawalChainSupport : ChainTestSupport() {

    @Autowired lateinit var scanner: BlockScanner
    @Autowired lateinit var withdrawals: WithdrawalService
    @Autowired internal lateinit var withdrawalStore: WithdrawalStore
    @Autowired internal lateinit var nonces: VaultNonceStore
    @Autowired internal lateinit var wallet: VaultWallet
    @Autowired internal lateinit var handlers: WithdrawalSourceHandlers
    @Autowired lateinit var transfers: ChainTransferService
    @Autowired lateinit var rpc: ChainRpcClient
    @Autowired lateinit var properties: StablePgProperties
    @Autowired lateinit var transactionManager: PlatformTransactionManager
    @Autowired lateinit var jdbc: JdbcTemplate

    /**
     * 다른 테스트가 남긴 출금은 이 테스트의 검증 대상이 아니다. 그대로 두면 워커가 먼저 보내 이 테스트가 넣은 수탁 지갑 잔액을 쓴다.
     * 어떤 테스트가 먼저 도는지는 빌드마다 다를 수 있다.
     */
    @BeforeEach
    fun closeLeftoverWithdrawals() {
        jdbc.update("UPDATE withdrawal SET status = 'FAILED' WHERE status IN ('REQUESTED', 'SIGNED', 'SENT')")
    }

    internal fun newWorker(client: ChainRpcClient = rpc) =
        WithdrawalWorker(withdrawalStore, nonces, wallet, handlers, transfers, client, properties, transactionManager)

    /** 트랜잭션 전송만 닿지 않는 RPC. 서명을 저장한 뒤 보내기 전에 중단된 상황을 만든다. */
    fun unreachable(): ChainRpcClient = object : ChainRpcClient by rpc {
        override fun sendRawTransaction(rawTransaction: String) = throw ChainRpcException("전송 직전 중단")
    }

    fun <T> tx(block: () -> T): T = TransactionTemplate(transactionManager).execute { block() }!!

    fun fundVault(amount: Long) = anvil.mint(token, vault, BigInteger.valueOf(amount))

    /** 남은 출금이 모두 확정·실패될 때까지 블록을 쌓고 스캔한다. */
    fun settleAll(worker: WithdrawalWorker) {
        repeat(10) {
            worker.runOnce()
            anvil.mine(CONFIRMATIONS)
            catchUp()
            worker.runOnce()
            val open = jdbc.queryForObject("SELECT COUNT(*) FROM withdrawal WHERE status IN ('SIGNED', 'SENT')", Int::class.java)!!
            if (open == 0) return
        }
        throw AssertionError("출금이 확정되지 않았습니다")
    }

    fun catchUp() {
        repeat(200) { if (scanner.scanOnce() is ScanOutcome.UpToDate) return }
        throw AssertionError("스캐너가 따라잡지 못했습니다")
    }

    /**
     * 수탁 지갑의 토큰 잔액을 잠시 0으로 만든 채 [block]을 실행하고 되돌린다. 서명해 둔 출금이 블록 안에서 되돌려지게 할 때 쓴다.
     * TestToken의 balanceOf는 저장소 1번 슬롯의 매핑이다(totalSupply가 0번).
     */
    fun <T> withEmptyVault(block: () -> T): T {
        val slot = Numeric.toHexString(Hash.sha3(Numeric.hexStringToByteArray(AnvilNode.word(vault) + AnvilNode.word(BigInteger.ONE))))
        val saved = anvil.rpc("eth_getStorageAt", token, slot, "latest").asText()
        anvil.rpc("anvil_setStorageAt", token, slot, "0x" + "0".repeat(64))
        try {
            return block()
        } finally {
            anvil.rpc("anvil_setStorageAt", token, slot, saved)
            anvil.mine(1)
        }
    }

    fun withdrawalTransfers(to: String): Int = jdbc.queryForObject(
        "SELECT COUNT(*) FROM chain_transfer WHERE direction = 'WITHDRAWAL' AND to_address = ? AND status = 'CONFIRMED'", Int::class.java, to,
    )!!

    fun randomAddress(): String = "0x" + Keys.getAddress(Keys.createEcKeyPair()).lowercase()
}
