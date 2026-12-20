plugins {
    id("org.springframework.boot") version "3.5.16"
    id("io.spring.dependency-management") version "1.1.7"
    kotlin("jvm") version "2.2.21"
    kotlin("plugin.spring") version "2.2.21"
    kotlin("plugin.jpa") version "2.2.21"
}

group = "io.stablepg"
version = "0.0.1-SNAPSHOT"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    // 지표를 Prometheus 형식으로 노출한다(/actuator/prometheus)
    runtimeOnly("io.micrometer:micrometer-registry-prometheus")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-batch")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("org.flywaydb:flyway-core")
    implementation("org.flywaydb:flyway-mysql")
    implementation("org.springframework.kafka:spring-kafka")
    // 입금 주소 파생(BIP-32 공개키 파생, secp256k1, Keccak-256)
    implementation("org.bouncycastle:bcprov-jdk18on:1.86")
    // EIP-7702 위임 서명과 타입 4 트랜잭션 인코딩(설계 8.4)
    implementation("org.web3j:crypto:6.1.0")
    // 백오피스 계정 비밀번호 해시(BCrypt). Spring Security 전체가 아니라 암호화 모듈만 쓴다.
    implementation("org.springframework.security:spring-security-crypto")
    runtimeOnly("com.mysql:mysql-connector-j")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:junit-jupiter")
    testImplementation("org.testcontainers:mysql")
    testImplementation("org.testcontainers:kafka")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// 운영자 도구(입금 주소 키 생성기 등). 서버 jar에는 들어가지 않고, 테스트는 같은 코드를 쓴다.
val tools: SourceSet by sourceSets.creating {
    compileClasspath += sourceSets.main.get().output + sourceSets.main.get().compileClasspath
    runtimeClasspath += sourceSets.main.get().output + sourceSets.main.get().runtimeClasspath
}

sourceSets.test {
    compileClasspath += tools.output
    runtimeClasspath += tools.output
}

tasks.register<JavaExec>("generateDepositKeys") {
    description = "입금 주소용 BIP-32 시드와 m/44'/60'/0'/0 확장 공개키 짝을 새로 만들어 출력한다(테스트넷·로컬 전용)."
    group = "tools"
    classpath = tools.runtimeClasspath
    mainClass.set("io.stablepg.tools.DepositKeyGeneratorKt")
}

tasks.register<JavaExec>("apiLoadTest") {
    description = "결제 생성·조회 API에 부하를 주고 응답 시간을 잰다(TC-NFR-04). 환경 변수는 ApiLoadTest.kt 참고."
    group = "tools"
    classpath = tools.runtimeClasspath
    mainClass.set("io.stablepg.tools.ApiLoadTestKt")
}

tasks.register<JavaExec>("indexCheck") {
    description = "DB 설계 9.2의 조회가 의도한 인덱스를 타는지 확인한다(TC-NFR-06). 환경 변수는 IndexCheck.kt 참고."
    group = "tools"
    classpath = tools.runtimeClasspath
    mainClass.set("io.stablepg.tools.IndexCheckKt")
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict")
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
    jvmArgs("-Duser.timezone=UTC")
}

tasks.named<Jar>("jar") {
    enabled = false
}

// 1단계 인수 테스트(QA 7.1 대응표의 케이스와 종단 흐름). 전체 빌드에도 포함되며, 이 묶음만 따로 돌릴 때 쓴다.
val acceptanceCases = listOf(
    "TC-NFR-01", "TC-NFR-02", "TC-EVT-03", "TC-CHN-05", "TC-CHN-06", "TC-REC-02",
    "TC-NFR-09", "TC-BAT-01", "TC-STL-06", "TC-LED-05", "TC-REC-14", "QA-7-2",
)

tasks.register<Test>("acceptanceTest") {
    description = "QA 7.1 인수 테스트와 종단 흐름을 실행한다."
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter { acceptanceCases.forEach { includeTestsMatching("*$it *") } }
}
