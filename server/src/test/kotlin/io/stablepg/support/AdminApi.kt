package io.stablepg.support

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.stablepg.admin.AdminAccountService
import io.stablepg.admin.AdminRole
import io.stablepg.common.Ulid
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.http.RequestEntity
import org.springframework.http.ResponseEntity
import java.net.URI

/**
 * 백오피스 API 테스트 클라이언트. 계정은 테스트마다 새로 만들고, 비밀번호는 실행마다 무작위로 만든다.
 * 토큰 없이 부르려면 token을 null로 준다.
 */
class AdminApi(private val rest: TestRestTemplate, private val accounts: AdminAccountService) {
    private val json = jacksonObjectMapper()

    data class Session(val id: Long, val loginId: String, val token: String)

    fun newAdmin(role: AdminRole): Session {
        val loginId = "${role.name.lowercase()}-${Ulid.next().lowercase()}"
        val password = "pw-" + Ulid.next()
        val admin = accounts.create(loginId, password.toCharArray(), role)
        val login = send(HttpMethod.POST, "/admin/v1/auth/login", null, """{"loginId":"$loginId","password":"$password"}""")
        check(login.statusCode.value() == 200) { "로그인 실패: ${login.statusCode} ${login.body}" }
        return Session(admin.id, loginId, read(login)["accessToken"].asText())
    }

    fun get(token: String?, path: String): ResponseEntity<String> = send(HttpMethod.GET, path, token, null)

    fun post(token: String?, path: String, body: String? = null, headers: Map<String, String> = emptyMap()): ResponseEntity<String> =
        send(HttpMethod.POST, path, token, body, headers)

    fun patch(token: String?, path: String, body: String): ResponseEntity<String> = send(HttpMethod.PATCH, path, token, body)

    fun send(method: HttpMethod, path: String, token: String?, body: String?, extra: Map<String, String> = emptyMap()): ResponseEntity<String> {
        val headers = HttpHeaders().apply {
            token?.let { setBearerAuth(it) }
            contentType = MediaType.APPLICATION_JSON
            extra.forEach { (k, v) -> set(k, v) }
        }
        val uri = URI.create(rest.rootUri + path)
        val request = if (body == null) RequestEntity<Void>(headers, method, uri) else RequestEntity(body, headers, method, uri)
        return rest.exchange(request, String::class.java)
    }

    fun read(response: ResponseEntity<String>): JsonNode = json.readTree(response.body)

    fun code(response: ResponseEntity<String>): String = read(response)["code"].asText()
}
