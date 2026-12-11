package io.stablepg.support

import io.stablepg.payment.SettlementPayment
import org.springframework.batch.item.Chunk
import org.springframework.batch.item.ItemWriter
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 정산 Job 장애 주입. collectPaymentStep의 라이터를 감싸, 테스트가 정한 조건에서 한 번 예외를 던진다.
 * 운영 코드에는 장애 주입 지점을 두지 않는다.
 */
@TestConfiguration
class SettlementFaults {

    /** 이 조건에 맞는 청크를 만나면 예외를 던지고 조건을 지운다. 인자는 (이번 실행의 몇 번째 청크인지, 청크). */
    @Volatile var failWhen: ((Int, Chunk<out SettlementPayment>) -> Boolean)? = null
    val calls = AtomicInteger()

    fun reset() {
        failWhen = null
        calls.set(0)
    }

    fun wrap(delegate: ItemWriter<SettlementPayment>): ItemWriter<SettlementPayment> = ItemWriter { chunk ->
        val n = calls.incrementAndGet()
        val condition = failWhen
        if (condition != null && condition(n, chunk)) {
            failWhen = null
            throw IllegalStateException("정산 수집 장애 주입(테스트): ${n}번째 청크")
        }
        delegate.write(chunk)
    }

    companion object {
        @JvmStatic
        @Bean
        fun settlementFaultWrapper(faults: org.springframework.beans.factory.ObjectProvider<SettlementFaults>): BeanPostProcessor =
            object : BeanPostProcessor {
                @Suppress("UNCHECKED_CAST")
                override fun postProcessAfterInitialization(bean: Any, beanName: String): Any =
                    if (beanName == "scopedTarget.collectPaymentWriter") faults.getObject().wrap(bean as ItemWriter<SettlementPayment>) else bean
            }
    }
}
