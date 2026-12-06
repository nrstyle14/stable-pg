package io.stablepg

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.ConfigurationPropertiesScan
import org.springframework.boot.runApplication
import java.util.TimeZone

@SpringBootApplication
@ConfigurationPropertiesScan
class StablePgApplication

fun main(args: Array<String>) {
    // 시각은 UTC로 다룬다. KST는 정산 기준일 계산에서만 명시적으로 쓴다.
    TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    runApplication<StablePgApplication>(*args)
}
