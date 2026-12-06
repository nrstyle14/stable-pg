package io.stablepg.common.config

import org.springframework.boot.context.properties.ConfigurationPropertiesBinding
import org.springframework.core.convert.converter.Converter
import org.springframework.stereotype.Component

/** 비밀 설정값. 로그나 toString으로 값이 새지 않게 감싼다. 값은 reveal()로만 꺼낸다. */
class Secret(private val value: String) {
    fun reveal(): String = value
    override fun toString(): String = "****"
}

@Component
@ConfigurationPropertiesBinding
class SecretConverter : Converter<String, Secret> {
    override fun convert(source: String): Secret = Secret(source)
}
