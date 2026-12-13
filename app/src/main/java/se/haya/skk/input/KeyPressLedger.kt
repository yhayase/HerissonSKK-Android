package se.haya.skk.input

/** 押下時の処理結果をキーアップまで保持します。セッションをまたぐ長押しも再入力しません。 */
class KeyPressLedger {
    private data class Key(val device: Int, val code: Int)
    private data class Press(val time: Long, val generation: Long, val deliveryGeneration: Long, val handled: Boolean)
    private val presses = mutableMapOf<Key, Press>()

    fun down(device: Int, code: Int, time: Long, generation: Long, repeat: Int,
             repeatable: Boolean, expired: Boolean = false, deliveryGeneration: Long = generation,
             handle: () -> Boolean): Boolean {
        val key = Key(device, code)
        val previous = presses[key]
        if (repeat > 0 && previous?.time == time) {
            if (previous.generation != generation) return true
            if (previous.handled && repeatable) {
                // この反復だけを入力先へ渡し、解放に使う最初の押下結果は保持します。
                if (expired) return false
                handle()
            }
            return previous.handled
        }
        val handled = handle()
        presses[key] = Press(time, generation, deliveryGeneration, handled)
        return handled
    }

    fun up(device: Int, code: Int, time: Long, deliveryGeneration: Long? = null): Boolean {
        val key = Key(device, code)
        val press = presses[key] ?: return false
        if (press.time != time) return false
        presses.remove(key)
        return press.handled || deliveryGeneration != null && press.deliveryGeneration != deliveryGeneration
    }

    fun removeDevice(device: Int) { presses.keys.removeAll { it.device == device } }
}
