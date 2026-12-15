package io.stablepg.admin

import io.stablepg.common.error.ErrorCode
import io.stablepg.common.error.StablePgException
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.context.annotation.Configuration
import org.springframework.core.MethodParameter
import org.springframework.web.bind.support.WebDataBinderFactory
import org.springframework.web.context.request.NativeWebRequest
import org.springframework.web.context.request.RequestAttributes
import org.springframework.web.method.HandlerMethod
import org.springframework.web.method.support.HandlerMethodArgumentResolver
import org.springframework.web.method.support.ModelAndViewContainer
import org.springframework.web.servlet.HandlerInterceptor
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

/**
 * 백오피스 엔드포인트가 요구하는 역할(설계 6.4의 권한 열). 클래스나 메서드에 붙인다. 메서드의 값이 우선한다.
 * 붙지 않은 /admin/v1 엔드포인트는 로그인만 하면 부를 수 있다. 로그인 엔드포인트만 [AdminPublic]으로 토큰 없이 연다.
 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class AdminAccess(val role: AdminRole)

@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class AdminPublic

/** /admin/v1 아래 요청의 토큰과 역할을 확인한다. 미로그인·만료 토큰과 없어진 계정은 401, 역할 부족은 403이다(TC-ADM-01). */
internal class AdminAuthInterceptor(private val tokens: AdminTokenService, private val accounts: AdminAccountService) : HandlerInterceptor {
    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        if (handler !is HandlerMethod) return true
        if (handler.hasMethodAnnotation(AdminPublic::class.java)) return true
        val header = request.getHeader("Authorization")
        val token = header?.takeIf { it.startsWith(BEARER, ignoreCase = true) }?.substring(BEARER.length)?.trim()
        val principal = token?.let(tokens::verify)?.let { accounts.current(it.id) }
            ?: throw StablePgException(ErrorCode.UNAUTHORIZED, ErrorCode.UNAUTHORIZED.defaultMessage)
        val required = handler.getMethodAnnotation(AdminAccess::class.java)?.role
            ?: handler.beanType.getAnnotation(AdminAccess::class.java)?.role
        if (required != null && !principal.role.covers(required)) {
            throw StablePgException(ErrorCode.FORBIDDEN, ErrorCode.FORBIDDEN.defaultMessage)
        }
        request.setAttribute(PRINCIPAL, principal)
        return true
    }

    companion object {
        const val PRINCIPAL = "stablepg.admin.principal"
        private const val BEARER = "Bearer "
    }
}

/** 백오피스 컨트롤러가 [AdminPrincipal] 타입 인자로 로그인한 사용자를 받게 한다. */
internal class AdminPrincipalResolver : HandlerMethodArgumentResolver {
    override fun supportsParameter(parameter: MethodParameter): Boolean = parameter.parameterType == AdminPrincipal::class.java

    override fun resolveArgument(
        parameter: MethodParameter,
        mavContainer: ModelAndViewContainer?,
        webRequest: NativeWebRequest,
        binderFactory: WebDataBinderFactory?,
    ): AdminPrincipal =
        webRequest.getAttribute(AdminAuthInterceptor.PRINCIPAL, RequestAttributes.SCOPE_REQUEST) as? AdminPrincipal
            ?: throw StablePgException(ErrorCode.UNAUTHORIZED, ErrorCode.UNAUTHORIZED.defaultMessage)
}

@Configuration(proxyBeanMethods = false)
internal class AdminWebConfig(private val tokens: AdminTokenService, private val accounts: AdminAccountService) : WebMvcConfigurer {
    override fun addInterceptors(registry: InterceptorRegistry) {
        registry.addInterceptor(AdminAuthInterceptor(tokens, accounts)).addPathPatterns("/admin/v1/**")
    }

    override fun addArgumentResolvers(resolvers: MutableList<HandlerMethodArgumentResolver>) {
        resolvers.add(AdminPrincipalResolver())
    }
}
