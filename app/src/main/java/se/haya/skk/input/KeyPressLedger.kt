package se.haya.skk.input

import android.view.KeyEvent

/** 押下時の処理結果をキーアップまで保持します。セッションをまたぐ長押しも再入力しません。 */
class KeyPressLedger {
    private data class Key(val device: Int, val code: Int)
    private data class Press(val time: Long, val generation: Long, val deliveryGeneration: Long, val handled: Boolean)
    private val presses = mutableMapOf<Key, Press>()

    fun down(device: Int, code: Int, time: Long, generation: Long, repeat: Int,
             repeatable: Boolean, expired: Boolean = false, deliveryGeneration: Long = generation,
             hasComposition: Boolean = false, handle: () -> Boolean): Boolean {
        val key = Key(device, code)
        val previous = presses[key]
        if (repeat > 0 && previous?.time == time) {
            if (previous.deliveryGeneration != deliveryGeneration) return true
            if (previous.generation != generation) {
                // 新しい合成が始まっていないときは、入力先が処理した削除と矢印の反復を渡します。
                if (previous.handled || hasComposition) return true
                return when (code) {
                    KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> false
                    else -> true
                }
            }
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
