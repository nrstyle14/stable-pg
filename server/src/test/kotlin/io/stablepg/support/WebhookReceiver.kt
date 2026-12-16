package io.stablepg.support

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** 가맹점의 웹훅 수신 서버. 받은 요청을 모두 기록하고 [respond]가 정한 상태 코드로 답한다. */
class WebhookReceiver : AutoCloseable {
    class Received(val path: String, val headers: Map<String, String>, val body: ByteArray)

    val received = CopyOnWriteArrayList<Received>()

    /** 몇 번째 요청(1부터)인지 받아 상태 코드를 돌려준다. */
    @Volatile var respond: (Int) -> Int = { 200 }

    private val executor = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = this@WebhookReceiver.executor
        createContext("/") { exchange ->
            val body = exchange.requestBody.readAllBytes()
            val order = synchronized(received) {
                received += Received(exchange.requestURI.path, exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }, body)
                received.size
            }
            val code = respond(order)
            if (code in 300..399) exchange.responseHeaders.add("Location", "/redirected")
            exchange.sendResponseHeaders(code, -1)
            exchange.close()
        }
        start()
    }

    val url: String = "http://127.0.0.1:${server.address.port}/webhook"

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
    }
}
