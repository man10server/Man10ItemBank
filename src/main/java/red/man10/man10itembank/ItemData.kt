package red.man10.man10itembank

import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.java.JavaPlugin
import red.man10.man10itembank.service.ApiResult
import red.man10.man10itembank.service.Fetched
import red.man10.man10itembank.service.ItemListResponse
import red.man10.man10itembank.service.ItemResponse
import red.man10.man10itembank.service.ItemUnregisteredResponse
import red.man10.man10itembank.service.LocationBody
import red.man10.man10itembank.service.MarketServiceClient
import red.man10.man10itembank.service.RegisterItemBody
import red.man10.man10itembank.service.RequestSender
import red.man10.man10itembank.service.SnapshotResponse
import red.man10.man10itembank.service.StorageAmountResponse
import red.man10.man10itembank.service.StorageChangeBody
import red.man10.man10itembank.service.StorageListResponse
import red.man10.man10itembank.service.StorageTransferBody
import red.man10.man10itembank.service.StorageTransferResponse
import red.man10.man10itembank.service.UnregisterItemBody
import red.man10.man10itembank.util.Utility
import red.man10.man10itembank.util.Utility.itemToBase64
import red.man10.man10itembank.util.Utility.log
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.logging.Level

/**
 * 在庫操作の結果。
 *
 * 「在庫が足りない(＝正常な失敗)」と「それ以外の失敗」を区別する。
 * どちらの場合も在庫は変更されていないので、呼び出し側は現物を渡さない・返却する、のどちらかを行う。
 */
sealed interface StockResult {

    /** 成功。amountは更新後の在庫 */
    data class Updated(val amount: Int) : StockResult

    /** 在庫不足、または上限超過。在庫は変更されていない */
    data object Insufficient : StockResult

    /**
     * 取引所に接続できない、未登録のアイテム、など。在庫は変更されていない。
     *
     * @param message プレイヤーに見せられる説明
     */
    data class Error(val message: String) : StockResult
}

/**
 * 銘柄(登録アイテム)と、プレイヤーの倉庫の在庫。
 *
 * 実体は Man10MarketService が持っており、ここは API を呼ぶだけである。
 * 銘柄の一覧と現在の価格だけは、一定間隔で取得してメモリに持つ(メニューなどから頻繁に参照されるため)。
 *
 * コールバックは、通信用のスレッドから呼ばれる。Bukkit の操作をする場合は、メインスレッドへ移すこと。
 */
object ItemData {

    private const val SHUTDOWN_TIMEOUT_MS = 15_000L
    private const val ITEM_NAME_LIMIT = 128
    private const val PLAYER_NAME_LIMIT = 16
    private const val WORLD_NAME_LIMIT = 64

    @Volatile
    private var itemIndex = ConcurrentHashMap<Int, ItemIndex>()

    private lateinit var plugin: JavaPlugin
    private lateinit var client: MarketServiceClient
    private lateinit var sender: RequestSender

    private var syncThread: ScheduledExecutorService? = null

    /** 手元の銘柄一覧の版。サービス側の版と違っていたら、一覧を取り直す */
    @Volatile
    private var itemsVersion: String? = null

    /** 前回取得した市場の状態の ETag。変わっていなければ、サービスは本文を返さない */
    private var snapshotEtag: String? = null

    /** サービスから状態を取得できているか。ログを、状態の変わり目にだけ出すために持つ */
    private var connected = false

    /** 最後に市場の状態を取得できた時刻(System.currentTimeMillis)。一度も取得できていなければ 0 */
    @Volatile
    var lastSyncedAt = 0L
        private set

    /** 直近の市場の状態の取得が失敗していれば、その理由。成功していれば null */
    @Volatile
    var lastSyncError: String? = null
        private set

    /** 手元にある銘柄の数 */
    val itemCount: Int
        get() = itemIndex.size

    /**
     * 市場が開いているか。サービスから最後に取得できた値で、一度も取得できていない間は false。
     * 開閉はサービスが持っており、あるゲームサーバーで行った開閉が、全てのサーバーに反映される。
     *
     * false には「閉場している」と「まだ分からない」の両方がありうるので、
     * プレイヤーに理由を伝える時は、先に [isMarketStateKnown] を見ること。
     */
    @Volatile
    var isMarketOpen = false
        private set

    /**
     * 市場の状態を、起動してから一度でもサービスから取得できたか。
     * false の間は、開いているか閉じているかが分からない(サービスに接続できていない)。
     */
    @Volatile
    var isMarketStateKnown = false
        private set

    private val snapshotListeners = SnapshotListeners<SnapshotResponse> { e ->
        plugin.logger.log(Level.SEVERE, "市場の状態の変化を受け取る処理でエラーが発生しました", e)
    }

    /**
     * 市場の状態(開閉、銘柄の一覧の版、全銘柄の価格と最高値・最安値)が変わるたびに呼ばれる処理を登録する。
     *
     * 呼ばれるのは、手元の銘柄の一覧と価格を更新した後で、同期用のスレッドからである。
     * 値上がりの通知のように、前回との差を見る処理に使う。
     *
     * 既に状態を受け取っていれば、登録した時にも、最新の状態で一度呼ぶ(2.1.3 から)。
     * このプラグインより後に起動したプラグインも、起動直後の状態を受け取れるようにするため。
     * 登録は同期用のスレッドで行うので、この関数から戻った時点では、まだ登録が済んでいないことがある。
     */
    fun addSnapshotListener(listener: (SnapshotResponse) -> Unit) {

        val thread = syncThread

        // 起動前は、まだ状態を配っていないので、そのまま登録する
        if (thread == null) {
            snapshotListeners.add(listener)
            return
        }

        // 登録と最初の受け渡しを、状態の配布と同じスレッドに並べる。
        // 別々のスレッドで行うと、新しい状態を受け取った直後に、古い状態を受け取ることがある
        try {
            thread.execute { snapshotListeners.add(listener) }
        } catch (e: RejectedExecutionException) {
            // 停止の途中。もう状態は配らない
        }
    }
    private var syncFailureLogged = false

    /**
     * 起動処理。サービスに繋がらなくても起動し、繋がった時点で銘柄の一覧を読み込む。
     * (サービスの再起動のたびに、ゲームサーバー側の操作が必要にならないようにするため)
     *
     * @param syncIntervalMs 銘柄の一覧と価格を取得する間隔
     */
    fun start(plugin: JavaPlugin, client: MarketServiceClient, sender: RequestSender, syncIntervalMs: Long) {

        this.plugin = plugin
        this.client = client
        this.sender = sender

        // サービスが落ちている間の復帰の確認は、下の定期取得が行う。
        // プレイヤーの操作を確認役にすると、失敗の表示が接続タイムアウトの分だけ遅れる
        client.probeByPollingOnly = true

        syncThread = Executors.newSingleThreadScheduledExecutor { job ->
            Thread(job, "Man10ItemBank-Sync").also { it.isDaemon = true }
        }.also {
            it.scheduleWithFixedDelay({ sync() }, 0, syncIntervalMs, TimeUnit.MILLISECONDS)
        }
    }

    /**
     * 実行中の要求が終わるのを待ってから止める。
     */
    fun shutdown() {

        syncThread?.shutdownNow()
        syncThread = null

        sender.shutdown(SHUTDOWN_TIMEOUT_MS)
    }

    //処理が詰まった時に確認するためのもの
    fun getQueueSize(): Int {
        return sender.pendingCount
    }

    fun getItemData(id: Int): ItemIndex? {
        return itemIndex[id]
    }

    //ItemStackからItemIndex取得
    fun getItemData(item: ItemStack): ItemIndex? {
        return itemIndex.values.firstOrNull { it.item?.isSimilar(item) ?: false }
    }

    //KeyからItemIndex取得
    fun getItemData(key: String): ItemIndex? {
        return itemIndex.values.firstOrNull { it.itemKey == key }
    }

    fun getID(key: String): Int {
        return getItemData(key)?.id ?: -1
    }

    fun getItemIndexMap(): Map<Int, ItemIndex> {
        return itemIndex
    }

    /**
     * ItemIndexに新規アイテムを登録する。
     * callBackの引数は失敗の理由で、nullは成功。
     */
    fun registerItem(
        player: Player,
        key: String,
        item: ItemStack,
        initialPrice: Long,
        tick: Double,
        callBack: (String?) -> Unit = {}
    ) {

        val base64 = runCatching { itemToBase64(item) }.getOrNull()

        if (base64 == null) {
            plugin.logger.severe("アイテムのシリアライズに失敗しました item_key:$key")
            callBack.invoke("アイテムを保存できる形に変換できませんでした")
            return
        }

        val body = RegisterItemBody(
            requestId = UUID.randomUUID(),
            orderUuid = player.uniqueId,
            orderPlayerName = player.name.take(PLAYER_NAME_LIMIT),
            itemKey = key,
            itemName = (item.i18NDisplayName ?: "").take(ITEM_NAME_LIMIT),
            initialPrice = initialPrice,
            tick = tick,
            base64 = base64,
        )

        sender.post("アイテム登録 item_key=$key", "/api/Items", body, ItemResponse::class.java) { result ->

            if (result is ApiResult.Success) {
                // 次の定期取得を待たずに、登録したアイテムを使えるようにする
                loadItemIndex()
                log("アイテムインデックス登録 item_key:${key}", player)
            }

            callBack.invoke(errorMessage(result))
        }
    }

    /**
     * アイテムを削除する。板に指値が残っているアイテムは削除できない。
     * callBackの引数は失敗の理由で、nullは成功。
     */
    fun unregisterItem(player: Player, id: Int, callBack: (String?) -> Unit = {}) {

        val body = UnregisterItemBody(
            requestId = UUID.randomUUID(),
            orderUuid = player.uniqueId,
            orderPlayerName = player.name.take(PLAYER_NAME_LIMIT),
        )

        sender.post(
            "アイテム削除 item_id=$id", "/api/Items/$id/unregister", body, ItemUnregisteredResponse::class.java
        ) { result ->

            if (result is ApiResult.Success) {
                loadItemIndex()
                log("アイテムインデックス削除 item_key:${result.value.itemKey}", player)
            }

            callBack.invoke(errorMessage(result))
        }
    }

    ////////////////////////////////////////////////////////////
    //      在庫操作
    ////////////////////////////////////////////////////////////

    /**
     * 在庫を増減する。失敗理由まで受け取れるので、プラグイン内からはこれを使う。
     *
     * @param delta 正で追加、負で取り出し
     * @param action 台帳に残す操作の種類。追加は AddItem / PutItem / OpAddItem / ReturnItem / AutoCollect、
     *               取り出しは TakeItem / OpTakeItem
     */
    fun changeItemAmount(
        order: UUID?,
        target: UUID,
        id: Int,
        delta: Int,
        action: String,
        callBack: (StockResult) -> Unit = {}
    ) {

        if (id <= 0) {
            callBack.invoke(StockResult.Error("未登録のアイテムです"))
            return
        }

        if (delta == 0) {
            callBack.invoke(StockResult.Error("個数が不正です"))
            return
        }

        // 取り出しで Int.MIN_VALUE が渡された場合、符号を反転すると int に収まらない
        if (delta == Int.MIN_VALUE) {
            callBack.invoke(StockResult.Insufficient)
            return
        }

        val path = if (delta > 0) "/api/Storage/add" else "/api/Storage/take"
        val body = changeBody(order, target, id, if (delta > 0) delta else -delta, action)

        sender.post(
            "在庫更新($action) target=$target item_id=$id delta=$delta requestId=${body.requestId}",
            path, body, StorageAmountResponse::class.java
        ) { result ->
            callBack.invoke(toStockResult(result) { it.amount })
        }
    }

    /**
     * アイテムを別のプレイヤーへ移す。
     * 減算と加算はサービス側の1つのトランザクションで行われるため、片側だけ成功することがない。
     * callBackに渡る在庫は、送付元の残り。
     */
    fun transferItem(
        order: UUID?,
        from: UUID,
        to: UUID,
        id: Int,
        amount: Int,
        callBack: (StockResult) -> Unit = {}
    ) {

        if (id <= 0) {
            callBack.invoke(StockResult.Error("未登録のアイテムです"))
            return
        }

        if (amount <= 0) {
            callBack.invoke(StockResult.Error("送付する個数が不正です"))
            return
        }

        if (from == to) {
            callBack.invoke(StockResult.Error("自分自身には送れません"))
            return
        }

        val body = StorageTransferBody(
            requestId = UUID.randomUUID(),
            orderUuid = order,
            orderPlayerName = order?.let { nameOf(it) },
            fromUuid = from,
            fromPlayerName = nameOf(from),
            toUuid = to,
            toPlayerName = nameOf(to),
            itemId = id,
            amount = amount,
            location = locationOf(order),
        )

        sender.post(
            "アイテム送付 from=$from to=$to item_id=$id amount=$amount requestId=${body.requestId}",
            "/api/Storage/transfer", body, StorageTransferResponse::class.java
        ) { result ->
            callBack.invoke(toStockResult(result) { it.fromAmount })
        }
    }

    //返り値は在庫。失敗時はコールバックが呼ばれない(詳細が必要な場合はchangeItemAmountを使う)
    fun addItemAmount(order: UUID?, target: UUID, id: Int, amount: Int, callBack: (Int) -> Unit = {}) {

        if (amount < 0) {
            plugin.logger.severe("addItemAmountに負の数が渡されました target=$target item_id=$id amount=$amount")
            return
        }

        changeItemAmount(order, target, id, amount, "AddItem") {
            if (it is StockResult.Updated) callBack.invoke(it.amount)
        }
    }

    //返り値は在庫(取り出せなかった場合はnull)
    fun takeItemAmount(order: UUID?, target: UUID, id: Int, amount: Int, callBack: (Int?) -> Unit = {}) {

        if (amount < 0) {
            plugin.logger.severe("takeItemAmountに負の数が渡されました target=$target item_id=$id amount=$amount")
            callBack.invoke(null)
            return
        }

        changeItemAmount(order, target, id, -amount, "TakeItem") {
            callBack.invoke((it as? StockResult.Updated)?.amount)
        }
    }

    //アイテム数を設定する 返り値は最新の在庫(nullは失敗)
    fun setItemAmount(order: UUID?, target: UUID, id: Int, amount: Int, callBack: (Int?) -> Unit = {}) {

        if (id <= 0) {
            callBack.invoke(null)
            return
        }

        val newAmount = if (amount < 0) 0 else amount
        val body = changeBody(order, target, id, newAmount, null)

        sender.post(
            "在庫設定 target=$target item_id=$id amount=$newAmount requestId=${body.requestId}",
            "/api/Storage/set", body, StorageAmountResponse::class.java
        ) { result ->
            callBack.invoke((result as? ApiResult.Success)?.value?.amount)
        }
    }

    //アイテム数を取得する、callBack関数は、取得後に走る処理、引数のresultが取得した数(-1は失敗)
    fun getItemAmount(uuid: UUID, id: Int, callBack: (Int) -> Unit = {}) {

        if (id <= 0) {
            callBack.invoke(-1)
            return
        }

        sender.execute {
            val result = client.get("/api/Storage/$uuid/$id", StorageAmountResponse::class.java)
            callBack.invoke((result as? ApiResult.Success)?.value?.amount ?: -1)
        }
    }

    /**
     * プレイヤーが持っている在庫を、まとめて取得する。メニューを開く時は、銘柄ごとに取得せずこれを使う。
     * callBackの引数は「銘柄ID → 在庫」で、在庫が0の銘柄は含まない。nullは失敗。
     */
    fun getStorage(uuid: UUID, callBack: (Map<Int, Int>?) -> Unit) {

        sender.execute {

            val result = client.get("/api/Storage/$uuid", StorageListResponse::class.java)

            if (result is ApiResult.Success) {
                callBack.invoke(result.value.items.orEmpty().associate { it.itemId to it.amount })
            } else {
                callBack.invoke(null)
            }
        }
    }

    ////////////////////////////////////////////////////////////
    //      要求の組み立て
    ////////////////////////////////////////////////////////////

    private fun changeBody(order: UUID?, target: UUID, id: Int, amount: Int, action: String?) = StorageChangeBody(
        requestId = UUID.randomUUID(),
        orderUuid = order,
        orderPlayerName = order?.let { nameOf(it) },
        uuid = target,
        playerName = nameOf(target),
        itemId = id,
        amount = amount,
        action = action,
        location = locationOf(order),
    )

    /**
     * サービスに渡すプレイヤー名。
     * オフラインプレイヤーの名前解決はMojang APIへの問い合わせでブロックしうるため、
     * オンラインのプレイヤーを優先して引く。名前が分からない場合はUUIDで代用する。
     */
    private fun nameOf(uuid: UUID): String {
        val name = Bukkit.getPlayer(uuid)?.name
            ?: Bukkit.getOfflinePlayer(uuid).name
            ?: uuid.toString()
        return name.take(PLAYER_NAME_LIMIT)
    }

    /** 操作したプレイヤーがいる場所。オフライン、またはコンソールからの操作では null */
    private fun locationOf(order: UUID?): LocationBody? {
        val location = order?.let { Bukkit.getPlayer(it) }?.location ?: return null
        val world = location.world?.name ?: return null
        return LocationBody(world.take(WORLD_NAME_LIMIT), location.x, location.y, location.z)
    }

    private fun <T> toStockResult(result: ApiResult<T>, amount: (T) -> Int): StockResult = when (result) {
        is ApiResult.Success -> StockResult.Updated(amount(result.value))
        is ApiResult.Rejected ->
            if (result.code == "InsufficientStock") StockResult.Insufficient
            else StockResult.Error(result.message)

        is ApiResult.NotSent -> StockResult.Error(result.message)
        // RequestSender は結果が確定するまで再送するので、ここには来ない
        is ApiResult.Unknown -> StockResult.Error(result.message)
    }

    /** 失敗の理由。成功ならnull */
    private fun errorMessage(result: ApiResult<*>): String? = when (result) {
        is ApiResult.Success -> null
        is ApiResult.Rejected -> result.message
        is ApiResult.NotSent -> result.message
        is ApiResult.Unknown -> result.message
    }

    ////////////////////////////////////////////////////////////
    //      ItemIndex と価格
    ////////////////////////////////////////////////////////////

    /**
     * 市場の現在の状態を取得し、手元の価格に反映する。銘柄の一覧が変わっていたら取り直す。
     * 同期用のスレッドから、一定間隔で呼ばれる。
     */
    private fun sync() {

        try {

            val result = client.getIfChanged(
                "/api/Market/snapshot", snapshotEtag, SnapshotResponse::class.java, probe = true
            )

            if (result !is ApiResult.Success) {
                onSyncFailed(errorMessage(result) ?: "")
                return
            }

            val fetched = result.value

            if (fetched is Fetched.Changed) {

                val snapshot = fetched.value

                // 一覧を取り直せなかった場合は ETag を進めず、次回もう一度本文を受け取る
                if (snapshot.itemsVersion != itemsVersion && !loadItemIndex()) {
                    onSyncFailed("銘柄の一覧を取得できませんでした")
                    return
                }

                snapshot.prices.orEmpty().forEach { price ->
                    val data = itemIndex[price.itemId] ?: return@forEach
                    data.price = price.price
                    data.bid = price.bid
                    data.ask = price.ask
                }

                isMarketOpen = snapshot.marketOpen
                isMarketStateKnown = true
                snapshotEtag = fetched.etag

                snapshotListeners.publish(snapshot)
            }

            lastSyncedAt = System.currentTimeMillis()
            lastSyncError = null

            if (!connected) {
                connected = true
                plugin.logger.info("Man10MarketService から価格を取得しています (${itemIndex.size}銘柄)")
            }

        } catch (e: Throwable) {
            // 例外で抜けると以降の定期実行が止まるため、ここで受ける
            plugin.logger.log(Level.SEVERE, "価格の取得でエラーが発生しました", e)
        }
    }

    private fun onSyncFailed(reason: String) {

        // 一定間隔で呼ばれ続けるので、取得できなくなった時(と、起動してから一度も取得できていない時)に1回だけ出す
        if (connected || !syncFailureLogged) {
            plugin.logger.severe("Man10MarketService から価格を取得できません(最後に取得できた値を使い続けます): $reason")
        }

        syncFailureLogged = true
        connected = false
        lastSyncError = reason.ifBlank { "理由は分かりません" }
    }

    /**
     * ItemIndexの読み込み。
     *
     * 失敗した場合は、既存のキャッシュを維持する。
     * (空にすると、メニューなどの data.item!! がNPEになる)
     */
    @Synchronized
    private fun loadItemIndex(): Boolean {

        val result = client.get("/api/Items", ItemListResponse::class.java)

        if (result !is ApiResult.Success) {
            plugin.logger.severe("ItemIndexの読み込みに失敗しました(既存のキャッシュを維持します): ${errorMessage(result)}")
            return false
        }

        val index = ConcurrentHashMap<Int, ItemIndex>()

        for (item in result.value.items.orEmpty()) {

            val data = ItemIndex()

            data.id = item.itemId
            data.itemKey = item.itemKey
            data.price = item.price
            data.bid = item.bid
            data.ask = item.ask
            data.tick = item.tick

            //1件の破損データで全体の読み込みを失敗させない
            data.item = runCatching { Utility.itemFromBase64(item.base64 ?: "") }.getOrNull()

            if (data.item == null) {
                log("ID:${data.id},Name:${data.itemKey} アイテムデータの取得に失敗！")
                continue
            }

            index[data.id] = data
        }

        itemIndex = index
        itemsVersion = result.value.itemsVersion

        log("ItemIndexを読み込みました (${index.size}件)")

        return true
    }

    class ItemIndex {

        var id: Int = 0
        var itemKey: String = ""//識別名

        // 価格は Man10MarketService が持っている値の写しで、一定間隔で更新される
        @Volatile
        var price: Double = 0.0

        @Volatile
        var bid: Double = 0.0

        @Volatile
        var ask: Double = 0.0
        var tick: Double = 0.0

        // 呼び出し側が受け取ったItemStackを編集してもItemIndexの原本が変わらないようにする
        var item: ItemStack? = null
            get() = field?.clone()
    }
}
