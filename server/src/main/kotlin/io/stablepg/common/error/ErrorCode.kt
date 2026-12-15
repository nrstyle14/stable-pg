package io.stablepg.common.error

import org.springframework.http.HttpStatus

/**
 * 설계 문서 6.1의 오류 코드. NOT_FOUND와 INTERNAL_ERROR는 도메인 밖의 오류에 쓴다.
 * UNAUTHORIZED, FORBIDDEN, APPROVAL_NOT_PENDING, INVALID_STATUS, RESOURCE_NOT_FOUND는 백오피스 API(WP-16)에서 더했다.
 */
enum class ErrorCode(val status: HttpStatus, val defaultMessage: String) {
    INVALID_REQUEST(HttpStatus.BAD_REQUEST, "요청 형식이 올바르지 않습니다."),
    INVALID_SIGNATURE(HttpStatus.UNAUTHORIZED, "인증에 실패했습니다."),
    UNAUTHORIZED(HttpStatus.UNAUTHORIZED, "로그인이 필요합니다."),
    FORBIDDEN(HttpStatus.FORBIDDEN, "이 작업을 할 권한이 없습니다."),
    APPROVAL_SELF_NOT_ALLOWED(HttpStatus.FORBIDDEN, "요청자와 승인자가 같을 수 없습니다."),
    PAYMENT_NOT_FOUND(HttpStatus.NOT_FOUND, "결제를 찾을 수 없습니다."),
    REFUND_NOT_FOUND(HttpStatus.NOT_FOUND, "환불을 찾을 수 없습니다."),
    NOT_FOUND(HttpStatus.NOT_FOUND, "요청한 경로를 찾을 수 없습니다."),
    RESOURCE_NOT_FOUND(HttpStatus.NOT_FOUND, "대상을 찾을 수 없습니다."),
    IDEMPOTENCY_CONFLICT(HttpStatus.CONFLICT, "같은 멱등키로 다른 요청이 들어왔습니다."),
    DUPLICATE_ORDER_NO(HttpStatus.CONFLICT, "같은 주문번호의 결제가 이미 있습니다."),
    INVALID_PAYMENT_STATUS(HttpStatus.CONFLICT, "현재 상태에서 허용되지 않는 요청입니다."),
    INVALID_STATUS(HttpStatus.CONFLICT, "대상의 현재 상태에서 허용되지 않는 요청입니다."),
    APPROVAL_NOT_PENDING(HttpStatus.CONFLICT, "대기 중인 승인 요청이 아닙니다."),
    REFUND_AMOUNT_EXCEEDED(HttpStatus.UNPROCESSABLE_ENTITY, "환불 가능 금액을 초과했습니다."),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "요청을 처리하지 못했습니다."),
}
