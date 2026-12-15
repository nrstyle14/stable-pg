package io.stablepg.admin

import io.stablepg.common.error.ErrorCode
import io.stablepg.common.error.StablePgException

/** 백오피스 목록 응답. nextCursor가 null이면 마지막 페이지다. 다음 페이지는 cursor 파라미터로 nextCursor를 보낸다. */
data class AdminPage<T>(val items: List<T>, val nextCursor: String?)

object AdminPaging {
    const val DEFAULT_LIMIT = 50
    const val MAX_LIMIT = 200

    fun limit(requested: Int?): Int {
        val limit = requested ?: DEFAULT_LIMIT
        if (limit !in 1..MAX_LIMIT) throw StablePgException(ErrorCode.INVALID_REQUEST, "limit: 1~${MAX_LIMIT}이어야 합니다.")
        return limit
    }

    /** ID 커서. 비어 있으면 처음부터다. */
    fun idCursor(cursor: String?): Long? = cursor?.takeIf { it.isNotBlank() }?.let {
        it.toLongOrNull()?.takeIf { id -> id >= 0 } ?: throw StablePgException(ErrorCode.INVALID_REQUEST, "cursor 형식이 올바르지 않습니다.")
    }

    /** limit+1건을 읽은 결과로 페이지를 만든다. 남는 1건이 있으면 마지막 항목의 커서를 다음 커서로 준다. */
    fun <T> page(rows: List<T>, limit: Int, cursorOf: (T) -> String): AdminPage<T> =
        if (rows.size > limit) AdminPage(rows.take(limit), cursorOf(rows[limit - 1])) else AdminPage(rows, null)

    fun invalid(message: String) = StablePgException(ErrorCode.INVALID_REQUEST, message)

    fun notFound(message: String) = StablePgException(ErrorCode.RESOURCE_NOT_FOUND, message)
}
