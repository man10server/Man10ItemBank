package red.man10.man10itembank.menu

import org.bukkit.Material
import org.bukkit.entity.Player
import red.man10.man10itembank.ItemData
import red.man10.man10itembank.Man10ItemBank
import red.man10.man10itembank.util.Utility

class ItemPayMenu(p:Player,private val page:Int) : MenuFramework(p,54,"§a§l送るアイテムを選択"){

    private companion object {
        const val ITEMS_PER_PAGE = 45
    }

    override fun init()  {

        //アイテムを入れられないように
        setClickAction{ it.isCancelled = true }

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
            previous.setClickAction{ ItemPayMenu(p,page-1).open() }
            arrayOf(45,46,47).forEach { setButton(previous,it) }

        }

        //next
        if (itemIndex.size > (page+1)*ITEMS_PER_PAGE){
            val next = Button(Material.RED_STAINED_GLASS_PANE)
            next.title("次のページへ")
            next.setClickAction{ ItemPayMenu(p,page+1).open() }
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

                    val template = data.item?:return@forEachIndexed
                    val amount = storage[data.id]?:0

                    val button = Button(template.type)
                    button.title("§b${data.itemKey}")
                    if (template.hasItemMeta() && template.itemMeta.hasCustomModelData()){
                        button.cmd(template.itemMeta.customModelData)
                    }

                    button.setClickAction{e,->
                        p.performCommand("ipay c1 ${data.itemKey}")
                        p.closeInventory()
                    }

                    button.enchant(amount>0)
                    button.lore(mutableListOf("§a所有数:§e${Utility.format(amount)}"))

                    setButton(button,slot)
                }
            }
        }
    }

}
