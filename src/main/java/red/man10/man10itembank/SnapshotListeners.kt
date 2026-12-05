package red.man10.man10itembank

import java.util.concurrent.CopyOnWriteArrayList

/**
 * 市場の状態(スナップショット)を受け取る処理の一覧。
 *
 * 最後に配った状態を覚えておき、後から登録した処理にも、登録した時にすぐ渡す。
 * Man10Market のように Man10ItemBank より後に起動するプラグインは、起動直後の状態を受け取れないと、
 * 次に状態が変わるまで、価格マップの登録や、値動きの通知の比較の元が無いままになるため。
 *
 * [publish] と [add] は、同じ 1 つのスレッドから順に呼ぶこと。別々のスレッドから呼ぶと、
 * 登録した処理が、新しい状態を受け取った直後に、古い状態を受け取ることがある。
 *
 * @param onError 処理が例外を投げた時に呼ぶ。1 つの処理の失敗で、他の処理への受け渡しを止めない
 */
class SnapshotListeners<T : Any>(private val onError: (Throwable) -> Unit) {

    private val listeners = CopyOnWriteArrayList<(T) -> Unit>()

    /** 最後に配った状態。まだ一度も配っていなければ null */
    @Volatile
    private var latest: T? = null

    /** 新しい状態を、全ての処理に渡す */
    fun publish(value: T) {
        latest = value
        listeners.forEach { deliver(it, value) }
    }

    /** 処理を登録する。最後に配った状態があれば、その場で渡す */
    fun add(listener: (T) -> Unit) {
        listeners.add(listener)
        latest?.let { deliver(listener, it) }
    }

    private fun deliver(listener: (T) -> Unit, value: T) {
        try {
            listener(value)
        } catch (e: Throwable) {
            onError(e)
        }
    }
}
