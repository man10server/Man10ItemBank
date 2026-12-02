package red.man10.man10itembank.menu

import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.inventory.InventoryAction
import red.man10.man10itembank.ItemData
import red.man10.man10itembank.Man10ItemBank
import red.man10.man10itembank.StockResult
import red.man10.man10itembank.util.Utility

class TakeMenu(p:Player,private val page : Int) : MenuFramework(p,54,"アイテムを取り出す"){

    private companion object {
        const val ITEMS_PER_PAGE = 45
    }

    override fun init() {

        //アイテムを入れられないように
        setClickAction(){ it.isCancelled = true }

        val itemIndex = ItemData.getItemIndexMap().values.sortedBy { it.id }
        val pageItems = itemIndex.drop(page*ITEMS_PER_PAGE).take(ITEMS_PER_PAGE)

        //Back
        val back = Button(Material.LIGHT_BLUE_STAINED_GLASS_PANE)
        back.title("")
        arrayOf(45,46,47,48,49,50,51,52,53).forEach { setButton(back,it) }

        //previous
        if (page!=0){
            val previous = Button(Material.RED_STAINED_GLASS_PANE)
            previous.title("前のページへ")
            previous.setClickAction{ TakeMenu(p,page-1).open() }
            arrayOf(45,46,47).forEach { setButton(previous,it) }

        }

        //next
        if (itemIndex.size > (page+1)*ITEMS_PER_PAGE){
            val next = Button(Material.RED_STAINED_GLASS_PANE)
            next.title("次のページへ")
            next.setClickAction{ TakeMenu(p,page+1).open() }
            arrayOf(51,52,53).forEach { setButton(next,it) }
        }

        //所有数は、銘柄ごとではなく1回の通信でまとめて取得する
        ItemData.getStorage(p.uniqueId){ storage ->

            dispatch(Man10ItemBank.plugin){

                if (storage == null){
                    Utility.sendError(p,"現在取引所に接続できないため、所有数を取得できません")
                    return@dispatch
                }

                pageItems.forEachIndexed { slot, data ->
                    val button = createButton(data, slot)?:return@forEachIndexed
                    showAmount(button, data, storage[data.id]?:0)
                    setButton(button,slot)
                }
            }
        }
    }

    private fun createButton(data:ItemData.ItemIndex, slot:Int):Button?{

        val template = data.item?:return null

        val button = Button(template.type)
        button.title("§b${data.itemKey}")
        if (template.hasItemMeta() && template.itemMeta.hasCustomModelData()){
            button.cmd(template.itemMeta.customModelData)
        }

        button.setClickAction{e,->

            val amount = when(e.action){
                InventoryAction.PICKUP_ALL -> 1
                InventoryAction.MOVE_TO_OTHER_INVENTORY -> template.maxStackSize
                else -> return@setClickAction
            }

            //取り出した後の在庫で、表示を更新する
            takeItemFromItemStorage(p,data.id,amount){ stock ->
                showAmount(button, data, stock)
                setButton(button,slot)
            }
        }

        return button
    }

    //所有数と評価額を表示する
    private fun showAmount(button:Button, data:ItemData.ItemIndex, amount:Int){

        button.enchant(amount>0)

        button.lore(mutableListOf(
            "§a所有数:§e${Utility.format(amount)}",
            "§a単価:§e${Utility.format(data.bid)}",
            "§a推定評価額:§e${Utility.format(data.bid*amount.toDouble())}"))
    }

    /**
     * @param onStockChanged 在庫が変わった時に、メインスレッドで呼ばれる。引数は変更後の在庫
     */
    private fun takeItemFromItemStorage(p:Player, id:Int, amount:Int, onStockChanged:(Int)->Unit){

        ItemData.changeItemAmount(p.uniqueId,p.uniqueId,id,-amount,"TakeItem"){ result ->

            when(result){

                is StockResult.Insufficient ->
                    Utility.sendError(p,"在庫ないので取り出すことができません")

                //在庫は減っていないので現物を渡してはいけない
                is StockResult.Error ->
                    Utility.sendError(p,"取り出せませんでした: ${result.message}")

                is StockResult.Updated -> {

                    val data = ItemData.getItemData(id)

                    if (data?.item == null){
                        returnToBank(p,id,amount,"NoItemData")
                        return@changeItemAmount
                    }

                    dispatch(Man10ItemBank.plugin){ giveItem(p,data,id,amount,result.amount,onStockChanged) }
                }
            }
        }
    }

    //メインスレッドで実行する
    private fun giveItem(p:Player, data:ItemData.ItemIndex, id:Int, amount:Int, stock:Int, onStockChanged:(Int)->Unit){

        if (!p.isOnline){
            returnToBank(p,id,amount,"Offline")
            return
        }

        val template = data.item!!
        val max = template.maxStackSize.coerceAtLeast(1)

        var rest = amount
        var failed = 0

        while (rest > 0){

            val stack = template.clone()
            stack.amount = minOf(rest,max)
            rest -= stack.amount

            //旧実装はaddItemの戻り値(入り切らなかった分)を捨てており、そのまま消えていた
            p.inventory.addItem(stack).values.forEach { failed += it.amount }
        }

        if (failed > 0){
            Utility.sendError(p,"インベントリがいっぱいなので${Utility.format(failed)}個は取り出せませんでした")
            returnToBank(p,id,failed,"FullOfInventory")
        }

        val given = amount - failed

        if (given > 0){
            Utility.sendMsg(p,"${Utility.format(given)}個取り出しました(現在の在庫:${Utility.format(stock+failed)})")
        }

        onStockChanged(stock+failed)
    }

    //渡せなかった分を倉庫へ戻す
    private fun returnToBank(p:Player, id:Int, amount:Int, reason:String){

        ItemData.changeItemAmount(p.uniqueId,p.uniqueId,id,amount,"ReturnItem"){ result ->
            if (result !is StockResult.Updated){
                Man10ItemBank.plugin.logger.severe(
                    "取り出せなかった分を倉庫へ戻せませんでした " +
                            "player=${p.name} uuid=${p.uniqueId} item_id=$id amount=$amount reason=$reason")
            }
        }
    }

}
