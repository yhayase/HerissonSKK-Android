package se.haya.skk.input

import android.view.KeyEvent
import se.haya.skk.core.BasicSkkAction
import se.haya.skk.core.BasicSkkDictionary
import se.haya.skk.core.BasicSkkEngine
import se.haya.skk.core.DictionaryCandidate
import se.haya.skk.core.RegistrationPolicy
import org.junit.Assert.*
import org.junit.Test

class KeyPressLedgerTest {
    @Test fun heldEnterIsConsumedUntilKeyUp() {
        val ledger = KeyPressLedger()
        var calls = 0
        assertTrue(ledger.down(1, 66, 10, 1, 0, false) { calls++; true })
        assertTrue(ledger.down(1, 66, 10, 1, 1, false) { calls++; false })
        assertEquals(1, calls)
        assertTrue(ledger.up(1, 66, 10))
        assertFalse(ledger.down(1, 66, 20, 1, 0, false) { false })
        assertFalse(ledger.up(1, 66, 20))
    }

    @Test fun sessionSwitchStopsRepeatsButConsumesMatchingKeyUp() {
        val ledger = KeyPressLedger()
        var calls = 0
        ledger.down(1, 29, 10, 1, 0, true) { calls++; true }
        assertTrue(ledger.down(1, 29, 10, 2, 1, true) { calls++; true })
        assertEquals(1, calls)
        assertTrue(ledger.up(1, 29, 10))
    }

    @Test fun unhandledPressRemainsUnhandledEvenIfModeChanges() {
        val ledger = KeyPressLedger()
        ledger.down(1, 29, 10, 1, 0, true) { false }
        assertFalse(ledger.down(1, 29, 10, 1, 1, true) { error("再解釈しません") })
        assertFalse(ledger.up(1, 29, 10))
    }

    @Test fun `同じ配送先では選択変更後の反復を止めても未処理の解放を渡す`() {
        val ledger = KeyPressLedger()
        for (code in listOf(KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_ENTER)) {
            val repeatable = code != KeyEvent.KEYCODE_ENTER
            assertFalse(ledger.down(1, code, 10, 1, 0, repeatable, deliveryGeneration = 1) { false })
            assertTrue(ledger.down(1, code, 10, 2, 1, repeatable, deliveryGeneration = 1) { error("再処理しません") })
            assertFalse(ledger.up(1, code, 10, deliveryGeneration = 1))
        }
    }

    @Test fun `未処理の削除と矢印は選択変更後も同じ配送先へ反復を渡す`() {
        val ledger = KeyPressLedger()
        for (code in listOf(KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN)) {
            assertFalse(ledger.down(1, code, 10, 1, 0, true, deliveryGeneration = 1) { false })
            assertFalse("選択変更後の反復を入力先に渡します ($code)",
                ledger.down(1, code, 10, 2, 1, true, deliveryGeneration = 1) { error("再処理しません") })
            assertFalse("期限を過ぎた反復も同じ入力先に渡します ($code)",
                ledger.down(1, code, 10, 3, 2, true, expired = true, deliveryGeneration = 1) { error("再処理しません") })
            assertFalse(ledger.up(1, code, 10, deliveryGeneration = 1))
        }
    }

    @Test fun `処理済みの削除は選択変更後に反復を渡さない`() {
        val ledger = KeyPressLedger()
        val code = KeyEvent.KEYCODE_DEL
        assertTrue(ledger.down(1, code, 10, 1, 0, true, deliveryGeneration = 1) { true })
        assertTrue(ledger.down(1, code, 10, 2, 1, true, deliveryGeneration = 1) { error("再処理しません") })
        assertTrue(ledger.down(1, code, 10, 2, 2, true, expired = true, deliveryGeneration = 1) { error("再処理しません") })
        assertTrue(ledger.up(1, code, 10, deliveryGeneration = 1))
    }

    @Test fun matchingDeviceAndTimestampAreRequired() {
        val ledger = KeyPressLedger()
        ledger.down(1, 29, 10, 1, 0, true) { true }
        assertFalse(ledger.up(2, 29, 10))
        assertFalse(ledger.up(1, 29, 9))
        assertTrue(ledger.up(1, 29, 10))
    }

    @Test fun repeatablePressRunsAgainWithinSession() {
        val ledger = KeyPressLedger()
        var calls = 0
        ledger.down(1, 67, 10, 1, 0, true) { calls++; true }
        ledger.down(1, 67, 10, 1, 1, true) { calls++; true }
        assertEquals(2, calls)
    }

    @Test fun `繰り返し変換は同じセッションの候補を続けて進める`() {
        val engine = BasicSkkEngine(
            BasicSkkDictionary { listOf(DictionaryCandidate("候補1"), DictionaryCandidate("候補2"), DictionaryCandidate("候補3")) },
            RegistrationPolicy(),
        )
        val ledger = KeyPressLedger()
        engine.dispatch(BasicSkkAction.Text("Ka "))

        assertTrue(ledger.down(1, 62, 10, 1, 0, true) {
            engine.dispatch(BasicSkkAction.ConvertNext).handled
        })
        assertTrue(ledger.down(1, 62, 10, 1, 1, true) {
            engine.dispatch(BasicSkkAction.ConvertNext).handled
        })

        assertEquals("候補3", engine.currentView.candidate?.selected?.text)
        assertTrue(ledger.up(1, 62, 10))
    }
}
