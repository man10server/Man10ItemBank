package red.man10.man10itembank.testsupport

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import red.man10.man10itembank.service.MarketServiceClient
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.logging.Logger

/**
 * テスト用の、偽の Man10MarketService。
 *
 * 受け取った要求を記録し、テストが指定した応答を返す。
 */
class FakeService : AutoCloseable {

    /** 受け取った要求 */
    data class Received(
        val method: String,
        val path: String,
        val body: String,
        val headers: Map<String, String>,
    )

    /** 返す応答。delayMs を指定すると、その時間だけ待ってから返す(応答待ちのタイムアウトを起こすため) */
    data class Reply(
        val status: Int,
        val body: String = "",
        val headers: Map<String, String> = emptyMap(),
        val delayMs: Long = 0,
    )

    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val executor = Executors.newCachedThreadPool()

    val received = CopyOnWriteArrayList<Received>()

    /** 要求を受けるたびに呼ばれる。テストごとに差し替える */
    @Volatile
    var handler: (Received) -> Reply = { Reply(200, "{}") }

    val baseUrl: String
        get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.executor = executor
        server.createContext("/") { exchange -> handle(exchange) }
        server.start()
    }

    private fun handle(exchange: HttpExchange) {

        val request = Received(
            method = exchange.requestMethod,
            path = exchange.requestURI.toString(),
            body = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8),
            headers = exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString(",") },
        )
        received.add(request)

        val reply = handler(request)

        if (reply.delayMs > 0) {
            try {
                Thread.sleep(reply.delayMs)
            } catch (e: InterruptedException) {
                exchange.close()
                return
            }
        }

        try {
            reply.headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
            val bytes = reply.body.toByteArray(StandardCharsets.UTF_8)

            if (reply.status == 304 || bytes.isEmpty()) {
                exchange.sendResponseHeaders(reply.status, -1)
            } else {
                exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
                exchange.sendResponseHeaders(reply.status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
        } catch (e: java.io.IOException) {
            // クライアントが待ち切れずに切断した場合。テストの対象ではない
        } finally {
            exchange.close()
        }
    }

    /** この偽サービスに接続するクライアントを作る。タイムアウトはテストが速く終わるよう短くしてある */
    fun client(
        apiKey: String = "test-key",
        requestTimeoutMs: Long = 300,
        failureThreshold: Int = 3,
        probeIntervalMs: Long = 200,
    ): MarketServiceClient = MarketServiceClient(
        MarketServiceClient.Settings(
            baseUrl = baseUrl,
            apiKey = apiKey,
            connectTimeoutMs = 300,
            requestTimeoutMs = requestTimeoutMs,
            failureThreshold = failureThreshold,
            probeIntervalMs = probeIntervalMs,
        ),
        Logger.getLogger("FakeService"),
    )

    /** 待ち受けをやめる。以降の接続は拒否される */
    fun stop() {
        server.stop(0)
    }

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
    }

    companion object {

        /** サービスのエラー応答(ProblemDetails)の本文 */
        fun problem(code: String, title: String, status: Int): String =
            """{"title":"$title","status":$status,"code":"$code"}"""
    }
}
