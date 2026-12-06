package io.stablepg.common.trace

import io.stablepg.common.Ulid
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter

/**
 * 모든 요청에 추적 ID를 새로 부여한다. 응답 헤더와 로그(MDC)에 같은 값을 넣고,
 * 요청이 끝나면 메서드, 경로, 상태, 처리 시간을 한 줄로 남긴다.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class TraceIdFilter : OncePerRequestFilter() {

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        val traceId = Ulid.next()
        MDC.put(MDC_KEY, traceId)
        response.setHeader(HEADER, traceId)
        val startedAt = System.nanoTime()
        try {
            filterChain.doFilter(request, response)
        } finally {
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
            log.info("{} {} {} {}ms", request.method, request.requestURI, response.status, elapsedMs)
            MDC.remove(MDC_KEY)
        }
    }

    companion object {
        const val HEADER = "X-Trace-Id"
        const val MDC_KEY = "traceId"
        private val log = LoggerFactory.getLogger(TraceIdFilter::class.java)

        fun current(): String? = MDC.get(MDC_KEY)
    }
}
