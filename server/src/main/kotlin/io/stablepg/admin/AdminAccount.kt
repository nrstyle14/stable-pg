package io.stablepg.admin

import io.stablepg.common.error.ErrorCode
import io.stablepg.common.error.StablePgException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.sql.ResultSet
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/**
 * 백오피스 역할(ADM-01). 승인자는 운영자 기능도 쓴다. 승인자만 승인·반려와 감사 로그 조회를 한다.
 * 승인자가 요청자가 될 수 있어야 요청자와 승인자가 같은 경우를 막는 규칙(ADM-04)이 의미가 있다.
 */
enum class AdminRole {
    OPERATOR, APPROVER;

    fun covers(required: AdminRole): Boolean = this == APPROVER || required == OPERATOR
}

/** 로그인한 백오피스 사용자. 토큰의 ID로 요청마다 admin_user에서 읽는다. */
data class AdminPrincipal(val id: Long, val loginId: String, val role: AdminRole) {
    /** refund.requested_by·approved_by에 쓰는 표기(DB 설계 2장). */
    val actor: String get() = "ADMIN:$id"
}

internal data class AdminUserRow(val id: Long, val loginId: String, val passwordHash: String, val role: AdminRole)

@Repository
internal class AdminUserStore(private val jdbc: JdbcTemplate, private val clock: Clock) {

    fun findByLoginId(loginId: String): AdminUserRow? =
        jdbc.query("SELECT id, login_id, password_hash, role FROM admin_user WHERE login_id = ?", ::map, loginId).firstOrNull()

    fun findById(id: Long): AdminUserRow? =
        jdbc.query("SELECT id, login_id, password_hash, role FROM admin_user WHERE id = ?", ::map, id).firstOrNull()

    fun insert(loginId: String, passwordHash: String, role: AdminRole): Long {
        val now = LocalDateTime.ofInstant(Instant.now(clock).truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC)
        jdbc.update(
            "INSERT INTO admin_user (login_id, password_hash, role, created_at, updated_at) VALUES (?, ?, ?, ?, ?)",
            loginId, passwordHash, role.name, now, now,
        )
        return jdbc.queryForObject("SELECT id FROM admin_user WHERE login_id = ?", Long::class.java, loginId)!!
    }

    private fun map(rs: ResultSet, @Suppress("UNUSED_PARAMETER") row: Int) =
        AdminUserRow(rs.getLong("id"), rs.getString("login_id"), rs.getString("password_hash"), AdminRole.valueOf(rs.getString("role")))
}

/** 로그인 결과. 토큰은 Authorization: Bearer 헤더로 보낸다(설계 6.1). */
data class AdminLogin(val token: String, val expiresAt: Instant, val principal: AdminPrincipal)

/**
 * 백오피스 계정. 비밀번호는 BCrypt 해시로만 저장하고, 평문과 해시는 로그에 남기지 않는다.
 * 없는 아이디와 틀린 비밀번호는 같은 오류로 돌려준다.
 */
@Service
class AdminAccountService internal constructor(
    private val users: AdminUserStore,
    private val tokens: AdminTokenService,
) {
    private val encoder = BCryptPasswordEncoder()

    @Transactional
    fun create(loginId: String, password: CharArray, role: AdminRole): AdminPrincipal {
        require(LOGIN_ID.matches(loginId)) { "로그인 아이디는 영문, 숫자, '.', '_', '-'로 3~50자여야 합니다" }
        require(password.size >= MIN_PASSWORD) { "비밀번호는 ${MIN_PASSWORD}자 이상이어야 합니다" }
        val hash = encoder.encode(String(password))
        return AdminPrincipal(users.insert(loginId, hash, role), loginId, role)
    }

    @Transactional(readOnly = true)
    fun login(loginId: String, password: String): AdminLogin {
        val user = users.findByLoginId(loginId)
        // 없는 아이디도 해시 비교 한 번만큼 시간을 쓰게 해 아이디 존재 여부가 응답 시간으로 드러나지 않게 한다.
        val ok = encoder.matches(password, user?.passwordHash ?: DUMMY_HASH) && user != null
        if (!ok) throw StablePgException(ErrorCode.UNAUTHORIZED, "아이디 또는 비밀번호가 올바르지 않습니다.")
        val principal = AdminPrincipal(user!!.id, user.loginId, user.role)
        val (token, expiresAt) = tokens.issue(principal)
        return AdminLogin(token, expiresAt, principal)
    }

    /** 토큰의 사용자를 지금 계정 정보로 바꾼다. 계정이 없어졌으면 null이다. 역할 변경과 계정 삭제가 발급된 토큰에도 바로 적용된다. */
    @Transactional(readOnly = true)
    fun current(id: Long): AdminPrincipal? = users.findById(id)?.let { AdminPrincipal(it.id, it.loginId, it.role) }

    companion object {
        private val LOGIN_ID = Regex("^[A-Za-z0-9._-]{3,50}$")
        private const val MIN_PASSWORD = 12
        private val DUMMY_HASH = BCryptPasswordEncoder().encode("not-a-real-password-for-timing")
    }
}
