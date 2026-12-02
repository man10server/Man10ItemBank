package red.man10.man10itembank

import red.man10.man10itembank.service.ApiResult
import red.man10.man10itembank.service.MarketServiceClient
import red.man10.man10itembank.service.StorageAddBatchResponse
import red.man10.man10itembank.service.StorageBatchBody
import red.man10.man10itembank.service.StorageBatchEntryBody
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger

/**
 * 自動回収で拾ったアイテムを溜め、まとめて倉庫へ送る。
 *
 * アイテムを拾うたびに送ると、採掘中のプレイヤーの人数と拾う頻度に比例して通信が増える。
 * そこで、拾った分をプレイヤー・アイテムごとに合算して持ち、一定間隔で全員分を1回の要求にまとめて送る。
 * ログアウト時とプラグイン停止時にも送る。
 *
 * 拾ったアイテムはその場でワールドから消えているので、送れなかった分は捨てずに持ち続ける。
 * - 断られた・送っていない場合は、倉庫に入っていないので、溜めている分に戻して次回に送る
 * - 送ったが応答が無い場合は、入ったかどうかが分からないので、その後に拾った分とは混ぜずに、
 *   同じ requestId・同じ内容で再送する(サービスは同じ requestId の要求を二重に実行しない)
 *
 * サービスが落ちたままゲームサーバーが止まると、溜めていた分は失われる(内容はサーバーログに残す)。
 *
 * @param retryDelayMs 応答が無かった要求を再送するまでの間隔
 * @param onRejected サービスが個別に受け付けなかった項目(未登録のアイテム、上限超過)を受け取る。
 *                   倉庫には入っていない。通信用のスレッドから呼ばれる
 */
class AutoCollector(
    private val client: MarketServiceClient,
    private val logger: Logger,
    private val retryDelayMs: Long = 5_000,
    private val onRejected: (uuid: UUID, itemId: Int, amount: Int, reason: String) -> Unit,
) {

    companion object {
        /** サービスが1回の要求で受け付ける項目数の上限 */
        const val MAX_ENTRIES = 2_000

        private const val ACTION = "AutoCollect"
        private const val PATH = "/api/Storage/add-batch"
        private const val PLAYER_NAME_LIMIT = 16
    }

    private data class Key(val uuid: UUID, val itemId: Int)

    /** 送信中のひとまとまり。結果が確定するまで、内容を変えずに持つ */
    private class Batch(val body: StorageBatchBody) {
        @Volatile
        var maybeDelivered = false
    }

    /** 拾って、まだ送っていない分 */
    private val collected = ConcurrentHashMap<Key, Int>()
    private val names = ConcurrentHashMap<UUID, String>()

    /** 送ったが、結果がまだ確定していない分 */
    private val inFlight = ConcurrentHashMap<UUID, Batch>()

    private val executor = Executors.newSingleThreadScheduledExecutor { job ->
        Thread(job, "Man10ItemBank-AutoCollect").also { it.isDaemon = false }
    }

    /** まだ倉庫に入ったことを確認できていない項目の数 */
    val pendingCount: Int
        get() = collected.size + inFlight.values.sumOf { it.body.entries.size }

    /** 一定間隔で全員分を送り始める */
    fun start(intervalSeconds: Long) {
        executor.scheduleWithFixedDelay({ sendCollected(null) }, intervalSeconds, intervalSeconds, TimeUnit.SECONDS)
    }

    /** 拾ったアイテムを溜める。通信はしない */
    fun add(uuid: UUID, playerName: String, itemId: Int, amount: Int) {

        if (amount <= 0) return

        names[uuid] = playerName.take(PLAYER_NAME_LIMIT)
        collected.merge(Key(uuid, itemId), amount) { old, new -> old + new }
    }

    /**
     * 溜めている分を送る。完了を待たずに戻る。
     *
     * @param uuid このプレイヤーの分だけを送る。null なら全員分
     */
    fun flush(uuid: UUID? = null): Future<*>? =
        try {
            executor.submit { sendCollected(uuid) }
        } catch (e: RejectedExecutionException) {
            // 停止処理と重なった。shutdown が全員分を送る
            null
        }

    /**
     * 溜めている分と、結果が確定していない分を送ってから止める。
     * 倉庫に入ったことを確認できなかった分は、手作業で補填できるよう、内容をサーバーログに残す。
     */
    fun shutdown(timeoutMs: Long) {

        executor.shutdown()

        if (!executor.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)) {
            executor.shutdownNow()
        }

        // ここからは、このスレッドで1回ずつ送る(再送の予約はもうできない)
        inFlight.values.toList().forEach { send(it, retry = false) }
        sendCollected(null, retry = false)

        val lost = inFlight.values.flatMap { it.body.entries } +
                collected.map { StorageBatchEntryBody(it.key.uuid, names[it.key.uuid] ?: "", it.key.itemId, it.value) }

        if (lost.isNotEmpty()) {
            logger.severe("自動回収の${lost.size}件を、倉庫に入ったことを確認できないまま停止します")
            lost.forEach {
                logger.severe("自動回収の未確認分: uuid=${it.uuid} player=${it.playerName} item_id=${it.itemId} amount=${it.amount}")
            }
        }
    }

    private fun sendCollected(uuid: UUID?, retry: Boolean = true) {

        try {

            val entries = mutableListOf<StorageBatchEntryBody>()

            for (key in collected.keys.toList()) {

                if (uuid != null && key.uuid != uuid) continue

                // 先に取り出してから送る。送信中に拾った分は、次のまとまりに入る
                val amount = collected.remove(key) ?: continue

                entries.add(StorageBatchEntryBody(key.uuid, names[key.uuid] ?: key.uuid.toString().take(PLAYER_NAME_LIMIT), key.itemId, amount))
            }

            entries.chunked(MAX_ENTRIES).forEach { chunk ->
                send(Batch(StorageBatchBody(UUID.randomUUID(), ACTION, chunk)), retry)
            }

        } catch (e: Throwable) {
            // 例外で抜けると以降の定期実行が止まるため、ここで受ける
            logger.log(Level.SEVERE, "自動回収の送信でエラーが発生しました", e)
        }
    }

    private fun send(batch: Batch, retry: Boolean) {

        val requestId = batch.body.requestId

        when (val result = client.post(PATH, batch.body, StorageAddBatchResponse::class.java)) {

            is ApiResult.Success -> {
                inFlight.remove(requestId)
                result.value.rejected.orEmpty().forEach { rejected ->
                    val uuid = runCatching { UUID.fromString(rejected.uuid) }.getOrNull() ?: return@forEach
                    try {
                        onRejected(uuid, rejected.itemId, rejected.amount, rejected.reason)
                    } catch (e: Throwable) {
                        logger.log(Level.SEVERE, "自動回収で受け付けられなかった項目の処理でエラーが発生しました", e)
                    }
                }
            }

            is ApiResult.Rejected -> {
                // 全体が断られた。1件も入っていないので、溜めている分に戻して次回に送る
                inFlight.remove(requestId)
                restore(batch)
                logger.severe(
                    "自動回収の送信が断られました(${result.code} ${result.message})。" +
                            "${batch.body.entries.size}件を次回に送り直します"
                )
            }

            is ApiResult.NotSent ->
                if (batch.maybeDelivered) {
                    // 以前の送信が届いていたかもしれないので、内容を変えずに再送を続ける
                    retryLater(batch, retry)
                } else {
                    restore(batch)
                }

            is ApiResult.Unknown -> {
                if (!batch.maybeDelivered) {
                    batch.maybeDelivered = true
                    logger.warning(
                        "自動回収の送信の結果を確認できなかったため、確認できるまで同じ requestId で再送します " +
                                "requestId=$requestId (${batch.body.entries.size}件)"
                    )
                }
                retryLater(batch, retry)
            }
        }
    }

    private fun retryLater(batch: Batch, retry: Boolean) {

        inFlight[batch.body.requestId] = batch

        if (!retry) return

        try {
            executor.schedule({ send(batch, true) }, retryDelayMs, TimeUnit.MILLISECONDS)
        } catch (e: RejectedExecutionException) {
            // 停止処理と重なった。shutdown が最後に1回送り直す
        }
    }

    private fun restore(batch: Batch) {
        batch.body.entries.forEach { entry ->
            collected.merge(Key(entry.uuid, entry.itemId), entry.amount) { old, new -> old + new }
        }
    }
}
