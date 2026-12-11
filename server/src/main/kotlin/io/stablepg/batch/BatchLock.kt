package io.stablepg.batch

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.security.MessageDigest
import java.sql.Connection
import javax.sql.DataSource

/**
 * Job·기준값 단위 실행 잠금. MySQL 이름 잠금(GET_LOCK)이라 서버를 여러 대 띄워도 같은 DB를 쓰는 한 하나만 잡는다.
 *
 * - 잠금은 세션(연결)에 묶이므로 잡은 연결 하나를 실행이 끝날 때까지 들고 있다가 같은 연결로 푼다.
 * - 프로세스가 죽으면 연결이 끊기면서 MySQL이 잠금을 푼다. 그래서 잠금을 잡았는데 진행 중 실행이 남아 있으면 그 실행은 멈춘 것이다.
 * - 이것은 실행 배제다. 데이터 중복 방지는 여전히 조건부 갱신과 유일 제약이 맡는다.
 */
@Component
internal class BatchLock(private val dataSource: DataSource) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** 잠금을 못 잡으면 [onBusy], 잡으면 [block]을 실행하고 잠금을 푼다. 기다리지 않는다. */
    fun <T> withLock(jobName: String, base: String, onBusy: () -> T, block: () -> T): T {
        val name = lockName(jobName, base)
        dataSource.connection.use { connection ->
            if (!acquire(connection, name)) return onBusy()
            try {
                return block()
            } finally {
                release(connection, name)
            }
        }
    }

    private fun acquire(connection: Connection, name: String): Boolean =
        connection.prepareStatement("SELECT GET_LOCK(?, 0)").use { st ->
            st.setString(1, name)
            st.executeQuery().use { rs -> rs.next() && rs.getInt(1) == 1 && !rs.wasNull() }
        }

    private fun release(connection: Connection, name: String) {
        try {
            connection.prepareStatement("SELECT RELEASE_LOCK(?)").use { st ->
                st.setString(1, name)
                st.executeQuery().close()
            }
        } catch (e: Exception) {
            // 잠금을 쥔 채 연결이 풀로 돌아가면 안 된다. 실제 연결을 닫아 세션과 잠금을 함께 끝낸다.
            log.warn("배치 잠금 해제 실패, 연결을 닫습니다: lock={} error={}", name, e.toString())
            runCatching { connection.unwrap(Connection::class.java).close() }
        }
    }

    companion object {
        private const val PREFIX = "stablepg.batch:"
        private const val MAX = 64 // MySQL 이름 잠금 길이 한도

        fun lockName(jobName: String, base: String): String {
            val readable = "$PREFIX$jobName|$base"
            if (readable.length <= MAX) return readable
            val digest = MessageDigest.getInstance("SHA-256").digest("$jobName|$base".toByteArray())
            return PREFIX + digest.joinToString("") { "%02x".format(it) }.take(MAX - PREFIX.length)
        }
    }
}
