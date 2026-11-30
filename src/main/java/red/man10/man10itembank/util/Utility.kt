package red.man10.man10itembank.util

import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.yaml.snakeyaml.external.biz.base64Coder.Base64Coder

object Utility {

    const val prefix = "§4§l[§2§lMarket§4§l]§f§r"

    fun sendMsg(p:Player,text:String){
        p.sendMessage(prefix +text)
    }

    fun sendMsg(sender:CommandSender,text: String){
        sender.sendMessage(prefix +text)
    }

    fun sendError(p:Player,text: String){
        p.sendMessage("${prefix}§c§l${text}")
    }

    fun sendError(sender:CommandSender, text: String){
        sender.sendMessage("${prefix}§c§l${text}")
    }

    fun log(text: String,player: Player? = null){
        Bukkit.getLogger().info(prefix +text)
//        Log.systemLog(player?.uniqueId,text)
    }

    ///////////////////////////////
    //base 64
    //////////////////////////////
    fun itemFromBase64(data: String): ItemStack? {
        val bytes = Base64Coder.decodeLines(data)
        return ItemStack.deserializeBytes(bytes)
    }

    fun itemToBase64(item: ItemStack): String {
        val bytes = item.serializeAsBytes()
        return Base64Coder.encodeLines(bytes)
    }

    /**
     * アイテムを現物で渡す。インベントリに入り切らない分は足元に落とす。
     * メインスレッドから呼ぶこと。
     */
    fun giveOrDrop(p:Player, template:ItemStack, amount:Int){

        var rest = amount
        val max = template.maxStackSize.coerceAtLeast(1)

        while (rest > 0){

            val stack = template.clone()
            stack.amount = minOf(rest, max)
            rest -= stack.amount

            p.inventory.addItem(stack).values.forEach { leftover ->
                p.world.dropItem(p.location, leftover)
            }
        }
    }

    fun hasUserPermission(p:Player):Boolean{
        if (!p.hasPermission("market.user")){
            sendError(p,"あなたには権限がありません！")
            return false
        }
        return true
    }

    fun hasCollectPermission(p:Player):Boolean{
        return p.hasPermission("market.collect")
    }

    fun hasOPPermission(p:Player):Boolean{
        if (!p.hasPermission("market.op")){
            sendError(p,"あなたには権限がありません！")
            return false
        }
        return true
    }

    fun format(double: Double):String{
        return String.format("%,.0f",double)
    }

    fun format(int: Int):String{
        return String.format("%,d",int)
    }

}