package io.stablepg.event

import io.stablepg.admin.AdminAccess
import io.stablepg.admin.AdminPage
import io.stablepg.admin.AdminPaging
import io.stablepg.admin.AdminPrincipal
import io.stablepg.admin.AdminRole
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

/** DLQ 이벤트. eventId가 null이면 본문을 읽을 수 없는 레코드라 재처리할 수 없다. */
data class AdminDeadLetter(
    val position: String, val eventId: String?, val type: String?, val topic: String, val aggregateKey: String?, val consumerGroup: String?,
    val error: String?, val body: String, val failedAt: Instant,
)

data class AdminDlqReprocessed(val eventId: String, val topic: String, val consumerGroups: List<String>)

@RestController
@AdminAccess(AdminRole.OPERATOR)
internal class DlqAdminController(private val deadLetters: DeadLetterService) {

    @GetMapping("/admin/v1/dlq")
    fun list(@RequestParam(required = false) cursor: String?, @RequestParam(required = false) limit: Int?): AdminPage<AdminDeadLetter> {
        val size = AdminPaging.limit(limit)
        val all = deadLetters.pending()
        val from = cursor?.takeIf { it.isNotBlank() }?.let(::Position)
        val rows = all.filter { from == null || Position(it.position) < from }.take(size + 1)
        val page = AdminPaging.page(rows, size) { it.position }
        return AdminPage(
            page.items.map { AdminDeadLetter(it.position, it.eventId, it.type, it.topic, it.key, it.consumerGroup, it.error, it.value, it.failedAt) },
            page.nextCursor,
        )
    }

    @PostMapping("/admin/v1/dlq/{eventId}/reprocess")
    fun reprocess(principal: AdminPrincipal, @PathVariable eventId: String): AdminDlqReprocessed = deadLetters.reprocess(eventId, principal)

    /** [DeadLetter.position]의 순서. 그 사이 항목이 빠져도 다음 페이지가 건너뛰지 않게 위치로 자른다. */
    private class Position(text: String) : Comparable<Position> {
        private val time: Long
        private val topic: String
        private val partition: Int
        private val offset: Long

        init {
            val parts = text.split(":")
            val bad = { AdminPaging.invalid("cursor 형식이 올바르지 않습니다.") }
            if (parts.size != 4) throw bad()
            time = parts[0].toLongOrNull() ?: throw bad()
            topic = parts[1]
            partition = parts[2].toIntOrNull() ?: throw bad()
            offset = parts[3].toLongOrNull() ?: throw bad()
        }

        override fun compareTo(other: Position): Int = compareValuesBy(this, other, { it.time }, { it.topic }, { it.partition }, { it.offset })
    }
}
