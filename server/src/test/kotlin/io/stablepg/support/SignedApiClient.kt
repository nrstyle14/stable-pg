package io.stablepg.support

import io.stablepg.merchant.ApiSignatureFilter
import io.stablepg.merchant.IssuedCredentials
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.http.RequestEntity
import org.springframework.http.ResponseEntity
import java.net.URI
import java.time.Instant
import java.util.HexFormat

/** 가맹점 자격 증명으로 서명한 요청을 보내는 테스트용 클라이언트. 설계 6.1의 서명 규칙을 그대로 따른다. */
class SignedApiClient(private val rest: TestRestTemplate, private val credentials: IssuedCredentials) {

    fun get(pathWithQuery: String): ResponseEntity<String> = send(HttpMethod.GET, pathWithQuery, null, emptyMap())

    fun post(pathWithQuery: String, body: String?, headers: Map<String, String> = emptyMap()): ResponseEntity<String> =
        send(HttpMethod.POST, pathWithQuery, body, headers)

    private fun send(method: HttpMethod, pathWithQuery: String, body: String?, extra: Map<String, String>): ResponseEntity<String> {
        val timestamp = Instant.now().epochSecond.toString()
        val bytes = body?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        val signature = ApiSignatureFilter.sign(
            credentials.signingSecret.toByteArray(Charsets.UTF_8),
            timestamp,
            method.name(),
            pathWithQuery,
            bytes,
        )
        val headers = HttpHeaders().apply {
            set(ApiSignatureFilter.HEADER_API_KEY, credentials.apiKey)
            set(ApiSignatureFilter.HEADER_TIMESTAMP, timestamp)
            set(ApiSignatureFilter.HEADER_SIGNATURE, HexFormat.of().formatHex(signature))
            if (body != null) contentType = MediaType.APPLICATION_JSON
            extra.forEach { (k, v) -> set(k, v) }
        }
        val uri = URI.create(rest.rootUri + pathWithQuery)
        val request = if (body == null) RequestEntity<Void>(headers, method, uri) else RequestEntity(bytes, headers, method, uri)
        return rest.exchange(request, String::class.java)
    }
}
