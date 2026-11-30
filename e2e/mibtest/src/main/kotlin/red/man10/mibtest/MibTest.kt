package red.man10.mibtest

import org.bukkit.Material
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.java.JavaPlugin
import red.man10.man10itembank.ItemData
import red.man10.man10itembank.Man10ItemBank
import red.man10.man10itembank.StockResult
import red.man10.man10itembank.util.Utility
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Man10ItemBank の在庫操作を実サーバー上で検証するための、e2e専用プラグイン。
 *
 * /mibop も /ipay もオンラインのプレイヤーを要求するためRCONからは叩けない。
 * このプラグインが ItemData を直接呼ぶことで、クライアント無しで在庫操作を通す。
 *
 * kotlin-stdlib を同梱しており、実サーバーの Man10CommonLibs と同じ役割も兼ねる。
 */
class MibTest : JavaPlugin(), CommandExecutor {

    companion object {
        /** 「応答が無い間に送った操作」の検証で使う、決め打ちのプレイヤー。run.sh がDBを照合する */
        val PENDING_UUID: UUID = UUID.fromString("99999999-9999-9999-9999-999999999999")

        /** 「停止時に自動回収が送られる」の検証で使う、決め打ちのプレイヤー */
        val COLLECT_UUID: UUID = UUID.fromString("88888888-8888-8888-8888-888888888888")
    }

    lateinit var db: Db
        private set

    @Volatile
    private var running = false

    private val resultFile: File
        get() = File(server.worldContainer, "mibtest-result.txt")

    private val itemKey: String
        get() = config.getString("item.key") ?: "e2e_diamond"

    override fun onEnable() {

        saveDefaultConfig()

        val host = config.getString("mysql.host") ?: "mysql"
        val port = config.getInt("mysql.port", 3306)
        val database = config.getString("mysql.db") ?: "man10_market"
        val user = config.getString("mysql.user") ?: "root"
        val pass = config.getString("mysql.pass") ?: "rootpw"

        db = Db(
            "jdbc:mysql://$host:$port/$database?sslMode=DISABLED&allowPublicKeyRetrieval=true" +
                    "&characterEncoding=UTF-8&connectionTimeZone=SERVER&useAffectedRows=false",
            user,
            pass
        )

        getCommand("mibtest")!!.setExecutor(this)

        logger.info("MibTest 有効化 (db=$host:$port/$database)")
    }

    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {

        when (args.firstOrNull()) {

            "seed" -> seed(sender)

            "run" -> run(sender)

            "ping" -> ping(sender)

            "bench" -> bench(sender, args.getOrNull(1)?.toIntOrNull() ?: 100)

            "pending" -> pending(sender)

            "collect" -> collect(sender)

            "status" -> logger.info(
                "STATUS queue=${ItemData.getQueueSize()} " +
                        "autoCollect=${Man10ItemBank.autoCollector.pendingCount} " +
                        "indexSize=${ItemData.getItemIndexMap().size}"
            )

            else -> {
                sender.sendMessage("/mibtest seed    : 検証用アイテムを item_index へ登録する")
                sender.sendMessage("/mibtest run     : 在庫操作の検証を実行する")
                sender.sendMessage("/mibtest ping    : プラグインからサービスへ到達できるか確かめる")
                sender.sendMessage("/mibtest bench   : 在庫操作を連続で投げて速さを測る")
                sender.sendMessage("/mibtest pending : 在庫の追加を1件投げ、結果が確定したらログに出す")
                sender.sendMessage("/mibtest collect : 自動回収の溜め置きに追加する(送信はしない)")
                sender.sendMessage("/mibtest status  : 処理中の件数と、読み込んだ銘柄の数をログに出す")
            }
        }

        return true
    }

    private fun itemIdOrNull(what: String): Int? {

        val itemId = ItemData.getID(itemKey)

        if (itemId == -1) {
            logger.warning("$what ng (item_key=$itemKey が未読み込み)")
            return null
        }

        return itemId
    }

    /**
     * 在庫操作を連続で投げ、捌ける速さを測る。
     *
     * サービスが落ちている状態で走らせると、失敗経路の速さ(＝詰まらないか)が分かる。
     */
    private fun bench(sender: CommandSender, count: Int) {

        val itemId = itemIdOrNull("BENCH") ?: return

        val uuid = UUID.randomUUID()
        val done = CountDownLatch(count)
        val ok = AtomicInteger(0)

        val started = System.nanoTime()

        //投入自体はメインスレッドから一気に行う
        repeat(count) {
            ItemData.changeItemAmount(null, uuid, itemId, 1, "AddItem") { result ->
                if (result is StockResult.Updated) ok.incrementAndGet()
                done.countDown()
            }
        }

        Thread({
            val finished = done.await(120, TimeUnit.SECONDS)
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            val perSec = if (elapsedMs > 0) count * 1000L / elapsedMs else -1

            logger.info(
                "BENCH count=$count ok=${ok.get()} elapsedMs=$elapsedMs perSec=$perSec " +
                        "completed=$finished queue=${ItemData.getQueueSize()}"
            )
        }, "MibTest-Bench").start()

        sender.sendMessage("bench を開始しました (count=$count)")
    }

    /**
     * プラグインからサービスへ到達できるかを見る。
     *
     * サービスが復帰していても、JVMがホスト名の解決失敗を数秒キャッシュしているため
     * すぐには繋がらないことがある。検証の開始前にこれで待てるようにしておく。
     */
    private fun ping(sender: CommandSender) {

        val itemId = itemIdOrNull("PING") ?: return

        ItemData.getItemAmount(UUID.randomUUID(), itemId) { amount ->
            //getItemAmount は失敗時に -1 を返す
            if (amount >= 0) logger.info("PING ok") else logger.warning("PING ng")
        }

        sender.sendMessage("ping を投げました")
    }

    /**
     * 在庫の追加を1件だけ投げ、結果が確定した時点でログに出す。
     *
     * サービスを一時停止した状態で呼ぶと、応答が無いので結果が確定せず、
     * 再開した後に同じ requestId の再送で確定する。その間に二重に加算されないことを run.sh が照合する。
     */
    private fun pending(sender: CommandSender) {

        val itemId = itemIdOrNull("PENDING") ?: return

        logger.info("PENDING started")

        ItemData.changeItemAmount(null, PENDING_UUID, itemId, 7, "AddItem") { result ->
            logger.info("PENDING done $result")
        }

        sender.sendMessage("pending を投げました")
    }

    /** 自動回収の溜め置きに追加する。送信はしないので、停止時に送られることを確かめられる */
    private fun collect(sender: CommandSender) {

        val itemId = itemIdOrNull("COLLECT") ?: return

        Man10ItemBank.autoCollector.add(COLLECT_UUID, "E2ECollect", itemId, 64)
        logger.info("COLLECT added pending=${Man10ItemBank.autoCollector.pendingCount}")

        sender.sendMessage("collect を追加しました")
    }

    ////////////////////////////////
    //      seed
    ////////////////////////////////

    /**
     * 検証用アイテムを item_index に直接INSERTする。
     *
     * ItemData.registerItem は Player を要求するため、SQLで入れる。
     * 別のゲームサーバーが銘柄を登録した場合と同じ状況になり、
     * 再起動しなくても、次の定期取得で読み込まれることを確かめられる。
     */
    private fun seed(sender: CommandSender) {

        val itemKey = itemKey

        //ItemStackのシリアライズはメインスレッドで行う
        val base64 = runCatching { Utility.itemToBase64(ItemStack(Material.DIAMOND)) }.getOrElse {
            sender.sendMessage("シリアライズに失敗しました: ${it.message}")
            return
        }

        Thread({
            try {
                val exists = db.int("SELECT COUNT(*) FROM item_index WHERE item_key = ?", itemKey) > 0

                if (exists) {
                    logger.info("SEED already-present item_key=$itemKey")
                    return@Thread
                }

                db.update(
                    "INSERT INTO item_index (item_key, item_name, price, bid, ask, tick, time, disabled, base64) " +
                            "VALUES (?, ?, ?, ?, ?, ?, now(), 0, ?)",
                    itemKey, "Diamond", 100.0, 90.0, 110.0, 1.0, base64
                )

                logger.info("SEED inserted item_key=$itemKey")

            } catch (e: Throwable) {
                logger.severe("SEED failed: ${e.message}")
            }
        }, "MibTest-Seed").start()
    }

    ////////////////////////////////
    //      run
    ////////////////////////////////

    private fun run(sender: CommandSender) {

        if (running) {
            sender.sendMessage("既に実行中です")
            return
        }

        val itemKey = itemKey

        running = true
        resultFile.delete()

        Thread({
            val scenarios = Scenarios(this, db)

            val summary = try {
                scenarios.runAll(itemKey)
            } catch (e: Throwable) {
                logger.severe("検証の実行に失敗しました: ${e.message}")
                "RESULT pass=0 fail=1 (${e.message})"
            } finally {
                running = false
            }

            val body = scenarios.report() + summary + "\n"

            runCatching { resultFile.writeText(body) }
                .onFailure { logger.severe("結果の書き出しに失敗: ${it.message}") }

            logger.info(summary)

        }, "MibTest-Run").start()

        sender.sendMessage("検証を開始しました。結果は mibtest-result.txt に出ます")
    }
}
