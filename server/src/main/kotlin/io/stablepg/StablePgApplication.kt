package io.stablepg

import org.springframework.boot.SpringApplication
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.ConfigurationPropertiesScan
import org.springframework.boot.runApplication
import java.util.TimeZone
import kotlin.system.exitProcess

@SpringBootApplication
@ConfigurationPropertiesScan
class StablePgApplication

private val SEED_PROPERTIES = listOf("stablepg.seed.admin-login", "stablepg.seed.merchant-name", "stablepg.sample.count")

fun main(args: Array<String>) {
    // 시각은 UTC로 다룬다. KST는 정산 기준일 계산에서만 명시적으로 쓴다.
    TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    val context = runApplication<StablePgApplication>(*args)
    // 시드와 합성 데이터 실행(deploy/seed-*.sh, deploy/sample-data.sh)은 데이터를 만든 뒤 바로 끝낸다. 두면 스캐너와 출금 워커가 계속 돌아 컨테이너가 끝나지 않는다.
    if (SEED_PROPERTIES.any(context.environment::containsProperty)) exitProcess(SpringApplication.exit(context))
}
