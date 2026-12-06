package io.stablepg.common.config

import org.springframework.boot.SpringApplication
import org.springframework.boot.env.EnvironmentPostProcessor
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource

/**
 * 기동 초기에 3장의 설정을 점검한다.
 * 필수 설정이 비어 있으면 빠진 이름을 모두 담아 실패시키고, 기본값이 있는 설정이 비어 있으면 기본값을 채운다.
 * DB 연결 같은 다른 초기화보다 먼저 실행되므로 빠진 설정이 다른 오류에 가려지지 않는다.
 */
class SettingsEnvironmentPostProcessor : EnvironmentPostProcessor {

    override fun postProcessEnvironment(environment: ConfigurableEnvironment, application: SpringApplication) {
        val missing = Settings.missing(environment)
        if (missing.isNotEmpty()) throw MissingSettingsException(missing)
        val defaults = Settings.defaultsToApply(environment)
        if (defaults.isNotEmpty()) {
            environment.propertySources.addFirst(MapPropertySource(PROPERTY_SOURCE_NAME, defaults))
        }
    }

    companion object {
        const val PROPERTY_SOURCE_NAME = "stablepgSettingDefaults"
    }
}

class MissingSettingsException(val names: List<String>) :
    IllegalStateException("필수 설정이 비어 있습니다: ${names.joinToString(", ")}")
