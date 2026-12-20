package io.stablepg.common.trace

import io.stablepg.common.Ulid
import org.slf4j.MDC
import org.springframework.boot.task.ThreadPoolTaskSchedulerCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.method.HandlerMethod
import org.springframework.web.servlet.HandlerInterceptor
import org.springframework.web.servlet.HandlerMapping
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse

/**
 * 로그에 붙는 추적 ID와 결제 키(NFR-16). 로그 형식은 `LEVEL [추적 ID] [결제 키]`다.
 *
 * - API 요청: 요청마다 새 추적 ID([TraceIdFilter]). 응답 헤더와 같다.
 * - 스캐너, 워커, 배치: 실행마다 새 추적 ID([newTrace]).
 * - 컨슈머: 이벤트의 eventId. 이벤트를 기록한 쪽도 eventId를 로그에 남기므로, 기록한 실행의 추적 ID와 이어진다.
 *
 * 한 결제의 전체 경로는 결제 키로, 한 실행 안의 일은 추적 ID로 찾는다.
 * 스레드를 다시 쓰므로 모든 범위는 끝날 때 이전 값으로 되돌린다.
 */
object LogContext {
    const val TRACE_ID = "traceId"
    const val PAYMENT_KEY = "paymentKey"

    val paymentKey: String? get() = MDC.get(PAYMENT_KEY)

    /** 새 추적 ID로 [block]을 실행한다. 바깥의 결제 키는 이어받지 않는다. */
    fun <T> trace(traceId: String, block: () -> T): T = scoped(mapOf(TRACE_ID to traceId, PAYMENT_KEY to null), block)

    /** [block]의 로그에 결제 키를 붙인다. null이면 바깥 값을 그대로 둔다. */
    fun <T> payment(paymentKey: String?, block: () -> T): T =
        if (paymentKey == null) block() else scoped(mapOf(PAYMENT_KEY to paymentKey), block)

    /** 지금 범위([trace] 또는 API 요청)가 끝날 때까지 결제 키를 붙인다. 처리 도중에 결제를 알게 되는 곳에서 쓴다. */
    fun setPaymentKey(paymentKey: String) = MDC.put(PAYMENT_KEY, paymentKey)

    /** 주기 실행 작업을 실행할 때마다 새 추적 ID로 감싼다. */
    fun newTrace(task: Runnable): Runnable = Runnable { trace(Ulid.next()) { task.run() } }

    /** 다른 스레드에 맡기는 작업이 맡긴 쪽의 추적 ID와 결제 키를 이어받게 한다. */
    fun inherit(task: Runnable): Runnable {
        val captured = mapOf(TRACE_ID to MDC.get(TRACE_ID), PAYMENT_KEY to MDC.get(PAYMENT_KEY))
        return Runnable { scoped(captured) { task.run() } }
    }

    internal fun clear() {
        MDC.remove(TRACE_ID)
        MDC.remove(PAYMENT_KEY)
    }

    private fun <T> scoped(values: Map<String, String?>, block: () -> T): T {
        val previous = listOf(TRACE_ID, PAYMENT_KEY).associateWith { MDC.get(it) }
        values.forEach(::put)
        try {
            return block()
        } finally {
            previous.forEach(::put)
        }
    }

    private fun put(key: String, value: String?) = if (value == null) MDC.remove(key) else MDC.put(key, value)
}

@Configuration(proxyBeanMethods = false)
internal class LogContextConfig : WebMvcConfigurer {

    /** @Scheduled 작업(릴레이, 스캐너, 수집·출금 워커)이 실행마다 새 추적 ID를 갖게 한다. */
    @Bean
    fun tracedScheduling() = ThreadPoolTaskSchedulerCustomizer { it.setTaskDecorator(LogContext::newTrace) }

    /** 경로에 결제 키가 있는 API(결제 조회·취소, 환불, 백오피스 결제)의 로그에 그 값을 붙인다. */
    override fun addInterceptors(registry: InterceptorRegistry) {
        registry.addInterceptor(PaymentKeyInterceptor)
    }
}

private object PaymentKeyInterceptor : HandlerInterceptor {
    /** 결제 키 형식(ULID)만 로그에 넣는다. 요청이 보낸 임의의 값(줄바꿈 등)이 로그 줄을 꾸미지 못하게 한다. */
    private val FORMAT = Regex("[0-9A-HJKMNP-TV-Z]{26}")

    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        if (handler is HandlerMethod) {
            val variables = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE) as? Map<*, *>
            (variables?.get("paymentKey") as? String)?.takeIf(FORMAT::matches)?.let(LogContext::setPaymentKey)
        }
        return true
    }
}
