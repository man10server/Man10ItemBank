package red.man10.man10itembank

import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.entity.EntityPickupItemEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import red.man10.man10itembank.util.Utility

object Event : Listener{

    @EventHandler
    fun pickupEvent(e:EntityPickupItemEvent){
        val p = e.entity
        if (p !is Player)return

        //許可してない人はリターン
        if (!Man10ItemBank.allowAutoCollectUsers.contains(p.uniqueId)){
            return
        }

        //ドロップアイテムの取得
        val item = e.item.itemStack
        val data = ItemData.getItemData(item)?:return
        val amount = item.amount
        e.item.remove()
        e.isCancelled = true

        //拾った分は溜めておき、一定間隔でまとめて倉庫へ送る
        Man10ItemBank.autoCollector.add(p.uniqueId,p.name,data.id,amount)
    }

    @EventHandler
    fun login(e:PlayerJoinEvent){

        val p = e.player
        if (!Utility.hasCollectPermission(p))return

        //ログイン直後の他のメッセージに埋もれないよう、3秒後に知らせる。
        //1本のスレッドで順に待つと、同時にログインした人数の分だけ後ろの人が遅れるため、プレイヤーごとに予約する
        Bukkit.getScheduler().runTaskLater(Man10ItemBank.plugin, Runnable {
            if (!p.isOnline) return@Runnable
            val ret = if (Man10ItemBank.allowAutoCollectUsers.contains(p.uniqueId)) "有効" else "無効"
            Utility.sendMsg(p,"アイテムバンクの自動保存は${ret}です")
        }, 60L)
    }

    @EventHandler
    fun logout(e:PlayerQuitEvent){
        //次の定期送信を待たずに、このプレイヤーの分を送る
        Man10ItemBank.autoCollector.flush(e.player.uniqueId)
    }

}