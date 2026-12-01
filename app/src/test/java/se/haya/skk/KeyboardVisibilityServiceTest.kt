package se.haya.skk

import android.text.InputType
import android.os.Binder
import android.os.Looper
import android.view.View
import android.view.InputDevice
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethod
import android.view.inputmethod.InputMethodManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation
import org.robolectric.shadows.ShadowInputDevice
import org.robolectric.util.ReflectionHelpers
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class KeyboardVisibilityServiceTest {
    @Implements(InputDevice::class)
    class ConnectedPhysicalKeyboard : ShadowInputDevice() {
        companion object {
            var connected = true
            @JvmStatic @Implementation fun getDeviceIds(): IntArray = if (connected) intArrayOf(1) else intArrayOf()
            @JvmStatic @Implementation fun getDevice(id: Int): InputDevice? =
                if (id == 1) ShadowInputDevice.makeInputDeviceNamed("試験用キーボード").also {
                    ReflectionHelpers.setField(it, "mSources", InputDevice.SOURCE_KEYBOARD)
                    ReflectionHelpers.setField(it, "mKeyboardType", InputDevice.KEYBOARD_TYPE_ALPHABETIC)
                } else null
        }
    }

    @Test @Config(shadows = [ConnectedPhysicalKeyboard::class])
    fun `戻るの押下中は物理ホストを保持し離した時に閉じる`() {
        val controller = Robolectric.buildService(SkkInputMethodService::class.java).create()
        val service = controller.get()
        val state = KeyEvent.DispatcherState()
        try {
            ReflectionHelpers.setField(service, "physicalHostAllowed", true)
            ReflectionHelpers.setField(service, "physicalHostRequested", true)
            assertTrue(KeyEvent(1, 1, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0)
                .dispatch(service, state, service))
            assertTrue(ReflectionHelpers.getField<Boolean>(service, "physicalHostRequested"))
            assertTrue(KeyEvent(1, 2, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0)
                .dispatch(service, state, service))
            assertFalse(ReflectionHelpers.getField<Boolean>(service, "physicalHostRequested"))
            assertFalse(ReflectionHelpers.getField<Boolean>(service, "physicalHostAllowed"))
        } finally {
            controller.destroy()
        }
    }

    @Test @Config(shadows = [ConnectedPhysicalKeyboard::class])
    fun `取り消された戻るキーは物理ホストを閉じない`() {
        val controller = Robolectric.buildService(SkkInputMethodService::class.java).create()
        val service = controller.get()
        val state = KeyEvent.DispatcherState()
        try {
            ReflectionHelpers.setField(service, "physicalHostAllowed", true)
            ReflectionHelpers.setField(service, "physicalHostRequested", true)
            KeyEvent(1, 1, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0)
                .dispatch(service, state, service)
            val up = KeyEvent(1, 2, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0)
            KeyEvent.changeFlags(up, KeyEvent.FLAG_CANCELED).dispatch(service, state, service)
            assertTrue(ReflectionHelpers.getField<Boolean>(service, "physicalHostRequested"))
        } finally {
            controller.destroy()
        }
    }

    @Test @Config(sdk = [35]) fun `窓の準備時に失敗した物理ホストを再接続する`() {
        val controller = Robolectric.buildService(SkkInputMethodService::class.java).create()
        val service = controller.get()
        val host = RecordingPhysicalHost(service) { it == 2 }
        var token: Binder? = null
        try {
            ReflectionHelpers.setField(service, "physicalHostAllowed", true)
            ReflectionHelpers.setField(service, "physicalHostVisibility", { true })
            ReflectionHelpers.setField(service, "physicalPopupHostFactory", { host })
            ReflectionHelpers.setField(service, "physicalHostWindowToken", { token })

            service.onWindowShown() // トークンなし: addView を呼ばない。
            assertEquals(0, host.showCalls)
            assertFalse(ReflectionHelpers.getField<Boolean>(service, "physicalHostRequested"))

            token = Binder()
            service.onWindowShown() // addView 失敗: 次の窓準備まで未接続のまま。
            assertEquals(1, host.showCalls)
            assertFalse(ReflectionHelpers.getField<Boolean>(service, "physicalHostRequested"))

            service.onWindowShown() // 窓準備後の再試行が成功する。
            assertEquals(2, host.showCalls)
            assertTrue(ReflectionHelpers.getField<Boolean>(service, "physicalHostRequested"))

            ReflectionHelpers.setField(service, "physicalHostAllowed", false)
            ReflectionHelpers.setField(service, "physicalHostRequested", false)
            service.onWindowShown()
            assertEquals(2, host.showCalls)
        } finally {
            controller.destroy()
        }
    }

    @Test @Config(shadows = [ConnectedPhysicalKeyboard::class])
    fun `入力欄が未確定でも表示要求と表示評価を受け入れる`() {
        val preferences = RuntimeEnvironment.getApplication()
            .getSharedPreferences("settings", 0)
        preferences.edit().putBoolean("hide_touch_keyboard_with_hardware", false).commit()
        val controller = Robolectric.buildService(SkkInputMethodService::class.java).create()
        val service = controller.get()
        try {
            // FirefoxなどではEditorInfoや接続の設定前に表示要求が届く。
            ReflectionHelpers.setField(service, "mInputEditorInfo", null)
            ReflectionHelpers.setField(service, "mInputConnection", null)
            ReflectionHelpers.setField(service, "mStartedInputConnection", null)
            assertTrue(service.onShowInputRequested(0, false))
            assertTrue(service.onEvaluateInputViewShown())

            ReflectionHelpers.setField(service, "mInputEditorInfo", editor(InputType.TYPE_NULL))
            assertTrue(service.onShowInputRequested(0, false))
            assertTrue(service.onEvaluateInputViewShown())

            // 次の有効な入力欄が開始した後も表示要求を受け入れる。
            val connection = Connection()
            ReflectionHelpers.setField(service, "mInputEditorInfo", editor(InputType.TYPE_CLASS_TEXT))
            ReflectionHelpers.setField(service, "mInputConnection", connection)
            ReflectionHelpers.setField(service, "mStartedInputConnection", connection)
            assertTrue(service.onShowInputRequested(0, false))
            assertTrue(service.onEvaluateInputViewShown())
        } finally {
            controller.destroy()
            preferences.edit().remove("hide_touch_keyboard_with_hardware").commit()
        }
    }

    @Test @Config(shadows = [ConnectedPhysicalKeyboard::class])
    fun `物理キーボード非表示設定は入力欄情報に関係なく表示要求を拒否する`() {
        val preferences = RuntimeEnvironment.getApplication()
            .getSharedPreferences("settings", 0)
        preferences.edit().putBoolean("hide_touch_keyboard_with_hardware", true).commit()
        val controller = Robolectric.buildService(SkkInputMethodService::class.java).create()
        val service = controller.get()
        try {
            ReflectionHelpers.setField(service, "mInputEditorInfo", editor(InputType.TYPE_NULL))
            ReflectionHelpers.setField(service, "mInputConnection", null)
            ReflectionHelpers.setField(service, "mStartedInputConnection", null)
            assertFalse(service.onShowInputRequested(0, false))
            assertFalse(service.onEvaluateInputViewShown())
        } finally {
            controller.destroy()
            preferences.edit().remove("hide_touch_keyboard_with_hardware").commit()
        }
    }

    @Test fun `物理表示の候補ホストは測定用表示を初期化して高さを持たない`() {
        val controller = Robolectric.buildService(SkkInputMethodService::class.java).create()
        val service = controller.get()
        try {
            val host = service.onCreateCandidatesView()
            assertNotNull(ReflectionHelpers.getField<CandidateStatusView?>(service, "candidateStatusView"))
            host.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.AT_MOST))
            assertEquals(0, host.measuredHeight)
            assertFalse(host.isClickable)
            assertFalse(host.isFocusable)
        } finally {
            controller.destroy()
        }
    }

    @Test @Config(sdk = [30], shadows = [ConnectedPhysicalKeyboard::class])
    fun `Android 11 の物理候補は親窓を表示しても文字キーを表示しない`() {
        val preferences = RuntimeEnvironment.getApplication().getSharedPreferences("settings", 0)
        val controller = Robolectric.buildService(SkkInputMethodService::class.java).create()
        val service = controller.get()
        try {
            assertFalse(service.onShowInputRequested(0, false))

            ReflectionHelpers.setField(service, "physicalHostRequested", true)
            assertTrue(service.onShowInputRequested(0, false))
            assertFalse(service.onEvaluateInputViewShown())

            // 文字キーを出せる設定になっても、物理候補のための表示要求を文字キーに流用しません。
            preferences.edit().putBoolean("hide_touch_keyboard_with_hardware", false).commit()
            assertFalse(service.onEvaluateInputViewShown())
            ReflectionHelpers.setField(service, "physicalHostRequested", false)
            ReflectionHelpers.setField(service, "legacyPhysicalHidePending", true)
            assertFalse(service.onShowInputRequested(0, false))
            assertFalse(service.onEvaluateInputViewShown())

            service.onWindowHidden()
            assertTrue(service.onShowInputRequested(0, false))
            assertTrue(service.onEvaluateInputViewShown())
        } finally {
            controller.destroy()
            preferences.edit().remove("hide_touch_keyboard_with_hardware").commit()
        }
    }

    @Test @Config(sdk = [30], shadows = [ConnectedPhysicalKeyboard::class])
    fun `物理候補の非表示中に受けた文字キーの要求は同じ入力欄だけに再送する`() {
        val preferences = RuntimeEnvironment.getApplication().getSharedPreferences("settings", 0)
        val controller = Robolectric.buildService(SkkInputMethodService::class.java).create()
        val service = controller.get()
        val shows = mutableListOf<Int>()
        val editor = editor(InputType.TYPE_CLASS_TEXT)
        val connection = Connection()
        fun markHiding() = ReflectionHelpers.setField(service, "legacyPhysicalHidePending", true)
        fun notifyHidden() {
            service.requestHideSelf(0)
            shadowOf(Looper.getMainLooper()).idle()
        }

        try {
            observeApi30VisibilityRequests(service) { method, flags ->
                if (method == "showMySoftInput") shows += flags
            }
            ReflectionHelpers.setField(service, "mInputStarted", true)
            ReflectionHelpers.setField(service, "mStartedInputConnection", connection)
            ReflectionHelpers.setField(service, "mInputEditorInfo", editor)

            markHiding()
            preferences.edit().putBoolean("hide_touch_keyboard_with_hardware", false).commit()
            assertFalse(service.onShowInputRequested(0, true))
            ReflectionHelpers.setField(service, "legacyPhysicalShowPending", true)
            assertFalse(service.onShowInputRequested(0, false))
            notifyHidden()
            assertTrue(shows.isEmpty())

            markHiding()
            assertFalse(service.onShowInputRequested(InputMethod.SHOW_EXPLICIT, false))
            assertFalse(service.onEvaluateInputViewShown())
            assertTrue(shows.isEmpty())
            notifyHidden()
            notifyHidden()
            assertEquals(listOf(0), shows)

            markHiding()
            assertFalse(service.onShowInputRequested(0, false))
            notifyHidden()
            assertEquals(listOf(0, InputMethodManager.SHOW_IMPLICIT), shows)

            markHiding()
            assertFalse(service.onShowInputRequested(InputMethod.SHOW_EXPLICIT, false))
            ReflectionHelpers.setField(service, "mInputEditorInfo", editor(InputType.TYPE_CLASS_TEXT))
            notifyHidden()

            markHiding()
            assertFalse(service.onShowInputRequested(InputMethod.SHOW_EXPLICIT, false))
            ReflectionHelpers.setField(service, "mStartedInputConnection", Connection())
            notifyHidden()

            markHiding()
            assertFalse(service.onShowInputRequested(InputMethod.SHOW_EXPLICIT, false))
            ReflectionHelpers.setField(service, "mInputStarted", false)
            notifyHidden()
            ReflectionHelpers.setField(service, "mInputStarted", true)

            markHiding()
            assertFalse(service.onShowInputRequested(InputMethod.SHOW_EXPLICIT, false))
            preferences.edit().putBoolean("hide_touch_keyboard_with_hardware", true).commit()
            notifyHidden()
            assertEquals(listOf(0, InputMethodManager.SHOW_IMPLICIT), shows)
        } finally {
            controller.destroy()
            preferences.edit().remove("hide_touch_keyboard_with_hardware").commit()
        }
    }

    @Test @Config(sdk = [30], shadows = [ConnectedPhysicalKeyboard::class])
    fun `物理キーボードの取り外し通知より先に届く文字キーの表示要求を再送する`() {
        val controller = Robolectric.buildService(SkkInputMethodService::class.java).create()
        val service = controller.get()
        val requests = mutableListOf<Pair<String, Int>>()
        try {
            observeApi30VisibilityRequests(service) { method, flags -> requests += method to flags }
            ReflectionHelpers.setField(service, "mInputStarted", true)
            ReflectionHelpers.setField(service, "mStartedInputConnection", Connection())
            ReflectionHelpers.setField(service, "mInputEditorInfo", editor(InputType.TYPE_CLASS_TEXT))
            ReflectionHelpers.setField(service, "physicalHostRequested", true)
            ReflectionHelpers.setField(service, "legacyPhysicalShowPending", true)
            assertTrue(service.onShowInputRequested(0, false))
            service.onWindowShown()
            assertFalse(service.onEvaluateInputViewShown())

            // デバイス一覧の更新とメインルーパーでの取り外し通知の間に、入力先が表示を要求します。
            ConnectedPhysicalKeyboard.connected = false
            assertFalse(service.onShowInputRequested(InputMethod.SHOW_EXPLICIT, false))
            assertEquals(listOf("hideMySoftInput" to 0), requests)
            assertFalse(service.onEvaluateInputViewShown())

            service.onInputDeviceRemoved(1)
            assertEquals(listOf("hideMySoftInput" to 0), requests)
            service.onWindowHidden()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("hideMySoftInput" to 0, "showMySoftInput" to 0), requests)
            assertTrue(service.onShowInputRequested(InputMethod.SHOW_EXPLICIT, false))
            assertTrue(service.onEvaluateInputViewShown())
        } finally {
            ConnectedPhysicalKeyboard.connected = true
            controller.destroy()
        }
    }

    @Test fun `閉じた物理ホストは受動更新では許可されず実入力だけが再開できる`() {
        val controller = Robolectric.buildService(SkkInputMethodService::class.java).create()
        val service = controller.get()
        try {
            ReflectionHelpers.setField(service, "physicalHostAllowed", true)
            ReflectionHelpers.setField(service, "physicalHostRequested", true)
            service.onWindowHidden()
            assertFalse(ReflectionHelpers.getField<Boolean>(service, "physicalHostAllowed"))
            assertFalse(ReflectionHelpers.getField<Boolean>(service, "physicalHostRequested"))

            service.onUpdateSelection(0, 0, 0, 0, -1, -1)
            assertFalse(ReflectionHelpers.getField<Boolean>(service, "physicalHostAllowed"))
            assertTrue(shouldRestorePhysicalHostForKey(touchCharacters = false,
                active = true, protectedInput = false))
            assertFalse(shouldRestorePhysicalHostForKey(touchCharacters = true,
                active = true, protectedInput = false))
            assertFalse(shouldRestorePhysicalHostForKey(touchCharacters = false,
                active = true, protectedInput = true))
        } finally {
            controller.destroy()
        }
    }

    @Test @Config(sdk = [35]) fun `予測型戻る操作は物理ホストを閉じて再表示を許可しない`() {
        val controller = Robolectric.buildService(SkkInputMethodService::class.java).create()
        val service = controller.get()
        try {
            ReflectionHelpers.setField(service, "physicalHostAllowed", true)
            ReflectionHelpers.setField(service, "physicalHostRequested", true)

            service.handlePhysicalHostBack()

            assertFalse(ReflectionHelpers.getField<Boolean>(service, "physicalHostAllowed"))
            assertFalse(ReflectionHelpers.getField<Boolean>(service, "physicalHostRequested"))
        } finally {
            controller.destroy()
        }
    }

    @Test fun `同じ入力欄の再開始は閉じた物理ホストを再許可しない`() {
        assertFalse(physicalHostAllowedForStartedInput(restarting = true,
            previouslyAllowed = false))
        assertTrue(physicalHostAllowedForStartedInput(restarting = true,
            previouslyAllowed = true))
        assertTrue(physicalHostAllowedForStartedInput(restarting = false,
            previouslyAllowed = false))
    }

    private fun editor(type: Int) = EditorInfo().apply { inputType = type }

    private fun observeApi30VisibilityRequests(service: SkkInputMethodService, record: (String, Int) -> Unit) {
        // API 30 のフレームワークからシステムへ出る表示・非表示要求を記録します。
        val ops = ReflectionHelpers.getField<Any>(service, "mPrivOps")
        val api = Class.forName("com.android.internal.inputmethod.IInputMethodPrivilegedOperations")
        val recorder = Proxy.newProxyInstance(api.classLoader, arrayOf(api)) { _, method, args ->
            if (method.name == "showMySoftInput" || method.name == "hideMySoftInput") {
                record(method.name, args.single() as Int)
            }
            null
        }
        ops.javaClass.getMethod("set", api).invoke(ops, recorder)
    }

    private class Connection : BaseInputConnection(
        View(RuntimeEnvironment.getApplication()), true,
    )

    private class RecordingPhysicalHost(
        context: android.content.Context,
        private val result: (Int) -> Boolean,
    ) : PhysicalPopupHostPort {
        override val view = View(context)
        var showCalls = 0
        override fun show(imeToken: android.os.IBinder): Boolean = result(++showCalls)
        override fun dismiss() = Unit
    }
}
