package io.stablepg.common.error

import io.stablepg.common.trace.TraceIdFilter
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatusCode
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.context.request.WebRequest
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler

@RestControllerAdvice
class GlobalExceptionHandler : ResponseEntityExceptionHandler() {

    @ExceptionHandler(StablePgException::class)
    fun handleStablePg(ex: StablePgException): ResponseEntity<ErrorResponse> =
        respond(ex.errorCode, ex.message ?: ex.errorCode.defaultMessage)

    @ExceptionHandler(Exception::class)
    fun handleUnexpected(ex: Exception): ResponseEntity<ErrorResponse> {
        log.error("처리하지 못한 예외", ex)
        return respond(ErrorCode.INTERNAL_ERROR, ErrorCode.INTERNAL_ERROR.defaultMessage)
    }

    /** Spring MVC가 던지는 표준 예외(본문 파싱 실패, 검증 실패, 없는 경로 등)를 같은 형식으로 바꾼다. */
    override fun handleExceptionInternal(
        ex: Exception,
        body: Any?,
        headers: HttpHeaders,
        statusCode: HttpStatusCode,
        request: WebRequest,
    ): ResponseEntity<Any>? {
        val code = when {
            statusCode.value() == 404 -> ErrorCode.NOT_FOUND
            statusCode.is4xxClientError -> ErrorCode.INVALID_REQUEST
            else -> ErrorCode.INTERNAL_ERROR
        }
        if (code == ErrorCode.INTERNAL_ERROR) log.error("처리하지 못한 예외", ex)
        val message = when (ex) {
            is MethodArgumentNotValidException ->
                ex.bindingResult.fieldErrors.joinToString(", ") { "${it.field}: ${it.defaultMessage}" }
            else -> code.defaultMessage
        }
        return ResponseEntity.status(statusCode).headers(headers)
            .body(ErrorResponse(code.name, message, TraceIdFilter.current()))
    }

    private fun respond(code: ErrorCode, message: String): ResponseEntity<ErrorResponse> =
        ResponseEntity.status(code.status).body(ErrorResponse(code.name, message, TraceIdFilter.current()))

    companion object {
        private val log = LoggerFactory.getLogger(GlobalExceptionHandler::class.java)
    }
}
