package red.man10.man10itembank.service

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.bukkit.configuration.ConfigurationSection
import java.io.IOException
import java.net.ConnectException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Logger

/**
 * Man10MarketService と HTTP で通信する。
 *
 * - 呼び出しは応答が返るまでブロックするので、メインスレッドから呼ばないこと
 * - 失敗は例外ではなく [ApiResult] で返す
 * - サービスが落ちている間は、接続を試みずに即座に失敗させる(下のサーキットブレーカー)
 *
 * 同じサーバーの他のプラグイン(Man10Market)も、このクライアントを共有して使う。
 * 接続先と API キーの設定を1か所にするためである。
 */
class MarketServiceClient(private val settings: Settings, private val logger: Logger) {

    /**
     * @param baseUrl Man10MarketService の URL(例: http://localhost:5036)
     * @param apiKey API キー。空の場合は付けない(サービスが開発環境で動いている場合だけ通る)
     * @param connectTimeoutMs 接続の確立を待つ上限
     * @param requestTimeoutMs 応答を待つ上限
     * @param failureThreshold 何回続けて応答が無かったら、即時失敗へ切り替えるか
     * @param probeIntervalMs 即時失敗中に、復帰を確かめるため1件だけ通す間隔
     */
    data class Settings(
        val baseUrl: String,
        val apiKey: String,
        val connectTimeoutMs: Long = 1_000,
        val requestTimeoutMs: Long = 5_000,
        val failureThreshold: Int = 3,
        val probeIntervalMs: Long = 1_000,
    ) {
        companion object {

            /** config.yml の service セクションから読む */
            fun from(section: ConfigurationSection?): Settings = Settings(
                baseUrl = section?.getString("baseUrl") ?: "http://localhost:5036",
                apiKey = section?.getString("apiKey") ?: "",
                connectTimeoutMs = (section?.getLong("connectTimeoutMs", 1_000) ?: 1_000).coerceAtLeast(100),
                requestTimeoutMs = (section?.getLong("requestTimeoutMs", 5_000) ?: 5_000).coerceAtLeast(100),
                failureThreshold = (section?.getInt("circuitBreaker.failureThreshold", 3) ?: 3).coerceAtLeast(1),
                probeIntervalMs = (section?.getLong("circuitBreaker.probeIntervalMs", 1_000) ?: 1_000).coerceAtLeast(100),
            )
        }
    }

    companion object {
        const val UNAVAILABLE_MESSAGE = "現在取引所に接続できません"

        /** エラーの本文のうち、どのエラーにも共通で付く項目 */
        private val STANDARD_PROBLEM_FIELDS = setOf("type", "title", "status", "detail", "instance", "traceId", "code")
    }

    val gson = Gson()

    private val baseUrl = settings.baseUrl.trimEnd('/')

    /** 接続先の URL(状態の表示に使う) */
    val endpoint: String
        get() = baseUrl

    /** API キーが設定されているか(状態の表示に使う。キーそのものは出さない) */
    val hasApiKey: Boolean
        get() = settings.apiKey.isNotBlank()

    private val http: HttpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofMillis(settings.connectTimeoutMs))
        .build()

    ////////////////////////////////
    //      サーキットブレーカー
    ////////////////////////////////

    /*
     * サービスが落ちている間、操作のたびに接続を試みると、1件ごとにタイムアウトの時間だけ待たされる。
     * 続けて応答が無かったら、以降は接続を試みずに即座に失敗させ、一定間隔で1件だけ通して復帰を確かめる。
     * 即座に失敗させた要求は送っていないので、何も変更されていない(現物を元に戻してよい)。
     */

    private val consecutiveFailures = AtomicInteger(0)

    /** 0なら通常。それ以外は、この時刻(System.nanoTime)まで即座に失敗させる */
    private val openUntil = AtomicLong(0L)

    /** 接続を控えている間は false */
    val isAvailable: Boolean
        get() = openUntil.get() == 0L

    /**
     * true にすると、接続を控えている間の復帰の確認を、定期取得([getIfChanged] の probe = true)だけに任せる。
     *
     * false(既定)では、期限が来た時に最初に来た要求が確認役になる。その要求がプレイヤーの操作だと、
     * 接続を試みる間(接続タイムアウトまで)、失敗の表示を待たされる。
     * 一定間隔で状態を取得している場合は true にしておけば、プレイヤーの操作は常に即座に失敗として返る。
     */
    @Volatile
    var probeByPollingOnly = false

    /**
     * 送ってよいか。控えている間でも、期限が来たら1スレッドだけ通して復帰を確かめる。
     *
     * @param probe 復帰の確認役になれる要求か
     */
    private fun tryAcquirePermit(probe: Boolean): Boolean {

        val until = openUntil.get()
        if (until == 0L) return true

        if (probeByPollingOnly && !probe) return false

        val now = System.nanoTime()
        if (now - until < 0) return false

        // 期限を先へ延ばせた1スレッドだけが確かめに行く
        return openUntil.compareAndSet(until, nextProbeTime(now))
    }

    private fun nextProbeTime(now: Long): Long {
        val next = now + settings.probeIntervalMs * 1_000_000
        // 0は「通常」を表すので避ける
        return if (next == 0L) 1L else next
    }

    private fun onResponded() {
        consecutiveFailures.set(0)
        if (openUntil.getAndSet(0L) != 0L) {
            logger.info("Man10MarketService への接続が復帰しました")
        }
    }

    private fun onNoResponse(reason: String) {

        if (consecutiveFailures.incrementAndGet() < settings.failureThreshold) return

        if (openUntil.getAndSet(nextProbeTime(System.nanoTime())) == 0L) {
            logger.severe(
                "Man10MarketService に接続できません($reason)。復帰するまで、取引所への操作を即座に失敗させます"
            )
        }
    }

    ////////////////////////////////
    //      呼び出し
    ////////////////////////////////

    /** 読み取り。path は /api/... の形 */
    fun <T> get(path: String, type: Class<T>): ApiResult<T> =
        unwrap(send(request(path).GET().build(), type))

    /**
     * 前回から変わっている場合だけ本文を受け取る読み取り。
     *
     * @param etag 前回の [Fetched.Changed.etag]。初回は null
     * @param probe 一定間隔で呼ぶ取得の場合に true。接続を控えている間の、復帰の確認役になる
     */
    fun <T> getIfChanged(path: String, etag: String?, type: Class<T>, probe: Boolean = false): ApiResult<Fetched<T>> {

        val builder = request(path).GET()
        if (etag != null) builder.header("If-None-Match", etag)

        return send(builder.build(), type, probe)
    }

    /**
     * 変更。body には requestId を含めること。
     *
     * [ApiResult.Unknown] が返った場合は、同じ body(同じ requestId)で再送すれば、
     * 二重に実行されることなく結果を受け取れる。
     */
    fun <T> post(path: String, body: Any, type: Class<T>): ApiResult<T> {

        val request = request(path)
            .header("Content-Type", "application/json; charset=utf-8")
            .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(body), StandardCharsets.UTF_8))
            .build()

        return unwrap(send(request, type))
    }

    /** If-None-Match を付けていない要求の結果から、本文を取り出す */
    private fun <T> unwrap(result: ApiResult<Fetched<T>>): ApiResult<T> = when (result) {
        is ApiResult.Success -> when (val fetched = result.value) {
            is Fetched.Changed -> ApiResult.Success(fetched.value)
            Fetched.NotModified -> ApiResult.Unknown("本文の無い応答が返りました")
        }

        is ApiResult.Rejected -> result
        is ApiResult.NotSent -> result
        is ApiResult.Unknown -> result
    }

    /** 通信を打ち切る。プラグインの停止時に呼ぶ */
    fun shutdown() {
        http.shutdownNow()
    }

    private fun request(path: String): HttpRequest.Builder {

        val builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
            .timeout(Duration.ofMillis(settings.requestTimeoutMs))
            .header("Accept", "application/json")

        if (settings.apiKey.isNotBlank()) {
            builder.header("Authorization", "Bearer ${settings.apiKey}")
        }

        return builder
    }

    private val unauthorizedLogged = AtomicBoolean(false)

    private fun <T> send(request: HttpRequest, type: Class<T>, probe: Boolean = false): ApiResult<Fetched<T>> {

        if (!tryAcquirePermit(probe)) return ApiResult.NotSent(UNAVAILABLE_MESSAGE)

        val response = try {
            http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        } catch (e: HttpConnectTimeoutException) {
            // 接続が確立していないので、要求は届いていない
            onNoResponse(describe(e))
            return ApiResult.NotSent(UNAVAILABLE_MESSAGE)
        } catch (e: ConnectException) {
            onNoResponse(describe(e))
            return ApiResult.NotSent(UNAVAILABLE_MESSAGE)
        } catch (e: IOException) {
            // 応答待ちのタイムアウトや、途中での切断。要求が届いて実行されたかもしれない
            onNoResponse(describe(e))
            return ApiResult.Unknown("${UNAVAILABLE_MESSAGE}(${describe(e)})")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return ApiResult.Unknown("通信が中断されました")
        }

        val status = response.statusCode()

        if (status == 304) {
            onResponded()
            return ApiResult.Success(Fetched.NotModified)
        }

        if (status in 200..299) {
            onResponded()
            return try {
                val value = gson.fromJson(response.body(), type)
                    ?: return ApiResult.Unknown("応答の本文が空でした(HTTP $status)")
                ApiResult.Success(Fetched.Changed(response.headers().firstValue("ETag").orElse(null), value))
            } catch (e: RuntimeException) {
                ApiResult.Unknown("応答を読み取れませんでした(${describe(e)})")
            }
        }

        val problem = parseProblem(response.body(), status)

        if (problem == null) {
            // Man10MarketService のエラーには必ず code が付く。付いていない応答は、
            // 手前のプロキシなどが返したもので、要求がサービスに届いて実行されたかどうかは分からない
            onNoResponse("HTTP $status")
            return ApiResult.Unknown("${UNAVAILABLE_MESSAGE}(HTTP $status)")
        }

        onResponded()

        if ((status == 401 || status == 403) && unauthorizedLogged.compareAndSet(false, true)) {
            logger.severe(
                "Man10MarketService に拒否されました(HTTP $status ${problem.code})。" +
                        "config.yml の service.apiKey と、キーのスコープ(admin)を確認してください"
            )
        }

        return problem
    }

    /**
     * エラーの本文(ProblemDetails)を読む。code が無ければ null。
     *
     * 入力の誤りの場合は、どの項目が誤っているかが errors に入っているので、最初の1件を説明に足す。
     */
    private fun parseProblem(body: String?, status: Int): ApiResult.Rejected? {

        if (body.isNullOrBlank()) return null

        val json: JsonObject = try {
            JsonParser.parseString(body).takeIf { it.isJsonObject }?.asJsonObject ?: return null
        } catch (e: RuntimeException) {
            return null
        }

        val code = json.get("code")?.takeIf { it.isJsonPrimitive }?.asString ?: return null
        val title = json.get("title")?.takeIf { it.isJsonPrimitive }?.asString ?: code

        val detail = json.get("errors")?.takeIf { it.isJsonObject }?.asJsonObject
            ?.entrySet()?.firstOrNull()?.value
            ?.takeIf { it.isJsonArray && !it.asJsonArray.isEmpty }
            ?.asJsonArray?.get(0)?.takeIf { it.isJsonPrimitive }?.asString

        // エラーの種類に固有の項目(返金に失敗した金額など)。値が単純なものだけを文字列で渡す
        val details = json.entrySet()
            .filter { it.key !in STANDARD_PROBLEM_FIELDS && it.value.isJsonPrimitive }
            .associate { it.key to it.value.asString }

        return ApiResult.Rejected(code, if (detail == null) title else "$title $detail", status, details)
    }

    private fun describe(e: Throwable): String =
        e.message?.takeIf { it.isNotBlank() }?.let { "${e.javaClass.simpleName}: $it" } ?: e.javaClass.simpleName
}
