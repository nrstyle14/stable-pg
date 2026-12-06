package io.stablepg.common.error

/** 설계 문서 6.1의 오류 응답 형식. */
data class ErrorResponse(
    val code: String,
    val message: String,
    val traceId: String?,
)
