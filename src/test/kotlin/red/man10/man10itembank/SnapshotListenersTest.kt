package red.man10.man10itembank

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * 市場の状態を受け取る処理の一覧の検証。
 * Man10Market のように、後から登録した処理が、起動直後の状態を受け取れること(Man10Market#11)。
 */
class SnapshotListenersTest {

    private val errors = mutableListOf<Throwable>()
    private val listeners = SnapshotListeners<String> { errors.add(it) }

    @Test
    @DisplayName("後から登録した処理には、最後に配った状態を、登録した時にすぐ渡す")
    fun lateListenerReceivesLatest() {

        val received = mutableListOf<String>()

        listeners.publish("1回目")
        listeners.publish("2回目")
        listeners.add { received.add(it) }

        assertEquals(listOf("2回目"), received)
    }

    @Test
    @DisplayName("まだ何も配っていなければ、登録しても呼ばない。その後に配った状態から受け取る")
    fun listenerBeforeFirstPublishWaits() {

        val received = mutableListOf<String>()

        listeners.add { received.add(it) }
        assertEquals(emptyList<String>(), received)

        listeners.publish("1回目")
        assertEquals(listOf("1回目"), received)
    }

    @Test
    @DisplayName("配るたびに、全ての処理に渡す")
    fun publishReachesAllListeners() {

        val first = mutableListOf<String>()
        val second = mutableListOf<String>()
        listeners.add { first.add(it) }
        listeners.add { second.add(it) }

        listeners.publish("1回目")
        listeners.publish("2回目")

        assertEquals(listOf("1回目", "2回目"), first)
        assertEquals(listOf("1回目", "2回目"), second)
    }

    @Test
    @DisplayName("1つの処理が例外を投げても、他の処理には渡し、例外は onError に渡す")
    fun failingListenerDoesNotStopOthers() {

        val received = mutableListOf<String>()
        listeners.add { throw IllegalStateException("失敗") }
        listeners.add { received.add(it) }

        listeners.publish("1回目")

        assertEquals(listOf("1回目"), received)
        assertEquals(listOf("失敗"), errors.map { it.message })
    }

    @Test
    @DisplayName("登録した時の受け渡しで例外を投げても、onError に渡し、登録は残る")
    fun failingLateListenerStaysRegistered() {

        var calls = 0
        listeners.publish("1回目")
        listeners.add {
            calls++
            if (it == "1回目") throw IllegalStateException("失敗")
        }

        listeners.publish("2回目")

        assertEquals(2, calls)
        assertEquals(1, errors.size)
    }
}
