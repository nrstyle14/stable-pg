package io.stablepg.tools

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReferenceArray
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.system.exitProcess

/**
 * 결제 생성·조회 API 부하 측정(NFR-07, TC-NFR-04). 생성과 조회를 각각 초당 [rate]건씩 정해진 시각에 보낸다.
 * 응답이 늦어도 다음 요청을 미루지 않고, 응답 시간은 보낼 예정이던 시각부터 잰다. 그래야 서버가 밀린 시간이 빠지지 않는다.
 *
 * 환경 변수: LOAD_API_KEY, LOAD_SIGNING_SECRET(로컬 시드 가맹점의 값), LOAD_BASE_URL(기본 http://localhost:8080),
 * LOAD_RATE(기본 100), LOAD_SECONDS(기본 300), LOAD_WARMUP_SECONDS(기본 30, 결과에서 뺀다)
 */
fun main() {
    val test = ApiLoadTest(
        base = env("LOAD_BASE_URL", "http://localhost:8080"),
        apiKey = env("LOAD_API_KEY", null),
        secret = env("LOAD_SIGNING_SECRET", null).toByteArray(),
    )
    val rate = env("LOAD_RATE", "100").toInt()
    test.run(rate, env("LOAD_WARMUP_SECONDS", "30").toInt())
    val failed = test.report(rate, env("LOAD_SECONDS", "300").toInt())
    exitProcess(if (failed) 1 else 0)
}

private fun env(name: String, default: String?): String =
    System.getenv(name)?.takeIf { it.isNotBlank() } ?: default ?: error("환경 변수 $name 이 필요합니다")

private class Result(val nanos: ConcurrentLinkedQueue<Long> = ConcurrentLinkedQueue(), val errors: ConcurrentHashMap<String, Int> = ConcurrentHashMap())

private class ApiLoadTest(private val base: String, private val apiKey: String, private val secret: ByteArray) {
    private val executor = Executors.newVirtualThreadPerTaskExecutor()
    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).executor(executor).build()
    private val keys = AtomicReferenceArray<String>(4096)

    fun report(rate: Int, seconds: Int): Boolean {
        val startedAt = Instant.now()
        val (create, get) = run(rate, seconds)
        println("시작 $startedAt, 생성 초당 ${rate}건 + 조회 초당 ${rate}건, ${seconds}초")
        println("| API | 요청 | 오류 | p50(ms) | p95(ms) | p99(ms) | 최대(ms) |")
        println("| --- | --- | --- | --- | --- | --- | --- |")
        listOf("결제 생성" to create, "결제 조회" to get).forEach { (name, r) ->
            val sorted = r.nanos.sorted()
            fun p(q: Double) = if (sorted.isEmpty()) "-" else "%.1f".format(sorted[(q * (sorted.size - 1)).toInt()] / 1e6)
            println("| $name | ${sorted.size + r.errors.values.sum()} | ${r.errors.values.sum()} | ${p(0.5)} | ${p(0.95)} | ${p(0.99)} | ${p(1.0)} |")
            if (r.errors.isNotEmpty()) println("오류: ${r.errors}")
        }
        return create.errors.isNotEmpty() || get.errors.isNotEmpty()
    }

    fun run(rate: Int, seconds: Int): Pair<Result, Result> {
        val create = Result()
        val get = Result()
        if (keys.get(0) == null) (0 until keys.length()).take(64).forEach { i -> keys.set(i, create(expect = true)!!) }
        val total = rate.toLong() * seconds
        val interval = 1_000_000_000L / rate
        val start = System.nanoTime() + 100_000_000
        for (n in 0 until total) {
            val due = start + n * interval
            while (true) {
                val wait = due - System.nanoTime()
                if (wait <= 0) break
                TimeUnit.NANOSECONDS.sleep(wait)
            }
            executor.execute { measure(create, due) { create()?.let { keys.set((n % keys.length()).toInt(), it) } } }
            executor.execute { measure(get, due) { get() } }
        }
        while (create.count() + get.count() < total * 2) Thread.sleep(50)
        return create to get
    }

    private fun Result.count() = nanos.size.toLong() + errors.values.sum()

    private fun measure(result: Result, due: Long, call: () -> Unit) {
        try {
            call()
            result.nanos.add(System.nanoTime() - due)
        } catch (e: Exception) {
            result.errors.merge(e.message ?: e.javaClass.simpleName, 1, Int::plus)
        }
    }

    private fun create(expect: Boolean = false): String? {
        val id = UUID.randomUUID().toString()
        val body = """{"orderNo":"LOAD-$id","amount":"25000000"}"""
        val response = send("POST", "/api/v1/payments", body, id)
        check(response.statusCode() == 201) { "생성 HTTP ${response.statusCode()}" }
        return KEY.find(response.body())?.groupValues?.get(1).also { check(!expect || it != null) { "응답에 paymentKey가 없습니다" } }
    }

    private fun get() {
        var key: String?
        do key = keys.get(ThreadLocalRandom.current().nextInt(keys.length())) while (key == null)
        val response = send("GET", "/api/v1/payments/$key", null, null)
        check(response.statusCode() == 200) { "조회 HTTP ${response.statusCode()}" }
    }

    private fun send(method: String, path: String, body: String?, idempotencyKey: String?): HttpResponse<String> {
        val timestamp = Instant.now().epochSecond.toString()
        val bytes = body?.toByteArray() ?: ByteArray(0)
        val request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(30))
            .header("X-Api-Key", apiKey)
            .header("X-Timestamp", timestamp)
            .header("X-Signature", sign(timestamp, method, path, bytes))
        if (body != null) request.header("Content-Type", "application/json").header("Idempotency-Key", idempotencyKey!!)
        request.method(method, if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(bytes))
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    /** 설계 6.1의 서명: HMAC-SHA256(timestamp + method + path + body)의 소문자 16진수. */
    private fun sign(timestamp: String, method: String, path: String, body: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret, "HmacSHA256")) }
        mac.update((timestamp + method + path).toByteArray())
        return HexFormat.of().formatHex(mac.doFinal(body))
    }

    private companion object {
        val KEY = Regex("\"paymentKey\"\\s*:\\s*\"([0-9A-Z]{26})\"")
    }
}
