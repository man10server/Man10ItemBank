package red.man10.man10itembank.service

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import red.man10.man10itembank.testsupport.FakeService
import red.man10.man10itembank.testsupport.FakeService.Reply
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger

/**
 * 結果が確定するまで再送する仕組みの検証。
 */
class RequestSenderTest {

    private data class Amount(val amount: Int)

    private val service = FakeService()
    private val logger = Logger.getLogger("RequestSenderTest")
    private val body = mapOf("requestId" to "11111111-1111-1111-1111-111111111111", "amount" to 5)

    private var sender: RequestSender? = null

    @AfterEach
    fun tearDown() {
        sender?.shutdown(1_000)
        service.close()
    }

    private fun sender(client: MarketServiceClient): RequestSender =
        RequestSender(client, logger, threads = 2, retryDelayMs = 100).also { sender = it }

    private fun RequestSender.postAndWait(): CompletableFuture<ApiResult<Amount>> {
        val done = CompletableFuture<ApiResult<Amount>>()
        post("テスト用の追加", "/api/Storage/add", body, Amount::class.java) { done.complete(it) }
        return done
    }

    @Test
    @DisplayName("成功した要求は、結果をそのまま知らせる")
    fun success() {

        service.handler = { Reply(200, """{"amount":5}""") }

        val result = sender(service.client()).postAndWait().get(2, TimeUnit.SECONDS)

        assertEquals(ApiResult.Success(Amount(5)), result)
        assertEquals(1, service.received.size)
    }

    @Test
    @DisplayName("断られた要求は再送せず、その結果を知らせる")
    fun rejectedIsFinal() {

        service.handler = { Reply(409, FakeService.problem("InsufficientStock", "在庫が足りません", 409)) }

        val result = sender(service.client()).postAndWait().get(2, TimeUnit.SECONDS)

        assertEquals(ApiResult.Rejected("InsufficientStock", "在庫が足りません", 409), result)
        assertEquals(1, service.received.size)
    }

    @Test
    @DisplayName("最初から接続できなかった要求は再送せず、送っていないものとして知らせる")
    fun notSentIsFinal() {

        val client = service.client()
        service.stop()

        val result = sender(client).postAndWait().get(2, TimeUnit.SECONDS)

        assertEquals(ApiResult.NotSent(MarketServiceClient.UNAVAILABLE_MESSAGE), result)
    }

    @Test
    @DisplayName("応答が無かった要求は、同じ内容で再送し、応答が得られてから結果を知らせる")
    fun retriesUntilAnswered() {

        val calls = AtomicInteger(0)
        service.handler = {
            // 1回目だけ応答を返さない(サービス側では実行済みで、応答だけが届かなかった場合に当たる)
            if (calls.incrementAndGet() == 1) Reply(200, """{"amount":5}""", delayMs = 1_000)
            else Reply(200, """{"amount":5}""")
        }

        val future = sender(service.client(requestTimeoutMs = 100, failureThreshold = 100)).postAndWait()
        val result = future.get(3, TimeUnit.SECONDS)

        assertEquals(ApiResult.Success(Amount(5)), result)
        assertEquals(2, service.received.size)
        // 再送は初回と同じ本文(同じ requestId)
        assertEquals(service.received[0].body, service.received[1].body)
    }

    @Test
    @DisplayName("応答が無かった後に接続を控えている間は、結果を確定させずに待つ")
    fun doesNotGiveUpWhileUnavailable() {

        val calls = AtomicInteger(0)
        service.handler = {
            if (calls.incrementAndGet() == 1) Reply(200, """{"amount":5}""", delayMs = 1_000)
            else Reply(200, """{"amount":5}""")
        }

        // 1回の失敗で接続を控える設定。再送は「送っていない」になるが、初回の結果は分からないまま
        val client = service.client(requestTimeoutMs = 100, failureThreshold = 1, probeIntervalMs = 400)
        val future = sender(client).postAndWait()

        Thread.sleep(300)
        assertFalse(future.isDone, "結果が分からないうちに確定させてはいけない")

        assertEquals(ApiResult.Success(Amount(5)), future.get(3, TimeUnit.SECONDS))
    }

    @Test
    @DisplayName("停止までに結果が分からなかった要求は、呼び出し元に知らせず、未確認として残す")
    fun unresolvedAtShutdown() {

        service.handler = { Reply(200, """{"amount":5}""", delayMs = 2_000) }

        val target = sender(service.client(requestTimeoutMs = 100, failureThreshold = 100))
        val future = target.postAndWait()

        Thread.sleep(250)
        target.shutdown(1_000)
        sender = null

        assertFalse(future.isDone)
        assertEquals(listOf("テスト用の追加"), target.unresolvedDescriptions())
        assertTrue(service.received.size >= 2)
    }
}
