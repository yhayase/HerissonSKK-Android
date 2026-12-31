package se.haya.skk.input

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Insets
import android.graphics.Rect
import android.os.SystemClock
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.FrameLayout
import android.widget.SeekBar
import android.widget.TextView
import se.haya.skk.SkkInputMethodService
import se.haya.skk.TouchCandidateOverlay
import se.haya.skk.core.BasicSkkAction
import se.haya.skk.core.BasicSkkEngine
import se.haya.skk.core.InputMode
import se.haya.skk.core.InputPhase
import se.haya.skk.core.editing.EditCommand
import se.haya.skk.settings.ScreenKeyboardLayout
import se.haya.skk.settings.TouchKeyboardSettings
import se.haya.skk.settings.TouchKeyboardSettingsStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.Robolectric
import org.robolectric.shadows.ShadowLooper
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class TouchKeyboardViewTest {
    private fun view(commands: MutableList<TouchKeyboardCommand> = mutableListOf()) =
        TouchKeyboardView(RuntimeEnvironment.getApplication()) { commands += it }
    private fun attachedView(commands: MutableList<TouchKeyboardCommand> = mutableListOf()): TouchKeyboardView {
        val view = view(commands)
        Robolectric.buildActivity(Activity::class.java).setup().get().setContentView(view)
        return view
    }

    @Test fun `送信と検索は単色アイコンになり他の主操作は文字へ戻る`() {
        val commands = mutableListOf<TouchKeyboardCommand>()
        val view = view(commands)
        for (layout in ScreenKeyboardLayout.entries) {
            view.configure(TouchKeyboardSettings(layout = layout))
            for ((label, expected) in listOf("送信" to "送信", "検索" to "検索", "確定" to "確定", "登録" to "登録", "完了" to "完了", "⏎" to "⏎")) {
                view.updatePrimaryAction(label)
                val primary = buttons(view).filterIsInstance<PrimaryActionButton>().single()
                assertEquals(expected, primary.contentDescription)
                assertEquals(if (label == "送信" || label == "検索") "" else label, primary.text.toString())
                assertEquals(label, primary.actionLabel)
                if (label == "送信" || label == "検索") {
                    primary.performClick()
                    assertEquals(listOf(TouchKeyboardCommand.Skk(BasicSkkAction.Enter)), commands)
                    commands.clear()
                }
            }
        }
    }

    @Test fun `押下中の確定や登録が入力先アクションに変わった場合はクリックを取り消す`() {
        val looper = Shadows.shadowOf(Looper.getMainLooper())
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val primary = PrimaryActionButton(activity)
        var clicks = 0
        primary.setOnClickListener { clicks++ }
        activity.setContentView(primary)
        looper.idle()
        primary.layout(0, 0, 100, 100)
        for (label in listOf("確定", "登録")) {
            for (returnToConfirmation in listOf(false, true)) {
                primary.setActionLabel(label)
                event(primary, MotionEvent.ACTION_DOWN)
                primary.setActionLabel("送信")
                if (returnToConfirmation) primary.setActionLabel(label)
                event(primary, MotionEvent.ACTION_UP)
                looper.idle()
                assertEquals(0, clicks)

                // 次の通常タップは一度だけ配送されます。
                primary.setActionLabel("送信")
                event(primary, MotionEvent.ACTION_DOWN)
                event(primary, MotionEvent.ACTION_UP)
                looper.idle()
                assertEquals(1, clicks)
                clicks = 0
            }

            // UP の後にまだクリックが配送されていない場合も取り消します。
            primary.setActionLabel(label)
            event(primary, MotionEvent.ACTION_DOWN)
            event(primary, MotionEvent.ACTION_UP)
            assertEquals(0, clicks)
            primary.setActionLabel("検索")
            looper.idle()
            assertEquals(0, clicks)

            // アクセシビリティなどのクリックは現在のラベルで通常どおり動作します。
            assertTrue(primary.performClick())
            assertEquals(1, clicks)
            clicks = 0
        }
    }

    @Test fun `同じ描画状態ではキーの文字を書き換えず再構築後も状態を保つ`() {
        for (layout in ScreenKeyboardLayout.entries) {
            val view = view().apply { configure(TouchKeyboardSettings(layout = layout)) }
            // 分割QWERTYも空白・変換キーの更新を通します。
            measureWideQwerty(view)
            fun update() {
                view.updateMode(InputMode.HIRAGANA, enabled = false)
                view.updateReadingConversion(true)
                view.updateShiftPending(true)
                view.updateSpaceAction(true)
                view.updatePrimaryAction("検索", enabled = false)
            }
            update()
            val primary = buttons(view).filterIsInstance<PrimaryActionButton>().single()
            val reading = buttons(view).filterIsInstance<ReadingModeButton>().singleOrNull()
            var textChanges = 0
            buttons(view).forEach { it.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { textChanges++ }
                override fun afterTextChanged(s: android.text.Editable?) {}
            }) }
            repeat(3) { update() }
            assertEquals(0, textChanges)
            assertFalse(primary.isEnabled)
            assertEquals("検索", primary.contentDescription)
            if (layout == ScreenKeyboardLayout.TEN_KEY) {
                assertNotNull(reading)
                assertFalse(reading!!.isEnabled)
                assertFalse(reading.showShift)
            }
            view.resetForEditorSession()
            val rebuilt = buttons(view).filterIsInstance<PrimaryActionButton>().single()
            assertNotSame(primary, rebuilt)
            assertFalse(rebuilt.isEnabled)
            assertEquals("検索", rebuilt.contentDescription)
            assertEquals("", rebuilt.text.toString())
            view.updateMode(InputMode.DIRECT, enabled = true)
            view.updatePrimaryAction("⏎", enabled = true)
            view.updateShiftPending(true)
            view.updateSpaceAction(false)
            assertTrue(rebuilt.isEnabled)
            assertEquals("⏎", rebuilt.text.toString())
            assertEquals("⏎", rebuilt.contentDescription)
            buttons(view).filterIsInstance<ReadingModeButton>().forEach {
                assertTrue(it.isEnabled)
                assertTrue(it.showShift)
            }
        }
    }

    @Test fun `両配列の設定操作は設定コマンドを一度送り入力文字を送らない`() {
        for (layout in ScreenKeyboardLayout.entries) {
            val commands = mutableListOf<TouchKeyboardCommand>()
            val view = view(commands)
            view.configure(TouchKeyboardSettings(layout = layout))
            val switch = buttons(view).filterIsInstance<LayoutSwitchKey>().single()
            assertTrue(switch.performAccessibilityAction(se.haya.skk.R.id.layout_switch_settings, null))
            assertEquals(listOf(TouchKeyboardCommand.OpenSettings), commands)
        }
    }

    @Test fun `英字面は四段で最下段は空白記号と読点句点の順になる`() {
        val view = view()
        val area = view.getChildAt(1) as ViewGroup
        assertEquals(4, area.childCount)
        assertEquals("空白", key(view, "␣").contentDescription)
        assertEquals(listOf("", "123", "あ A", "␣", ",", ".", "⏎"),
            buttons(area.getChildAt(3)).map { it.text.toString() })
        assertTrue(buttons(area.getChildAt(2)).any { it.text.toString() == "-" })
    }

    @Test fun `物理用に文字面を隠すと補助行やナビゲーション余白を残さない`() {
        val view = view()
        view.setCharacterAreaVisible(false)
        assertEquals(View.GONE, view.getChildAt(1).visibility)
        assertEquals(0, view.paddingBottom)
        assertEquals(2, view.childCount)
    }

    @Test fun `配列を往復してもモード文字面一回Shiftと形状を保持し古いキーは無効になる`() {
        val context = RuntimeEnvironment.getApplication()
        val settings = TouchKeyboardSettings(tenKeyHeightDp = 300, tenKeyWidthPercent = 70,
            tenKeyPositionPercent = 80, tenKeyBottomPaddingDp = 32)
        se.haya.skk.settings.TouchKeyboardSettingsStore.save(context, settings)
        val commands = mutableListOf<TouchKeyboardCommand>()
        val view = view(commands)
        view.configure(settings)
        view.updateMode(InputMode.KATAKANA)
        key(view, "⇧").performClick()
        val oldCharacter = key(view, "Q")
        val oldSwitch = buttons(view).filterIsInstance<LayoutSwitchKey>().single()
        oldSwitch.performClick()
        assertTrue(commands.isEmpty())
        key(view, "あA1").performClick()
        key(view, "a/A").performClick()
        key(view, "半 全").performClick()
        val oldTenKeyCharacter = key(view, "ABC")
        buttons(view).filterIsInstance<LayoutSwitchKey>().single().performClick()
        assertNotNull(key(view, "Q"))
        assertNotNull(key(view, "ア A"))
        oldSwitch.performClick()
        oldCharacter.performClick()
        oldTenKeyCharacter.performClick()
        assertTrue(commands.isEmpty())
        key(view, "123").performClick()
        key(view, "記号2").performClick()
        buttons(view).filterIsInstance<LayoutSwitchKey>().single().performClick()
        assertNotNull(key(view, "あA1"))
        assertNotNull(key(view, "半 全"))
        assertEquals(settings.copy(layout = ScreenKeyboardLayout.TEN_KEY),
            se.haya.skk.settings.TouchKeyboardSettingsStore.read(context))
        buttons(view).filterIsInstance<LayoutSwitchKey>().single().performClick()
        assertNotNull(key(view, "記号1"))
        assertTrue(commands.isEmpty())
    }

    @Test fun `配列切替は押しているShiftを持ち越さず一回Shiftを新しく作らない`() {
        val view = view()
        val oldShift = key(view, "⇧")
        event(oldShift, MotionEvent.ACTION_DOWN)
        assertNotNull(key(view, "Q"))
        buttons(view).filterIsInstance<LayoutSwitchKey>().single().performClick()
        buttons(view).filterIsInstance<LayoutSwitchKey>().single().performClick()
        event(oldShift, MotionEvent.ACTION_UP)
        assertNotNull(key(view, "q"))
    }

    @Test fun `入力欄の切替はShiftと記号面を初期化する`() {
        val view = view()
        key(view, "⇧").performClick()
        assertNotNull(key(view, "Q"))
        key(view, "123").performClick()
        key(view, "記号2").performClick()
        view.resetForEditorSession()
        assertNotNull(key(view, "q"))
        assertNotNull(key(view, "123"))
    }

    @Test fun `二つの記号面を往復して全ASCII記号と円記号をタップできる`() {
        val commands = mutableListOf<TouchKeyboardCommand>()
        val view = view(commands)
        key(view, "123").performClick()
        val first = TouchKeyboardController.SYMBOL_ROWS_1.flatten() + listOf(",", ".")
        first.forEach { key(view, it).performClick() }
        key(view, "記号2").performClick()
        val second = TouchKeyboardController.SYMBOL_ROWS_2.flatten() + listOf(",", ".")
        second.forEach { key(view, it).performClick() }
        assertEquals((first + second).map { TouchKeyboardCommand.Skk(BasicSkkAction.Text(it)) }, commands)
        val expected = (33..126).map(Int::toChar).filterNot(Char::isLetterOrDigit).map(Char::toString).toSet()
        assertTrue((first + second).containsAll(expected))
        assertTrue("¥" in second)
        key(view, "ABC").performClick()
        key(view, "123").performClick()
        assertNotNull(key(view, "記号2"))
    }

    @Test fun `上下フリックはガイド待ちなしで大文字と記号を一度だけ送る`() {
        val commands = mutableListOf<TouchKeyboardCommand>()
        val view = view(commands)
        flick(key(view, "m"), -50f)
        flick(key(view, "m"), 50f)
        flick(key(view, ","), -50f)
        flick(key(view, "."), -50f)
        assertEquals(listOf("M", "/", "!", "?").map {
            TouchKeyboardCommand.Skk(BasicSkkAction.Text(it))
        }, commands)
    }

    @Test fun `長音キーは入力モードに関わらず原文のハイフンを渡す`() {
        val commands = mutableListOf<TouchKeyboardCommand>()
        val view = view(commands)
        view.updateMode(InputMode.DIRECT)
        key(view, "-").performClick()
        view.updateMode(InputMode.HIRAGANA)
        key(view, "-").performClick()
        assertEquals(listOf(
            TouchKeyboardCommand.Skk(BasicSkkAction.Text("-")),
            TouchKeyboardCommand.Skk(BasicSkkAction.Text("-")),
        ), commands)
    }

    @Test fun `各キーは本文を変えず上下候補だけを控えめに表示する`() {
        val view = view()
        val q = key(view, "q") as TouchKeyboardView.FlickHintButton
        val comma = key(view, ",") as TouchKeyboardView.FlickHintButton
        assertEquals("q", q.text.toString())
        assertEquals(null, q.displayedUpHint)
        assertEquals("1", q.displayedDownHint)
        assertEquals("!", comma.displayedUpHint)
        assertEquals(null, comma.displayedDownHint)

        key(view, "123").performClick()
        val one = key(view, "1") as TouchKeyboardView.FlickHintButton
        assertEquals(null, one.displayedUpHint)
        assertEquals(null, one.displayedDownHint)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) fun `フリック補助は矢印を付けず中心文字と重ならない右上下に収める`() {
        val button = key(laidOutView(), ",") as TouchKeyboardView.FlickHintButton

        val hints = button.hintLayouts()
        val face = button.visibleFaceBounds()
        val center = button.centerLabelLayout()!!.bounds
        assertEquals(listOf("!"), hints.map { it.text })
        assertTrue(hints.none { it.text.contains('↑') || it.text.contains('↓') })
        assertTrue(hints.all { face.contains(it.bounds) })
        assertTrue(hints[0].bounds.centerY() < face.centerY())
        assertTrue(hints.none { android.graphics.RectF.intersects(it.bounds, center) })
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) fun `主文字を大きくし句読点を英字のベースライン付近に置く`() {
        val view = laidOutView(width = 320)
        val letter = key(view, "a") as TouchKeyboardView.FlickHintButton
        val comma = key(view, ",") as TouchKeyboardView.FlickHintButton
        val period = key(view, ".") as TouchKeyboardView.FlickHintButton
        val density = view.resources.displayMetrics.density
        assertTrue("${letter.centerLabelLayout()} face=${letter.visibleFaceBounds()} hints=${letter.hintLayouts()}",
            letter.centerLabelLayout()!!.textSize >= 20f * density)
        listOf(comma, period).forEach {
            val glyph = it.centerLabelLayout()!!
            assertTrue(glyph.textSize >= 24f * density)
            assertTrue(glyph.bounds.top > it.visibleFaceBounds().centerY())
            val hint = it.hintLayouts().single()
            assertTrue(it.visibleFaceBounds().right - hint.bounds.right >= 3.9f * density)
            assertTrue(hint.bounds.top - it.visibleFaceBounds().top >= 3.9f * density)
        }
        assertTrue(comma.centerLabelLayout()!!.bounds.height() > period.centerLabelLayout()!!.bounds.height())
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) fun `狭いキーと大きな文字でも実グリフを省略せずキー面内で分離する`() {
        val base = RuntimeEnvironment.getApplication()
        val configuration = Configuration(base.resources.configuration).apply { fontScale = 2f }
        val context = base.createConfigurationContext(configuration)
        val button = key(laidOutView(context, width = 320), "q") as TouchKeyboardView.FlickHintButton

        val hints = button.hintLayouts()
        val face = button.visibleFaceBounds()
        val center = button.centerLabelLayout()!!.bounds
        assertEquals(listOf("1"), hints.map { it.text })
        assertTrue(hints.all { face.contains(it.bounds) })
        assertTrue(hints[0].bounds.centerY() > face.centerY())
        assertTrue(hints.none { android.graphics.RectF.intersects(it.bounds, center) })
        assertTrue(hints.single().textSize >= context.resources.displayMetrics.scaledDensity * 5f)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) fun `縦横と文字倍率が変わっても補助グリフはキー面内で中心と交差しない`() {
        val base = RuntimeEnvironment.getApplication()
        listOf(
            Triple(Configuration.ORIENTATION_PORTRAIT, 1f, 320),
            Triple(Configuration.ORIENTATION_PORTRAIT, 1.5f, 320),
            Triple(Configuration.ORIENTATION_LANDSCAPE, 2f, 480),
            Triple(Configuration.ORIENTATION_PORTRAIT, 2f, 800),
        ).forEach { (orientation, fontScale, width) ->
            val configuration = Configuration(base.resources.configuration).apply {
                this.orientation = orientation
                this.fontScale = fontScale
            }
            val context = base.createConfigurationContext(configuration)
            val button = key(laidOutView(context, width), "q") as TouchKeyboardView.FlickHintButton
            val face = button.visibleFaceBounds()
            val center = button.centerLabelLayout()!!.bounds
            val hint = button.hintLayouts().single()

            assertEquals("1", hint.text)
            assertTrue("$orientation/$fontScale/$width: $hint outside $face", face.contains(hint.bounds))
            assertFalse("$orientation/$fontScale/$width: $hint intersects $center",
                android.graphics.RectF.intersects(hint.bounds, center))
        }
    }

    @Test
    @Config(sdk = [35])
    @LooperMode(LooperMode.Mode.PAUSED)
    fun `長押しガイドは短い待機では表示せず約200ミリ秒で表示する`() {
        val view = attachedView()
        val q = key(view, "q")
        event(q, MotionEvent.ACTION_DOWN)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(150, TimeUnit.MILLISECONDS)
        assertNull(view.visibleFlickGuide)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        assertNotNull(view.visibleFlickGuide)
        event(q, MotionEvent.ACTION_CANCEL)
    }

    @Test fun `長押しと移動中のガイドは中心と上下の選択を更新する`() {
        val view = attachedView()
        val q = key(view, "q")
        event(q, MotionEvent.ACTION_DOWN)
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        assertEquals(TouchKeyboardController.Flick.TAP, view.activeFlickGuide)
        assertEquals("・  q", guideOption(view, 1).text)
        assertEquals(KeyboardColors.resolve(view.context).text, guideOption(view, 1).currentTextColor)
        event(q, MotionEvent.ACTION_MOVE, y = -50f)
        assertEquals(TouchKeyboardController.Flick.UP, view.activeFlickGuide)
        assertEquals("↑  Q", guideOption(view, 0).text)
        assertEquals(KeyboardColors.resolve(view.context).text, guideOption(view, 0).currentTextColor)
        event(q, MotionEvent.ACTION_MOVE, y = 60f)
        assertEquals(TouchKeyboardController.Flick.DOWN, view.activeFlickGuide)
        assertEquals("↓  1", guideOption(view, 2).text)
        assertEquals(KeyboardColors.resolve(view.context).text, guideOption(view, 2).currentTextColor)
        event(q, MotionEvent.ACTION_MOVE)
        assertEquals(TouchKeyboardController.Flick.TAP, view.activeFlickGuide)
        assertEquals(KeyboardColors.resolve(view.context).text, guideOption(view, 1).currentTextColor)
        event(q, MotionEvent.ACTION_CANCEL)
        assertEquals(null, view.activeFlickGuide)
    }

    @Test fun `Shift中の中心ガイドは確定する大文字を示す`() {
        val view = attachedView()
        key(view, "⇧").performClick()
        val q = key(view, "Q")
        event(q, MotionEvent.ACTION_DOWN)
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        assertEquals("・  Q", guideOption(view, 1).text)
        event(q, MotionEvent.ACTION_CANCEL)
    }

    @Test fun `一回Shiftを別キーが消費すると残るキーの中心ガイドも更新する`() {
        val commands = mutableListOf<TouchKeyboardCommand>()
        val view = attachedView(commands)
        key(view, "⇧").performClick()
        val q = key(view, "Q")
        val w = key(view, "W")
        event(q, MotionEvent.ACTION_DOWN)
        event(q, MotionEvent.ACTION_MOVE, y = -50f)
        event(w, MotionEvent.ACTION_DOWN)
        event(w, MotionEvent.ACTION_MOVE, y = -50f)
        event(w, MotionEvent.ACTION_MOVE)
        assertEquals("・  W", guideOption(view, 1).text)
        event(q, MotionEvent.ACTION_UP, y = -50f)
        assertEquals("・  w", guideOption(view, 1).text)
        event(w, MotionEvent.ACTION_UP)
        assertEquals(listOf("Q", "w").map { TouchKeyboardCommand.Skk(BasicSkkAction.Text(it)) }, commands)
    }

    @Test fun `別キーの取消と遅延表示は現在のガイドを消さない`() {
        val view = attachedView()
        val q = key(view, "q")
        val w = key(view, "w")
        event(q, MotionEvent.ACTION_DOWN)
        event(w, MotionEvent.ACTION_DOWN)
        event(w, MotionEvent.ACTION_MOVE, y = -50f)
        assertEquals("↑  W", guideOption(view, 0).text)
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        assertEquals("↑  W", guideOption(view, 0).text)
        event(q, MotionEvent.ACTION_CANCEL)
        assertEquals(TouchKeyboardController.Flick.UP, view.activeFlickGuide)
        assertEquals("↑  W", guideOption(view, 0).text)
        event(w, MotionEvent.ACTION_CANCEL)
    }

    @Test fun `強調中のフリック値だけを一度送信し取消後に遅延ガイドを残さない`() {
        val commands = mutableListOf<TouchKeyboardCommand>()
        val view = view(commands)
        val q = key(view, "q")
        event(q, MotionEvent.ACTION_DOWN)
        event(q, MotionEvent.ACTION_MOVE, y = -50f)
        assertEquals(TouchKeyboardController.Flick.UP, view.activeFlickGuide)
        event(q, MotionEvent.ACTION_UP, y = -50f)
        assertEquals(listOf(TouchKeyboardCommand.Skk(BasicSkkAction.Text("Q"))), commands)
        assertEquals(null, view.activeFlickGuide)

        event(q, MotionEvent.ACTION_DOWN)
        event(q, MotionEvent.ACTION_CANCEL)
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        assertEquals(null, view.activeFlickGuide)
        assertEquals(1, commands.size)
    }

    @Test fun `Shiftを押している間に文字へ触れて先にShiftを離しても大文字となる`() {
        val commands = mutableListOf<TouchKeyboardCommand>()
        val view = view(commands)
        val shift = key(view, "⇧")
        event(shift, MotionEvent.ACTION_DOWN)
        val letter = key(view, "N")
        event(letter, MotionEvent.ACTION_DOWN)
        event(shift, MotionEvent.ACTION_UP)
        event(letter, MotionEvent.ACTION_UP)
        key(view, "i").performClick()
        assertEquals(listOf("N", "i").map { TouchKeyboardCommand.Skk(BasicSkkAction.Text(it)) }, commands)
    }

    @Test fun `一回Shift中に二つの文字へ触れても最初に送った文字だけを大文字にする`() {
        val commands = mutableListOf<TouchKeyboardCommand>()
        val view = view(commands)
        key(view, "⇧").performClick()
        val n = key(view, "N")
        val i = key(view, "I")
        event(n, MotionEvent.ACTION_DOWN)
        event(i, MotionEvent.ACTION_DOWN)
        event(n, MotionEvent.ACTION_UP)
        event(i, MotionEvent.ACTION_UP)
        assertEquals(listOf("N", "i").map { TouchKeyboardCommand.Skk(BasicSkkAction.Text(it)) }, commands)
    }

    @Test fun `一回Shiftは取消で消費せず同時押しShiftは複数文字に使える`() {
        val commands = mutableListOf<TouchKeyboardCommand>()
        val view = view(commands)
        key(view, "⇧").performClick()
        val n = key(view, "N")
        event(n, MotionEvent.ACTION_DOWN)
        event(n, MotionEvent.ACTION_CANCEL)
        key(view, "I").performClick()
        val shift = key(view, "⇧")
        event(shift, MotionEvent.ACTION_DOWN)
        val q = key(view, "Q")
        val w = key(view, "W")
        event(q, MotionEvent.ACTION_DOWN)
        event(w, MotionEvent.ACTION_DOWN)
        event(shift, MotionEvent.ACTION_UP)
        event(q, MotionEvent.ACTION_UP)
        event(w, MotionEvent.ACTION_UP)
        assertEquals(listOf("I", "Q", "W").map { TouchKeyboardCommand.Skk(BasicSkkAction.Text(it)) }, commands)
    }

    @Test fun `取消されたフリックは送信せずキー再構築でも再生しない`() {
        val commands = mutableListOf<TouchKeyboardCommand>()
        val view = view(commands)
        val q = key(view, "q")
        event(q, MotionEvent.ACTION_DOWN)
        event(q, MotionEvent.ACTION_MOVE, y = -50f)
        event(q, MotionEvent.ACTION_CANCEL)
        event(q, MotionEvent.ACTION_UP, y = -50f)
        view.configurationChanged()
        assertTrue(commands.isEmpty())
    }

    @Test fun `モードと右下キーの表示は記号面でも現在値を保つ`() {
        val commands = mutableListOf<TouchKeyboardCommand>()
        val view = view(commands)
        view.updateMode(InputMode.DIRECT)
        view.updatePrimaryAction("検索")
        key(view, "123").performClick()
        key(view, "あ A").performClick()
        assertEquals(TouchKeyboardCommand.Skk(BasicSkkAction.SetInputMode(InputMode.HIRAGANA)), commands.single())
        assertEquals("検索", buttons(view).filterIsInstance<PrimaryActionButton>().single().contentDescription)
        view.updateMode(InputMode.DIRECT, enabled = false)
        assertFalse(key(view, "あ A").isEnabled)
        view.updatePrimaryAction("確定", enabled = false)
        assertFalse(key(view, "確定").isEnabled)
    }

    @Test fun `横画面と大きな文字でも文字キーの高さは増やさない`() {
        val base = RuntimeEnvironment.getApplication()
        fun letter(font: Float): Button {
            val context = base.createConfigurationContext(Configuration(base.resources.configuration).apply {
                orientation = Configuration.ORIENTATION_LANDSCAPE
                fontScale = font
            })
            val keyboard = TouchKeyboardView(context) {}
            measureWideQwerty(keyboard, (400 * context.resources.displayMetrics.density).toInt())
            return key(keyboard, "q")
        }
        val normal = letter(1f)
        val large = letter(2f)
        assertEquals(normal.height, large.height)
        assertEquals(28f, large.textSize / large.resources.displayMetrics.density, .1f)
    }

    @Test @Config(sdk = [35]) fun `両配列はInsetsが未通知か消費済みでもOSボタンの下部領域を確保する`() {
        ScreenKeyboardLayout.entries.forEach { layout ->
            val view = view().apply { configure(TouchKeyboardSettings(layout = layout)) }
            val minimum = (48 * view.resources.displayMetrics.density).toInt()
            assertEquals(minimum, view.paddingBottom)
            listOf(WindowInsets.Builder().build(), WindowInsets.CONSUMED).forEach { insets ->
                repeat(3) { view.dispatchApplyWindowInsets(insets) }
                assertEquals(minimum, view.paddingBottom)
                view.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.AT_MOST))
                view.layout(0, 0, view.measuredWidth, view.measuredHeight)
                assertTrue(view.getChildAt(1).bottom <= view.height - minimum)
                view.setCharacterAreaVisible(false)
                assertEquals(0, view.paddingBottom)
                view.dispatchApplyWindowInsets(insets)
                assertEquals(0, view.paddingBottom)
                view.setCharacterAreaVisible(true)
                assertEquals(minimum, view.paddingBottom)
            }
        }
    }

    @Test @Config(sdk = [35]) fun `両配列の下部余白はOS領域の最大値を使い再通知で加算しない`() {
        ScreenKeyboardLayout.entries.forEach { layout ->
            val view = view().apply { configure(TouchKeyboardSettings(layout = layout)) }
            val minimum = (48 * view.resources.displayMetrics.density).toInt()
            listOf(WindowInsets.Type.navigationBars(), WindowInsets.Type.systemGestures(),
                WindowInsets.Type.mandatorySystemGestures(), WindowInsets.Type.tappableElement()).forEach { type ->
                val reported = minimum + 24
                val insets = WindowInsets.Builder().setInsets(type, Insets.of(0, 0, 0, reported))
                    .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, 600)).build()
                repeat(3) { view.dispatchApplyWindowInsets(insets) }
                assertEquals(reported, view.paddingBottom)
                view.setCharacterAreaVisible(false)
                assertEquals(0, view.paddingBottom)
                view.setCharacterAreaVisible(true)
                assertEquals(reported, view.paddingBottom)
                view.dispatchApplyWindowInsets(WindowInsets.CONSUMED)
                assertEquals(minimum, view.paddingBottom)
            }
        }
    }

    @Suppress("DEPRECATION")
    @Test @Config(sdk = [29]) fun `API29のジェスチャー領域も下部余白に反映する`() {
        ScreenKeyboardLayout.entries.forEach { layout ->
            val view = view().apply { configure(TouchKeyboardSettings(layout = layout)) }
            val reported = (72 * view.resources.displayMetrics.density).toInt()
            // API29のBuilderはシステム領域が消費済みだと、build時にジェスチャー情報も破棄します。
            val insets = WindowInsets.Builder()
                .setSystemWindowInsets(Insets.of(0, 1, 0, 0))
                .setSystemGestureInsets(Insets.of(0, 0, 0, reported)).build()
            assertEquals(reported, insets.systemGestureInsets.bottom)
            assertFalse(insets.isConsumed)
            view.dispatchApplyWindowInsets(insets)
            assertEquals(reported, view.paddingBottom)
        }
    }

    @Suppress("DEPRECATION")
    @Test @Config(sdk = [26]) fun `旧APIでも両配列のOS領域と最小余白を確保する`() {
        fun insets(bottom: Int): WindowInsets = ReflectionHelpers.callConstructor(
            WindowInsets::class.java,
            ClassParameter.from(android.graphics.Rect::class.java, android.graphics.Rect(0, 0, 0, bottom)),
        )
        ScreenKeyboardLayout.entries.forEach { layout ->
            val view = view().apply { configure(TouchKeyboardSettings(layout = layout)) }
            val minimum = (48 * view.resources.displayMetrics.density).toInt()
            view.dispatchApplyWindowInsets(insets(minimum + 24))
            assertEquals(minimum + 24, view.paddingBottom)
            repeat(3) { view.dispatchApplyWindowInsets(insets(0)) }
            assertEquals(minimum, view.paddingBottom)
            view.setCharacterAreaVisible(false)
            assertEquals(0, view.paddingBottom)
            view.setCharacterAreaVisible(true)
            assertEquals(minimum, view.paddingBottom)
        }
    }

    @Test @Config(sdk = [35]) fun `10キーの最大高さはOSボタン領域を除く高さに収まる`() {
        val view = view().apply {
            configure(TouchKeyboardSettings(layout = ScreenKeyboardLayout.TEN_KEY, tenKeyHeightDp = 400))
        }
        val reserve = (72 * view.resources.displayMetrics.density).toInt()
        view.dispatchApplyWindowInsets(WindowInsets.Builder()
            .setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 0, reserve)).build())
        view.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.AT_MOST))
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        val area = view.getChildAt(1) as ViewGroup
        val keyboard = area.getChildAt(0)
        assertEquals(300 - reserve, keyboard.measuredHeight)
        assertEquals(reserve, view.paddingBottom)
        assertTrue(area.top + keyboard.bottom <= view.height - reserve)
        assertTrue(view.height <= 300)
    }

    @Test @Config(qualifiers = "w600dp-h400dp-land-mdpi")
    fun `背が低い横画面でも候補と大きな文字の読みと通知でキーの位置が動かない`() {
        val app = RuntimeEnvironment.getApplication()
        val context = app.createConfigurationContext(Configuration(app.resources.configuration).apply { fontScale = 2f })
        val view = TouchKeyboardView(context) {}.apply {
            configure(TouchKeyboardSettings(layout = ScreenKeyboardLayout.TEN_KEY, tenKeyHeightDp = 400))
        }
        val metrics = context.resources.displayMetrics
        val safe = Rect(24, 48, metrics.widthPixels - 96, metrics.heightPixels)
        val host = object : FrameLayout(context) {
            override fun getWindowVisibleDisplayFrame(outRect: Rect) = outRect.set(safe)
        }.apply {
            addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        }
        val active = se.haya.skk.CandidateStatusPresentation("",
            menuItems = listOf(se.haya.skk.CandidateMenuItem(' ', "候補")))
        fun layout() {
            host.measure(View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY))
            host.layout(0, 0, host.measuredWidth, host.measuredHeight)
        }
        layout()
        fun spaceAboveKeys(): Rect = TouchCandidateOverlay.availableAboveKeys(safe,
            view.left + view.candidateAnchor.left, view.top + view.candidateAnchor.top, view.candidateAnchor.width)
        val before = spaceAboveKeys()
        view.candidateStatusView.show(active)
        view.candidateStatusView.measure(View.MeasureSpec.makeMeasureSpec(safe.width(), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(safe.height(), View.MeasureSpec.AT_MOST))
        val preview = TouchCandidateOverlay.previewTextView(context).apply { text = "こうほ│" }
        val unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        preview.measure(unspecified, unspecified)
        view.requestLayout()
        layout()
        assertEquals(safe.top, before.top)
        assertEquals(safe.width(), before.width())
        assertTrue(preview.measuredHeight > 32)
        val status = TouchCandidateOverlay.statusTextView(context).apply {
            text = "辞書を更新しています"
            measure(unspecified, unspecified)
        }
        val required = view.candidateStatusView.measuredHeight + preview.measuredHeight + status.measuredHeight
        assertTrue("安全領域 $before に候補と読みと通知の高さ ${required}px が収まります", before.height() >= required)
        assertEquals(before, spaceAboveKeys())
        view.candidateStatusView.show(active.copy(text = "辞書を更新しています"))
        view.requestLayout()
        layout()
        assertEquals(before, spaceAboveKeys())
        view.candidateStatusView.show(se.haya.skk.CandidateStatusPresentation(""))
        view.requestLayout()
        layout()
        assertEquals(before, spaceAboveKeys())
        assertEquals(0, view.candidateAnchor.height)
        assertEquals(0, view.characterArea.top)
    }

    @Test @Config(qualifiers = "w600dp-h720dp-mdpi")
    fun `候補の測定値があっても10キーの高さと上端は変わらない`() {
        val view = view().apply { configure(TouchKeyboardSettings(layout = ScreenKeyboardLayout.TEN_KEY)) }
        val width = View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY)
        val height = View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.AT_MOST)
        view.measure(width, height)
        view.candidateStatusView.show(se.haya.skk.CandidateStatusPresentation("",
            menuItems = listOf(se.haya.skk.CandidateMenuItem(' ', "候補"))))
        view.candidateStatusView.measure(width, height)
        assertTrue(view.candidateStatusView.measuredHeight > 0)
        view.requestLayout()
        view.measure(width, height)
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        assertEquals(view.characterArea.top, view.candidateAnchor.bottom)
        val keyboard = (view.getChildAt(1) as ViewGroup).getChildAt(0)
        assertEquals((256 * view.resources.displayMetrics.density).toInt(), keyboard.measuredHeight)
        assertEquals(keyboard.measuredHeight + view.paddingBottom, view.measuredHeight)
    }

    @Test fun `形状調整は文字面の上に表示し下の余白を追加して縮小時も下端を固定する`() {
        val view = view().apply {
            configure(TouchKeyboardSettings(layout = ScreenKeyboardLayout.TEN_KEY, tenKeyBottomPaddingDp = 24))
            candidateStatusView.visibility = View.GONE
        }
        fun layout() {
            view.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.AT_MOST))
            view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        }
        layout()
        assertEquals((72 * view.resources.displayMetrics.density).toInt(), view.paddingBottom)
        view.showGeometryAdjustment()
        layout()
        val panel = view.getChildAt(1)
        val area = view.getChildAt(2) as ViewGroup
        assertTrue(panel.bottom <= area.top)
        assertEquals(view.height - view.paddingBottom, area.bottom)
        assertTrue(descendants(panel).any { it.contentDescription == "10キーの下の余白" })
        assertTrue(buttons(panel).any { it.text.toString() == "調整を閉じる" })
        view.setTenKeyGeometry(160, 100, 50)
        layout()
        assertEquals(view.height - view.paddingBottom, area.bottom)
    }

    @Test @LooperMode(LooperMode.Mode.PAUSED)
    fun `入力面終了と窓非表示は接続中のキーの削除リピートを止める`() {
        ScreenKeyboardLayout.entries.forEach { layout ->
            listOf(false, true).forEach { hideWindow ->
                val commands = mutableListOf<TouchKeyboardCommand>()
                val activity = Robolectric.buildActivity(Activity::class.java).setup()
                val service = Robolectric.buildService(SkkInputMethodService::class.java).create()
                try {
                    val keyboard = view(commands).apply { configure(TouchKeyboardSettings(layout = layout)) }
                    activity.get().setContentView(keyboard)
                    ReflectionHelpers.setField(service.get(), "touchKeyboardView", keyboard)
                    assertTrue(keyboard.isAttachedToWindow)
                    event(key(keyboard, "⌫"), MotionEvent.ACTION_DOWN)
                    assertEquals(1, commands.size)
                    if (hideWindow) service.get().onWindowHidden() else service.get().onFinishInputView(false)
                    assertTrue(keyboard.isAttachedToWindow)
                    Shadows.shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
                    assertEquals(1, commands.size)
                } finally {
                    service.destroy()
                    activity.pause().stop().destroy()
                }
            }
        }
    }

    @Test
    @Config(qualifiers = "w800dp-h800dp")
    @LooperMode(LooperMode.Mode.PAUSED)
    fun `カーソルキーは押下直後と削除と同じ間隔で送り離すと止まる`() {
        val commands = mutableListOf<TouchKeyboardCommand>()
        val keyboard = attachedView(commands)
        val looper = Shadows.shadowOf(Looper.getMainLooper())
        looper.idle()
        measureWideQwerty(keyboard)
        val arrows = listOf("←" to EditCommand.LEFT, "↓" to EditCommand.DOWN,
            "↑" to EditCommand.UP, "→" to EditCommand.RIGHT)
        arrows.forEach { (label, direction) ->
            val arrow = key(keyboard, label)
            val move = TouchKeyboardCommand.MoveCursor(direction)
            event(arrow, MotionEvent.ACTION_DOWN)
            assertEquals(listOf(move), commands)
            looper.idleFor(399, TimeUnit.MILLISECONDS)
            assertEquals(listOf(move), commands)
            looper.idleFor(1, TimeUnit.MILLISECONDS)
            assertEquals(List(2) { move }, commands)
            looper.idleFor(60, TimeUnit.MILLISECONDS)
            assertEquals(List(3) { move }, commands)
            event(arrow, MotionEvent.ACTION_UP)
            looper.idleFor(1, TimeUnit.SECONDS)
            assertEquals(List(3) { move }, commands)
            commands.clear()
        }
        val arrow = key(keyboard, "←")
        event(arrow, MotionEvent.ACTION_DOWN)
        keyboard.cancelInteractions()
        looper.idleFor(1, TimeUnit.SECONDS)
        assertEquals(listOf(TouchKeyboardCommand.MoveCursor(EditCommand.LEFT)), commands)
    }

    @Test fun `広がったIME入力フレーム内でも調整前後と閉じた後の文字面下端を固定する`() {
        val controller = Robolectric.buildService(SkkInputMethodService::class.java).create()
        try {
            val service = controller.get()
            val host = service.onCreateInputView()
            service.setInputView(host)
            val frame = host.parent as ViewGroup
            val keyboard = descendants(host).filterIsInstance<TouchKeyboardView>().single().apply {
                configure(TouchKeyboardSettings(layout = ScreenKeyboardLayout.TEN_KEY))
                visibility = View.VISIBLE
                setCharacterAreaVisible(true)
                candidateStatusView.visibility = View.GONE
            }
            fun lowerEdge(): Int {
                frame.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY))
                frame.layout(0, 0, frame.measuredWidth, frame.measuredHeight)
                val face = descendants(keyboard).filterIsInstance<TenKeyKeyboardView>().single()
                val bounds = android.graphics.Rect(0, 0, face.width, face.height)
                frame.offsetDescendantRectToMyCoords(face, bounds)
                return bounds.bottom
            }
            val initialBottom = lowerEdge()
            assertTrue(initialBottom > 0)
            keyboard.showGeometryAdjustment()
            keyboard.setTenKeyGeometry(160, 60, 100)
            assertEquals(initialBottom, lowerEdge())
            key(keyboard, "調整を閉じる").performClick()
            assertEquals(initialBottom, lowerEdge())
        } finally {
            controller.destroy()
        }
    }

    @Test @Config(qualifiers = "w800dp-h400dp-land-mdpi")
    fun `高さが限られた調整中も100dpからの変更を文字面に反映する`() {
        val layouts = listOf(ScreenKeyboardLayout.TEN_KEY to 800,
            ScreenKeyboardLayout.QWERTY to 800, ScreenKeyboardLayout.QWERTY to 520)
        for ((layout, width) in layouts) {
            val keyboard = view().apply {
                configure(TouchKeyboardSettings(layout = layout, tenKeyHeightDp = 100, qwertyHeightDp = 100))
            }
            fun measure(height: Int) {
                keyboard.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST))
                keyboard.layout(0, 0, keyboard.measuredWidth, keyboard.measuredHeight)
            }
            measure(390)
            keyboard.showGeometryAdjustment()
            val panel = keyboard.getChildAt(1) as ViewGroup
            val area = keyboard.getChildAt(2)
            val slider = descendants(panel).filterIsInstance<SeekBar>().first().apply { keyProgressIncrement = 20 }
            assertEquals(100, slider.min)
            assertTrue(descendants(panel).filterIsInstance<TextView>().any { it.text == "幅 100%" })
            val left = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)
            slider.onKeyDown(left.keyCode, left)
            assertEquals(100, slider.progress)
            val right = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)
            for (expected in listOf(100, 120, 140, 160, 180, 200)) {
                measure(390)
                assertEquals(expected, slider.progress)
                assertTrue(descendants(panel).filterIsInstance<TextView>().any { it.text == "高さ $expected dp" })
                assertEquals(expected, area.height)
                assertEquals(keyboard.candidateAnchor.bottom, panel.top)
                assertTrue(panel.height >= 60)
                assertTrue(panel.getChildAt(0).height > panel.height)
                assertEquals(keyboard.height - keyboard.paddingBottom, area.bottom)
                if (expected < 200) assertTrue(slider.onKeyDown(right.keyCode, right))
            }

            measure(keyboard.paddingBottom + 80)
            assertEquals(40, panel.height)
            assertEquals(40, area.height)
        }
    }

    @Test fun `縮小後のIME窓を再測定しても調整面を連鎖して縮めない`() {
        val keyboard = view().apply {
            configure(TouchKeyboardSettings(layout = ScreenKeyboardLayout.TEN_KEY))
            candidateStatusView.visibility = View.GONE
            showGeometryAdjustment()
        }
        val width = View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY)
        keyboard.measure(width, View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.AT_MOST))
        val panelHeight = keyboard.getChildAt(1).measuredHeight
        val shrink = (96 * keyboard.resources.displayMetrics.density).toInt()
        val resizedWindowHeight = keyboard.measuredHeight - shrink
        keyboard.setTenKeyGeometry(160, 60, 100)
        keyboard.measure(width, View.MeasureSpec.makeMeasureSpec(resizedWindowHeight, View.MeasureSpec.AT_MOST))
        assertEquals(panelHeight, keyboard.getChildAt(1).measuredHeight)
        assertEquals(resizedWindowHeight, keyboard.measuredHeight)
    }

    @Test fun `QWERTYの高さ幅左右位置と下の余白を広幅と狭幅に反映する`() {
        val keyboard = view().apply {
            configure(TouchKeyboardSettings(qwertySplit = true, qwertyHeightDp = 224,
                qwertyWidthPercent = 70, qwertyPositionPercent = 100, qwertyBottomPaddingDp = 20))
        }
        val scale = keyboard.resources.displayMetrics.density
        for ((windowDp, keyPercent) in listOf(400 to 70, 800 to 75)) {
            val window = (windowDp * scale).toInt()
            measureWideQwerty(keyboard, window)
            val area = keyboard.getChildAt(1)
            val expectedWidth = window * keyPercent / 100
            assertEquals(window, keyboard.candidateAnchor.width)
            assertEquals(expectedWidth, area.width)
            assertEquals(window - expectedWidth, area.left)
            assertEquals((224 * scale).toInt(), area.height)
            assertEquals((48 * scale).toInt() + (20 * scale).toInt(), keyboard.paddingBottom)
            assertEquals(keyboard.height - keyboard.paddingBottom, area.bottom)
        }
        measureWideQwerty(keyboard, (400 * scale).toInt())
        keyboard.showGeometryAdjustment()
        val controls = descendants(keyboard).filterIsInstance<SeekBar>().map { it.contentDescription.toString() }
        assertEquals(listOf("QWERTYの高さ", "QWERTYの幅", "QWERTYの左右位置", "QWERTYの下の余白"), controls)
    }

    @Test fun `10キーの空き側にあるボタンをタップすると反転した位置だけを保存する`() {
        val commands = mutableListOf<TouchKeyboardCommand>()
        val keyboard = attachedView(commands)
        val original = TouchKeyboardSettings(layout = ScreenKeyboardLayout.TEN_KEY, tenKeyHeightDp = 224,
            tenKeyWidthPercent = 20, tenKeyPositionPercent = 0, tenKeyBottomPaddingDp = 20)
        assertTrue(TouchKeyboardSettingsStore.save(keyboard.context, original))
        keyboard.configure(original)
        val metrics = keyboard.resources.displayMetrics
        val windowWidth = minOf((320 * metrics.density).toInt(), metrics.widthPixels)
        measureWideQwerty(keyboard, windowWidth)
        val area = keyboard.getChildAt(1) as ViewGroup
        val keys = area.getChildAt(0)
        val move = buttons(keyboard).single { it.contentDescription == "キーボードを右側に移動" }
        assertEquals(windowWidth / 5, keys.width)
        assertEquals(KeyboardColors.resolve(keyboard.context).geometryControl, move.currentTextColor)
        assertNull(move.background)
        val margin = (4 * metrics.density).toInt()
        assertEquals("→", move.text.toString())
        assertEquals(margin, move.left - keys.right)
        val screen = IntArray(2)
        move.getLocationOnScreen(screen)
        assertTrue(keyboard.isCharacterAreaHit(screen[0] + move.width / 2f, screen[1] + move.height / 2f))

        fun tapMove() {
            val bounds = Rect(0, 0, move.width, move.height).also { keyboard.offsetDescendantRectToMyCoords(move, it) }
            val now = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(now, now, action, bounds.centerX().toFloat(), bounds.centerY().toFloat(), 0)
                try { assertTrue(keyboard.dispatchTouchEvent(event)) } finally { event.recycle() }
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            measureWideQwerty(keyboard, windowWidth)
        }

        tapMove()
        assertEquals("←", move.text.toString())
        assertEquals(margin, keys.left - move.right)
        assertEquals(original.copy(tenKeyPositionPercent = 100), TouchKeyboardSettingsStore.read(keyboard.context))
        tapMove()
        assertEquals("→", move.text.toString())
        assertEquals(margin, move.left - keys.right)
        assertEquals(original, TouchKeyboardSettingsStore.read(keyboard.context))
        assertTrue(commands.isEmpty())

        keyboard.setTenKeyGeometry(original.tenKeyHeightDp, 10, 0)
        measureWideQwerty(keyboard, windowWidth)
        assertEquals(windowWidth / 10, keys.width)
        assertEquals(10, TouchKeyboardSettingsStore.read(keyboard.context).tenKeyWidthPercent)

        keyboard.setTenKeyGeometry(original.tenKeyHeightDp, 100, 0)
        measureWideQwerty(keyboard, windowWidth)
        assertEquals(View.GONE, move.visibility)
    }

    @Test fun `広幅QWERTYは一体と分割の両方で通常キーと共有操作を配置する`() {
        val commands = mutableListOf<TouchKeyboardCommand>()
        val keyboard = view(commands).apply {
            configure(TouchKeyboardSettings(qwertyHeightDp = 240))
            candidateStatusView.visibility = View.GONE
        }
        measureWideQwerty(keyboard)
        val q = key(keyboard, "q")
        val backspace = key(keyboard, "⌫")
        assertEquals(q.top, backspace.top)
        val primary = buttons(keyboard).filterIsInstance<PrimaryActionButton>().single()
        assertEquals(key(keyboard, "l").top, primary.top)
        assertTrue(kotlin.math.abs(key(keyboard, "l").width - key(keyboard, "-").width) <= 1)
        assertEquals("/", (key(keyboard, "m") as TouchKeyboardView.FlickHintButton).displayedDownHint)
        assertFalse(buttons(keyboard).any { it.text.toString() == "/" })
        val arrows = listOf("←" to EditCommand.LEFT, "↓" to EditCommand.DOWN, "↑" to EditCommand.UP, "→" to EditCommand.RIGHT)
        val arrowPositions = arrows.map { (label, _) -> key(keyboard, label).also { it.performClick() }.left }
        assertEquals(arrowPositions.sorted(), arrowPositions)
        assertEquals(arrows.map { TouchKeyboardCommand.MoveCursor(it.second) }, commands)
        commands.clear()

        val toggle = key(keyboard, "←→")
        assertTrue(kotlin.math.abs(keyboard.width / 2 - (toggle.left + toggle.right) / 2) <= 1)
        assertEquals((240 * keyboard.resources.displayMetrics.density).toInt(), (q.parent as View).height)
        fun assertSpacesReachOuterFifths() {
            val spaces = buttons(keyboard).filter { it.text.toString() == "␣" }.sortedBy { it.left }
            val margin = keyboard.resources.displayMetrics.density.toInt()
            assertEquals(2, spaces.size)
            assertEquals(keyboard.width / 5f + margin, spaces.first().left.toFloat(), 1f)
            assertEquals(keyboard.width / 5f + margin, (keyboard.width - spaces.last().right).toFloat(), 1f)
        }
        assertSpacesReachOuterFifths()
        assertTrue(toggle.performClick())
        measureWideQwerty(keyboard)
        assertSpacesReachOuterFifths()
        assertTrue(TouchKeyboardSettingsStore.read(keyboard.context).qwertySplit)
        assertEquals("→←", toggle.text.toString())
        assertTrue(key(keyboard, "b").right < toggle.left)
        assertTrue(key(keyboard, "n").left > toggle.right)
        for (labels in listOf(listOf("t", "g", "b"), listOf("y", "h", "n"))) {
            val starts = labels.map { key(keyboard, it).left }
            assertTrue(starts.zipWithNext().all { (first, second) -> first < second })
        }
        val spaces = buttons(keyboard).filter { it.text.toString() == "␣" }
        assertEquals(2, spaces.size)
        assertTrue(spaces.first().right > gapHandle(keyboard, "左").left)
        assertTrue(spaces.last().left < gapHandle(keyboard, "右").right)
        spaces.forEach { it.performClick() }
        assertEquals(List(2) { TouchKeyboardCommand.SpaceOrConvert() }, commands)
        keyboard.updateSpaceAction(true)
        assertTrue(spaces.all { it.contentDescription == "変換" })
        val shifts = buttons(keyboard).filter { it.contentDescription == "Shift" }
        assertEquals(2, shifts.size)
        shifts.first().performClick()
        assertTrue(shifts.all { it.isSelected })
        key(keyboard, "H").performClick()
        assertTrue(shifts.none { it.isSelected })
        assertEquals(TouchKeyboardCommand.Skk(BasicSkkAction.Text("H")), commands.last())

        val compactWidth = (450 * keyboard.resources.displayMetrics.density).toInt()
        measureWideQwerty(keyboard, compactWidth)
        assertEquals(1, buttons(keyboard).count { it.text.toString() == "␣" })
        assertEquals(1, buttons(keyboard).count { it.contentDescription == "Shift" })
        assertFalse(buttons(keyboard).any { it.contentDescription == "QWERTYの分割を解除" })
        measureWideQwerty(keyboard)
        key(keyboard, "→←").performClick()
        assertFalse(TouchKeyboardSettingsStore.read(keyboard.context).qwertySplit)
    }

    @Test fun `広幅QWERTYの境界ドラッグは左右に反映し離したときだけ保存する`() {
        val commands = mutableListOf<TouchKeyboardCommand>()
        val keyboard = view(commands)
        val settings = TouchKeyboardSettings(qwertySplit = true)
        assertTrue(TouchKeyboardSettingsStore.save(keyboard.context, settings))
        keyboard.configure(settings)
        measureWideQwerty(keyboard)
        val left = gapHandle(keyboard, "左")
        val right = gapHandle(keyboard, "右")
        assertEquals("◀", left.text.toString())
        assertEquals("▶", right.text.toString())
        assertNull(left.background)
        assertNull(right.background)
        val controlColor = KeyboardColors.resolve(keyboard.context).geometryControl
        assertEquals(controlColor, left.currentTextColor)
        assertEquals(controlColor, right.currentTextColor)
        assertTrue(left.isClickable && right.isClickable)
        val toggle = key(keyboard, "→←")
        fun bottomBounds(): List<Rect> = buttons(toggle.parent as ViewGroup)
            .filter { it.top == toggle.top }.sortedBy { it.left }
            .map { Rect(it.left, it.top, it.right, it.bottom) }
        val initialBottom = bottomBounds()
        assertEquals(10, initialBottom.size)
        val spaces = buttons(keyboard).filter { it.text.toString() == "␣" }.sortedBy { it.left }
        val margins = 2 * keyboard.resources.displayMetrics.density.toInt()
        assertEquals(margins, toggle.left - spaces.first().right)
        assertEquals(margins, spaces.last().left - toggle.right)
        val initialLeft = left.left
        val initialRight = right.right
        val target = Rect(0, 0, left.width, left.height).also { keyboard.offsetDescendantRectToMyCoords(left, it) }
        val downTime = SystemClock.uptimeMillis()
        val movement = (40 * keyboard.resources.displayMetrics.density).toInt()
        fun touch(action: Int, offset: Int = 0) {
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                (target.centerX() + offset).toFloat(), target.centerY().toFloat(), 0)
            assertTrue(keyboard.dispatchTouchEvent(event))
            event.recycle()
        }
        touch(MotionEvent.ACTION_DOWN)
        touch(MotionEvent.ACTION_MOVE, -movement)
        measureWideQwerty(keyboard)
        assertEquals(initialLeft - movement, left.left)
        assertEquals(initialRight + movement, right.right)
        assertEquals(initialBottom, bottomBounds())
        assertEquals(28, TouchKeyboardSettingsStore.read(keyboard.context).qwertyGapPercent)
        touch(MotionEvent.ACTION_CANCEL, -movement)
        measureWideQwerty(keyboard)
        assertEquals(initialLeft, left.left)
        assertEquals(initialRight, right.right)
        assertEquals(initialBottom, bottomBounds())

        touch(MotionEvent.ACTION_DOWN)
        touch(MotionEvent.ACTION_MOVE, -movement)
        touch(MotionEvent.ACTION_UP, -movement)
        measureWideQwerty(keyboard)
        assertEquals(38, TouchKeyboardSettingsStore.read(keyboard.context).qwertyGapPercent)
        assertEquals(initialLeft - movement, left.left)
        assertEquals(initialRight + movement, right.right)
        assertEquals(initialBottom, bottomBounds())
        assertTrue(commands.isEmpty())
        assertTrue(toggle.performLongClick())
        assertTrue(keyboard.adjustingGeometry)
        assertTrue(descendants(keyboard).any { it.contentDescription == "QWERTYの高さ" })
    }

    @Test fun `広幅の下限では分割間隔を狭めて文字キーの幅を保つ`() {
        val keyboard = view().apply {
            configure(TouchKeyboardSettings(qwertySplit = true, qwertyGapPercent = 48))
            candidateStatusView.visibility = View.GONE
        }
        val density = keyboard.resources.displayMetrics.density
        measureWideQwerty(keyboard, (600 * density).toInt())
        assertTrue(key(keyboard, "l").width >= (36 * density).toInt())
        val left = gapHandle(keyboard, "左")
        val right = gapHandle(keyboard, "右")
        assertTrue(left.right <= right.left)
        assertTrue(key(keyboard, "→←").performLongClick())
        val gap = descendants(keyboard).filterIsInstance<SeekBar>().single { it.contentDescription == "QWERTYの分割時の間隔" }
        assertEquals(gap.max, gap.progress)
        assertTrue(gap.max < 48)
        measureWideQwerty(keyboard)
        assertEquals(gap.max, gap.progress)
        assertTrue(gap.max > 20)
    }

    private fun measureWideQwerty(keyboard: TouchKeyboardView,
        width: Int = (800 * keyboard.resources.displayMetrics.density).toInt()) {
        keyboard.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.AT_MOST))
        keyboard.layout(0, 0, width, keyboard.measuredHeight)
    }

    private fun gapHandle(keyboard: TouchKeyboardView, side: String) =
        buttons(keyboard).single { it.contentDescription == "${side}側の境界を調整" }

    private fun flick(button: Button, delta: Float) {
        event(button, MotionEvent.ACTION_DOWN)
        event(button, MotionEvent.ACTION_MOVE, y = 10f + delta)
        event(button, MotionEvent.ACTION_UP, y = 10f + delta)
    }
    private fun laidOutView(context: Context = RuntimeEnvironment.getApplication(), width: Int = 480): TouchKeyboardView =
        TouchKeyboardView(context) {}.apply {
            measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(220, View.MeasureSpec.EXACTLY))
            layout(0, 0, width, 220)
        }
    private fun event(button: Button, action: Int, x: Float = 10f, y: Float = 10f) {
        MotionEvent.obtain(SystemClock.uptimeMillis(), SystemClock.uptimeMillis(), action, x, y, 0).also {
            button.dispatchTouchEvent(it)
            it.recycle()
        }
    }
    private fun key(view: View, label: String) = buttons(view).single { it.text.toString() == label }
    private fun guideOption(view: TouchKeyboardView, index: Int) =
        view.visibleFlickGuide?.getChildAt(index) as? TextView
            ?: throw AssertionError("フリックガイドが表示されていません")
    private fun buttons(view: View): List<Button> = descendants(view).filterIsInstance<Button>()
    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
    @Test fun `狭いキーでは選択中の文字を残し幅を戻すと選択肢を復元する`() {
        val button = Button(RuntimeEnvironment.getApplication())
        button.setModeChoices(listOf("あ", "A", "1"), 1, "入力面切替", "英字面", separator = "", inactiveScale = .9f)
        button.layout(0, 0, 200, 48)
        assertEquals("あA1", button.text.toString())
        val text = button.text as android.text.Spanned
        val colors = text.getSpans(0, text.length, android.text.style.ForegroundColorSpan::class.java)
        assertTrue(colors.map { it.foregroundColor }.distinct().size > 1)
        button.layout(0, 0, 4, 48)
        assertEquals("A", button.text.toString())
        assertEquals("英字面", androidx.core.view.ViewCompat.getStateDescription(button))
        button.layout(0, 0, 200, 48)
        assertEquals("あA1", button.text.toString())
        button.clearModeChoices()
        button.text = "変換"
        button.layout(0, 0, 4, 48)
        assertEquals("変換", button.text.toString())
    }

    @Test fun `入力モードの選択肢は現在値を強調し状態を通知する`() {
        val view = view()
        val cases = listOf(
            Triple(InputMode.HIRAGANA, "あ A", "ひらがな"),
            Triple(InputMode.KATAKANA, "ア A", "カタカナ"),
            Triple(InputMode.HALFWIDTH, "ｱ A", "半角カナ"),
            Triple(InputMode.DIRECT, "あ A", "直接英数"),
            Triple(InputMode.FULLWIDTH, "あ Ａ", "全角英数"),
        )
        for ((input, label, state) in cases) {
            view.updateMode(input)
            val button = buttons(view).single { it.contentDescription == "入力モード切替" }
            assertEquals(label, button.text.toString())
            assertEquals(state, androidx.core.view.ViewCompat.getStateDescription(button))
            val styled = button.text as android.text.Spanned
            val bold = styled.getSpans(0, styled.length, android.text.style.StyleSpan::class.java).single()
            assertEquals(if (input == InputMode.DIRECT || input == InputMode.FULLWIDTH) 2 else 0, styled.getSpanStart(bold))
        }
    }

    @Test fun `入力モード一覧の長押し補助記号は主ラベルと更新を保つ`() {
        val view = view(mutableListOf())
        val mode = key(view, "あ A") as AlternativeFunctionButton
        assertEquals("…", mode.alternativeHint)
        mode.layout(0, 0, 60, 46)
        assertTrue(mode.alternativeHintBounds().top > mode.height / 2f)
        view.updateMode(InputMode.DIRECT)
        assertEquals("あ A", mode.text.toString())
        val globe = buttons(view).filterIsInstance<LayoutSwitchKey>().single()
        assertNotNull(globe.centeredIcon)
        assertEquals(mode.currentTextColor, globe.currentTextColor)
        assertFalse(globe.showAlternativeHint)
        assertFalse(key(view, "⌫") is AlternativeFunctionButton)
    }
    @Test fun `読みの確定先は配列変更と再構築で保持し入力欄変更で初期化する`() {
        val commands = mutableListOf<TouchKeyboardCommand>()
        val view = view(commands)
        view.updateReadingConversion(true, InputMode.HIRAGANA)
        view.configure(TouchKeyboardSettings(layout = ScreenKeyboardLayout.TEN_KEY))
        assertEquals("読みの変換確定", key(view, "かな").contentDescription)
        view.configurationChanged()
        val kind = key(view, "かな")
        event(kind, MotionEvent.ACTION_DOWN)
        event(kind, MotionEvent.ACTION_MOVE, x = 30f, y = -40f)
        event(kind, MotionEvent.ACTION_UP, x = 30f, y = -40f)
        assertEquals(listOf(TouchKeyboardCommand.Skk(BasicSkkAction.ConvertTouchReading(halfwidth = true))), commands)
        view.resetForEditorSession()
        assertEquals("文字種切替", key(view, "あ ア").contentDescription)
    }

    @Test @Config(qualifiers = "land-hdpi") fun `固定距離の小さな揺れはキー寸法を変えてもタップになる`() {
        val commands = mutableListOf<TouchKeyboardCommand>()
        val keyboard = view(commands)
        for ((width, height) in listOf(24 to 28, 80 to 120, 120 to 48)) {
            for ((label, moveDp) in listOf("q" to -12f, "a" to 12f)) {
                val source = key(keyboard, label)
                source.layout(0, 0, width, height)
                val density = source.resources.displayMetrics.density
                event(source, MotionEvent.ACTION_DOWN)
                event(source, MotionEvent.ACTION_MOVE, y = 10f + moveDp * density)
                event(source, MotionEvent.ACTION_UP, y = 10f - 20f * density)
                assertEquals(TouchKeyboardCommand.Skk(BasicSkkAction.Text(label)), commands.single())
                commands.clear()
            }
        }
    }
    @Test fun `離す位置だけの上移動と横移動と距離上限からの復帰は文字を送らない`() {
        val commands = mutableListOf<TouchKeyboardCommand>()
        val keyboard = view(commands)
        val a = key(keyboard, "a")
        val density = a.resources.displayMetrics.density
        event(a, MotionEvent.ACTION_DOWN)
        event(a, MotionEvent.ACTION_UP, y = 10f - 32f * density)
        assertTrue(commands.isEmpty())

        event(a, MotionEvent.ACTION_DOWN)
        event(a, MotionEvent.ACTION_MOVE, x = 10f + 32f * density)
        event(a, MotionEvent.ACTION_UP, x = 10f + 32f * density)
        assertTrue(commands.isEmpty())

        event(a, MotionEvent.ACTION_DOWN)
        event(a, MotionEvent.ACTION_MOVE, y = 10f - 260f * density)
        event(a, MotionEvent.ACTION_MOVE)
        event(a, MotionEvent.ACTION_UP)
        assertTrue(commands.isEmpty())
    }

    @Test fun `確定した上方向は反対側で離しても大文字を送り下方向は数字を送る`() {
        val commands = mutableListOf<TouchKeyboardCommand>()
        val keyboard = view(commands)
        val a = key(keyboard, "a")
        val density = a.resources.displayMetrics.density
        event(a, MotionEvent.ACTION_DOWN)
        event(a, MotionEvent.ACTION_MOVE, y = 10f - 32f * density)
        event(a, MotionEvent.ACTION_UP, y = 10f + 20f * density)
        val uppercase = (commands.single() as TouchKeyboardCommand.Skk).action
        assertEquals(BasicSkkAction.Text("A"), uppercase)
        val engine = BasicSkkEngine { emptyList() }
        engine.dispatch(uppercase)
        assertEquals(InputPhase.READING, engine.state.phase)
        assertEquals("あ", engine.dispatch(BasicSkkAction.Enter).commit)
        commands.clear()

        flick(key(keyboard, "q"), 32f * density)
        val digit = (commands.single() as TouchKeyboardCommand.Skk).action
        assertEquals(BasicSkkAction.Text("1"), digit)
        assertEquals("1", engine.dispatch(digit).commit)
    }

    @Test fun `離すイベントの接触履歴で確定した方向は最後の揺れで変わらない`() {
        val commands = mutableListOf<TouchKeyboardCommand>()
        val keyboard = view(commands)
        val q = key(keyboard, "q")
        event(q, MotionEvent.ACTION_DOWN)
        val time = SystemClock.uptimeMillis()
        MotionEvent.obtain(time, time, MotionEvent.ACTION_MOVE, 10f, -50f, 0).also {
            it.addBatch(time + 1, 10f, 10f, 1f, 1f, 0)
            it.action = MotionEvent.ACTION_UP
            q.dispatchTouchEvent(it)
            it.recycle()
        }
        assertEquals(listOf(TouchKeyboardCommand.Skk(BasicSkkAction.Text("Q"))), commands)
    }

}
