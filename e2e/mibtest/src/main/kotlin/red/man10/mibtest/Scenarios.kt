package red.man10.mibtest

import red.man10.man10itembank.ItemData
import red.man10.man10itembank.Man10ItemBank
import red.man10.man10itembank.StockResult
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 実サーバーから、実物の Man10MarketService に対して在庫操作を叩き、DBの中身で結果を照合する。
 *
 * ItemData のコールバックは通信用のスレッドから呼ばれるため、
 * このクラスは必ずメインスレッド以外から実行すること。
 */
class Scenarios(private val plugin: MibTest, private val db: Db) {

    private companion object {
        const val OP_TIMEOUT_SEC = 30L
        const val MAX_AMOUNT = Int.MAX_VALUE
    }

    private val passed = mutableListOf<String>()
    private val failed = mutableListOf<String>()

    fun runAll(itemKey: String): String {

        val itemId = ItemData.getID(itemKey)

        if (itemId == -1) {
            return "RESULT pass=0 fail=1 (item_key=$itemKey が ItemIndex に読み込まれていません)"
        }

        plugin.logger.info("item_key=$itemKey item_id=$itemId で検証を開始します")

        stockBasics(itemId)
        setAmountBehaviour(itemId)
        transferBehaviour(itemId)
        rejections(itemId)
        logConsistency(itemId)
        concurrency(itemId)
        storageList(itemId)
        autoCollect(itemId)

        return "RESULT pass=${passed.size} fail=${failed.size}"
    }

    fun report(): String = buildString {
        passed.forEach { appendLine("PASS  $it") }
        failed.forEach { appendLine("FAIL  $it") }
    }

    ////////////////////////////////////////////////////////////
    //      シナリオ
    ////////////////////////////////////////////////////////////

    /**
     * 倉庫行の作成と相対更新。
     *
     * シナリオ同士が状態を共有すると、1つ失敗しただけで後続が連鎖して落ち、
     * 本当の原因が分からなくなる。各シナリオは自分でUUIDと初期在庫を用意する。
     */
    private fun stockBasics(itemId: Int) {

        scenario("add_creates_row_once") {

            val uuid = UUID.randomUUID()

            expect("初回追加", StockResult.Updated(100), change(uuid, itemId, 100))
            expect("行数", 1, db.storageRowCount(uuid.toString(), itemId))

            expect("2回目の追加", StockResult.Updated(150), change(uuid, itemId, 50))
            expect("行数は増えない", 1, db.storageRowCount(uuid.toString(), itemId))
            expect("DB上の在庫", 150, db.stock(uuid.toString(), itemId))
        }

        scenario("take_reduces_stock") {

            val uuid = UUID.randomUUID()
            expect("準備", StockResult.Updated(150), change(uuid, itemId, 150))

            expect("取り出し", StockResult.Updated(120), change(uuid, itemId, -30))
            expect("DB上の在庫", 120, db.stock(uuid.toString(), itemId))
        }

        scenario("insufficient_leaves_db_untouched") {

            val uuid = UUID.randomUUID()
            expect("準備", StockResult.Updated(120), change(uuid, itemId, 120))

            val result = change(uuid, itemId, -121)

            expect("在庫不足の判定", StockResult.Insufficient, result)
            expect("在庫は変化しない", 120, db.stock(uuid.toString(), itemId))
        }

        scenario("overflow_is_rejected") {

            val overflowUuid = UUID.randomUUID()

            setAmount(overflowUuid, itemId, MAX_AMOUNT - 5)
            expect("準備", MAX_AMOUNT - 5, db.stock(overflowUuid.toString(), itemId))

            val result = change(overflowUuid, itemId, 10)

            expect("上限超過の判定", StockResult.Insufficient, result)
            expect("在庫は変化しない", MAX_AMOUNT - 5, db.stock(overflowUuid.toString(), itemId))
        }
    }

    /** 絶対値設定と、台帳に残る変動量 */
    private fun setAmountBehaviour(itemId: Int) {

        val uuid = UUID.randomUUID()

        scenario("set_amount_records_delta_not_absolute") {

            change(uuid, itemId, 200)

            expect("設定後の在庫", 500, setAmount(uuid, itemId, 500))

            val last = db.lastLog(uuid.toString(), itemId)
                ?: throw AssertionError("storage_log に記録がありません")

            expect("action", "SetItem", last.first)
            expect("edit_amount は変動量", 300, last.second)
            expect("storage_amount は設定後の在庫", 500, last.third)
        }

        scenario("negative_set_clamps_to_zero") {

            val zeroUuid = UUID.randomUUID()

            change(zeroUuid, itemId, 10)
            expect("負数指定は0になる", 0, setAmount(zeroUuid, itemId, -50))
            expect("DB上の在庫", 0, db.stock(zeroUuid.toString(), itemId))
        }
    }

    /** 送付は片側だけ成立してはいけない */
    private fun transferBehaviour(itemId: Int) {

        scenario("transfer_moves_both_sides_atomically") {

            val from = UUID.randomUUID()
            val to = UUID.randomUUID()

            change(from, itemId, 100)
            change(to, itemId, 20)

            expect("送付元の残り", StockResult.Updated(60), transfer(from, to, itemId, 40))

            expect("送付元DB", 60, db.stock(from.toString(), itemId))
            expect("送付先DB", 60, db.stock(to.toString(), itemId))
        }

        scenario("transfer_insufficient_keeps_both_sides") {

            val from = UUID.randomUUID()
            val to = UUID.randomUUID()

            change(from, itemId, 10)
            change(to, itemId, 5)

            expect("在庫不足", StockResult.Insufficient, transfer(from, to, itemId, 999))

            expect("送付元DB", 10, db.stock(from.toString(), itemId))
            expect("送付先DB", 5, db.stock(to.toString(), itemId))
        }

        scenario("transfer_overflow_does_not_lose_sender_stock") {

            val from = UUID.randomUUID()
            val to = UUID.randomUUID()

            change(from, itemId, 100)
            setAmount(to, itemId, MAX_AMOUNT)

            //受け取り側が上限。減算だけ通ると送付元のアイテムが消える
            expect("上限超過で中止", StockResult.Insufficient, transfer(from, to, itemId, 50))

            expect("送付元DB(消えていないこと)", 100, db.stock(from.toString(), itemId))
            expect("送付先DB", MAX_AMOUNT, db.stock(to.toString(), itemId))
        }
    }

    /** 不正な入力 */
    private fun rejections(itemId: Int) {

        scenario("transfer_to_self_is_rejected") {

            val uuid = UUID.randomUUID()
            change(uuid, itemId, 100)

            val result = transfer(uuid, uuid, itemId, 10)

            if (result !is StockResult.Error) throw AssertionError("自分自身への送付が拒否されていません: $result")
            expect("在庫は変化しない", 100, db.stock(uuid.toString(), itemId))
        }

        scenario("unknown_item_is_rejected") {

            //プラグインは銘柄を知らなくてもサービスに問い合わせ、サービスが断る
            val result = change(UUID.randomUUID(), 999_999, 10)

            if (result !is StockResult.Error) throw AssertionError("未登録アイテムが拒否されていません: $result")
        }

        scenario("transfer_with_zero_amount_is_rejected") {

            val from = UUID.randomUUID()
            val to = UUID.randomUUID()
            change(from, itemId, 50)

            val result = transfer(from, to, itemId, 0)

            if (result !is StockResult.Error) throw AssertionError("0個の送付が拒否されていません: $result")
            expect("在庫は変化しない", 50, db.stock(from.toString(), itemId))
        }
    }

    /** storage_log の合計が実在庫と一致すること */
    private fun logConsistency(itemId: Int) {

        scenario("logged_deltas_sum_to_stock") {

            val uuid = UUID.randomUUID()

            change(uuid, itemId, 500)
            change(uuid, itemId, -120)
            change(uuid, itemId, 30)
            setAmount(uuid, itemId, 999)
            change(uuid, itemId, -99)

            val stock = db.stock(uuid.toString(), itemId)
            val logged = db.loggedDelta(uuid.toString(), itemId)

            expect("実在庫", 900, stock)
            //edit_amount が符号付きで記録されていれば、合計は在庫と一致する
            expect("storage_log の変動量合計", stock.toLong(), logged)
        }
    }

    /** プラグインは要求を並行して送る。同じ在庫への加算が失われないこと */
    private fun concurrency(itemId: Int) {

        scenario("concurrent_adds_are_not_lost") {

            val uuid = UUID.randomUUID()

            val threads = 8
            val perThread = 25
            val pool = Executors.newFixedThreadPool(threads)
            val errors = java.util.Collections.synchronizedList(mutableListOf<String>())

            try {
                val futures = (1..threads).map {
                    pool.submit {
                        repeat(perThread) {
                            val result = runCatching { change(uuid, itemId, 1) }.getOrElse { e -> StockResult.Error(e.toString()) }
                            if (result !is StockResult.Updated) errors.add(result.toString())
                        }
                    }
                }
                futures.forEach { it.get(120, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }

            if (errors.isNotEmpty()) throw AssertionError("並列の追加でエラー: ${errors.first()}")

            expect("並列の追加の反映数", threads * perThread, db.stock(uuid.toString(), itemId))
            expect("台帳の行数", threads * perThread, db.logRowCount(uuid.toString(), itemId))
        }
    }

    /** メニューが使う、在庫の一覧 */
    private fun storageList(itemId: Int) {

        scenario("storage_list_returns_holdings") {

            val uuid = UUID.randomUUID()
            change(uuid, itemId, 42)

            val latch = CountDownLatch(1)
            var storage: Map<Int, Int>? = null

            ItemData.getStorage(uuid) {
                storage = it
                latch.countDown()
            }

            if (!latch.await(OP_TIMEOUT_SEC, TimeUnit.SECONDS)) throw AssertionError("在庫の一覧がタイムアウトしました")

            expect("在庫の一覧", mapOf(itemId to 42), storage)
        }
    }

    /** 自動回収のまとめ送り */
    private fun autoCollect(itemId: Int) {

        scenario("autocollect_is_sent_as_one_batch") {

            val first = UUID.randomUUID()
            val second = UUID.randomUUID()
            val collector = Man10ItemBank.autoCollector

            collector.add(first, "E2EFirst", itemId, 64)
            collector.add(first, "E2EFirst", itemId, 36)
            collector.add(second, "E2ESecond", itemId, 5)

            (collector.flush(first) ?: throw AssertionError("送信を開始できませんでした")).get(OP_TIMEOUT_SEC, TimeUnit.SECONDS)

            expect("拾った分が合算されて倉庫に入る", 100, db.stock(first.toString(), itemId))
            expect("台帳の行は1件", 1, db.logRowCount(first.toString(), itemId))
            expect("台帳の action", "AutoCollect", db.lastLog(first.toString(), itemId)?.first)
            expect("指定していないプレイヤーの分は送られない", 0, db.stock(second.toString(), itemId))

            (collector.flush() ?: throw AssertionError("送信を開始できませんでした")).get(OP_TIMEOUT_SEC, TimeUnit.SECONDS)

            expect("全員分の送信で残りも入る", 5, db.stock(second.toString(), itemId))
        }
    }

    ////////////////////////////////////////////////////////////
    //      土台
    ////////////////////////////////////////////////////////////

    private fun scenario(name: String, block: () -> Unit) {
        try {
            block()
            passed.add(name)
            plugin.logger.info("PASS  $name")
        } catch (e: Throwable) {
            val message = e.message ?: e.toString()
            failed.add("$name : $message")
            plugin.logger.warning("FAIL  $name : $message")
        }
    }

    private fun expect(what: String, expected: Any?, actual: Any?) {
        if (expected != actual) throw AssertionError("$what expected=$expected actual=$actual")
    }

    private fun change(target: UUID, itemId: Int, delta: Int): StockResult {

        val latch = CountDownLatch(1)
        var result: StockResult? = null

        ItemData.changeItemAmount(target, target, itemId, delta, if (delta > 0) "AddItem" else "TakeItem") {
            result = it
            latch.countDown()
        }

        if (!latch.await(OP_TIMEOUT_SEC, TimeUnit.SECONDS)) throw AssertionError("在庫操作がタイムアウトしました")

        return result ?: throw AssertionError("結果が返りませんでした")
    }

    private fun transfer(from: UUID, to: UUID, itemId: Int, amount: Int): StockResult {

        val latch = CountDownLatch(1)
        var result: StockResult? = null

        ItemData.transferItem(from, from, to, itemId, amount) {
            result = it
            latch.countDown()
        }

        if (!latch.await(OP_TIMEOUT_SEC, TimeUnit.SECONDS)) throw AssertionError("送付がタイムアウトしました")

        return result ?: throw AssertionError("結果が返りませんでした")
    }

    private fun setAmount(target: UUID, itemId: Int, amount: Int): Int? {

        val latch = CountDownLatch(1)
        var result: Int? = null

        ItemData.setItemAmount(target, target, itemId, amount) {
            result = it
            latch.countDown()
        }

        if (!latch.await(OP_TIMEOUT_SEC, TimeUnit.SECONDS)) throw AssertionError("在庫設定がタイムアウトしました")

        return result
    }
}
