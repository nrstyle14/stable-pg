package io.stablepg.admin

import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component

/**
 * 백오피스 계정 시드. `deploy/seed-admin.sh`가 `--stablepg.seed.admin-login=...`으로 실행할 때만 동작한다.
 * 비밀번호는 명령행 인자가 아니라 환경 변수 [PASSWORD_ENV]로 받아 BCrypt 해시만 저장한다. 평문은 출력하지 않는다.
 */
@Component
@ConditionalOnProperty("stablepg.seed.admin-login")
internal class AdminSeedRunner(
    private val accounts: AdminAccountService,
    private val environment: Environment,
) : ApplicationRunner {

    override fun run(args: ApplicationArguments) {
        val loginId = environment.getRequiredProperty("stablepg.seed.admin-login")
        val role = AdminRole.valueOf(environment.getRequiredProperty("stablepg.seed.admin-role").uppercase())
        val password = System.getenv(PASSWORD_ENV)?.toCharArray()?.takeIf { it.isNotEmpty() }
            ?: throw IllegalStateException("$PASSWORD_ENV 환경 변수로 비밀번호를 넘겨야 합니다")
        val admin = try {
            accounts.create(loginId, password, role)
        } finally {
            password.fill('\u0000')
        }
        println("\n== 백오피스 계정을 만들었습니다: id=${admin.id} loginId=${admin.loginId} role=${admin.role} ==\n")
    }

    companion object {
        const val PASSWORD_ENV = "SEED_ADMIN_PASSWORD"
    }
}
