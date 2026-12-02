package red.man10.man10itembank

import org.bukkit.plugin.java.JavaPlugin
import red.man10.man10itembank.menu.MenuFramework
import red.man10.man10itembank.service.MarketServiceClient
import red.man10.man10itembank.service.RequestSender
import red.man10.man10itembank.util.Utility
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class Man10ItemBank : JavaPlugin() {

    companion object {
        private const val AUTO_COLLECT_SHUTDOWN_TIMEOUT_MS = 10_000L

        lateinit var plugin: JavaPlugin
        // 同じプレイヤーを二重に持たないよう、リストではなく集合にする
        val allowAutoCollectUsers: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
        lateinit var autoCollector: AutoCollector

        /** Man10MarketService との通信。同じサービスを使う他のプラグイン(Man10Market)も、これを共有する */
        lateinit var client: MarketServiceClient
            private set

        /** 要求をメインスレッド以外で実行し、変更の要求は結果が確定するまで再送する */
        lateinit var sender: RequestSender
            private set
    }

    /**
     * 自動回収で拾ったが、倉庫に入れられなかったアイテム(未登録になった、上限を超えた)を現物で返す。
     * 拾った時点でワールドからは消えているので、返さなければ消失する。
     */
    private fun returnRejectedCollect(uuid: UUID, itemId: Int, amount: Int, reason: String) {

        val lost = "自動回収したアイテムを倉庫に入れられず、返却もできませんでした " +
                "uuid=$uuid item_id=$itemId amount=$amount reason=$reason"

        // 停止処理の中ではタスクを予約できない
        if (!isEnabled) {
            logger.severe(lost)
            return
        }

        server.scheduler.runTask(this, Runnable {

            val player = server.getPlayer(uuid)
            val data = ItemData.getItemData(itemId)
            val template = data?.item

            if (player == null || data == null || template == null) {
                logger.severe(lost)
                return@Runnable
            }

            Utility.sendError(player, "自動回収した${data.itemKey}を保存できなかったため、${Utility.format(amount)}個を返却します")
            Utility.giveOrDrop(player, template, amount)
        })
    }

    override fun onEnable() {
        // Plugin startup logic

        plugin = this

        saveDefaultConfig()

        if (!config.isConfigurationSection("service")) {
            logger.warning(
                "config.yml に service の設定がありません。既定の接続先(http://localhost:5036、APIキーなし)を使います"
            )
        }

        // 在庫と銘柄は Man10MarketService が持っている。
        // サービスに繋がらなくても起動し、繋がるまでの操作は「接続できません」として断る
        client = MarketServiceClient(
            MarketServiceClient.Settings.from(config.getConfigurationSection("service")), logger
        )
        sender = RequestSender(client, logger)

        ItemData.start(
            this, client, sender,
            config.getLong("service.syncIntervalMs", 1_000L).coerceAtLeast(200L)
        )

        autoCollector = AutoCollector(client, logger, onRejected = ::returnRejectedCollect).also {
            it.start(config.getLong("autoCollect.flushIntervalSeconds", 60L).coerceAtLeast(1L))
        }

        MenuFramework.setup(this)

        getCommand("mib")!!.setExecutor(Command)
        getCommand("mibop")!!.setExecutor(Command)
        getCommand("ipay")!!.setExecutor(Command)

        server.pluginManager.registerEvents(MenuFramework.MenuListener, this)
        server.pluginManager.registerEvents(Event, this)
    }

    override fun onDisable() {
        // Plugin shutdown logic

        // サーバー停止時、PlayerQuitEventはプラグイン無効化より後に発火することがあるため
        // 自動回収で溜めている分はここで明示的に送る
        autoCollector.shutdown(AUTO_COLLECT_SHUTDOWN_TIMEOUT_MS)

        // 送った要求の結果を受け取り切ってから通信を閉じる(順序が逆だと、実行中の要求の結果が分からなくなる)
        ItemData.shutdown()

        client.shutdown()
    }
}
