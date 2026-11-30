package red.man10.man10itembank.service

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import red.man10.man10itembank.testsupport.FakeService
import red.man10.man10itembank.testsupport.FakeService.Reply
import java.util.UUID

/**
 * サービスとの通信の検証。偽のサービスに対して実行する。
 */
class MarketServiceClientTest {

    private data class Amount(val itemId: Int, val amount: Int)

    private data class AddBody(val requestId: UUID, val playerName: String, val orderUuid: UUID?)

    private val service = FakeService()

    @AfterEach
    fun tearDown() {
        service.close()
    }

    ////////////////////////////////
    //      応答の読み取り
    ////////////////////////////////

    @Test
    @DisplayName("成功した応答は、本文を型に読み取って返す")
    fun success() {

        service.handler = { Reply(200, """{"itemId":3,"amount":128}""") }

        val result = service.client().get("/api/Storage/x/3", Amount::class.java)

        assertEquals(ApiResult.Success(Amount(3, 128)), result)
    }

    @Test
    @DisplayName("API キーを Authorization ヘッダーに付けて送る")
    fun sendsApiKey() {

        service.client(apiKey = "secret").get("/api/Items", Amount::class.java)

        assertEquals("Bearer secret", service.received.single().headers["authorization"])
    }

    @Test
    @DisplayName("API キーが空の場合は Authorization ヘッダーを付けない")
    fun omitsEmptyApiKey() {

        service.client(apiKey = "").get("/api/Items", Amount::class.java)

        assertFalse(service.received.single().headers.containsKey("authorization"))
    }

    @Test
    @DisplayName("変更の要求は JSON で送り、値が null の項目は含めない")
    fun postBody() {

        val requestId = UUID.fromString("11111111-1111-1111-1111-111111111111")

        service.client().post("/api/Storage/add", AddBody(requestId, "日本語の名前", null), Amount::class.java)

        val request = service.received.single()
        assertEquals("POST", request.method)
        assertEquals("/api/Storage/add", request.path)
        assertEquals(
            """{"requestId":"11111111-1111-1111-1111-111111111111","playerName":"日本語の名前"}""",
            request.body
        )
        assertTrue(request.headers.getValue("content-type").startsWith("application/json"))
    }

    @Test
    @DisplayName("サービスが返したエラーは、コードと日本語の説明を取り出して返す")
    fun rejected() {

        service.handler = { Reply(409, FakeService.problem("InsufficientStock", "在庫が足りません", 409)) }

        val result = service.client().post("/api/Storage/take", mapOf("a" to 1), Amount::class.java)

        assertEquals(ApiResult.Rejected("InsufficientStock", "在庫が足りません", 409), result)
    }

    @Test
    @DisplayName("入力の誤りは、どの項目が誤っているかを説明に含める")
    fun validationDetail() {

        service.handler = {
            Reply(
                400,
                """{"title":"入力が不正です。","status":400,"code":"ValidationError",""" +
                        """"errors":{"ItemKey":["itemKey は 1〜32 文字で指定してください。"]}}"""
            )
        }

        val result = service.client().post("/api/Items", mapOf("a" to 1), Amount::class.java)

        assertEquals(
            ApiResult.Rejected("ValidationError", "入力が不正です。 itemKey は 1〜32 文字で指定してください。", 400),
            result
        )
    }

    @Test
    @DisplayName("エラーに付いている追加の情報を、項目名と値の組として取り出す")
    fun rejectionDetails() {

        service.handler = {
            Reply(
                500,
                """{"title":"返金に失敗しました","status":500,"code":"RefundFailed",""" +
                        """"uuid":"11111111-1111-1111-1111-111111111111","amount":1200,"bankRequestId":"abc","cause":"Busy"}"""
            )
        }

        val result = service.client().post("/api/Orders/market", mapOf("a" to 1), Amount::class.java)

        assertEquals(
            ApiResult.Rejected(
                "RefundFailed", "返金に失敗しました", 500,
                mapOf(
                    "uuid" to "11111111-1111-1111-1111-111111111111",
                    "amount" to "1200",
                    "bankRequestId" to "abc",
                    "cause" to "Busy",
                )
            ),
            result
        )
    }

    @Test
    @DisplayName("コードの付いていないエラー応答は、実行されたか分からないものとして扱う")
    fun errorWithoutCodeIsUnknown() {

        // 手前のプロキシが返す 502 など。要求がサービスに届いたかどうかは分からない
        service.handler = { Reply(502, "<html>Bad Gateway</html>") }

        val result = service.client().post("/api/Storage/add", mapOf("a" to 1), Amount::class.java)

        assertInstanceOf(ApiResult.Unknown::class.java, result)
    }

    ////////////////////////////////
    //      変わった時だけ受け取る読み取り
    ////////////////////////////////

    @Test
    @DisplayName("初回の取得では If-None-Match を付けず、本文と ETag を受け取る")
    fun fetchFirstTime() {

        service.handler = { Reply(200, """{"itemId":1,"amount":2}""", mapOf("ETag" to "\"v1\"")) }

        val result = service.client().getIfChanged("/api/Market/snapshot", null, Amount::class.java)

        assertEquals(ApiResult.Success(Fetched.Changed("\"v1\"", Amount(1, 2))), result)
        assertFalse(service.received.single().headers.containsKey("if-none-match"))
    }

    @Test
    @DisplayName("前回の ETag を付けて取得し、変わっていなければ本文なしで返る")
    fun fetchNotModified() {

        service.handler = { Reply(304) }

        val result = service.client().getIfChanged("/api/Market/snapshot", "\"v1\"", Amount::class.java)

        assertEquals(ApiResult.Success(Fetched.NotModified), result)
        assertEquals("\"v1\"", service.received.single().headers["if-none-match"])
    }

    ////////////////////////////////
    //      応答が無い場合
    ////////////////////////////////

    @Test
    @DisplayName("接続できない場合は、送っていないものとして返す")
    fun connectionRefused() {

        val client = service.client()
        service.stop()

        val result = client.post("/api/Storage/add", mapOf("a" to 1), Amount::class.java)

        assertEquals(ApiResult.NotSent(MarketServiceClient.UNAVAILABLE_MESSAGE), result)
    }

    @Test
    @DisplayName("送った後に応答が無い場合は、実行されたか分からないものとして返す")
    fun responseTimeout() {

        service.handler = { Reply(200, """{"itemId":1,"amount":2}""", delayMs = 1_000) }

        val result = service.client(requestTimeoutMs = 150).post("/api/Storage/add", mapOf("a" to 1), Amount::class.java)

        assertInstanceOf(ApiResult.Unknown::class.java, result)
        // 要求そのものはサービスに届いている
        assertEquals(1, service.received.size)
    }

    ////////////////////////////////
    //      サーキットブレーカー
    ////////////////////////////////

    @Test
    @DisplayName("続けて応答が無いと、以降は接続を試みずに即座に失敗させる")
    fun breakerOpens() {

        service.handler = { Reply(200, "{}", delayMs = 1_000) }
        val client = service.client(requestTimeoutMs = 100, failureThreshold = 2, probeIntervalMs = 60_000)

        repeat(2) { client.get("/api/Items", Amount::class.java) }

        assertFalse(client.isAvailable)

        val started = System.nanoTime()
        val result = client.post("/api/Storage/add", mapOf("a" to 1), Amount::class.java)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertEquals(ApiResult.NotSent(MarketServiceClient.UNAVAILABLE_MESSAGE), result)
        assertTrue(elapsedMs < 50, "即座に返るはずが ${elapsedMs}ms かかりました")
        // 3件目はサービスに送られていない
        assertEquals(2, service.received.size)
    }

    @Test
    @DisplayName("即座に失敗させている間も、一定間隔で1件だけ通し、応答があれば元に戻る")
    fun breakerRecovers() {

        service.handler = { Reply(200, "{}", delayMs = 1_000) }
        val client = service.client(requestTimeoutMs = 100, failureThreshold = 1, probeIntervalMs = 150)

        client.get("/api/Items", Amount::class.java)
        assertFalse(client.isAvailable)

        service.handler = { Reply(200, """{"itemId":1,"amount":2}""") }
        Thread.sleep(250)

        assertEquals(ApiResult.Success(Amount(1, 2)), client.get("/api/Items", Amount::class.java))
        assertTrue(client.isAvailable)
    }

    @Test
    @DisplayName("復帰の確認を定期取得に任せる設定では、通常の要求は期限が来ても送らず、即座に失敗させる")
    fun ordinaryRequestsNeverProbe() {

        service.handler = { Reply(200, "{}", delayMs = 1_000) }
        val client = service.client(requestTimeoutMs = 100, failureThreshold = 1, probeIntervalMs = 100)
        client.probeByPollingOnly = true

        client.get("/api/Items", Amount::class.java)
        assertFalse(client.isAvailable)

        // 確認の期限は過ぎているが、通常の要求は確認役にならない
        service.handler = { Reply(200, """{"itemId":1,"amount":2}""") }
        Thread.sleep(200)

        val started = System.nanoTime()
        val result = client.post("/api/Storage/add", mapOf("a" to 1), Amount::class.java)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertEquals(ApiResult.NotSent(MarketServiceClient.UNAVAILABLE_MESSAGE), result)
        assertTrue(elapsedMs < 50, "即座に返るはずが ${elapsedMs}ms かかりました")
        assertEquals(1, service.received.size)
        assertFalse(client.isAvailable)
    }

    @Test
    @DisplayName("復帰の確認を定期取得に任せる設定では、定期取得が通って応答があれば元に戻る")
    fun pollingProbes() {

        service.handler = { Reply(200, "{}", delayMs = 1_000) }
        val client = service.client(requestTimeoutMs = 100, failureThreshold = 1, probeIntervalMs = 100)
        client.probeByPollingOnly = true

        client.get("/api/Items", Amount::class.java)
        assertFalse(client.isAvailable)

        service.handler = { Reply(200, """{"itemId":1,"amount":2}""") }
        Thread.sleep(200)

        val polled = client.getIfChanged("/api/Market/snapshot", null, Amount::class.java, probe = true)

        assertEquals(ApiResult.Success(Fetched.Changed(null, Amount(1, 2))), polled)
        assertTrue(client.isAvailable)
        // 元に戻った後は、通常の要求も送られる
        assertEquals(ApiResult.Success(Amount(1, 2)), client.get("/api/Items", Amount::class.java))
    }

    @Test
    @DisplayName("サービスがエラーを返しただけでは、接続できないとは見なさない")
    fun rejectionDoesNotOpenBreaker() {

        service.handler = { Reply(409, FakeService.problem("InsufficientStock", "在庫が足りません", 409)) }
        val client = service.client(failureThreshold = 1)

        repeat(3) { client.post("/api/Storage/take", mapOf("a" to 1), Amount::class.java) }

        assertTrue(client.isAvailable)
        assertEquals(3, service.received.size)
    }
}
