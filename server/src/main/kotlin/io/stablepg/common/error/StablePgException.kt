package io.stablepg.common.error

/** 도메인 코드가 정해진 오류 코드로 응답하고 싶을 때 던진다. */
open class StablePgException(
    val errorCode: ErrorCode,
    message: String = errorCode.defaultMessage,
) : RuntimeException(message)
