package io.stablepg.support

import io.stablepg.chain.scanner.ChainReconService
import io.stablepg.chain.scanner.ChainRpcClient
import io.stablepg.reconciliation.MismatchService
import io.stablepg.reconciliation.NewMismatch
import io.stablepg.reconciliation.RegisteredMismatch
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import java.math.BigInteger

/**
 * 대사 테스트의 장애 주입. 운영 코드에는 주입 지점이 없고, 빈을 감싸서만 바꾼다.
 * - [skipRealtime]: 실시간 경로(payment-matcher)의 불일치 등록을 건너뛴다. 대사 배치의 등록(reconRunId가 있는 호출)은 그대로 둔다.
 *   건너뛴 등록은 created=false로 돌려줘 SUSPENSE_RECEIVED도 남지 않는다.
 * - [scannedBlock]: 스캐너 커서 대신 쓸 고정 블록. 체인 없는 통합 테스트용이다.
 * - [balanceAt]: 고정 블록의 온체인 잔액 대신 쓸 값. 체인 없는 통합 테스트용이다.
 */
@TestConfiguration
class ReconFaults {
    companion object {
        @Volatile var skipRealtime = false
        @Volatile var scannedBlock: Long? = null
        @Volatile var balanceAt: ((owner: String, block: Long) -> BigInteger)? = null

        fun reset() {
            skipRealtime = false
            scannedBlock = null
            balanceAt = null
        }

        @JvmStatic
        @Bean
        fun reconFaultWrapper(): BeanPostProcessor = object : BeanPostProcessor {
            override fun postProcessAfterInitialization(bean: Any, beanName: String): Any = when {
                bean is MismatchService && beanName == "jdbcMismatchService" -> object : MismatchService by bean {
                    override fun open(mismatch: NewMismatch, reconRunId: Long?): RegisteredMismatch =
                        if (skipRealtime && reconRunId == null) RegisteredMismatch(-1, created = false) else bean.open(mismatch, reconRunId)
                }
                bean is ChainReconService && beanName == "jdbcChainReconService" -> object : ChainReconService by bean {
                    override fun scannedBlock(): Long? = scannedBlock ?: bean.scannedBlock()
                }
                bean is ChainRpcClient && beanName == "chainRpcClient" -> object : ChainRpcClient by bean {
                    override fun tokenBalanceAt(token: String, owner: String, blockNumber: Long): BigInteger =
                        balanceAt?.invoke(owner, blockNumber) ?: bean.tokenBalanceAt(token, owner, blockNumber)
                }
                else -> bean
            }
        }
    }
}
