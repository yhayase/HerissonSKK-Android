package se.haya.skk.testeditor

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.SystemClock
import android.os.Bundle
import android.text.InputType
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiScrollable
import androidx.test.uiautomator.UiSelector
import androidx.test.uiautomator.Until
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith

/** 公開設定と実IMEの指操作で10キーの入力・境界・確定を検証します。 */
@RunWith(AndroidJUnit4::class)
class TenKeyInputTest {
    @Test fun holdTimeSliderControlsMinimumAndMaximumDelay() {
        try {
            configureOperation(holdMillis = 100)
            withEditor { editor, _ ->
                gesture("か", emptyList(), hold = true, holdMillis = 150)
                awaitText(editor, "か")
                composition(editor, true)
            }
            configureOperation(holdMillis = 1000)
            withEditor { editor, _ ->
                gesture("か", emptyList(), hold = true, holdMillis = 450)
                awaitText(editor, "か")
                composition(editor, false)
                gesture("か", emptyList(), hold = true, holdMillis = 1100)
                awaitText(editor, "かか")
                composition(editor, true)
            }
        } finally { configureOperation(holdMillis = 350) }
    }

    @Test fun sharedDistancesRejectJitterAndReleaseOnlyFlicks() = withEditor { editor, _ ->
        fun stroke(label: String, path: List<Pair<Float, Float>>, release: Pair<Float, Float> = path.lastOrNull() ?: (0f to 0f),
            screenshot: String? = null) {
            device.waitForIdle()
            val box = Rect().also(key(label)::getBoundsInScreen)
            val density = instrumentation.targetContext.resources.displayMetrics.density
            val down = SystemClock.uptimeMillis()
            fun inject(action: Int, point: Pair<Float, Float>) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    box.exactCenterX() + point.first * density, box.exactCenterY() + point.second * density, 0).apply {
                    source = InputDevice.SOURCE_TOUCHSCREEN
                }
                try { assertTrue(automation.injectInputEvent(event, true)) } finally { event.recycle() }
            }
            inject(MotionEvent.ACTION_DOWN, 0f to 0f)
            try {
                // 各接触点を別フレームで届け、同時刻の人工イベントが統合されるのを避けます。
                path.forEach { SystemClock.sleep(16); inject(MotionEvent.ACTION_MOVE, it) }
                screenshot?.let(::capture)
                SystemClock.sleep(16)
                inject(MotionEvent.ACTION_UP, release)
            } catch (error: Throwable) {
                inject(MotionEvent.ACTION_CANCEL, release)
                throw error
            }
            instrumentation.waitForIdleSync()
        }
        stroke("か", listOf(0f to 12f), 0f to -20f)
        awaitText(editor, "か")
        composition(editor, false)
        stroke("か", emptyList(), 0f to -32f)
        awaitText(editor, "か")
        tap("QWERTYへ切替")
        stroke("a", listOf(0f to 12f), 0f to -20f)
        awaitText(editor, "かあ")
        composition(editor, false)
        stroke("a", emptyList(), 0f to -32f)
        awaitText(editor, "かあ")
        stroke("a", listOf(0f to -32f), 0f to 20f)
        awaitText(editor, "かああ")
        composition(editor, true)
        tap("確定")
        stroke("q", listOf(0f to 32f))
        awaitText(editor, "かああ1")
        stroke("a", listOf(32f to 0f))
        awaitText(editor, "かああ1")
        stroke("a", listOf(0f to -260f, 0f to 0f), screenshot = "qwerty-terminal-cancel")
        awaitText(editor, "かああ1")
        tap("10キーへ切替")
        val context = instrumentation.targetContext
        val density = context.resources.displayMetrics.density
        val thresholdDp = maxOf(ViewConfiguration.get(context).scaledTouchSlop / density, 24f)
        // 左方向を確定した後、開始距離より少し内側まで戻します。
        stroke("か", listOf((-thresholdDp - 20f) to 0f, (-thresholdDp + .5f) to 0f))
        awaitText(editor, "かああ1き")
        composition(editor, false)
        stroke("か", listOf(0f to -260f, 0f to 0f), screenshot = "ten-key-terminal-cancel")
        awaitText(editor, "かああ1き")
    }

    @Test fun selectedTextDeletesExactlyAndRepeatContinuesFromCollapsedCursor() = withEditor { editor, scenario ->
        val url = "https://example.invalid/path?q=test"
        for (reversed in listOf(false, true)) {
            scenario.onActivity {
                editor.setText(url)
                editor.setSelection(if (reversed) url.length else 0, if (reversed) 0 else url.length)
            }
            device.waitForIdle()
            tap("⌫")
            awaitText(editor, "")
        }
        scenario.onActivity {
            editor.setText("abcd$url")
            editor.setSelection(4, editor.length())
        }
        device.waitForIdle()
        val bounds = Rect().also(key("⌫")::getBoundsInScreen)
        val down = SystemClock.uptimeMillis()
        fun inject(action: Int) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                bounds.exactCenterX(), bounds.exactCenterY(), 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            try { assertTrue(automation.injectInputEvent(event, true)) } finally { event.recycle() }
        }
        inject(MotionEvent.ACTION_DOWN)
        try {
            awaitText(editor, "abcd")
            awaitText(editor, "")
        } finally { inject(MotionEvent.ACTION_UP) }
        awaitText(editor, "")
        composition(editor, false)
    }

    @Test fun passwordSelectionDeletesThroughTheStandardEditorKey() = withEditor { editor, scenario ->
        scenario.onActivity {
            editor.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            editor.setText("secret")
            editor.setSelection(editor.length(), 0)
        }
        device.waitForIdle()
        key("123")
        key("abc")
        tap("⌫")
        awaitText(editor, "")
        composition(editor, false)
    }

    @Test fun confirmCommitsReadingWithoutChoosingPrediction() = withEditor { editor, scenario ->
        gesture("か", emptyList(), hold = true)
        awaitText(editor, "か")
        key("書く", exact = false)
        composition(editor, true)
        assertNoAction(scenario)
        tap("確定")
        awaitText(editor, "か")
        composition(editor, false)
        tap("あ")
        awaitText(editor, "かあ")
        assertNoAction(scenario)
    }

    @Test fun recognizedHoldSurvivesJitterAndCancelsOnCharacterOrKeySizeMovement() = withEditor { editor, _ ->
        fun heldStroke(startY: Float, endX: Float, endY: Float, screenshot: String? = null) {
            device.waitForIdle()
            val box = Rect().also(key("か")::getBoundsInScreen)
            val down = SystemClock.uptimeMillis()
            fun inject(action: Int, dx: Float, dy: Float) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    box.exactCenterX() + dx * box.width(), box.exactCenterY() + dy * box.height(), 0).apply {
                    source = InputDevice.SOURCE_TOUCHSCREEN
                }
                try { assertTrue(automation.injectInputEvent(event, true)) } finally { event.recycle() }
            }
            inject(MotionEvent.ACTION_DOWN, 0f, 0f)
            inject(MotionEvent.ACTION_MOVE, 0f, startY)
            SystemClock.sleep(450)
            screenshot?.let(::capture)
            inject(MotionEvent.ACTION_MOVE, endX, endY)
            inject(MotionEvent.ACTION_UP, endX, endY - .02f)
            instrumentation.waitForIdleSync()
        }
        heldStroke(.7f, 0f, .9f, "hold-cross-outline")
        awaitText(editor, "こ")
        composition(editor, true)
        tap("確定")
        heldStroke(0f, .4f, 0f)
        awaitText(editor, "こけ")
        composition(editor, false)
        heldStroke(.7f, 0f, 1.8f)
        awaitText(editor, "こけこ")
        composition(editor, false)
    }

    @Test fun extendedRightFlickOpensSettingsFromBothLayouts() {
        try {
            for (qwerty in listOf(false, true)) {
                withEditor { editor, _ ->
                    if (qwerty) tap("QWERTYへ切替")
                    val label = if (qwerty) "10キーへ切替" else "QWERTYへ切替"
                    gesture(label, listOf(3 to 0), hold = true,
                        captureHeld = if (qwerty) "settings-flick-qwerty" else "settings-flick-ten-key")
                    assertTrue("HerissonSKKの設定画面が開きません", device.wait(
                        Until.hasObject(By.pkg("se.haya.skk").text("ローマ字の打ち方")), UI_TIMEOUT_MS,
                    ))
                    awaitText(editor, "")
                }
            }
        } finally { device.pressBack() }
    }

    @Test fun layoutKeysPreserveReadingOkuriCandidatesAndRegistration() = withEditor { editor, _ ->
        tap("⇧")
        tap("か")
        switchFace("ABC")
        tap("全Ａ")
        tap("QWERTYへ切替")
        key("10キーへ切替")
        awaitText(editor, "か")
        composition(editor, true)
        tap("k")
        tap("i")
        awaitText(editor, "かき")
        tap("10キーへ切替")
        key("A")
        key("abc")
        tap("A")
        switchFace("123")
        switchFace("かな")
        tap("確定")
        awaitText(editor, "かき")
        composition(editor, false)
        tap("⇧")
        tap("か")
        tap("⇧")
        gesture("か", listOf(0 to -1))
        fun tenKeyAnchor() = Rect().also(key("ABC", windowType = AccessibilityWindowInfo.TYPE_INPUT_METHOD)::getBoundsInScreen)
        val candidate = Rect().also(key("書く")::getBoundsInScreen)
        val before = tenKeyAnchor()
        tap("QWERTYへ切替")
        key("書く")
        tap("10キーへ切替")
        awaitText(editor, "かきかく")
        composition(editor, true)
        device.waitForIdle()
        val after = tenKeyAnchor()
        // API 30 では配列変更直後に候補の読み上げ座標が欠けることがあるため、文字キーを基準に実際の候補をタップします。
        assertTrue(device.click(candidate.centerX() + after.left - before.left,
            candidate.centerY() + after.top - before.top))
        awaitText(editor, "かき書く")
        composition(editor, false)
        gesture("ら", listOf(-1 to 0), hold = true)
        gesture("や", listOf(0 to 1), hold = true)
        key("単語登録：りy", exact = false)
        tap("QWERTYへ切替")
        key("単語登録：りy", exact = false)
        tap("10キーへ切替")
        key("単語登録：りy", exact = false)
        tap("取消")
        awaitText(editor, "かき書くりよ")
        tap("確定")
        capture("layout-switch-roundtrip")
        try {
            gesture("QWERTYへ切替", listOf(1 to 0))
            awaitUi("IME切替ダイアログが開きません") {
                device.hasObject(By.res("android", "alertTitle")) && device.hasObject(By.textContains("HerissonSKK"))
            }
        } catch (error: Throwable) {
            runCatching { device.pressBack() }.onFailure(error::addSuppressed)
            throw error
        }
        device.pressBack()
        key("QWERTYへ切替")
        awaitText(editor, "かき書くりよ")
    }

    @Test fun fieldTypesChooseHalfWidthFacesAndRestoreTheOrdinaryFace() = withEditor { editor, scenario ->
        fun inputType(type: Int) {
            scenario.onActivity { activity ->
                editor.setText("")
                editor.inputType = type
                val manager = activity.getSystemService(InputMethodManager::class.java)
                manager.restartInput(editor)
                manager.showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
            }
            instrumentation.waitForIdleSync()
        }
        // 通常欄の全角英字面を、特殊な欄の初期面で上書きしないことを調べます。
        switchFace("ABC")
        tap("全Ａ")
        try {
            inputType(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED)
            key("かな")
            key("全１")
            tap("1")
            awaitText(editor, "1")
            composition(editor, false)
            for (variation in listOf(InputType.TYPE_TEXT_VARIATION_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)) {
                inputType(InputType.TYPE_CLASS_TEXT or variation)
                key("123")
                key("abc")
                key("全Ａ")
                assertTrue(!key("⇧").isEnabled)
            }
            inputType(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD)
            key("かな")
            key("全１")
            assertTrue(!key("⇧").isEnabled)
            capture("numeric-password-initial-face")
            inputType(InputType.TYPE_CLASS_TEXT)
            key("123")
            key("A")
            capture("restored-ordinary-face")
        } finally {
            inputType(InputType.TYPE_CLASS_TEXT)
            key("A")
            tap("A")
            switchFace("123")
            switchFace("かな")
        }
    }

    @Test fun longShiftPressRemembersEachFaceWithoutStartingAnEmptyReading() = withEditor { editor, _ ->
        fun face(next: String) {
            repeat(3) {
                val current = automation.windows.asSequence().mapNotNull { it.root }
                    .filter { it.packageName?.toString() == "se.haya.skk" }
                    .flatMap { root -> listOf("ABC", "123", "かな").asSequence().flatMap {
                        root.findAccessibilityNodeInfosByText(it).asSequence()
                    } }
                    .first { it.isVisibleToUser && it.text?.toString() in setOf("ABC", "123", "かな") }
                    .text.toString()
                if (current == next) return
                switchFace(current)
            }
            error("目的の文字面へ切り替えられません")
        }
        fun shiftKey(expected: String, ready: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
            var lastState: String? = null
            return key("⇧", ready = { node ->
                lastState = "選択状態=${node.isSelected}、状態の説明=${node.stateDescription ?: "なし"}"
                ready(node)
            }, timeoutMessage = {
                lastState?.let { "「⇧」の状態が一致しません（期待: $expected、最終観測: $it）" }
                    ?: "IMEに「⇧」がありません（期待: $expected）"
            })
        }
        fun automatic(enabled: Boolean) {
            if (key("⇧").isSelected != enabled) {
                gesture("⇧", emptyList(), hold = true,
                    holdMillis = ViewConfiguration.getLongPressTimeout().toLong() + 100)
            }
            assertEquals(enabled, shiftKey("選択状態=$enabled") { it.isSelected == enabled }.isSelected)
        }
        try {
            face("ABC"); automatic(false)
            face("123"); automatic(false)
            face("かな"); automatic(false)
            face("ABC"); automatic(true)
            awaitText(editor, "")
            composition(editor, false)
            capture("shift-led-without-empty-reading")
            tap("か")
            awaitText(editor, "か")
            composition(editor, true)
            switchFace("ABC")
            assertEquals(false, key("⇧").isSelected)
            tap("abc")
            awaitText(editor, "かa")
            composition(editor, true)
            tap("確定")
            composition(editor, false)
            tap("abc")
            awaitText(editor, "かaa")
            composition(editor, false)
            automatic(true)
            tap("def")
            awaitText(editor, "かaad")
            composition(editor, true)
            tap("確定")
            switchFace("123")
            assertEquals(false, key("⇧").isSelected)
            tap("1", windowType = AccessibilityWindowInfo.TYPE_INPUT_METHOD)
            awaitText(editor, "かaad1")
            composition(editor, false)
            automatic(true)
            tap("1", windowType = AccessibilityWindowInfo.TYPE_INPUT_METHOD)
            automatic(false)
            // 読みと同じ「1」が候補にも出るため、数字キーのある窓を指定します。
            tap("1", windowType = AccessibilityWindowInfo.TYPE_INPUT_METHOD)
            awaitText(editor, "かaad111")
            composition(editor, true)
            tap("確定")
            switchFace("かな")
            assertTrue(key("⇧").isSelected)
            tap("⇧")
            assertTrue(shiftKey("シフトオン") { it.stateDescription.toString().contains("シフトオン") }
                .stateDescription.toString().contains("シフトオン"))
            capture("shift-pending-and-automatic-reading")
            tap("か")
            assertTrue(shiftKey("シフトオフ") { it.stateDescription.toString().contains("シフトオフ") }
                .stateDescription.toString().contains("シフトオフ"))
            awaitText(editor, "かaad111か")
            composition(editor, true)
            tap("⇧")
            gesture("か", listOf(0 to -1))
            awaitText(editor, "かaad111かく")
            key("書く")
            automatic(false)
            key("書く")
            automatic(true)
            key("書く")
            tap("確定")
            awaitText(editor, "かaad111書く")
            capture("per-face-automatic-reading")
        } finally {
            face("ABC"); automatic(false)
            face("123"); automatic(false)
            face("かな"); automatic(false)
            face("ABC")
        }
    }

    @Test fun candidateAnnotationPreservesKeyboardAndEditorGeometry() = withEditor { editor, scenario ->
        gesture("た", listOf(1 to 0), hold = true)
        // ホールドで読み入力に入ったことを、入力先の本文と未確定範囲で待ちます。
        awaitComposedText(editor, "て")
        gesture("さ", listOf(0 to -1))
        gesture("た", listOf(0 to 1))
        awaitComposedText(editor, "てすと")
        key("候補1", timeoutMessage = {
            // 最初の補完候補が見つからない場合だけ、合成入力と対象IMEの状態を記録します。
            val tag = "TenKeyAnnotationProbe"
            runCatching {
                instrumentation.runOnMainSync {
                    android.util.Log.e(tag, "source=fixture textMatches=${editor.text.toString() == "てすと"} " +
                        "length=${editor.text.length} selection=${editor.selectionStart}:${editor.selectionEnd} " +
                        "composing=${BaseInputConnection.getComposingSpanStart(editor.text)}:" +
                        "${BaseInputConnection.getComposingSpanEnd(editor.text)}")
                }
            }.onFailure { android.util.Log.e(tag, "source=fixture diagnosticFailure=${it.javaClass.name}") }
            runCatching {
                automation.windows.forEach { window ->
                    val root = window.root
                    // 対象IMEの識別と候補の可視性だけを記録し、本文は出力しません。
                    if (window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                        root?.packageName?.toString() == "se.haya.skk") {
                        android.util.Log.e(tag, "source=accessibility windowId=${window.id} " +
                            "type=${window.type} root=${root != null}")
                        if (root?.packageName?.toString() == "se.haya.skk") {
                            val matches = descendants(root).filter { node ->
                                node.text?.toString() == "候補1" || node.contentDescription?.toString() == "候補1"
                            }
                            android.util.Log.e(tag, "source=exact-candidate windowId=${window.id} " +
                                "visible=${matches.count { it.isVisibleToUser }} " +
                                "invisible=${matches.count { !it.isVisibleToUser }}")
                        }
                    }
                }
            }.onFailure { android.util.Log.e(tag, "source=accessibility diagnosticFailure=${it.javaClass.name}") }
            "IMEに「候補1」がありません (TenKeyAnnotationProbe参照)"
        })
        capture("candidate-outlines-completion")
        tap("変換")
        // 補完と変換の両方に「候補1」が表示されるため、変換後の描画を待ちます。
        device.waitForIdle()
        key("候補1")
        capture("candidate-outlines-conversion")
        val keyboardBefore = Rect().also(key("ABC")::getBoundsInScreen)
        // フォーカスを持つ注釈窓の背後は読み上げツリーから隠れるため、実ウィンドウを測ります。
        fun imeBounds(): String {
            val windows = device.executeShellCommand("dumpsys window windows")
            val ime = windows.substringAfter(" InputMethod}:").substringBefore("\n  Window #")
            return checkNotNull(Regex("mFrame=(\\[-?\\d+,-?\\d+\\]\\[-?\\d+,-?\\d+\\])")
                .find(ime)).groupValues[1]
        }
        val imeBefore = imeBounds()
        val editorBefore = Rect()
        scenario.onActivity { editor.getGlobalVisibleRect(editorBefore) }
        val bounds = Rect().also(key("候補1")::getBoundsInScreen)
        val down = SystemClock.uptimeMillis()
        fun inject(action: Int) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                bounds.exactCenterX(), bounds.exactCenterY(), 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            try { assertTrue(automation.injectInputEvent(event, true)) } finally { event.recycle() }
        }
        inject(MotionEvent.ACTION_DOWN)
        try { SystemClock.sleep(650) } finally { inject(MotionEvent.ACTION_UP) }
        key("注釈", exact = false)
        capture("candidate-outlines-annotation")
        assertEquals(imeBefore, imeBounds())
        val editorAfter = Rect()
        scenario.onActivity { editor.getGlobalVisibleRect(editorAfter) }
        assertEquals(editorBefore, editorAfter)
        awaitText(editor, "てすと")
        composition(editor, true)
        device.pressBack()
        key("候補1")
        composition(editor, true)
        assertEquals(keyboardBefore, Rect().also(key("ABC")::getBoundsInScreen))
    }

    @Test fun backspaceWorksImmediatelyAfterPostInputKanaModifiers() = withEditor { editor, _ ->
        tap("は")
        tap("小゛゜")
        awaitText(editor, "ば")
        tap("⌫")
        awaitText(editor, "")
        tap("は")
        tap("小゛゜")
        tap("小゛゜")
        awaitText(editor, "ぱ")
        tap("⌫")
        awaitText(editor, "")
        gesture("た", listOf(0 to -1))
        tap("小゛゜")
        awaitText(editor, "っ")
        tap("⌫")
        awaitText(editor, "")
        tap("あ")
        awaitText(editor, "あ")
        composition(editor, false)
    }

    @Test fun outsideAnnotationTouchPassesTheFirstTapHoldAndFlick() {
        repeat(3) { operation -> withEditor { editor, _ ->
            gesture("た", listOf(1 to 0), hold = true)
            gesture("さ", listOf(0 to -1))
            gesture("た", listOf(0 to 1))
            tap("変換")
            val bounds = Rect().also(key("候補1")::getBoundsInScreen)
            val down = SystemClock.uptimeMillis()
            fun inject(action: Int) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    bounds.exactCenterX(), bounds.exactCenterY(), 0).apply {
                    source = InputDevice.SOURCE_TOUCHSCREEN
                }
                try { assertTrue(automation.injectInputEvent(event, true)) } finally { event.recycle() }
            }
            inject(MotionEvent.ACTION_DOWN)
            try { SystemClock.sleep(650) } finally { inject(MotionEvent.ACTION_UP) }
            key("注釈", exact = false)
            if (operation == 0) capture("annotation-text-only")
            device.waitForIdle()
            when (operation) {
                0 -> tap("あ")
                1 -> gesture("あ", emptyList(), hold = true)
                else -> gesture("か", listOf(0 to -1))
            }
            awaitText(editor, if (operation == 2) "候補1く" else "候補1あ")
            composition(editor, operation == 1)
            awaitUi("注釈窓が閉じません") {
                automation.windows.mapNotNull { it.root }.none { root ->
                    root.findAccessibilityNodeInfosByText("注釈1").any { it.isVisibleToUser }
                }
            }
        } }
    }

    @Test fun sparseCrossingsApplyModifiersWithAndWithoutPassingThroughCenter() = withEditor { editor, _ ->
        gesture("か", listOf(-1 to 0, 1 to 0))
        awaitText(editor, "げ")
        gesture("か", listOf(-1 to 0, 0 to -1))
        awaitText(editor, "げぐ")
        composition(editor, false)
    }

    @Test fun cancellingOkuriRegistrationKeepsAllTextAsPlainReading() = withEditor { editor, scenario ->
        gesture("ら", listOf(-1 to 0), hold = true)
        gesture("や", listOf(0 to 1), hold = true)
        key("単語登録：りy", exact = false)
        tap("取消")
        awaitText(editor, "りよ")
        composition(editor, true)
        tap("あ")
        awaitText(editor, "りよあ")
        composition(editor, true)
        tap("変換")
        key("単語登録：りよあ", exact = false)
        tap("取消")
        awaitText(editor, "りよあ")
        assertNoAction(scenario)
    }

    @Test fun cancellingHeldOutboundFlickLeavesTheEditorReadyForTheNextTap() = withEditor { editor, _ ->
        gesture("か", listOf(0 to -1), hold = true, cancel = true)
        awaitText(editor, "")
        composition(editor, false)
        tap("か")
        awaitText(editor, "か")
        composition(editor, false)
    }

    @Test fun movingToAnOutboundDirectionRestartsTheHoldTimer() = withEditor { editor, _ ->
        // 350ミリ秒の期限をまたいでも、移動先の「く」を選んでから離すまでは約220ミリ秒です。
        gesture("か", listOf(0 to -1, 0 to -1), stepMillis = 220)
        awaitText(editor, "く")
        composition(editor, false)
    }

    @Test fun geometrySlidersCanBeHiddenWithoutCommittingReading() = withEditor { editor, scenario ->
        fun openAdjustment(guideScreenshot: String? = "layout-switch-guide") {
            gesture("QWERTYへ切替", listOf(0 to -1), hold = true, captureHeld = guideScreenshot)
            key("サイズ・位置を調整")
        }
        try {
            // 前回の試験が途中終了しても、公開操作で標準形状から始めます。
            openAdjustment()
            tap("サイズ・位置を標準に戻す")
            tap("調整を閉じる")
            tap("⇧")
            tap("か")
            awaitText(editor, "か")
            composition(editor, true)
            val before = Rect().also(key("か")::getBoundsInScreen)
            val originalBottom = Rect().also(key("わ")::getBoundsInScreen).bottom
            capture("geometry-initial")
            fun setSlider(label: String, fraction: Float) {
                val node = key(label)
                val range = checkNotNull(node.rangeInfo)
                val arguments = Bundle().apply {
                    putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE,
                        range.min + (range.max - range.min) * fraction)
                }
                assertTrue(node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, arguments))
                device.waitForIdle()
            }
            openAdjustment()
            device.waitForIdle()
            val openedBottom = Rect().also(key("わ")::getBoundsInScreen).bottom
            capture("geometry-opened")
            setSlider("10キーの幅", 0f)
            setSlider("10キーの左右位置", 1f)
            setSlider("10キーの高さ", 0f)
            val after = Rect().also(key("か")::getBoundsInScreen)
            assertTrue("幅を狭めてもキー幅が変わりません", after.width() < before.width())
            assertTrue("右寄せしても位置が変わりません", after.left > before.left)
            val bottomBeforeMargin = Rect().also(key("わ")::getBoundsInScreen).bottom
            capture("geometry-resized")
            assertEquals("高さを下げるとキーボードの下端が移動しました（調整開始直後: $openedBottom）", originalBottom, bottomBeforeMargin)
            setSlider("10キーの下の余白", .25f)
            val bottomAfterMargin = Rect().also(key("わ")::getBoundsInScreen).bottom
            assertTrue("下の余白を増やしてもキー位置が変わりません", bottomAfterMargin < bottomBeforeMargin)
            tap("調整を閉じる")
            assertEquals("調整を閉じると下端が移動しました", bottomAfterMargin,
                Rect().also(key("わ")::getBoundsInScreen).bottom)
            awaitText(editor, "か")
            composition(editor, true)
            tap("か")
            awaitText(editor, "かか")
            openAdjustment()
            tap("サイズ・位置を標準に戻す")
            tap("調整を閉じる")
            awaitText(editor, "かか")
            composition(editor, true)
            assertNoAction(scenario)
        } catch (error: Throwable) {
            // 入力欄を閉じる前に、元の失敗を記録して標準形状と閉じた状態に戻します。
            runCatching { capture("geometry-failure") }.onFailure(error::addSuppressed)
            runCatching { openAdjustment(guideScreenshot = null) }.onFailure(error::addSuppressed)
            runCatching { tap("サイズ・位置を標準に戻す") }.onFailure(error::addSuppressed)
            runCatching { tap("調整を閉じる") }.onFailure(error::addSuppressed)
            throw error
        }
    }

    @Test fun paletteInsertsEmojiSequencesIntoTheSameReading() = withEditor { editor, scenario ->
        tap("⇧")
        tap("か")
        tap("記号")
        key("記号・絵文字")
        val tabs = automation.windows.asSequence().mapNotNull { it.root }
            .flatMap { descendants(it).asSequence() }
            .first { it.className?.toString() == "android.widget.HorizontalScrollView" }
        repeat(2) { tabs.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD); device.waitForIdle() }
        tap("顔・人")
        tap("笑顔")
        awaitText(editor, "か😀")
        tap("考える顔")
        awaitText(editor, "か😀🤔")
        composition(editor, true)
        tap("記号・絵文字を閉じる")
        gesture("ア", listOf(0 to -1))
        awaitText(editor, "カ😀🤔")
        composition(editor, false)
        assertNoAction(scenario)
    }

    @Test fun flickGuideIsCenteredOnItsSourceIncludingEdgeKeys() {
        try {
            // 境界の太い外周線が選択セルの塗りを隠すため、通常タップ・フリックで位置を測ります。
            configureOperation(holdMillis = null, operation = "通常タップ・フリック")
            withEditor { editor, _ ->
                val night = editor.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
                val fill = if (night) 0xff475d78.toInt() else 0xffc7d8ed.toInt()
                for (label in listOf("か", "ア", "わ")) assertFlickGuideCentered(label, fill)
                awaitText(editor, "")
                composition(editor, false)
            }
        } finally { configureOperation(holdMillis = 350) }
    }

    private fun assertFlickGuideCentered(label: String, fill: Int) {
        device.waitForIdle()
        val source = Rect().also(key(label)::getBoundsInScreen)
        val idle = checkNotNull(automation.takeScreenshot()) { "接触前の画面を取得できません: $label" }
        val width = idle.width
        val height = idle.height
        val before = IntArray(width * height)
        try { idle.getPixels(before, 0, width, 0, 0, width, height) } finally { idle.recycle() }
        val pixels = IntArray(before.size)
        val guide = Rect()
        val down = SystemClock.uptimeMillis()
        fun inject(action: Int) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                source.exactCenterX(), source.exactCenterY(), 0).apply { this.source = InputDevice.SOURCE_TOUCHSCREEN }
            try { assertTrue(automation.injectInputEvent(event, true)) } finally { event.recycle() }
        }
        inject(MotionEvent.ACTION_DOWN)
        try {
            awaitUi("画面上にガイドの選択セルがありません: $label, 元キー=$source") {
                val frame = automation.takeScreenshot() ?: return@awaitUi false
                try {
                    frame.getPixels(pixels, 0, width, 0, 0, width, height)
                } finally { frame.recycle() }
                // 操作を受け付けない子窓の選択セルを、接触後に塗りが現れた画素から測ります。
                for (index in pixels.indices) {
                    if (pixels[index] != fill || before[index] == fill) continue
                    val x = index % width
                    val y = index / width
                    guide.union(x, y, x + 1, y + 1)
                }
                !guide.isEmpty
            }
            val bounds = "$label, 元キー=$source, 選択セルの塗り=$guide"
            assertEquals("ガイドの左右位置が元キーからずれています: $bounds", source.exactCenterX(), guide.exactCenterX(), 1f)
            assertEquals("ガイドの上下位置が元キーからずれています: $bounds", source.exactCenterY(), guide.exactCenterY(), 1f)
        } catch (error: Throwable) {
            runCatching { capture("guide-$label") }.onFailure(error::addSuppressed)
            throw error
        } finally { inject(MotionEvent.ACTION_CANCEL) }
    }

    @Test fun keyboardAndPaletteFollowSystemNightMode() {
        fun night(enabled: Boolean) {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(
                automation.executeShellCommand("cmd uimode night ${if (enabled) "yes" else "no"}")
            ).use { it.readBytes() }
            device.waitForIdle()
        }
        fun lightness(vararg labels: String): List<Float> {
            device.waitForIdle()
            val bounds = labels.map { label -> Rect().also(key(label)::getBoundsInScreen) }
            val bitmap = checkNotNull(automation.takeScreenshot()) { "配色を確認する画面を取得できません" }
            return bounds.map { box ->
                android.graphics.Color.luminance(bitmap.getPixel(box.left + box.width() / 5, box.top + box.height() / 5))
            }
        }
        val colors = mutableListOf<List<Float>>()
        try {
            for (dark in listOf(false, true)) {
                night(dark)
                withEditor { _, _ ->
                    val keyboard = lightness("か", "ABC")
                    assertTrue("文字キーが機能キーより明るくありません", keyboard[0] > keyboard[1])
                    capture(if (dark) "keyboard-night" else "keyboard-day")
                    tap("記号")
                    colors += keyboard + lightness("記号・絵文字を閉じる")
                    capture(if (dark) "palette-night" else "palette-day")
                    tap("記号・絵文字を閉じる")
                }
            }
            val (dayColors, nightColors) = colors
            listOf("文字キー", "機能キー", "記号パレットを閉じるボタン").forEachIndexed { index, label ->
                assertTrue("夜間モードで${label}が暗くなりません", nightColors[index] < dayColors[index])
            }
        } finally { night(false) }
    }

    @Test fun heldBackspaceRepeatsAndStopsOnRelease() = withEditor { editor, _ ->
        val initial = "か".repeat(16)
        repeat(initial.length) { tap("か") }
        awaitText(editor, initial)
        val imeWindow = AccessibilityWindowInfo.TYPE_INPUT_METHOD
        val backspaceBounds = touchBounds("⌫", imeWindow)
        val marker = "あ"
        val markerBounds = touchBounds(marker, imeWindow)
        fun inject(action: Int, box: Rect, down: Long) {
            MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                box.centerX().toFloat(), box.centerY().toFloat(), 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }.also { try { assertTrue(automation.injectInputEvent(it, true)) } finally { it.recycle() } }
        }
        val down = SystemClock.uptimeMillis()
        inject(MotionEvent.ACTION_DOWN, backspaceBounds, down)
        try {
            // 400msの待機、60msの間隔、解放後の発行停止はTenKeyKeyboardViewTestの仮想時刻で検証します。
            assertTrue("長押しで繰返し削除しません", awaitEditorState(editor, 2_000) {
                editor.text.length <= initial.length - 2
            })
        } finally { inject(MotionEvent.ACTION_UP, backspaceBounds, down) }

        // 指を離す前に受け付けた削除は後から届くため、同じかな面で入力した「あ」が届くまで待ちます。
        var afterMarker = ""
        val delivered = awaitEditorState(editor, UI_TIMEOUT_MS, action = {
            val markerDown = SystemClock.uptimeMillis()
            inject(MotionEvent.ACTION_DOWN, markerBounds, markerDown)
            inject(MotionEvent.ACTION_UP, markerBounds, markerDown)
        }) {
            afterMarker = editor.text.toString()
            afterMarker.endsWith(marker)
        }
        assertTrue("削除後の本文に「あ」がありません（本文は「$afterMarker」です）", delivered)
        val remaining = afterMarker.dropLast(marker.length)
        assertTrue("繰返し削除後の本文が想定範囲外です（本文は「$afterMarker」です）",
            remaining.length in 1..(initial.length - 2) && remaining.all { it == 'か' })
        assertFalse("「あ」の入力後も削除が続きました", awaitEditorState(editor, 500) {
            editor.text.toString() != afterMarker
        })
        assertEquals("「あ」の入力後も削除が続きました", afterMarker, text(editor))
    }

    @Test fun heldReadingSurvivesFaceChangesAndConvertsWithoutSubmitting() = withEditor { editor, scenario ->
        gesture("な", listOf(-1 to 0), hold = true)
        awaitText(editor, "に")
        composition(editor, true)
        cycleFaces()
        awaitText(editor, "に")
        composition(editor, true)
        gesture("は", listOf(0 to 1))
        gesture("わ", listOf(0 to -1))
        awaitText(editor, "にほん")
        tap("変換")
        key("次の候補ページ")
        key("日本", exact = false)
        cycleFaces()
        awaitText(editor, "にほん")
        composition(editor, true)
        key("日本", exact = false)
        tap("確定")
        awaitText(editor, "日本")
        composition(editor, false)
        assertNoAction(scenario)
    }

    @Test fun fullWidthAlphaSpaceUsesIdeographicSpaceAndKeepsConversion() = withEditor { editor, scenario ->
        switchFace("ABC")
        tap("全Ａ")
        tap("abc")
        tap("空白")
        awaitText(editor, "ａ　")
        tap("A")
        tap("空白")
        awaitText(editor, "ａ　 ")
        switchFace("123")
        switchFace("かな")
        tap("⇧")
        gesture("な", listOf(-1 to 0))
        gesture("は", listOf(0 to 1))
        gesture("わ", listOf(0 to -1))
        awaitText(editor, "ａ　 にほん")
        switchFace("ABC")
        tap("全Ａ")
        tap("変換")
        key("日本", exact = false)
        tap("確定")
        awaitText(editor, "ａ　 日本")
        composition(editor, false)
        assertNoAction(scenario)
        // 面と幅は入力欄をまたいで保持されるため、次の試験へ標準状態を戻します。
        tap("A")
        switchFace("123")
        switchFace("かな")
    }

    @Test fun alphabetCharactersRemainLiteralEvenDuringCandidates() = withEditor { editor, scenario ->
        tap("⇧")
        gesture("な", listOf(-1 to 0))
        gesture("は", listOf(0 to 1))
        gesture("わ", listOf(0 to -1))
        tap("変換")
        key("日本", exact = false)
        switchFace("ABC")
        gesture("pqrs", listOf(-1 to 0))
        awaitText(editor, "日本q")
        composition(editor, false)
        gesture("wxyz", listOf(-1 to 0))
        gesture("@", listOf(0 to -1))
        tap("a/A")
        gesture("PQRS", listOf(-1 to 0))
        awaitText(editor, "日本qx/Q")
        tap("A/a")
        switchFace("123")
        switchFace("かな")
        composition(editor, false)
        assertNoAction(scenario)
    }

    @Test fun kindFlickConfirmsKanaAndPreservesEnglish() {
        for ((direction, expected) in listOf((0 to -1) to "APIカ", (1 to 0) to "APIｶ")) {
            withEditor { editor, scenario ->
                tap("⇧")
                switchFace("ABC")
                tap("a/A")
                tap("ABC")
                tap("PQRS")
                gesture("GHI", listOf(0 to -1))
                tap("A/a")
                switchFace("123")
                switchFace("かな")
                tap("か")
                awaitText(editor, "APIか")
                gesture("ア", listOf(direction))
                awaitText(editor, expected)
                composition(editor, false)
                assertNoAction(scenario)
            }
        }
    }

    private fun cycleFaces() { listOf("ABC", "123", "かな").forEach(::switchFace) }

    private fun switchFace(label: String) {
        val next = when (label) {
            "ABC" -> "123"
            "123" -> "かな"
            "かな" -> "ABC"
            else -> error("文字面を切り替えるキーが不明です: $label")
        }
        tap(label)
        touchBounds(next, AccessibilityWindowInfo.TYPE_INPUT_METHOD)
    }

    private fun gesture(label: String, path: List<Pair<Int, Int>>, hold: Boolean = false, cancel: Boolean = false,
        stepMillis: Long = 0, holdMillis: Long = 450, captureHeld: String? = null) {
        if (captureHeld != null || label == "QWERTYへ切替" || label == "10キーへ切替") device.waitForIdle()
        val box = touchBounds(label)
        val context = instrumentation.targetContext
        val density = context.resources.displayMetrics.density
        // 最小のキー高でもフリック開始距離を越えるようにします。
        val distance = maxOf(box.height() * .7f, 32f * density,
            ViewConfiguration.get(context).scaledTouchSlop + 8f * density)
        val down = SystemClock.uptimeMillis()
        var position = 0 to 0
        fun inject(action: Int) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                box.centerX() + position.first * distance, box.centerY() + position.second * distance, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            try { assertTrue(automation.injectInputEvent(event, true)) } finally { event.recycle() }
        }
        inject(MotionEvent.ACTION_DOWN)
        try {
            path.forEach {
                if (stepMillis > 0) SystemClock.sleep(stepMillis)
                position = it
                inject(MotionEvent.ACTION_MOVE)
            }
            if (hold) {
                // フレームワークの移動予測を静止サンプルで収束させてからホールドを測ります。
                repeat(3) {
                    SystemClock.sleep(32)
                    inject(MotionEvent.ACTION_MOVE)
                }
                SystemClock.sleep(holdMillis)
            }
            captureHeld?.let(::capture)
            inject(if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP)
        } catch (error: Throwable) {
            inject(MotionEvent.ACTION_CANCEL)
            throw error
        }
        instrumentation.waitForIdleSync()
        if (cancel) device.waitForIdle()
    }

    private fun assertNoAction(scenario: ActivityScenario<InputTestActivity>) {
        scenario.onActivity { assertEquals("確定で入力先へアクションを送りました", 0, it.editorActionCount) }
    }
    private fun text(editor: EditText): String {
        var value = ""
        instrumentation.runOnMainSync { value = editor.text.toString() }
        return value
    }
    private fun awaitText(editor: EditText, expected: String) = awaitEditorText(editor, expected, UI_TIMEOUT_MS)
    private fun awaitComposedText(editor: EditText, expected: String) {
        var actual = Triple("", -1, -1)
        var selection = -1 to -1
        val reached = awaitEditorState(editor, UI_TIMEOUT_MS) {
            // 本文と範囲を同じメインスレッド処理で取得し、更新途中の値を混ぜません。
            val editable = editor.text
            selection = editor.selectionStart to editor.selectionEnd
            actual = Triple(editable.toString(), BaseInputConnection.getComposingSpanStart(editable),
                BaseInputConnection.getComposingSpanEnd(editable))
            actual == Triple(expected, 0, expected.length)
        }
        assertTrue("本文と未確定範囲が一致しません: 本文一致=${actual.first == expected} " +
            "文字数=${actual.first.length}/${expected.length} 選択範囲=${selection.first}:${selection.second} " +
            "未確定範囲=[${actual.second},${actual.third}) 期待=[0,${expected.length})", reached)
    }
    private fun composition(editor: EditText, expected: Boolean) = assertTrue("未確定範囲が一致しません: $expected",
        awaitEditorState(editor, UI_TIMEOUT_MS) {
            (BaseInputConnection.getComposingSpanStart(editor.text) >= 0) == expected
        },
    )
    private fun descendants(node: AccessibilityNodeInfo): List<AccessibilityNodeInfo> = listOf(node) +
        (0 until node.childCount).flatMap { index -> node.getChild(index)?.let(::descendants).orEmpty() }

    companion object {
        private const val UI_TIMEOUT_MS = 8_000L
        private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
        private val device by lazy { UiDevice.getInstance(instrumentation) }
        private val automation get() = instrumentation.uiAutomation
        private var keyboardSettingsReady = false

        private fun touchBounds(label: String, windowType: Int? = null) = Rect().apply {
            key(label, windowType = windowType, ready = { node ->
                node.getBoundsInScreen(this)
                node.isEnabled && !isEmpty
            })
        }

        private fun tap(label: String, windowType: Int? = null) {
            if (label == "QWERTYへ切替" || label == "10キーへ切替") device.waitForIdle()
            val box = touchBounds(label, windowType)
            assertTrue(device.click(box.centerX(), box.centerY()))
            instrumentation.waitForIdleSync()
            // 同じ位置に次のキーが現れる場合も、入れ替わった面の座標が取れるまで待ちます。
            val nextLabel = when (label) {
                "全Ａ" -> "A"
                "A" -> "全Ａ"
                "a/A" -> "A/a"
                "A/a" -> "a/A"
                "QWERTYへ切替" -> "10キーへ切替"
                "10キーへ切替" -> "QWERTYへ切替"
                else -> null
            }
            nextLabel?.let { touchBounds(it, AccessibilityWindowInfo.TYPE_INPUT_METHOD) }
            when (label) {
                "サイズ・位置を標準に戻す", "調整を閉じる", "記号・絵文字を閉じる", "取消" -> device.waitForIdle()
            }
        }

        private fun withEditor(qwerty: Boolean = false, block: (EditText, ActivityScenario<InputTestActivity>) -> Unit) {
            ActivityScenario.launch<InputTestActivity>(android.content.Intent(instrumentation.targetContext,
                InputTestActivity::class.java).putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true)).use { scenario ->
                lateinit var editor: EditText
                scenario.onActivity { activity ->
                    editor = descendants(activity.window.decorView).filterIsInstance<EditText>()
                        .first { it.hint.toString().startsWith("送信") }
                }
                try {
                    // 設定画面から切り替わった直後でも、SKK が入力欄に接続してから表示を要求します。
                    val manager = editor.context.getSystemService(InputMethodManager::class.java)
                    assertTrue("SKKと入力欄の接続が準備できません", awaitEditorState(
                        editor, UI_TIMEOUT_MS, action = { scenario.onActivity { editor.requestFocus() } },
                    ) {
                        editor.hasWindowFocus() && editor.hasFocus() && manager.isActive(editor) && manager.isAcceptingText
                    })
                    scenario.onActivity { manager.showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT) }
                    val imeWindow = AccessibilityWindowInfo.TYPE_INPUT_METHOD
                    // 送信キーが有効になってから、この入力欄で必要な場合だけ配列を切り替えます。
                    touchBounds("送信", imeWindow)
                    val switchTo = if (qwerty) "QWERTYへ切替" else "10キーへ切替"
                    val switchBack = if (qwerty) "10キーへ切替" else "QWERTYへ切替"
                    val layoutKey = key(switchTo, switchBack, windowType = imeWindow, ready = { node ->
                        node.isEnabled && !Rect().also(node::getBoundsInScreen).isEmpty
                    })
                    if (layoutKey.contentDescription?.toString() == switchTo) tap(switchTo, imeWindow)
                    block(editor, scenario)
                } catch (error: Throwable) {
                    runCatching { capture("failure") }.onFailure(error::addSuppressed)
                    throw error
                }
            }
        }

        private fun capture(name: String) {
            val folder = java.io.File(instrumentation.targetContext.filesDir, "ten-key-ui-polish").apply { mkdirs() }
            saveScreenshot(java.io.File(folder, "$name.png"))
            device.dumpWindowHierarchy(java.io.File(folder, "$name.xml"))
            val descriptor = automation.executeShellCommand("dumpsys window windows")
            android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
                java.io.File(folder, "$name-window.txt").outputStream().use(input::copyTo)
            }
        }

        private fun saveScreenshot(file: java.io.File) {
            val screenshot = automation.takeScreenshot() ?: return
            file.outputStream().use { screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }

        private fun descendants(view: View): List<View> = listOf(view) +
            if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

        // 設定を退避するランナーを経由せずに実行した場合も、配列は一度だけ QWERTY に戻します。
        @JvmStatic
        @AfterClass
        fun restoreQwerty() {
            if (keyboardSettingsReady) withEditor(qwerty = true) { _, _ -> }
        }

        @JvmStatic
        @BeforeClass
        fun configureKeyboardSettings() {
            keyboardSettingsReady = false
            automation.apply {
                serviceInfo = serviceInfo.apply {
                    flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                }
            }
            enableTouchKeysThroughSettings(instrumentation)
            configureOperation(holdMillis = 350)
            keyboardSettingsReady = true
        }

        private fun configureOperation(holdMillis: Int?, operation: String = "ホールド＋往復") {
            device.executeShellCommand("am start -W -a android.intent.action.VIEW -f 0x14000000 -n se.haya.skk/.SettingsActivity")
            device.waitForIdle()
            if (!device.findObject(UiSelector().text("画面キーボード")).waitForExists(1_000)) {
                UiScrollable(UiSelector().scrollable(true)).scrollIntoView(UiSelector().text("画面キーボード"))
            }
            assertTrue(device.findObject(UiSelector().text("画面キーボード")).click())
            assertTrue(device.findObject(UiSelector().text("10キーの操作")).click())
            assertTrue(device.findObject(UiSelector().text("操作方式")).click())
            assertTrue(device.findObject(UiSelector().text(operation)).click())
            holdMillis?.let(::setHoldMillis)
            assertTrue(device.findObject(UiSelector().text("保存").className("android.widget.Button")).click())
            device.waitForIdle()
            assertTrue("設定の保存が完了しません", device.wait(
                Until.hasObject(By.pkg("se.haya.skk").text("10キーの大きさと位置")), UI_TIMEOUT_MS,
            ))
        }

        private fun setHoldMillis(millis: Int) {
            fun seek(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
                if (node.className?.toString() == "android.widget.SeekBar") return node
                for (index in 0 until node.childCount) node.getChild(index)?.let { child ->
                    seek(child)?.let { return it }
                }
                return null
            }
            var row = key("ホールド判定")
            var slider: AccessibilityNodeInfo? = null
            repeat(6) {
                if (slider == null) slider = seek(row)
                if (slider == null) row = checkNotNull(row.parent)
            }
            val control = checkNotNull(slider)
            val range = checkNotNull(control.rangeInfo)
            val progress = range.min + (range.max - range.min) * (millis - 100) / 900f
            val args = Bundle().apply {
                putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, progress)
            }
            if (kotlin.math.abs(range.current - progress) >= .5f) {
                assertTrue("ホールド判定を変更できません: ${range.current} -> $progress", control.performAction(
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, args))
            }
            device.waitForIdle()
            key("$millis ms")
        }

        private fun key(vararg labels: String, exact: Boolean = true, windowType: Int? = null,
            ready: ((AccessibilityNodeInfo) -> Boolean)? = null, timeoutMessage: (() -> String)? = null): AccessibilityNodeInfo {
            var result: AccessibilityNodeInfo? = null
            awaitUi("IMEに「${labels.joinToString("」「")}」がありません", timeoutMessage) {
                result = automation.windows.asSequence().filter { windowType == null || it.type == windowType }
                    .mapNotNull { it.root }
                    .filter { it.packageName?.toString() == "se.haya.skk" }
                    .flatMap { root -> labels.asSequence().flatMap { label ->
                        root.findAccessibilityNodeInfosByText(label).asSequence().filter { node ->
                            fun matchesLabel() = node.isVisibleToUser && sequenceOf(node.text, node.contentDescription).any {
                                if (exact) it?.toString() == label else it?.toString()?.startsWith(label) == true
                            }
                            matchesLabel() && (ready == null || (node.refresh() && matchesLabel() && ready(node)))
                        }
                    } }
                    .firstOrNull()
                result != null
            }
            return checkNotNull(result)
        }

        private fun awaitUi(message: String, timeoutMessage: (() -> String)? = null, condition: () -> Boolean) {
            check(device.wait(Condition<UiDevice, Boolean> { condition() }, UI_TIMEOUT_MS)) {
                timeoutMessage?.invoke() ?: message
            }
        }
    }
}
