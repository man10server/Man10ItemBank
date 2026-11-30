package red.man10.man10itembank

import org.bukkit.plugin.java.JavaPlugin
import red.man10.man10itembank.menu.MenuFramework
import red.man10.man10itembank.service.MarketServiceClient
import red.man10.man10itembank.service.RequestSender
import java.util.UUID

class Man10ItemBank : JavaPlugin() {

    companion object {
        lateinit var plugin: JavaPlugin
        var allowAutoCollectUsers = mutableListOf<UUID>()
    }

    private var client: MarketServiceClient? = null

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
        val client = MarketServiceClient(
            MarketServiceClient.Settings.from(config.getConfigurationSection("service")), logger
        )
        this.client = client

        ItemData.start(
            this, client, RequestSender(client, logger),
            config.getLong("service.syncIntervalMs", 1_000L).coerceAtLeast(200L)
        )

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
        // 自動回収キャッシュはここで明示的に流す
        ItemData.flushAllCaches()

        // 送った要求の結果を受け取り切ってから通信を閉じる(順序が逆だと、実行中の要求の結果が分からなくなる)
        ItemData.shutdown()
        Event.shutdown()

        client?.shutdown()
        client = null
    }
}
