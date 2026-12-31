package se.haya.skk

import android.content.Intent
import android.content.res.Configuration
import android.os.Binder
import android.text.InputType
import android.text.Selection
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputBinding
import android.widget.Button
import java.io.File
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import se.haya.skk.input.TouchKeyboardCommand
import se.haya.skk.input.EditorSession
import se.haya.skk.core.BasicSkkAction
import se.haya.skk.core.InputMode
import se.haya.skk.input.TenKeyKeyboardView
import se.haya.skk.input.TouchKeyboardView
import se.haya.skk.input.LayoutSwitchKey
import se.haya.skk.settings.ScreenKeyboardLayout
import se.haya.skk.settings.TouchKeyboardSettings
import se.haya.skk.settings.TenKeyReadingModeStore
import se.haya.skk.settings.TenKeyReadingModes
import se.haya.skk.settings.TouchKeyboardSettingsStore
import se.haya.skk.settings.CustomizationStore
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class TenKeyEditorServiceTest {
    @Test fun `生成済みと遅延生成の入力面でパスワードと数値欄の初期面を選ぶ`() {
        val types = listOf(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            InputType.TYPE_CLASS_NUMBER,
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED,
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL,
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED,
        )
        for (type in types) for (createFirst in listOf(true, false)) withService { service ->
            var host = if (createFirst) service.onCreateInputView() else null
            start(service, type)
            if (host == null) host = service.onCreateInputView()
            val labels = buttons(checkNotNull(host)).map { it.text.toString() }
            if (type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_NUMBER) {
                assertTrue(labels.containsAll(listOf("1", "0", "あ A 1")))
                assertFalse(labels.contains("１"))
            } else {
                assertTrue(labels.containsAll(listOf("abc", "a/A", "あ A 1")))
                assertTrue(labels.contains("半 全"))
            }
        }
    }

    @Test fun `数値系の入力は通常のQWERTY設定から一時的な半角10キーへ切り替える`() = withService { service ->
        assertTrue(TouchKeyboardSettingsStore.saveLayout(service, ScreenKeyboardLayout.QWERTY))
        for (type in listOf(InputType.TYPE_CLASS_NUMBER, InputType.TYPE_CLASS_PHONE,
            InputType.TYPE_CLASS_DATETIME, InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD)) {
            val info = editorInfo(type)
            val connection = Connection()
            attach(service, connection, info)
            service.onStartInput(info, false)
            val host = service.onCreateInputView()
            val session = ReflectionHelpers.getField<EditorSession>(service, "session")
            assertEquals(InputMode.DIRECT, session.engine.state.mode)
            key(host, "1").performClick()
            key(host, "0").performClick()
            assertEquals("10", connection.editable.toString())
            assertFalse(session.hasComposition)
            descendants(host).filterIsInstance<LayoutSwitchKey>().single().performClick()
            assertNotNull(key(host, "q"))
            service.onStartInput(info, true)
            assertNotNull(key(service.onCreateInputView(), "q"))
            assertEquals(ScreenKeyboardLayout.QWERTY, TouchKeyboardSettingsStore.read(service).layout)

            val another = editorInfo(type).apply { fieldId = 123 }
            attach(service, Connection(), another)
            service.onStartInput(another, true)
            assertNotNull(key(service.onCreateInputView(), "1"))
        }
        start(service, InputType.TYPE_CLASS_TEXT)
        assertNotNull(key(service.onCreateInputView(), "q"))
    }

    @Test fun `ASCII欄は文字を直接入力し手動選択したモードを同じ欄の再開で保持する`() = withService { service ->
        assertTrue(TouchKeyboardSettingsStore.saveLayout(service, ScreenKeyboardLayout.QWERTY))
        for (info in listOf(
            editorInfo(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS),
            editorInfo(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI),
            editorInfo(InputType.TYPE_CLASS_TEXT).apply { imeOptions = EditorInfo.IME_FLAG_FORCE_ASCII },
        )) {
            val connection = Connection()
            attach(service, connection, info)
            service.onStartInput(info, false)
            val host = service.onCreateInputView()
            key(host, "a").performClick()
            assertEquals("a", connection.editable.toString())
            val session = ReflectionHelpers.getField<EditorSession>(service, "session")
            assertFalse(session.hasComposition)
            assertTrue(session.handleTouchSetInputMode(InputMode.KATAKANA))
            descendants(host).filterIsInstance<LayoutSwitchKey>().single().performClick()
            assertEquals(ScreenKeyboardLayout.QWERTY, TouchKeyboardSettingsStore.read(service).layout)
            service.onStartInput(info, true)
            val restarted = ReflectionHelpers.getField<EditorSession>(service, "session")
            assertEquals(InputMode.KATAKANA, restarted.engine.state.mode)
            assertNotNull(key(service.onCreateInputView(), "abc"))
        }
    }

    @Test fun `数値欄の自動読みは初期状態で抑止し長押しで欄内だけ有効化する`() = withService { service ->
        for (auto in listOf(false, true)) {
            assertTrue(TenKeyReadingModeStore.save(service, TenKeyReadingModes(number = auto)))
            val info = editorInfo(InputType.TYPE_CLASS_NUMBER)
            val connection = Connection()
            attach(service, connection, info)
            service.onStartInput(info, false)
            val host = service.onCreateInputView()
            val session = ReflectionHelpers.getField<EditorSession>(service, "session")
            key(host, "1").performClick()
            assertEquals("1", connection.editable.toString())
            assertFalse(session.hasComposition)
            assertFalse(key(host, "⇧").isSelected)
            assertTrue(key(host, "⇧").performLongClick())
            assertTrue(key(host, "⇧").isSelected)
            key(host, "あ A 1").performClick()
            key(host, "あ A 1").performClick()
            key(host, "あ A 1").performClick()
            assertEquals(InputMode.DIRECT, session.engine.state.mode)
            assertTrue(key(host, "⇧").isSelected)
            key(host, "半 全").performClick()
            assertEquals(InputMode.FULLWIDTH, session.engine.state.mode)
            assertTrue(key(host, "⇧").isSelected)
            key(host, "2").performClick()
            assertTrue(session.hasComposition)
            key(host, "あ A 1").performClick()
            assertTrue(session.hasComposition)
            assertEquals(auto, TenKeyReadingModeStore.read(service).number)
        }
    }

    @Test fun `特殊欄の手動切替は再描画とビュー再生成で維持し通常欄の選択を復元する`() = withService { service ->
        var host = service.onCreateInputView()
        start(service, InputType.TYPE_CLASS_TEXT)
        key(host, "あ A 1").performClick()
        key(host, "a/A").performClick()
        assertNotNull(key(host, "DEF"))
        start(service, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        assertNotNull(key(host, "abc"))
        key(host, "あ A 1").performClick()
        assertNotNull(key(host, "1"))
        (descendants(host).filterIsInstance<TouchKeyboardView>().single()).configurationChanged()
        assertNotNull(key(host, "1"))
        host = service.onCreateInputView()
        assertNotNull(key(host, "1"))
        start(service, InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        key(host, "あ A 1").performClick()
        start(service, InputType.TYPE_CLASS_TEXT)
        assertNotNull(key(host, "DEF"))
        assertNotNull(key(host, "A/a"))
    }

    @Test fun `構成変更後の同一セッション再開は手動選択を初期化しない`() = withService { service ->
        val connection = Connection()
        val info = editorInfo(InputType.TYPE_CLASS_TEXT)
        attach(service, connection, info)
        ReflectionHelpers.setField(service, "mInputBinding", InputBinding(connection, Binder(), 1000, 2000))
        service.window.window!!.attributes = service.window.window!!.attributes.apply { token = Binder() }
        service.onStartInput(info, false)
        val host = service.onCreateInputView()
        key(host, "あ A 1").performClick()
        key(host, "あ A 1").performClick()
        val session = ReflectionHelpers.getField<EditorSession>(service, "session")
        session.handle(BasicSkkAction.Text("Ka"))
        assertNotNull(session.configurationCheckpoint())
        service.onConfigurationChanged(Configuration(service.resources.configuration))
        assertNotNull(ReflectionHelpers.getField<Any?>(service, "configurationRestart"))
        service.onStartInput(info, true)
        assertSame(session, ReflectionHelpers.getField<EditorSession>(service, "session"))
        assertNotNull(key(service.onCreateInputView(), "1"))
        val password = editorInfo(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        attach(service, connection, password)
        service.onStartInput(password, false)
        assertNotNull(key(service.onCreateInputView(), "abc"))
    }

    @Test fun `未変換文字のない保護欄と数値欄も構成変更で手動選択を維持する`() {
        val types = listOf(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            InputType.TYPE_CLASS_NUMBER,
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
        )
        for (type in types) withService { service ->
            val info = editorInfo(type)
            attach(service, Connection(), info)
            service.onStartInput(info, false)
            val host = service.onCreateInputView()
            val numeric = type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_NUMBER
            key(host, "あ A 1").performClick()
            val session = ReflectionHelpers.getField<EditorSession>(service, "session")
            assertNull(session.configurationCheckpoint())
            service.onConfigurationChanged(Configuration(service.resources.configuration))
            service.onStartInput(info, true)
            assertNotSame(session, ReflectionHelpers.getField<EditorSession>(service, "session"))
            assertNotNull(key(service.onCreateInputView(), if (numeric) "あ" else "1"))
            service.onStartInput(info, false)
            assertNotNull(key(service.onCreateInputView(), if (numeric) "1" else "abc"))
        }
    }

    @Test fun `再開時でも入力種別が変われば新しい欄の初期面を選ぶ`() = withService { service ->
        start(service, InputType.TYPE_CLASS_NUMBER)
        val host = service.onCreateInputView()
        key(host, "あ A 1").performClick()
        val password = editorInfo(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        attach(service, Connection(), password)
        service.onStartInput(password, true)
        assertNotNull(key(service.onCreateInputView(), "abc"))
        val number = editorInfo(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        attach(service, Connection(), number)
        service.onStartInput(number, true)
        assertNotNull(key(service.onCreateInputView(), "1"))
        val ordinary = editorInfo(InputType.TYPE_CLASS_TEXT)
        attach(service, Connection(), ordinary)
        service.onStartInput(ordinary, true)
        assertNotNull(key(service.onCreateInputView(), "あ"))
    }

    @Test fun `入力中の配列切替はセッションと未確定読みを保ち再生成と次の入力欄へ保存する`() = withService { service ->
        val connection = Connection()
        val info = editorInfo(InputType.TYPE_CLASS_TEXT)
        attach(service, connection, info)
        service.onStartInput(info, false)
        var host = service.onCreateInputView()
        val session = ReflectionHelpers.getField<EditorSession>(service, "session")
        session.handle(BasicSkkAction.Text("Ka"))
        val checkpoint = session.configurationCheckpoint()
        assertNotNull(checkpoint)
        val composing = connection.editable.toString()
        val oldSwitch = descendants(host).filterIsInstance<LayoutSwitchKey>().single()
        oldSwitch.performClick()
        assertSame(session, ReflectionHelpers.getField<EditorSession>(service, "session"))
        assertSame(checkpoint, session.configurationCheckpoint())
        assertEquals(composing, connection.editable.toString())
        assertNotNull(key(host, "q"))
        assertEquals(ScreenKeyboardLayout.QWERTY, TouchKeyboardSettingsStore.read(service).layout)
        host = service.onCreateInputView()
        assertNotNull(key(host, "q"))
        service.onConfigurationChanged(Configuration(service.resources.configuration))
        assertNotNull(key(service.onCreateInputView(), "q"))
        start(service, InputType.TYPE_CLASS_TEXT)
        assertNotNull(key(service.onCreateInputView(), "q"))
    }

    @Config(qualifiers = "port")
    @Test fun `10キーは向きに合う形状を表示し入力中の位置調整をその向きへ保存する`() = withService { service ->
        val portrait = TouchKeyboardSettings(layout = ScreenKeyboardLayout.TEN_KEY, tenKeyHeightDp = 172,
            tenKeyWidthPercent = 62, tenKeyPositionPercent = 20, tenKeyBottomPaddingDp = 12)
        val landscape = portrait.copy(tenKeyHeightDp = 216, tenKeyWidthPercent = 40,
            tenKeyPositionPercent = 90, tenKeyBottomPaddingDp = 26)
        assertTrue(TouchKeyboardSettingsStore.save(service, portrait, Configuration.ORIENTATION_PORTRAIT))
        assertTrue(TouchKeyboardSettingsStore.save(service, landscape, Configuration.ORIENTATION_LANDSCAPE))

        fun assertGeometry(view: TouchKeyboardView, expected: TouchKeyboardSettings) {
            measureKeyboard(view)
            val keys = descendants(view).filterIsInstance<TenKeyKeyboardView>().single()
            val width = view.width * expected.tenKeyWidthPercent / 100
            assertEquals(width, keys.width)
            assertEquals((view.width - width) * expected.tenKeyPositionPercent / 100, keys.left)
            assertEquals(view.dp(expected.tenKeyHeightDp), keys.height)
            assertEquals(view.dp(48) + view.dp(expected.tenKeyBottomPaddingDp), view.paddingBottom)
        }

        val initial = descendants(service.onCreateInputView()).filterIsInstance<TouchKeyboardView>().single()
        assertGeometry(initial, portrait)
        start(service, InputType.TYPE_CLASS_TEXT)
        val rotated = rotateKeyboard(service, Configuration.ORIENTATION_LANDSCAPE)
        assertGeometry(rotated, landscape)
        val move = buttons(rotated).single { it.contentDescription == "キーボードを左側に移動" }
        assertEquals(View.VISIBLE, move.visibility)
        assertTrue(move.performClick())
        val changed = landscape.copy(tenKeyPositionPercent = 10)
        assertEquals(changed, TouchKeyboardSettingsStore.read(service, Configuration.ORIENTATION_LANDSCAPE))
        assertEquals(portrait, TouchKeyboardSettingsStore.read(service, Configuration.ORIENTATION_PORTRAIT))
        assertGeometry(descendants(service.onCreateInputView()).filterIsInstance<TouchKeyboardView>().single(), changed)
        assertGeometry(rotateKeyboard(service, Configuration.ORIENTATION_PORTRAIT), portrait)
    }

    @Config(qualifiers = "port")
    @Test fun `広幅QWERTYは向きごとの形状と分割状態を再生成後も復元する`() = withService { service ->
        val portrait = TouchKeyboardSettings(qwertyHeightDp = 160, qwertyWidthPercent = 76,
            qwertyPositionPercent = 100, qwertyBottomPaddingDp = 8, qwertyGapPercent = 16)
        val landscape = portrait.copy(qwertyHeightDp = 208, qwertyWidthPercent = 90,
            qwertyPositionPercent = 25, qwertyBottomPaddingDp = 20, qwertySplit = true, qwertyGapPercent = 35)
        assertTrue(TouchKeyboardSettingsStore.save(service, portrait, Configuration.ORIENTATION_PORTRAIT))
        assertTrue(TouchKeyboardSettingsStore.save(service, landscape, Configuration.ORIENTATION_LANDSCAPE))

        fun assertGeometry(view: TouchKeyboardView, expected: TouchKeyboardSettings): Button {
            measureKeyboard(view)
            val keys = key(view, "q").parent as View
            val width = view.width * expected.qwertyWidthPercent / 100
            assertEquals(width, keys.width)
            assertEquals((view.width - width) * expected.qwertyPositionPercent / 100, (keys.parent as View).left)
            assertEquals(view.dp(expected.qwertyHeightDp), keys.height)
            assertEquals(view.dp(48) + view.dp(expected.qwertyBottomPaddingDp), view.paddingBottom)
            val left = buttons(view).single { it.contentDescription == "左側の境界を調整" }
            val right = buttons(view).single { it.contentDescription == "右側の境界を調整" }
            if (expected.qwertySplit) {
                assertEquals(View.VISIBLE, left.visibility)
                assertEquals(View.VISIBLE, right.visibility)
                val gap = (width * expected.qwertyGapPercent / 100f).roundToInt()
                assertEquals(gap.toFloat(), (right.right - left.left + 2 * view.dp(1)).toFloat(), 1f)
            } else {
                assertEquals(View.GONE, left.visibility)
                assertEquals(View.GONE, right.visibility)
            }
            return key(view, if (expected.qwertySplit) "→←" else "←→")
        }

        start(service, InputType.TYPE_CLASS_TEXT)
        assertGeometry(descendants(service.onCreateInputView()).filterIsInstance<TouchKeyboardView>().single(), portrait)
        assertGeometry(rotateKeyboard(service, Configuration.ORIENTATION_LANDSCAPE), landscape)
        val recreated = descendants(service.onCreateInputView()).filterIsInstance<TouchKeyboardView>().single()
        assertTrue(assertGeometry(recreated, landscape).performClick())
        val changed = landscape.copy(qwertySplit = false)
        assertEquals(changed, TouchKeyboardSettingsStore.read(service, Configuration.ORIENTATION_LANDSCAPE))
        assertEquals(portrait, TouchKeyboardSettingsStore.read(service, Configuration.ORIENTATION_PORTRAIT))
        assertGeometry(rotateKeyboard(service, Configuration.ORIENTATION_PORTRAIT), portrait)
        assertGeometry(rotateKeyboard(service, Configuration.ORIENTATION_LANDSCAPE), changed)
    }

    @Test fun `保護欄でも配列切替と十キーの形状調整を利用できる`() = withService { service ->
        start(service, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val host = service.onCreateInputView()
        val view = descendants(host).filterIsInstance<TouchKeyboardView>().single()
        val session = ReflectionHelpers.getField<EditorSession>(service, "session")
        descendants(host).filterIsInstance<LayoutSwitchKey>().single().performClick()
        assertNotNull(key(host, "q"))
        descendants(host).filterIsInstance<LayoutSwitchKey>().single().performClick()
        assertNotNull(key(host, "abc"))
        val switch = descendants(host).filterIsInstance<LayoutSwitchKey>().single()
        assertTrue(switch.performAccessibilityAction(R.id.layout_switch_geometry, null))
        assertTrue(view.adjustingGeometry)
        assertSame(session, ReflectionHelpers.getField<EditorSession>(service, "session"))
        assertTrue(switch.performAccessibilityAction(R.id.layout_switch_ime, null))
    }

    @Test fun `設定操作は両配列で未確定読みを保持してアプリの設定を開く`() = withService { service ->
        val connection = Connection()
        val info = editorInfo(InputType.TYPE_CLASS_TEXT)
        attach(service, connection, info)
        service.onStartInput(info, false)
        val host = service.onCreateInputView()
        val session = ReflectionHelpers.getField<EditorSession>(service, "session")
        session.handle(BasicSkkAction.Text("Ka"))
        val checkpoint = session.configurationCheckpoint()
        val composing = connection.editable.toString()
        repeat(2) {
            val switch = descendants(host).filterIsInstance<LayoutSwitchKey>().single()
            assertTrue(switch.performAccessibilityAction(R.id.layout_switch_settings, null))
            val intent = Shadows.shadowOf(service).nextStartedActivity
            assertEquals(SettingsActivity::class.java.name, intent.component?.className)
            assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
            assertNull(intent.action)
            assertNull(Shadows.shadowOf(service).nextStartedActivity)
            assertSame(session, ReflectionHelpers.getField<EditorSession>(service, "session"))
            assertSame(checkpoint, session.configurationCheckpoint())
            assertEquals(composing, connection.editable.toString())
            switch.performClick()
        }
    }

    @Test fun `設定コマンドはセッション開始前と保護欄と終了後にも設定画面を開く`() = withService { service ->
        fun open() {
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onTouchCommand",
                ReflectionHelpers.ClassParameter.from(TouchKeyboardCommand::class.java, TouchKeyboardCommand.OpenSettings))
            assertEquals(SettingsActivity::class.java.name, Shadows.shadowOf(service).nextStartedActivity.component?.className)
        }
        open()
        start(service, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        open()
        service.onFinishInput()
        open()
    }

    private fun withService(block: (SkkInputMethodService) -> Unit) {
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("settings", 0)
        preferences.edit().clear().putBoolean("show_status", false)
            .putString("touch_keyboard_layout", "TEN_KEY").commit()
        val path = File(context.cacheDir, "ten-key-editor-${System.nanoTime()}.json")
        val direct = Executor { it.run() }
        val customization = CustomizationStore(path, direct, direct).also { it.loadAsync() }
        val controller = Robolectric.buildService(SkkInputMethodService::class.java).create()
        ReflectionHelpers.setField(controller.get(), "customization", customization)
        try { block(controller.get()) } finally {
            controller.destroy()
            customization.close()
            path.delete()
            preferences.edit().clear().commit()
        }
    }

    private fun start(service: SkkInputMethodService, type: Int) {
        val info = editorInfo(type)
        attach(service, Connection(), info)
        service.onStartInput(info, false)
        assertNotNull(ReflectionHelpers.getField<EditorSession?>(service, "session"))
    }
    private fun rotateKeyboard(service: SkkInputMethodService, orientation: Int): TouchKeyboardView {
        // Robolectricではリソースを変更せず、構成変更の通知に渡った向きで切り替わることを確かめます。
        service.onConfigurationChanged(Configuration(service.resources.configuration).apply { this.orientation = orientation })
        return ReflectionHelpers.getField(service, "touchKeyboardView")
    }
    private fun measureKeyboard(view: TouchKeyboardView) {
        val width = view.dp(1000)
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(view.dp(600), View.MeasureSpec.AT_MOST))
        view.layout(0, 0, width, view.measuredHeight)
    }
    private fun TouchKeyboardView.dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun editorInfo(type: Int) = EditorInfo().apply {
        inputType = type
        packageName = "example.tenkey"
        initialSelStart = 0
        initialSelEnd = 0
    }
    private fun attach(service: SkkInputMethodService, connection: Connection, info: EditorInfo) {
        ReflectionHelpers.setField(service, "mInputConnection", connection)
        ReflectionHelpers.setField(service, "mStartedInputConnection", connection)
        ReflectionHelpers.setField(service, "mInputEditorInfo", info)
    }
    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
    private fun buttons(view: View) = descendants(view).filterIsInstance<Button>()
    private fun key(view: View, label: String) = buttons(view).first { it.text.toString() == label }
    private class Connection : BaseInputConnection(View(RuntimeEnvironment.getApplication()), true) {
        init { Selection.setSelection(editable, 0) }
        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText =
            ExtractedText().apply {
                text = editable.toString()
                startOffset = 0
                partialStartOffset = -1
                selectionStart = Selection.getSelectionStart(editable)
                selectionEnd = Selection.getSelectionEnd(editable)
            }
    }
}
