package red.man10.man10itembank

import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import red.man10.man10itembank.service.ApiResult
import red.man10.man10itembank.service.HealthResponse
import red.man10.man10itembank.util.Utility.sendMsg

/**
 * Man10MarketService との接続の状態を表示する(/mibop status)。運営が、つながっているかを確かめるためのもの。
 *
 * サービスの稼働確認(GET /api/Health)は、通常の通信の列(RequestSender)に並ばせず、別のスレッドで行う。
 * 通信が詰まっている時こそ状態を見たいので、詰まった列の後ろで待たないようにするためである。
 */
object StatusReport {

    fun show(sender: CommandSender) {

        Bukkit.getScheduler().runTaskAsynchronously(Man10ItemBank.plugin, Runnable { report(sender) })
    }

    private fun report(sender: CommandSender) {

        val client = Man10ItemBank.client

        sendMsg(sender, "§d§l===== Man10ItemBank の状態 =====")
        sendMsg(sender, "§f接続先: §e${client.endpoint} §7(APIキー: ${if (client.hasApiKey) "設定あり" else "§c未設定"}§7)")

        sendMsg(
            sender,
            if (client.isAvailable) "§f通信: §a正常"
            else "§f通信: §c接続を控えています §7(応答が続けて無かったため。復帰を確かめ続けています)"
        )

        healthLines().forEach { sendMsg(sender, it) }

        sendMsg(sender, syncLine())
        sendMsg(sender, marketLine())

        val unresolved = Man10ItemBank.sender.unresolvedDescriptions().size
        sendMsg(
            sender,
            "§f通信中の操作: §e${ItemData.getQueueSize()} §f結果待ちの操作: ${if (unresolved > 0) "§c" else "§e"}$unresolved " +
                    "§f自動回収の未送信: §e${Man10ItemBank.autoCollector.pendingCount}"
        )

        if (unresolved > 0) {
            sendMsg(sender, "§7結果待ちの操作は、応答が得られるまで、同じ内容で自動で送り直しています")
        }
    }

    /** サービスの稼働確認の結果。応答にかかった時間と、データベース・銀行に繋がるか */
    private fun healthLines(): List<String> {

        val started = System.nanoTime()
        val result = Man10ItemBank.client.get("/api/Health", HealthResponse::class.java)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        return when (result) {
            is ApiResult.Success -> {
                val health = result.value
                listOfNotNull(
                    "§fサービス: §a応答あり §7(${elapsedMs}ms、起動から${durationText(health.uptimeSeconds)})",
                    "§fデータベース: ${okText(health.database)} §f銀行: ${bankText(health)}",
                    bankHint(health),
                )
            }

            is ApiResult.Rejected -> listOf("§fサービス: §cエラーが返りました §7(${result.message})")
            is ApiResult.NotSent -> listOf("§fサービス: §c確かめられません §7(${result.message})")
            is ApiResult.Unknown -> listOf("§fサービス: §c応答がありません §7(${result.message})")
        }
    }

    /** 市場の状態(価格)の定期取得の結果。API キーの誤りも、ここで分かる */
    private fun syncLine(): String {

        val lastSynced = ItemData.lastSyncedAt
        val error = ItemData.lastSyncError
        val ago = if (lastSynced == 0L) "一度もありません" else "${agoText(lastSynced)}前"

        return if (error == null && lastSynced != 0L) {
            "§f価格の取得: §a${ago}に成功 §7(${ItemData.itemCount}銘柄)"
        } else {
            "§f価格の取得: §c失敗中 §7(${error ?: "まだ取得していません"}。最後の成功: $ago)"
        }
    }

    private fun marketLine(): String {

        if (!ItemData.isMarketStateKnown) return "§f市場: §7不明 (サービスから取得できていません)"

        // 取得できなくなっている間は、最後に取得できた値をそのまま持っている
        val stale = if (ItemData.lastSyncError != null || !Man10ItemBank.client.isAvailable) " §7(最後に取得できた値)" else ""

        return if (ItemData.isMarketOpen) "§f市場: §a開場中$stale" else "§f市場: §c閉場中$stale"
    }

    private fun okText(ok: Boolean): String = if (ok) "§a接続" else "§c接続できません"

    /** 銀行の状態。サービスが bankStatus を返さない版(0.1.2 まで)なら、bank だけで表す */
    private fun bankText(health: HealthResponse): String = when (health.bankStatus) {
        null, "Ok", "Unavailable" -> okText(health.bank)
        "Unauthorized" -> "§c認証できません"
        "Forbidden" -> "§c権限が足りません"
        else -> "§c想定外の応答"
    }

    /** 銀行に届くのに使えない時に、運営が確かめること */
    private fun bankHint(health: HealthResponse): String? = when (health.bankStatus) {
        null, "Ok", "Unavailable" -> null
        "Unauthorized" -> "§7銀行が、サービスの API キーを受け付けていません。サービスの Bank__ApiKey と、銀行に登録したキーを確かめてください"
        "Forbidden" -> "§7サービスの API キーに、銀行の admin スコープがありません。入金・出金ができません"
        else -> "§7銀行が想定していない応答を返しました(${health.bankStatus})。サービスのログを確かめてください"
    }

    /** 経過時間の表示(5秒、3分、2時間) */
    private fun agoText(at: Long): String = durationText((System.currentTimeMillis() - at) / 1000)

    /** 秒数の表示(5秒、3分、2時間5分、3日2時間) */
    private fun durationText(seconds: Long): String {

        val s = seconds.coerceAtLeast(0)

        return when {
            s < 60 -> "${s}秒"
            s < 3_600 -> "${s / 60}分"
            s < 86_400 -> "${s / 3_600}時間${s % 3_600 / 60}分"
            else -> "${s / 86_400}日${s % 86_400 / 3_600}時間"
        }
    }
}
