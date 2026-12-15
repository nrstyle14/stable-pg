package io.stablepg.support

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 입력마다 스레드를 하나씩 두고 모두 준비된 뒤 동시에 실행한다. */
fun <T, R> concurrently(inputs: List<T>, block: (T) -> R): List<R> {
    val pool = Executors.newFixedThreadPool(inputs.size)
    try {
        val ready = CountDownLatch(inputs.size)
        val go = CountDownLatch(1)
        val futures = inputs.map { input -> pool.submit<R> { ready.countDown(); go.await(); block(input) } }
        ready.await()
        go.countDown()
        return futures.map { it.get(60, TimeUnit.SECONDS) }
    } finally {
        pool.shutdownNow()
    }
}
