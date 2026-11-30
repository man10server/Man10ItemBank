package red.man10.man10itembank

import org.bukkit.plugin.java.JavaPlugin
import red.man10.man10itembank.menu.MenuFramework
import red.man10.man10itembank.util.Database
import red.man10.man10itembank.util.Migration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class Man10ItemBank : JavaPlugin() {

    companion object {
        lateinit var plugin: JavaPlugin
        // 同じプレイヤーを二重に持たないよう、リストではなく集合にする
        val allowAutoCollectUsers: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
    }

    private var database: Database? = null

    override fun onEnable() {
        // Plugin startup logic

        plugin = this

        saveDefaultConfig()

        val db = Database(this, "Man10ItemBank")

        // DBが使えない状態で動かすとアイテムの消失・複製に直結するため、ここで起動を止める
        if (!db.connect()) {
            logger.severe("MySQLに接続できないためMan10ItemBankを無効化します。config.ymlを確認してください")
            server.pluginManager.disablePlugin(this)
            return
        }

        database = db

        // UNIQUE(uuid, item_id) が無いと原子的な在庫操作が成立しないため、
        // 移行が完了するまで起動させない
        if (!Migration.run(db, logger, config.getBoolean("mysql.autoMigrate", true))) {
            logger.severe("スキーマ移行が完了していないためMan10ItemBankを無効化します")
            server.pluginManager.disablePlugin(this)
            return
        }

        Log.start(this, db)

        if (!ItemData.start(this, db)) {
            logger.severe("ItemIndexを読み込めないためMan10ItemBankを無効化します")
            server.pluginManager.disablePlugin(this)
            return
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
        // 自動回収キャッシュはここで明示的に流す
        ItemData.flushAllCaches()

        // キューを処理し切ってからプールを閉じる(順序が逆だと未処理分が全て失敗する)
        ItemData.shutdown()
        Log.shutdown()
        Event.shutdown()

        database?.shutdown()
        database = null
    }
}
