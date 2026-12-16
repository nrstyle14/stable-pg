package io.stablepg.merchant

import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException
import java.net.UnknownHostException

/** 웹훅을 보낼 수 없는 주소. 메시지에 주소를 넣지 않는다. */
class BlockedWebhookUrlException(message: String) : RuntimeException(message)

/**
 * 웹훅 주소 규칙. 서버가 내부망으로 요청을 보내는 데 쓰이지 않게 https와 공인 주소만 허용한다.
 *
 * - 등록할 때([problem]): 형식, https, IP로 적은 내부 주소와 localhost를 검사한다. 트랜잭션 안에서 부르므로 DNS는 조회하지 않는다.
 * - 보내기 직전([checkDestination]): 이름을 조회해 나온 주소가 하나라도 내부 주소면 막는다.
 *
 * 조회한 주소로 연결을 고정하지는 않는다. 검사와 연결 사이에 DNS 응답이 바뀌는 경우는 배포 구성의 외부 전송 통제로 막아야 한다(WP-24).
 * WEBHOOK_ALLOW_INTERNAL_URL=true면 http와 내부 주소도 허용한다. 로컬 개발과 테스트에서만 켠다.
 */
@Component
class WebhookUrlPolicy internal constructor(
    private val allowInternal: Boolean,
    private val resolve: (String) -> Array<InetAddress>,
) {
    @Autowired
    constructor(@Value("\${stablepg.webhook.allow-internal-url}") allowInternal: Boolean) : this(allowInternal, InetAddress::getAllByName)

    /** 등록할 수 없는 주소면 이유를, 괜찮으면 null을 돌려준다. */
    fun problem(url: String): String? {
        if (url.length > MAX_LENGTH) return "${MAX_LENGTH}자 이하여야 합니다"
        val uri = try {
            URI(url)
        } catch (e: URISyntaxException) {
            return "URL 형식이 올바르지 않습니다"
        }
        val host = uri.host ?: return "URL 형식이 올바르지 않습니다"
        val scheme = uri.scheme.lowercase()
        if (scheme != "https" && !(allowInternal && scheme == "http")) return "https 주소여야 합니다"
        if (allowInternal) return null
        val name = host.lowercase().trimEnd('.')
        if (name == "localhost" || name.endsWith(".localhost")) return INTERNAL
        if (isIpLiteral(name)) {
            val address = try {
                InetAddress.getByName(name)
            } catch (e: UnknownHostException) {
                return "URL 형식이 올바르지 않습니다"
            }
            if (isInternal(address)) return INTERNAL
        }
        return null
    }

    /** 보내도 되는 주소인지 이름을 조회해 확인한다. 트랜잭션 밖에서 부른다. */
    fun checkDestination(url: String) {
        problem(url)?.let { throw BlockedWebhookUrlException(it) }
        if (allowInternal) return
        if (resolve(URI(url).host).any(::isInternal)) throw BlockedWebhookUrlException(INTERNAL)
    }

    companion object {
        private const val MAX_LENGTH = 500
        private const val INTERNAL = "내부 주소는 쓸 수 없습니다"

        /** 숫자와 점으로만 된 이름과 대괄호로 감싼 IPv6. 이런 이름은 DNS를 조회하지 않고 해석된다. */
        private fun isIpLiteral(host: String): Boolean = host.startsWith("[") || host.all { it.isDigit() || it == '.' }

        /** 공인 주소가 아니면 true. IPv4를 품은 IPv6(::ffff:0:0/96)는 Java가 IPv4로 바꿔 준다. */
        internal fun isInternal(address: InetAddress): Boolean {
            if (address.isLoopbackAddress || address.isAnyLocalAddress || address.isLinkLocalAddress ||
                address.isSiteLocalAddress || address.isMulticastAddress
            ) return true
            val b = address.address.map { it.toInt() and 0xff }
            return if (address is Inet4Address) {
                b[0] == 0 || // 0.0.0.0/8
                    (b[0] == 100 && b[1] in 64..127) || // 100.64.0.0/10 통신사 공유 대역
                    (b[0] == 192 && b[1] == 0 && b[2] == 0) || // 192.0.0.0/24
                    (b[0] == 198 && b[1] in 18..19) || // 198.18.0.0/15 성능 시험용
                    b[0] >= 240 // 예약, 브로드캐스트
            } else {
                // 공인 IPv6는 2000::/3뿐이다. fc00::/7과 NAT64(64:ff9b::/96)가 여기서 걸린다. 2002::/16(6to4)은 IPv4를 품으므로 막는다.
                b[0] !in 0x20..0x3f || (b[0] == 0x20 && b[1] == 0x02)
            }
        }
    }
}
