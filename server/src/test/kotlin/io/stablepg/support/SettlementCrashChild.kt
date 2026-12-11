package io.stablepg.support

import io.stablepg.batch.BatchJobLauncher
import io.stablepg.batch.BatchTrigger
import org.springframework.batch.item.ItemWriter
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment

/**
 * TC-NFR-09에서 강제 종료할 자식 프로세스 쪽 구성. stablepg.test.crash.settle-date가 있을 때만 켜진다.
 * 기동하면 그 기준일로 settlementJob을 실행하고, 수집 청크마다 잠깐 멈춰 테스트가 실행 도중에 프로세스를 죽일 틈을 만든다.
 */
@Configuration
@ConditionalOnProperty("stablepg.test.crash.settle-date")
class SettlementCrashChild {

    @Bean
    fun crashRunner(launcher: BatchJobLauncher, env: Environment) = ApplicationRunner {
        launcher.launch("settlementJob", env.getRequiredProperty("stablepg.test.crash.settle-date"), BatchTrigger.MANUAL)
    }

    companion object {
        @JvmStatic
        @Bean
        fun slowCollectWriter(env: Environment): BeanPostProcessor = object : BeanPostProcessor {
            @Suppress("UNCHECKED_CAST")
            override fun postProcessAfterInitialization(bean: Any, beanName: String): Any {
                if (beanName != "scopedTarget.collectPaymentWriter") return bean
                val delay = env.getProperty("stablepg.test.crash.write-delay-ms", Long::class.java, 1000L)
                val delegate = bean as ItemWriter<Any>
                return ItemWriter<Any> { chunk ->
                    delegate.write(chunk)
                    Thread.sleep(delay)
                }
            }
        }
    }
}
