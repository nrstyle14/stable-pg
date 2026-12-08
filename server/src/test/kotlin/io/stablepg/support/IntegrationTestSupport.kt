package io.stablepg.support

import io.stablepg.common.config.Settings
import org.springframework.boot.test.context.SpringBootTest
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
 * DB와 Kafka를 뺀 필수 설정은 WP-01에서 쓰는 곳이 없어 자리 표시 값을 넣는다. 실제 키가 아니다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
abstract class IntegrationTestSupport {
    companion object {
        const val TEST_XPUB =
            "xpub68Gmy5EdvgibQVfPdqkBBCHxA5htiqg55crXYuXoQRKfDBFA1WEjWgP6LHhwBZeNK1VTsfTFUHCdrfp1bgwQ9xv5ski8PX9rL2dZXvgGDnw"

        val mysql: MySQLContainer<*> = MySQLContainer("mysql:8.4").apply { start() }
        val kafka: KafkaContainer = KafkaContainer("apache/kafka:3.9.1").apply { start() }

        init {
            Settings.REQUIRED.forEach { System.setProperty(it, "placeholder-not-a-real-value") }
            // 서명 비밀키 암호화 키는 형식을 검사하므로 실행마다 무작위 32바이트를 만든다. 실제 키가 아니다.
            System.setProperty("SIGNING_SECRET_KEK", Base64.getEncoder().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes)))
            // 입금 주소 파생용 확장 공개키. BIP-32 테스트 벡터 1의 공개 확장키(m/0H)다. 실제 지갑 키가 아니다.
            System.setProperty("DEPOSIT_XPUB", TEST_XPUB)
            System.setProperty("TOKEN_DECIMALS", "6")
            System.setProperty("REFUND_APPROVAL_AMOUNT", "1000000000")
            System.setProperty("VAULT_ADDRESS", "0x00000000000000000000000000000000000000AA")
            System.setProperty("SWEEP_DELEGATE_ADDRESS", "0x00000000000000000000000000000000000000BB")
            System.setProperty("KAFKA_BOOTSTRAP_SERVERS", kafka.bootstrapServers)
            System.setProperty("stablepg.outbox.relay-enabled", "false")
            System.setProperty("stablepg.scanner.enabled", "false")
            // 업무 컨슈머(payment-matcher 등)는 체인 테스트에서만 켠다. 여러 테스트 컨텍스트가 같은 그룹을 나눠 갖지 않게 한다.
            System.setProperty("stablepg.consumers.auto-startup", "false")
            System.setProperty("DB_URL", mysql.jdbcUrl)
            System.setProperty("DB_USER", mysql.username)
            System.setProperty("DB_PASSWORD", mysql.password)
        }
    }
}
