package red.man10.man10itembank

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import red.man10.man10itembank.service.MarketServiceClient
import red.man10.man10itembank.testsupport.FakeService
import red.man10.man10itembank.testsupport.FakeService.Reply
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger

/**
 * 自動回収のまとめ送りの検証。偽のサービスに対して実行する。
 */
class AutoCollectorTest {

    private val steve = UUID.fromString("11111111-1111-1111-1111-111111111111")
    private val alex = UUID.fromString("22222222-2222-2222-2222-222222222222")

    private val service = FakeService().also {
        it.handler = { Reply(200, """{"applied":0,"rejected":[]}""") }
    }

    private val rejected = CopyOnWriteArrayList<String>()
    private var collector: AutoCollector? = null

    @AfterEach
    fun tearDown() {
        collector?.shutdown(1_000)
        service.close()
    }

    private fun collector(client: MarketServiceClient = service.client()): AutoCollector =
        AutoCollector(client, Logger.getLogger("AutoCollectorTest"), retryDelayMs = 100) { uuid, itemId, amount, reason ->
            rejected.add("$uuid/$itemId/$amount/$reason")
        }.also { collector = it }

    private fun AutoCollector.flushAndWait(uuid: UUID? = null) {
        flush(uuid)!!.get(3, TimeUnit.SECONDS)
    }

    private fun body(index: Int): JsonObject = JsonParser.parseString(service.received[index].body).asJsonObject

    /** 送られた項目を「uuid/銘柄ID/個数」の形にして、順序に依らず比べられるようにする */
    private fun entries(index: Int): Set<String> = body(index).getAsJsonArray("entries").map {
        val entry = it.asJsonObject
        "${entry["uuid"].asString}/${entry["itemId"].asInt}/${entry["amount"].asInt}"
    }.toSet()

    @Test
    @DisplayName("拾った分をプレイヤー・アイテムごとに合算し、全員分を1回の要求で送る")
    fun sendsEveryoneInOneRequest() {

        val target = collector()

        target.add(steve, "Steve", 3, 10)
        target.add(steve, "Steve", 3, 5)
        target.add(steve, "Steve", 7, 1)
        target.add(alex, "Alex", 3, 64)

        target.flushAndWait()

        assertEquals(1, service.received.size)
        assertEquals("/api/Storage/add-batch", service.received[0].path)
        assertEquals("AutoCollect", body(0)["action"].asString)
        assertEquals(setOf("$steve/3/15", "$steve/7/1", "$alex/3/64"), entries(0))
        assertEquals(0, target.pendingCount)
    }

    @Test
    @DisplayName("項目には、拾った時のプレイヤー名を付けて送る")
    fun sendsPlayerName() {

        val target = collector()
        target.add(steve, "Steve", 3, 1)

        target.flushAndWait()

        assertEquals("Steve", body(0).getAsJsonArray("entries")[0].asJsonObject["playerName"].asString)
    }

    @Test
    @DisplayName("溜めている分が無ければ、何も送らない")
    fun sendsNothingWhenEmpty() {

        val target = collector()

        target.flushAndWait()

        assertTrue(service.received.isEmpty())
    }

    @Test
    @DisplayName("プレイヤーを指定した場合は、そのプレイヤーの分だけを送る")
    fun flushesOnePlayer() {

        val target = collector()
        target.add(steve, "Steve", 3, 10)
        target.add(alex, "Alex", 3, 64)

        target.flushAndWait(steve)

        assertEquals(setOf("$steve/3/10"), entries(0))
        assertEquals(1, target.pendingCount)
    }

    @Test
    @DisplayName("項目が上限を超える場合は、複数の要求に分けて送る")
    fun splitsLargeBatch() {

        val target = collector()
        repeat(AutoCollector.MAX_ENTRIES + 1) { target.add(steve, "Steve", it + 1, 1) }

        target.flushAndWait()

        assertEquals(2, service.received.size)
        assertEquals(AutoCollector.MAX_ENTRIES, entries(0).size)
        assertEquals(1, entries(1).size)
    }

    @Test
    @DisplayName("サービスが個別に受け付けなかった項目は、返却の処理に渡す")
    fun reportsRejectedEntries() {

        service.handler = {
            Reply(200, """{"applied":1,"rejected":[{"uuid":"$alex","itemId":7,"amount":12,"reason":"ItemNotFound"}]}""")
        }

        val target = collector()
        target.add(steve, "Steve", 3, 10)
        target.add(alex, "Alex", 7, 12)

        target.flushAndWait()

        assertEquals(listOf("$alex/7/12/ItemNotFound"), rejected.toList())
        assertEquals(0, target.pendingCount)
    }

    @Test
    @DisplayName("接続できなかった分は、捨てずに溜めたまま持ち続ける")
    fun keepsItemsWhenNotSent() {

        val target = collector(service.client())
        target.add(steve, "Steve", 3, 10)
        service.stop()

        target.flushAndWait()

        assertEquals(1, target.pendingCount)
    }

    @Test
    @DisplayName("全体が断られた分は溜めている分に戻し、次回は新しい requestId で送り直す")
    fun retriesRejectedBatchWithNewRequestId() {

        val calls = AtomicInteger(0)
        service.handler = {
            if (calls.incrementAndGet() == 1) Reply(503, FakeService.problem("Busy", "混み合っています", 503))
            else Reply(200, """{"applied":1,"rejected":[]}""")
        }

        val target = collector()
        target.add(steve, "Steve", 3, 10)

        target.flushAndWait()
        assertEquals(1, target.pendingCount)

        target.add(steve, "Steve", 3, 5)
        target.flushAndWait()

        assertEquals(setOf("$steve/3/15"), entries(1))
        assertNotEquals(body(0)["requestId"].asString, body(1)["requestId"].asString)
        assertEquals(0, target.pendingCount)
    }

    @Test
    @DisplayName("応答が無かった分は、その後に拾った分と混ぜずに、同じ requestId・同じ内容で再送する")
    fun resendsSameBatchWhenResultIsUnknown() {

        val calls = AtomicInteger(0)
        service.handler = {
            // 1回目だけ応答を返さない(サービス側では実行済みで、応答だけが届かなかった場合に当たる)
            if (calls.incrementAndGet() == 1) Reply(200, """{"applied":1,"rejected":[]}""", delayMs = 1_000)
            else Reply(200, """{"applied":1,"rejected":[]}""")
        }

        val target = collector(service.client(requestTimeoutMs = 100, failureThreshold = 100))
        target.add(steve, "Steve", 3, 10)

        target.flushAndWait()

        // 結果が分からない間に拾った分
        target.add(steve, "Steve", 3, 5)

        val deadline = System.currentTimeMillis() + 3_000
        while (service.received.size < 2 && System.currentTimeMillis() < deadline) Thread.sleep(20)

        assertEquals(service.received[0].body, service.received[1].body)
        assertEquals(setOf("$steve/3/10"), entries(1))

        target.flushAndWait()

        assertEquals(setOf("$steve/3/5"), entries(2))
        assertNotEquals(body(0)["requestId"].asString, body(2)["requestId"].asString)
        assertEquals(0, target.pendingCount)
    }

    @Test
    @DisplayName("停止時に、溜めている分を送る")
    fun flushesOnShutdown() {

        val target = collector()
        target.add(steve, "Steve", 3, 10)

        target.shutdown(1_000)
        collector = null

        assertEquals(setOf("$steve/3/10"), entries(0))
        assertEquals(0, target.pendingCount)
    }

    @Test
    @DisplayName("停止時に送れなかった分は、未確認として残す")
    fun reportsUnsentOnShutdown() {

        val client = service.client()
        val target = collector(client)
        target.add(steve, "Steve", 3, 10)
        service.stop()

        target.shutdown(1_000)
        collector = null

        assertEquals(1, target.pendingCount)
    }
}
