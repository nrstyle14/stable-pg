package io.stablepg.merchant

import org.springframework.context.annotation.Configuration
import org.springframework.core.MethodParameter
import org.springframework.web.bind.support.WebDataBinderFactory
import org.springframework.web.context.request.NativeWebRequest
import org.springframework.web.context.request.RequestAttributes
import org.springframework.web.method.support.HandlerMethodArgumentResolver
import org.springframework.web.method.support.ModelAndViewContainer
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

/**
 * 가맹점 API 컨트롤러가 [MerchantView] 타입 인자로 인증된 가맹점을 받게 한다.
 * 서명 검증 필터가 통과시킨 요청에만 값이 있다. 없으면 필터가 적용되지 않은 경로이므로 오류로 본다.
 */
internal class AuthenticatedMerchantResolver : HandlerMethodArgumentResolver {
    override fun supportsParameter(parameter: MethodParameter): Boolean = parameter.parameterType == MerchantView::class.java

    override fun resolveArgument(
        parameter: MethodParameter,
        mavContainer: ModelAndViewContainer?,
        webRequest: NativeWebRequest,
        binderFactory: WebDataBinderFactory?,
    ): MerchantView =
        webRequest.getAttribute(ApiSignatureFilter.AUTHENTICATED_MERCHANT, RequestAttributes.SCOPE_REQUEST) as? MerchantView
            ?: throw IllegalStateException("인증된 가맹점이 없습니다. 가맹점 API 경로(/api/v1)인지 확인하세요")
}

@Configuration(proxyBeanMethods = false)
internal class AuthenticatedMerchantConfig : WebMvcConfigurer {
    override fun addArgumentResolvers(resolvers: MutableList<HandlerMethodArgumentResolver>) {
        resolvers.add(AuthenticatedMerchantResolver())
    }
}
