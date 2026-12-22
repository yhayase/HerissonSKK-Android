package se.haya.skk

import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.Selection
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import java.time.Duration
import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import se.haya.skk.core.BasicSkkAction
import se.haya.skk.core.BasicSkkDictionary
import se.haya.skk.core.DictionaryCandidate
import se.haya.skk.core.InputMode
import se.haya.skk.core.dictionary.DeferredDictionaryReadException
import se.haya.skk.input.EditorSession
import se.haya.skk.input.TouchKeyboardCommand
import se.haya.skk.settings.CustomizationSettings

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 35], shadows = [CandidateStatusServiceTest.ConnectedPhysicalKeyboard::class])
class PhysicalKeyServiceTest {
    @Test fun `物理キーの本文更新と応答の後で構成変更用の本文全体を取得して描画する`() {
        val events = mutableListOf<String>()
        withEditor(events, initialText = "末尾") { service, connection ->
            val current = ReflectionHelpers.getField<EditorSession>(service, "session")
            Handler(Looper.getMainLooper()).post { events += "queued" }
            service.onCreateInputMethodSessionInterface().dispatchKeyEvent(42, key(KeyEvent.KEYCODE_N, physical = true)) { seq, handled ->
                assertEquals(42, seq)
                assertTrue(handled)
                assertEquals("n末尾", connection.editable.toString())
                assertNull(current.configurationCheckpoint())
                events += "ack"
            }

            assertEquals(listOf("compose:n", "ack"), events)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("compose:n", "ack", "snapshot", "render", "queued"), events)
            assertEquals("n末尾", requireNotNull(current.configurationCheckpoint()).snapshotText)
        }
    }

    @Test fun `表示切替で発行する合成更新もキーの応答前に完了する`() {
        val events = mutableListOf<String>()
        withEditor(events) { service, connection ->
            val current = ReflectionHelpers.getField<EditorSession>(service, "session")
            assertTrue(current.setTouchCandidatePresentation(true))
            events.clear()
            service.onCreateInputMethodSessionInterface().dispatchKeyEvent(1, key(KeyEvent.KEYCODE_N, physical = true)) { _, handled ->
                assertTrue(handled)
                events += "ack"
            }

            val expected = listOf("compose:n", "snapshot", "compose:n", "snapshot", "render", "ack")
            assertEquals(expected, events)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(expected, events)
            assertEquals("n", connection.editable.toString())
        }
    }

    @Test fun `同じ配送で次のキーが届いた場合は前の取得と文字確定を次の応答より先に行う`() {
        val events = mutableListOf<String>()
        withEditor(events) { service, connection ->
            val dispatch = service.onCreateInputMethodSessionInterface()
            dispatch.dispatchKeyEvent(1, key(KeyEvent.KEYCODE_M, physical = true)) { _, handled ->
                assertTrue(handled)
                events += "ack:1"
            }
            dispatch.dispatchKeyEvent(2, key(KeyEvent.KEYCODE_I, physical = true)) { _, handled ->
                assertTrue(handled)
                assertEquals("み", connection.editable.toString())
                events += "ack:2"
            }

            val throughAcknowledgment = listOf("compose:m", "ack:1", "snapshot", "render", "commit:み", "ack:2")
            assertEquals(throughAcknowledgment, events)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(throughAcknowledgment + "render", events)
        }
    }

    @Test fun `選択通知と構成変更は応答済みのキーの取得を先に完了する`() {
        for (rotate in listOf(false, true)) {
            val events = mutableListOf<String>()
            withEditor(events) { service, _ ->
                val current = ReflectionHelpers.getField<EditorSession>(service, "session")
                service.onCreateInputMethodSessionInterface().dispatchKeyEvent(1, key(KeyEvent.KEYCODE_N, physical = true)) { _, handled ->
                    assertTrue(handled)
                    events += "ack"
                }
                assertNull(current.configurationCheckpoint())

                if (rotate) service.onConfigurationChanged(Configuration(service.resources.configuration))
                else service.onUpdateSelection(0, 0, 1, 1, 0, 1)

                assertEquals(listOf("compose:n", "ack", "snapshot", "render"), events.take(4))
                assertEquals("n", requireNotNull(current.configurationCheckpoint()).snapshotText)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(1, events.count { it == "snapshot" })
            }
        }
    }

    @Test fun `外部の選択通知を受けても入力先へ渡した物理 Enter の解放を渡す`() =
        withEditor(initialText = "ab", initialCursor = 2) { service, connection ->
            val current = ReflectionHelpers.getField<EditorSession>(service, "session")
            assertTrue(current.handle(BasicSkkAction.SetInputMode(InputMode.DIRECT)))
            val text = requireNotNull(connection.editable)
            // 入力先が c を挿入し、直後の Enter の押下と解放の間に選択を通知します。
            text.append("c")
            Selection.setSelection(text, 3)
            val enter = key(KeyEvent.KEYCODE_ENTER, deviceId = 1, physical = true)
            assertFalse(service.onKeyDown(enter.keyCode, enter))
            assertEquals(2 to 2, current.expectedCursorSelection)

            service.onUpdateSelection(2, 2, 3, 3, -1, -1)
            assertEquals(3 to 3, current.expectedCursorSelection)

            assertFalse("一致する Enter の解放を入力先に渡します",
                service.onKeyUp(enter.keyCode, KeyEvent.changeAction(enter, KeyEvent.ACTION_UP)))
            assertEquals("abc", text.toString())
        }

    @Test fun `外部の選択通知で処理済みの長押しを止めて解放も消費する`() =
        withEditor { service, connection ->
            val a = key(KeyEvent.KEYCODE_A, deviceId = 1, physical = true)
            assertTrue(service.onKeyDown(a.keyCode, a))
            val text = requireNotNull(connection.editable)
            text.append("b")
            Selection.setSelection(text, 2)
            service.onUpdateSelection(1, 1, 2, 2, -1, -1)

            val repeat = key(a.keyCode, downTime = a.downTime, repeat = 1, deviceId = a.deviceId, physical = true)
            assertTrue(service.onKeyDown(a.keyCode, repeat))
            assertTrue(service.onKeyUp(a.keyCode, KeyEvent.changeAction(a, KeyEvent.ACTION_UP)))
            assertEquals("あb", text.toString())
        }

    @Test fun `入力先の選択通知を挟んでも物理の削除と矢印の反復を入力先へ渡す`() {
        val directions = mapOf(
            KeyEvent.KEYCODE_DEL to -1,
            KeyEvent.KEYCODE_DPAD_LEFT to -1,
            KeyEvent.KEYCODE_DPAD_RIGHT to 1,
            KeyEvent.KEYCODE_DPAD_UP to -1,
            KeyEvent.KEYCODE_DPAD_DOWN to 1,
        )
        for ((code, step) in directions) {
            withEditor(initialText = "abcdef", initialCursor = 3) { service, connection ->
                val label = KeyEvent.keyCodeToString(code)
                val current = ReflectionHelpers.getField<EditorSession>(service, "session")
                val text = requireNotNull(connection.editable)
                val down = key(code, deviceId = 1, physical = true)
                assertFalse(label, service.onKeyDown(code, down))

                for (count in 1..2) {
                    // 入力先の既定処理と選択通知が、次の反復の前に届きます。
                    val oldCursor = 3 + (count - 1) * step
                    val newCursor = oldCursor + step
                    if (code == KeyEvent.KEYCODE_DEL) text.delete(newCursor, oldCursor)
                    Selection.setSelection(text, newCursor)
                    service.onUpdateSelection(oldCursor, oldCursor, newCursor, newCursor, -1, -1)
                    assertEquals(label, newCursor to newCursor, current.expectedCursorSelection)

                    val repeat = key(code, downTime = down.downTime, repeat = count, deviceId = down.deviceId, physical = true)
                    if (count == 2) ShadowSystemClock.advanceBy(Duration.ofMillis(2_500))
                    assertFalse(label, service.onKeyDown(code, repeat))
                }
                assertFalse(label, service.onKeyUp(code, KeyEvent.changeAction(down, KeyEvent.ACTION_UP)))
            }
        }
    }

    @Test fun `読みの削除は IME が反復と解放を処理する`() = withEditor { service, _ ->
        val current = ReflectionHelpers.getField<EditorSession>(service, "session")
        assertTrue(current.handle(BasicSkkAction.Text("Kanakana")))
        assertEquals("かなかな", current.engine.state.reading)
        val down = key(KeyEvent.KEYCODE_DEL, deviceId = 1, physical = true)
        assertTrue(service.onKeyDown(down.keyCode, down))
        assertEquals("かなか", current.engine.state.reading)

        val repeat = key(down.keyCode, downTime = down.downTime, repeat = 1, deviceId = down.deviceId, physical = true)
        assertTrue(service.onKeyDown(repeat.keyCode, repeat))
        assertEquals("かな", current.engine.state.reading)
        assertTrue(service.onKeyUp(down.keyCode, KeyEvent.changeAction(down, KeyEvent.ACTION_UP)))
    }

    @Test fun `入力先へ渡した削除の反復は後から始まった読みを編集しない`() =
        withEditor(initialText = "abcdefg", initialCursor = 4) { service, connection ->
            val down = key(KeyEvent.KEYCODE_DEL, deviceId = 1, physical = true)
            assertFalse(service.onKeyDown(down.keyCode, down))
            val text = requireNotNull(connection.editable)
            text.delete(3, 4)
            Selection.setSelection(text, 3)
            service.onUpdateSelection(4, 4, 3, 3, -1, -1)

            val k = key(KeyEvent.KEYCODE_K, meta = KeyEvent.META_SHIFT_ON, deviceId = down.deviceId, physical = true)
            val a = key(KeyEvent.KEYCODE_A, deviceId = down.deviceId, physical = true)
            for (stroke in listOf(k, a)) {
                assertTrue(service.onKeyDown(stroke.keyCode, stroke))
                assertTrue(service.onKeyUp(stroke.keyCode, KeyEvent.changeAction(stroke, KeyEvent.ACTION_UP)))
            }
            val current = ReflectionHelpers.getField<EditorSession>(service, "session")
            assertEquals("か", current.engine.state.reading)
            val beforeRepeat = text.toString()
            val composing = BaseInputConnection.getComposingSpanStart(text) to BaseInputConnection.getComposingSpanEnd(text)
            assertTrue(composing.first >= 0 && composing.second > composing.first)

            val repeat = key(down.keyCode, downTime = down.downTime, repeat = 1, deviceId = down.deviceId, physical = true)
            val handled = service.onKeyDown(repeat.keyCode, repeat)
            val expired = key(down.keyCode, downTime = down.downTime, repeat = 2, deviceId = down.deviceId, physical = true)
            ShadowSystemClock.advanceBy(Duration.ofMillis(2_500))
            val handledExpired = service.onKeyDown(expired.keyCode, expired)
            val handledUp = service.onKeyUp(down.keyCode, KeyEvent.changeAction(down, KeyEvent.ACTION_UP))

            assertEquals(listOf(true, true, false), listOf(handled, handledExpired, handledUp))
            assertEquals("か", current.engine.state.reading)
            assertEquals(beforeRepeat, text.toString())
            assertEquals(composing, BaseInputConnection.getComposingSpanStart(text) to BaseInputConnection.getComposingSpanEnd(text))
        }

    @Test fun `入力先や配送条件の切替後は転送済みの長押しと解放を抑止する`() {
        val boundaries = listOf<Pair<String, (SkkInputMethodService) -> Unit>>(
            "入力開始" to { it.onStartInput(null, false) },
            "入力終了" to { it.onFinishInput() },
            "接続解除" to { it.onUnbindInput() },
            "構成変更" to { it.onConfigurationChanged(Configuration(it.resources.configuration)) },
            "使用中の機器の変更" to { it.onInputDeviceChanged(1) },
        )
        for ((label, crossBoundary) in boundaries) {
            withEditor { service, _ ->
                val presses = listOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DEL).map { code ->
                    key(code, deviceId = 1, physical = true).also {
                        assertFalse(label, service.onKeyDown(code, it))
                    }
                }
                crossBoundary(service)

                for (down in presses) {
                    val repeat = key(down.keyCode, downTime = down.downTime, repeat = 1,
                        deviceId = down.deviceId, physical = true)
                    assertTrue(label, service.onKeyDown(down.keyCode, repeat))
                    val expiredRepeat = key(down.keyCode, downTime = down.downTime, repeat = 2,
                        deviceId = down.deviceId, physical = true)
                    ShadowSystemClock.advanceBy(Duration.ofMillis(2_500))
                    assertTrue(label, service.onKeyDown(down.keyCode, expiredRepeat))
                    assertTrue(label, service.onKeyUp(down.keyCode, KeyEvent.changeAction(down, KeyEvent.ACTION_UP)))
                }
            }
        }
    }

    @Test fun `未処理と期限超過のキーは編集せず一度だけ未処理と応答する`() {
        val events = mutableListOf<String>()
        withEditor(events) { service, connection ->
            val dispatch = service.onCreateInputMethodSessionInterface()
            dispatch.dispatchKeyEvent(1, key(KeyEvent.KEYCODE_SHIFT_LEFT, physical = true)) { seq, handled ->
                assertEquals(1, seq)
                assertFalse(handled)
                events += "ack"
            }
            assertEquals(listOf("render", "ack"), events)
            assertEquals("", connection.editable.toString())
            events.clear()

            val expired = key(KeyEvent.KEYCODE_N, physical = true)
            ShadowSystemClock.advanceBy(Duration.ofMillis(2_500))
            dispatch.dispatchKeyEvent(2, expired) { seq, handled ->
                assertEquals(2, seq)
                assertFalse(handled)
                events += "ack"
            }
            assertEquals(listOf("ack"), events)
            assertEquals("", connection.editable.toString())
        }
    }

    @Test fun `辞書検索の再試行は同期通知と遅延通知のどちらでも元の応答に処理を残さない`() {
        for (completeInline in listOf(false, true)) {
            val events = mutableListOf<String>()
            val tasks = ArrayDeque<Runnable>()
            var loaded = false
            val createSession: (BaseInputConnection) -> EditorSession = { connection ->
                EditorSession(0, connection, false, false, 0, 0,
                    dictionary = BasicSkkDictionary {
                        if (!loaded) throw DeferredDictionaryReadException { loaded = true }
                        listOf(DictionaryCandidate("日本"))
                    }, onStateChanged = { events += "session render" },
                    callbackExecutor = Executor { it.run() },
                    dictionaryExecutor = Executor { if (completeInline) it.run() else tasks.addLast(it) })
            }
            withEditor(events, createSession = createSession) { service, connection ->
                val current = ReflectionHelpers.getField<EditorSession>(service, "session")
                assertTrue(current.handle(BasicSkkAction.Text("Nihon")))
                events.clear()
                service.onCreateInputMethodSessionInterface().dispatchKeyEvent(3, key(KeyEvent.KEYCODE_SPACE, physical = true)) { seq, handled ->
                    assertEquals(3, seq)
                    assertTrue(handled)
                    events += "ack"
                }

                val retry = listOf("compose:日本", "snapshot", "session render")
                if (completeInline) {
                    assertEquals(retry + listOf("render", "ack"), events)
                } else {
                    assertEquals(listOf("render", "ack"), events)
                    assertTrue(current.dictionaryReadPending)
                    tasks.removeFirst().run()
                    assertEquals(listOf("render", "ack") + retry, events)
                }
                assertFalse(current.dictionaryReadPending)
                assertEquals("日本", connection.editable.toString())
                assertEquals("日本", requireNotNull(current.configurationCheckpoint()).snapshotText)
            }
        }
    }

    @Test fun `配送が遅れた押下と同じ長押しは入力先へ渡し次の押下で変換を再開する`() =
        withEditor { service, connection ->
            val m = key(KeyEvent.KEYCODE_M)
            assertTrue(service.onKeyDown(m.keyCode, m))
            assertTrue(service.onKeyUp(m.keyCode, KeyEvent.changeAction(m, KeyEvent.ACTION_UP)))

            val oldI = key(KeyEvent.KEYCODE_I)
            ShadowSystemClock.advanceBy(Duration.ofMillis(2_500))
            // 入力先の既定処理だけが i を挿入し、選択通知はまだ届いていません。
            val text = requireNotNull(connection.editable)
            text.insert(1, "i")
            Selection.setSelection(text, 2)
            assertFalse(service.onKeyDown(oldI.keyCode, oldI))
            assertEquals("mi", text.toString())
            assertEquals(0, BaseInputConnection.getComposingSpanStart(text))

            val repeatI = key(oldI.keyCode, downTime = oldI.downTime, repeat = 1)
            assertFalse(service.onKeyDown(repeatI.keyCode, repeatI))
            assertFalse(service.onKeyUp(oldI.keyCode, KeyEvent.changeAction(oldI, KeyEvent.ACTION_UP)))
            assertEquals("mi", text.toString())

            val newI = key(KeyEvent.KEYCODE_I)
            assertTrue(service.onKeyDown(newI.keyCode, newI))
            assertTrue(service.onKeyUp(newI.keyCode, KeyEvent.changeAction(newI, KeyEvent.ACTION_UP)))
            assertEquals("miい", text.toString())
            assertEquals(-1, BaseInputConnection.getComposingSpanStart(text))
        }

    @Test fun `処理済みの押下は各反復の時刻を使い解放まで保持する`() = withEditor { service, connection ->
        val a = key(KeyEvent.KEYCODE_A)
        assertTrue(service.onKeyDown(a.keyCode, a))
        val expiredRepeat = key(a.keyCode, downTime = a.downTime, repeat = 1)
        ShadowSystemClock.advanceBy(Duration.ofMillis(2_500))

        assertFalse(service.onKeyDown(a.keyCode, expiredRepeat))
        assertEquals("あ", connection.editable.toString())
        val freshRepeat = key(a.keyCode, downTime = a.downTime, repeat = 2)
        assertTrue(service.onKeyDown(a.keyCode, freshRepeat))
        assertTrue(service.onKeyUp(a.keyCode, KeyEvent.changeAction(freshRepeat, KeyEvent.ACTION_UP)))
        assertEquals("ああ", connection.editable.toString())
    }

    @Test fun `引用待ちで遅れて届いたキーは一度だけ引用待ちを使う`() = withEditor { service, connection ->
        val prefix = key(KeyEvent.KEYCODE_Q, meta = KeyEvent.META_CTRL_ON)
        assertTrue(service.onKeyDown(prefix.keyCode, prefix))
        assertTrue(service.onKeyUp(prefix.keyCode, KeyEvent.changeAction(prefix, KeyEvent.ACTION_UP)))

        val quoted = key(KeyEvent.KEYCODE_I)
        ShadowSystemClock.advanceBy(Duration.ofMillis(2_500))
        assertFalse(service.onKeyDown(quoted.keyCode, quoted))
        assertFalse(service.onKeyUp(quoted.keyCode, KeyEvent.changeAction(quoted, KeyEvent.ACTION_UP)))
        assertEquals("", connection.editable.toString())

        val plain = key(KeyEvent.KEYCODE_I)
        assertTrue(service.onKeyDown(plain.keyCode, plain))
        assertEquals("い", connection.editable.toString())
    }

    @Test fun `遅れた修飾キーは合成中の読みを終わらせない`() = withEditor { service, connection ->
        val m = key(KeyEvent.KEYCODE_M)
        assertTrue(service.onKeyDown(m.keyCode, m))
        val shift = key(KeyEvent.KEYCODE_SHIFT_LEFT)
        ShadowSystemClock.advanceBy(Duration.ofMillis(2_500))
        assertFalse(service.onKeyDown(shift.keyCode, shift))
        assertFalse(service.onKeyUp(shift.keyCode, KeyEvent.changeAction(shift, KeyEvent.ACTION_UP)))

        val i = key(KeyEvent.KEYCODE_I)
        assertTrue(service.onKeyDown(i.keyCode, i))
        assertEquals("み", connection.editable.toString())
    }

    @Test fun `期限超過後の次の入力は入力先が動かしたカーソルに適用する`() =
        withEditor { service, connection ->
            val m = key(KeyEvent.KEYCODE_M)
            assertTrue(service.onKeyDown(m.keyCode, m))
            val i = key(KeyEvent.KEYCODE_I)
            ShadowSystemClock.advanceBy(Duration.ofMillis(2_500))
            val text = requireNotNull(connection.editable)
            text.insert(1, "i")
            Selection.setSelection(text, 0)
            assertFalse(service.onKeyDown(i.keyCode, i))

            val a = key(KeyEvent.KEYCODE_A)
            assertTrue(service.onKeyDown(a.keyCode, a))
            assertEquals("あmi", text.toString())
            assertEquals(1, Selection.getSelectionStart(text))
        }

    @Test fun `期限超過後の画面キーは入力先が挿入した文字の後に適用する`() =
        withEditor { service, connection ->
            val text = passExpiredI(service, connection)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onTouchCommand",
                ReflectionHelpers.ClassParameter.from(TouchKeyboardCommand::class.java,
                    TouchKeyboardCommand.Skk(BasicSkkAction.Text("a"))))

            assertEquals("miあ", text.toString())
            assertEquals(-1, BaseInputConnection.getComposingSpanStart(text))
        }

    @Test fun `辞書待ちで期限超過後に受け付けた画面確定は改行しない`() {
        val tasks = ArrayDeque<Runnable>()
        var loaded = false
        withEditor(createSession = { connection ->
            EditorSession(0, connection, false, false, 0, 0,
                dictionary = BasicSkkDictionary {
                    if (!loaded) throw DeferredDictionaryReadException { loaded = true }
                    listOf(DictionaryCandidate("日本"))
                }, callbackExecutor = Executor { it.run() },
                dictionaryExecutor = Executor { tasks.addLast(it) })
        }) { service, connection ->
            val current = ReflectionHelpers.getField<EditorSession>(service, "session")
            assertTrue(current.handle(BasicSkkAction.Text("Nihon")))
            val space = key(KeyEvent.KEYCODE_SPACE, physical = true)
            assertTrue(service.onKeyDown(space.keyCode, space))
            assertTrue(current.dictionaryReadPending)

            // 行末で期限超過した右矢印は入力先の本文と選択を変えません。
            val right = key(KeyEvent.KEYCODE_DPAD_RIGHT, physical = true)
            ShadowSystemClock.advanceBy(Duration.ofMillis(2_500))
            assertFalse(service.onKeyDown(right.keyCode, right))
            assertTrue(current.expiredPhysicalKeyAwaitingDictionary)
            assertEquals("確定", service.touchPrimaryActionLabel(current))

            val primary = TouchKeyboardCommand.Skk(BasicSkkAction.Enter)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onTouchCommand",
                ReflectionHelpers.ClassParameter.from(TouchKeyboardCommand::class.java, primary))
            assertTrue(current.dictionaryReadPending)
            assertEquals("にほn", connection.editable.toString())

            tasks.removeFirst().run()
            assertFalse(current.dictionaryReadPending)
            assertFalse(current.expiredPhysicalKeyAwaitingDictionary)
            assertFalse(current.hasComposition)
            assertEquals("日本", connection.editable.toString())
            assertEquals(-1, BaseInputConnection.getComposingSpanStart(requireNotNull(connection.editable)))

            ReflectionHelpers.callInstanceMethod<Unit>(service, "onTouchCommand",
                ReflectionHelpers.ClassParameter.from(TouchKeyboardCommand::class.java, primary))
            assertEquals("日本\n", connection.editable.toString())
        }
    }

    @Test fun `期限超過後に別の物理機器から入力してもカーソルの期待位置を保つ`() =
        withEditor { service, connection ->
            val text = passExpiredI(service, connection)
            val a = key(KeyEvent.KEYCODE_A)
            assertTrue(service.onKeyDown(a.keyCode, a))

            val current = ReflectionHelpers.getField<EditorSession>(service, "session")
            assertEquals("miあ", text.toString())
            assertEquals(3 to 3, current.expectedCursorSelection)
        }

    private fun passExpiredI(service: SkkInputMethodService, connection: BaseInputConnection): Editable {
        val m = key(KeyEvent.KEYCODE_M, deviceId = 1)
        assertTrue(service.onKeyDown(m.keyCode, m))
        val i = key(KeyEvent.KEYCODE_I, deviceId = 1)
        ShadowSystemClock.advanceBy(Duration.ofMillis(2_500))
        val text = requireNotNull(connection.editable)
        text.insert(1, "i")
        Selection.setSelection(text, 2)
        assertFalse(service.onKeyDown(i.keyCode, i))
        return text
    }

    private fun withEditor(
        events: MutableList<String>? = null,
        initialText: String = "",
        initialCursor: Int = 0,
        createSession: (BaseInputConnection) -> EditorSession = {
            EditorSession(0, it, false, false, initialCursor, initialCursor)
        },
        block: (SkkInputMethodService, BaseInputConnection) -> Unit,
    ) {
        val controller = Robolectric.buildService(SkkInputMethodService::class.java).create()
        val service = controller.get()
        val connection = object : BaseInputConnection(View(RuntimeEnvironment.getApplication()), true) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                events?.add("commit:$text")
                return super.commitText(text, newCursorPosition)
            }

            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                events?.add("compose:$text")
                return super.setComposingText(text, newCursorPosition)
            }

            override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText {
                events?.add("snapshot")
                return ExtractedText().apply {
                    text = editable.toString()
                    selectionStart = Selection.getSelectionStart(editable)
                    selectionEnd = Selection.getSelectionEnd(editable)
                    partialStartOffset = -1
                }
            }
        }
        val editable = requireNotNull(connection.editable)
        editable.append(initialText)
        Selection.setSelection(editable, initialCursor)
        try {
            val current = createSession(connection)
            ReflectionHelpers.setField(service, "session", current)
            ReflectionHelpers.setField(service, "sessionCustomization", CustomizationSettings(0, emacsEnabled = true))
            if (events != null) ReflectionHelpers.setField(service, "physicalHostVisibility", {
                events += "render"
                false
            })
            events?.clear()
            block(service, connection)
        } finally {
            controller.destroy()
        }
    }

    private fun key(code: Int, downTime: Long = SystemClock.uptimeMillis(), repeat: Int = 0, meta: Int = 0,
                    deviceId: Int = KeyCharacterMap.VIRTUAL_KEYBOARD, physical: Boolean = false) =
        if (physical) KeyEvent(downTime, SystemClock.uptimeMillis(), KeyEvent.ACTION_DOWN, code, repeat, meta,
            deviceId, 0, KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD)
        else KeyEvent(downTime, SystemClock.uptimeMillis(), KeyEvent.ACTION_DOWN, code, repeat, meta, deviceId, 0)
}
