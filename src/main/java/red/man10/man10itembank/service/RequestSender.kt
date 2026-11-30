package red.man10.man10itembank.service

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Level
import java.util.logging.Logger

/**
 * サービスへの要求を、メインスレッド以外で実行する。
 *
 * 変更の要求([post])は、結果が確定するまで面倒を見る。
 * 送った後に応答が無かった要求は、実行されたかどうかが分からない。
 * その状態で現物のアイテムを動かすと、消失か複製のどちらかが起きうる。
 * サービスは同じ requestId の再送に初回の結果を返すので、応答が得られるまで同じ内容で再送し、
 * 結果が確定してから呼び出し元に知らせる。
 *
 * @param threads 同時に実行する要求の数
 * @param retryDelayMs 結果が分からなかった要求を再送するまでの間隔
 */
class RequestSender(
    private val client: MarketServiceClient,
    private val logger: Logger,
    threads: Int = 4,
    private val retryDelayMs: Long = 2_000,
) {

    private class Pending<T>(
        val id: Long,
        val description: String,
        val path: String,
        val body: Any,
        val type: Class<T>,
        val onDone: (ApiResult<T>) -> Unit,
    ) {
        /** 一度でも「届いたかもしれない」状態になったか */
        @Volatile
        var maybeDelivered = false
    }

    private val threadNumber = AtomicInteger(0)

    private val executor = ScheduledThreadPoolExecutor(threads) { job ->
        Thread(job, "Man10ItemBank-Api-${threadNumber.incrementAndGet()}").also { it.isDaemon = false }
    }.also {
        // 停止を始めたら、予約済みの再送は実行しない(停止時に1回だけ送り直す)
        it.executeExistingDelayedTasksAfterShutdownPolicy = false
    }

    private val nextId = AtomicLong(0)
    private val unresolved = ConcurrentHashMap<Long, Pending<*>>()
    private val stopping = AtomicBoolean(false)

    /** 実行待ち・実行中・結果待ちの要求の数 */
    val pendingCount: Int
        get() = executor.queue.size + executor.activeCount

    /** 結果がまだ分かっていない要求の説明 */
    fun unresolvedDescriptions(): List<String> = unresolved.values.map { it.description }

    /** 読み取りなど、再送の要らない処理を実行する */
    fun execute(job: () -> Unit) {

        if (stopping.get()) return

        executor.execute {
            try {
                job()
            } catch (e: Throwable) {
                logger.log(Level.SEVERE, "取引所との通信の処理でエラーが発生しました", e)
            }
        }
    }

    /**
     * 変更の要求を送る。
     *
     * onDone には [ApiResult.Success] / [ApiResult.Rejected] / [ApiResult.NotSent] のいずれかが渡る。
     * [ApiResult.Unknown] は渡らない(確定するまで再送する)。
     * プラグインの停止までに確定しなかった場合、onDone は呼ばれず、内容がサーバーログに残る。
     *
     * @param description ログに出す、この要求の説明
     * @param body requestId を含む要求の本文。再送でも同じものを送る
     */
    fun <T> post(description: String, path: String, body: Any, type: Class<T>, onDone: (ApiResult<T>) -> Unit) {

        val pending = Pending(nextId.incrementAndGet(), description, path, body, type, onDone)

        if (stopping.get()) {
            finish(pending, ApiResult.NotSent(MarketServiceClient.UNAVAILABLE_MESSAGE))
            return
        }

        executor.execute { attempt(pending) }
    }

    private fun <T> attempt(pending: Pending<T>) {

        val result = try {
            client.post(pending.path, pending.body, pending.type)
        } catch (e: Throwable) {
            logger.log(Level.SEVERE, "取引所への要求でエラーが発生しました: ${pending.description}", e)
            ApiResult.Unknown(e.toString())
        }

        // 一度届いたかもしれない要求は、その後に「送っていない」が返っても、初回の結果が分からないまま
        val undetermined = result is ApiResult.Unknown || (result is ApiResult.NotSent && pending.maybeDelivered)

        if (!undetermined) {
            unresolved.remove(pending.id)
            finish(pending, result)
            return
        }

        if (!pending.maybeDelivered) {
            pending.maybeDelivered = true
            logger.warning("結果を確認できなかったため、確認できるまで同じ requestId で再送します: ${pending.description}")
        }

        unresolved[pending.id] = pending

        if (stopping.get()) return

        try {
            executor.schedule({ attempt(pending) }, retryDelayMs, TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            // 停止処理と重なった。shutdown が最後に1回送り直す
        }
    }

    private fun <T> finish(pending: Pending<T>, result: ApiResult<T>) {
        try {
            pending.onDone(result)
        } catch (e: Throwable) {
            logger.log(Level.SEVERE, "取引所からの結果の処理でエラーが発生しました: ${pending.description}", e)
        }
    }

    /**
     * 実行中の要求が終わるのを待ってから止める。
     *
     * 結果が分かっていない要求は、最後に1回だけ送り直す。それでも分からなかったものは、
     * 手作業で確かめられるよう、内容をサーバーログに残す。
     */
    fun shutdown(timeoutMs: Long) {

        stopping.set(true)
        executor.shutdown()

        if (!executor.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)) {
            logger.severe("取引所への要求が${timeoutMs}ms以内に完了しませんでした。強制停止します")
            executor.shutdownNow()
        }

        unresolved.values.toList().forEach { attempt(it) }

        unresolved.values.forEach {
            logger.severe(
                "取引所への要求の結果を確認できないまま停止します。実行されたかどうかを確かめてください: " +
                        "${it.description} path=${it.path} body=${client.gson.toJson(it.body)}"
            )
        }
    }
}
