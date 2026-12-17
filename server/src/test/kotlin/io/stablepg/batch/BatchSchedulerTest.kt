package io.stablepg.batch

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 배치 전용 스케줄러. 실제 스레드와 매초 cron으로 돌린다. */
class BatchSchedulerTest {

    @Test
    fun `긴 배치 작업이 도는 동안에도 다른 배치 작업은 전용 스케줄러 스레드에서 계속 돈다`() {
        val release = CountDownLatch(1)
        val slowStarted = CountDownLatch(1)
        val fastRuns = AtomicInteger()
        val threads = CopyOnWriteArrayList<String>()
        val scheduler = BatchScheduler(
            listOf(
                BatchTask("slow", EVERY_SECOND) {
                    threads += Thread.currentThread().name
                    slowStarted.countDown()
                    release.await(30, TimeUnit.SECONDS)
                },
                BatchTask("fast", EVERY_SECOND) {
                    threads += Thread.currentThread().name
                    fastRuns.incrementAndGet()
                },
            ),
        )
        try {
            scheduler.afterPropertiesSet()
            assertThat(slowStarted.await(5, TimeUnit.SECONDS)).isTrue()
            val before = fastRuns.get()
            awaitUntil { fastRuns.get() >= before + 2 }
            assertThat(release.count).describedAs("느린 작업은 아직 끝나지 않았다").isEqualTo(1)
            assertThat(threads).allMatch { it.startsWith(BatchScheduler.THREAD_PREFIX) }
        } finally {
            release.countDown()
            scheduler.destroy()
        }
    }

    @Test
    fun `작업이 예외를 던져도 다음 주기에 다시 실행된다`() {
        val runs = AtomicInteger()
        val scheduler = BatchScheduler(listOf(BatchTask("failing", EVERY_SECOND) { runs.incrementAndGet(); error("실패") }))
        try {
            scheduler.afterPropertiesSet()
            awaitUntil { runs.get() >= 2 }
        } finally {
            scheduler.destroy()
        }
    }

    @Test
    fun `운영 스케줄은 만료 매분, 정산 매일 01시, 대사 매일 02시, 집계 매일 02시 30분, 이력 정리 매시 30분 15초다`() {
        val tasks = BatchScheduler.defaultTasks(org.mockito.Mockito.mock(BatchSchedules::class.java), org.mockito.Mockito.mock(BatchHistoryCleaner::class.java))
        assertThat(tasks.associate { it.name to it.cron }).containsExactlyInAnyOrderEntriesOf(
            mapOf(
                "paymentExpire" to "0 * * * * *",
                "settlement" to "0 0 1 * * *",
                "reconciliation" to "0 0 2 * * *",
                "dailyStat" to "0 30 2 * * *",
                "purgeHistory" to "15 30 * * * *",
            ),
        )
    }

    private fun awaitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(50)
        }
        throw AssertionError("시간 안에 충족되지 않았습니다")
    }

    companion object {
        private const val EVERY_SECOND = "* * * * * *"
    }
}
