package io.stablepg.common.config

import org.springframework.boot.diagnostics.AbstractFailureAnalyzer
import org.springframework.boot.diagnostics.FailureAnalysis

/** 필수 설정 누락으로 기동이 실패하면 빠진 이름만 간결하게 보여 준다. */
class MissingSettingsFailureAnalyzer : AbstractFailureAnalyzer<MissingSettingsException>() {
    override fun analyze(rootFailure: Throwable, cause: MissingSettingsException): FailureAnalysis =
        FailureAnalysis(
            "필수 설정이 비어 있습니다: ${cause.names.joinToString(", ")}",
            "환경 변수 또는 저장소 루트의 .env에 값을 넣으세요. 설정 목록은 .env.example에 있습니다.",
            cause,
        )
}
