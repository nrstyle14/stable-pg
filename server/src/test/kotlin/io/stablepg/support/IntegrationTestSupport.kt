package io.stablepg.support

import io.stablepg.common.config.Settings
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalManagementPort
import org.springframework.context.annotation.Import
import org.testcontainers.containers.MySQLContainer
import org.testcontainers.kafka.KafkaContainer
import java.security.SecureRandom
import java.util.Base64

/**
 * 통합 테스트 기반. Testcontainers의 MySQL과 Kafka를 한 번 띄워 모든 통합 테스트가 같이 쓴다.
 * outbox 릴레이와 블록 스캐너 스케줄러는 끈다. 테스트가 직접 불러 실행 시점을 정한다.
 *
 * 설정 점검은 Spring 컨텍스트보다 먼저 환경 변수 이름으로 값을 확인하므로,
 * 컨테이너 접속 정보와 필수 설정을 같은 이름의 시스템 속성으로 넣는다.
 * 쓰는 곳이 없는 필수 설정은 자리 표시 값을 넣는다. 입금 시드, 릴레이어 키, 수탁 지갑 키는 실행마다 [TestKeys]가 새로 만든다. 실제 키가 아니다.
 * 수집·출금·웹훅 워커 스케줄러는 끈다. 체인 테스트가 직접 불러 실행 시점을 정한다.
 * 대사 테스트의 장애 주입([ReconFaults])은 모든 테스트가 같이 가진다. 테스트 클래스마다 따로 넣으면 컨텍스트가 갈라져,
 * 체인 테스트 컨텍스트 둘의 업무 컨슈머가 같은 그룹의 파티션을 나눠 갖는다. 기본값은 모두 꺼져 있다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(ReconFaults::class)
// 테스트에서는 Boot가 지표 노출을 끄므로 켠다. 주기 갱신은 끄고 테스트가 직접 부른다.
@AutoConfigureObservability(tracing = false)
abstract class IntegrationTestSupport {
    @LocalManagementPort
    private var managementPort = 0

    /** 상태 확인과 지표는 API와 다른 관리 포트에 있다. */
    protected fun management(path: String) = "http://localhost:$managementPort$path"

    companion object {
        val mysql: MySQLContainer<*> = MySQLContainer("mysql:8.4").apply { start() }
        val kafka: KafkaContainer = KafkaContainer("apache/kafka:3.9.1").apply { start() }

        init {
            Settings.REQUIRED.forEach { System.setProperty(it, "placeholder-not-a-real-value") }
            // 서명 비밀키 암호화 키는 형식을 검사하므로 실행마다 무작위 32바이트를 만든다. 실제 키가 아니다.
            System.setProperty("SIGNING_SECRET_KEK", Base64.getEncoder().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes)))
            // 입금 주소 파생용 확장 공개키와 서명 모듈의 시드. 같은 무작위 시드에서 만든 짝이다.
            // 백오피스 토큰 서명키는 32바이트 이상이어야 하므로 실행마다 무작위로 만든다. 실제 키가 아니다.
            System.setProperty("ADMIN_JWT_SECRET", Base64.getEncoder().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes)))
            System.setProperty("DEPOSIT_XPUB", TestKeys.xpub)
            System.setProperty("DEPOSIT_SEED", TestKeys.seedHex)
            System.setProperty("RELAYER_PRIVATE_KEY", TestKeys.relayerKeyHex)
            System.setProperty("TOKEN_DECIMALS", "6")
            System.setProperty("REFUND_APPROVAL_AMOUNT", "1000000000")
            // 체크섬(대소문자 섞인) 형식으로 넣어 소문자 정규화를 확인한다.
            System.setProperty("VAULT_ADDRESS", org.web3j.crypto.Keys.toChecksumAddress(TestKeys.vaultAddress))
            System.setProperty("VAULT_PRIVATE_KEY", TestKeys.vaultKeyHex)
            System.setProperty("SWEEP_DELEGATE_ADDRESS", "0x00000000000000000000000000000000000000BB")
            // 웹훅 수신 서버를 로컬에 띄우므로 내부 주소를 허용한다. 차단 규칙은 WebhookUrlPolicyTest가 확인한다.
            System.setProperty("WEBHOOK_ALLOW_INTERNAL_URL", "true")
            System.setProperty("KAFKA_BOOTSTRAP_SERVERS", kafka.bootstrapServers)
            System.setProperty("stablepg.outbox.relay-enabled", "false")
            System.setProperty("stablepg.scanner.enabled", "false")
            System.setProperty("stablepg.sweep-worker.enabled", "false")
            System.setProperty("stablepg.withdrawal-worker.enabled", "false")
            System.setProperty("stablepg.webhook-worker.enabled", "false")
            System.setProperty("stablepg.batch.scheduler-enabled", "false")
            // 테스트는 분개가 모두 기록된 뒤에 대사하므로 여유를 두지 않는다. 여유를 두면 앞선 테스트의 전송이 마감 블록 뒤에 섞인다.
            System.setProperty("stablepg.batch.recon-cutoff-margin-blocks", "0")
            System.setProperty("stablepg.metrics.refresh-enabled", "false")
            // 업무 컨슈머(payment-matcher 등)는 체인 테스트에서만 켠다. 여러 테스트 컨텍스트가 같은 그룹을 나눠 갖지 않게 한다.
            System.setProperty("stablepg.consumers.auto-startup", "false")
            System.setProperty("DB_URL", mysql.jdbcUrl)
            System.setProperty("DB_USER", mysql.username)
            System.setProperty("DB_PASSWORD", mysql.password)
        }
    }
}
