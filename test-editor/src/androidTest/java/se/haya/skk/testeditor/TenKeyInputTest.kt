package se.haya.skk.testeditor

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiScrollable
import androidx.test.uiautomator.UiSelector
import androidx.test.uiautomator.Until
import java.io.File
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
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
    @Test fun directKanaPredictionCanReplaceReadingOrBeIgnored() = withExtendedPredictionThroughSettings(instrumentation) {
        for (choose in listOf(true, false)) withEditor { editor, _ ->
            tap("あ")
            gesture("は", listOf(0 to -1))
            tap("小゛゜")
            tap("小゛゜")
            awaitText(editor, "あぷ")
            key("アプリ")
            if (choose) {
                tap("アプリ")
                awaitText(editor, "アプリ")
                composition(editor, false)
                tap("あ")
                awaitText(editor, "アプリあ")
            } else {
                tap("あ")
                awaitText(editor, "あぷあ")
            }
        }
    }

    @Test fun savedHoldTimeAppliesToTouchInputInTheNextEditor() {
        try {
            configureOperation(holdMillis = 100)
            withEditor { editor, _ ->
                gesture("か", emptyList(), hold = true, holdMillis = 150, settleMotion = false)
                awaitText(editor, "か")
                composition(editor, true)
            }
        } finally { configureOperation(holdMillis = 350) }
    }

    @Test fun selectedTextDeletesExactlyAndRepeatContinuesFromCollapsedCursor() = withEditor { editor, scenario ->
        val url = "https://example.invalid/path?q=test"
        for (reversed in listOf(false, true)) {
            scenario.onActivity {
                editor.setText(url)
                editor.setSelection(if (reversed) url.length else 0, if (reversed) 0 else url.length)
            }
            tap("⌫")
            awaitText(editor, "")
        }
        scenario.onActivity {
            editor.setText("abcd$url")
            editor.setSelection(4, editor.length())
        }
        val bounds = touchBounds("⌫", AccessibilityWindowInfo.TYPE_INPUT_METHOD)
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
        awaitEditorReady(editor, UI_TIMEOUT_MS)
        key("入力面切替", ready = { it.stateDescription == "英字面" })
        key("abc")
        key("⇧", ready = { !it.isEnabled })
        tap("⌫")
        awaitText(editor, "")
        composition(editor, false)
    }

    @Test fun confirmCommitsReadingWithoutChoosingPrediction() = withExtendedPredictionThroughSettings(instrumentation) {
        withEditor { editor, scenario ->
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
    }

    @Test fun extendedRightFlickOpensSettingsFromBothLayouts() {
        try {
            for (qwerty in listOf(false, true)) {
                withEditor { editor, _ ->
                    if (qwerty) tap("QWERTYへ切替")
                    val label = if (qwerty) "10キーへ切替" else "QWERTYへ切替"
                    gesture(label, listOf(2 to 0), hold = true, useKeyWidth = true,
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
        tap("文字種切替")
        tap("QWERTYへ切替")
        key("10キーへ切替")
        awaitText(editor, "か")
        composition(editor, true)
        tap("k")
        tap("i")
        awaitText(editor, "かき")
        tap("10キーへ切替")
        key("文字種切替", ready = { it.stateDescription == "全角" })
        key("abc")
        tap("文字種切替")
        switchFace("123")
        switchFace("かな")
        tap("確定")
        awaitText(editor, "かき")
        composition(editor, false)
        tap("⇧")
        tap("か")
        tap("⇧")
        gesture("か", listOf(0 to -1))
        fun tenKeyAnchor() = Rect().also(key("入力面切替", windowType = AccessibilityWindowInfo.TYPE_INPUT_METHOD)::getBoundsInScreen)
        val candidate = Rect().also(key("書く")::getBoundsInScreen)
        val before = tenKeyAnchor()
        tap("QWERTYへ切替")
        awaitCandidateWindow("書く")
        tap("10キーへ切替")
        awaitComposedText(editor, "かきかく", start = "かき".length)
        awaitCandidateWindow("書く")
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
            gesture("QWERTYへ切替", listOf(1 to 0), useKeyWidth = true)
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

    @Test fun ordinaryNumberFaceSelectsSymbolsByUpwardDistance() = withEditor { editor, _ ->
        switchFace("ABC")
        switchFace("123")
        gesture("-", listOf(0 to -2), useKeyHeight = true, hold = true, holdMillis = 60,
            cancel = true, captureHeld = "number-up-second-level")
        var expected = ""
        for ((label, symbols) in listOf("-" to listOf("+", "/", "="), "." to listOf(",", ":", "%"))) {
            symbols.forEachIndexed { index, symbol ->
                gesture(label, listOf(0 to -(index + 1)), useKeyHeight = true)
                expected += symbol
                awaitText(editor, expected)
            }
        }
        gesture("0", listOf(0 to -1), useKeyHeight = true)
        assertEquals(expected, text(editor))
        switchFace("かな")
    }

    @Test fun phoneFaceInputsMinusAndPlus() = withEditor { editor, scenario ->
        try {
            scenario.onActivity { activity ->
                editor.setText("")
                editor.inputType = InputType.TYPE_CLASS_PHONE
                val manager = activity.getSystemService(InputMethodManager::class.java)
                manager.restartInput(editor)
                manager.showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
            }
            awaitEditorReady(editor, UI_TIMEOUT_MS)
            tap("-")
            awaitText(editor, "-")
            tap("+")
            awaitText(editor, "-+")
        } finally {
            scenario.onActivity { activity ->
                editor.inputType = InputType.TYPE_CLASS_TEXT
                activity.getSystemService(InputMethodManager::class.java).restartInput(editor)
            }
        }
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
            awaitEditorReady(editor, UI_TIMEOUT_MS)
        }
        // 通常欄の全角英字面を、特殊な欄の初期面で上書きしないことを調べます。
        switchFace("ABC")
        tap("文字種切替")
        try {
            for (type in listOf(
                InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED,
                InputType.TYPE_CLASS_PHONE,
                InputType.TYPE_CLASS_DATETIME,
            )) {
                inputType(type)
                key("入力面切替", ready = { it.stateDescription == "数字面" })
                key("文字種切替", ready = { it.stateDescription == "半角" })
                tap("1")
                awaitText(editor, "1")
                composition(editor, false)
            }
            for (variation in listOf(
                InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
                InputType.TYPE_TEXT_VARIATION_URI,
            )) {
                inputType(InputType.TYPE_CLASS_TEXT or variation)
                key("入力面切替", ready = { it.stateDescription == "英字面" })
                key("abc")
                key("文字種切替", ready = { it.stateDescription == "半角" })
            }
            for (variation in listOf(InputType.TYPE_TEXT_VARIATION_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)) {
                inputType(InputType.TYPE_CLASS_TEXT or variation)
                key("入力面切替", ready = { it.stateDescription == "英字面" })
                key("abc")
                key("文字種切替", ready = { it.stateDescription == "半角" })
                key("⇧", ready = { !it.isEnabled }, timeoutMessage = { "保護入力に切り替わった後もシフトが有効です" })
            }
            inputType(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD)
            key("入力面切替", ready = { it.stateDescription == "数字面" })
            key("文字種切替", ready = { it.stateDescription == "半角" })
            key("⇧", ready = { !it.isEnabled }, timeoutMessage = { "数値パスワード欄でシフトが有効です" })
            capture("numeric-password-initial-face")
            inputType(InputType.TYPE_CLASS_TEXT)
            key("入力面切替", ready = { it.stateDescription == "英字面" })
            key("文字種切替", ready = { it.stateDescription == "全角" })
            capture("restored-ordinary-face")
        } finally {
            inputType(InputType.TYPE_CLASS_TEXT)
            key("文字種切替", ready = { it.stateDescription == "全角" })
            tap("文字種切替")
            switchFace("123")
            switchFace("かな")
        }
    }

    @Test fun qwertyReturnsAfterNumericFieldsAndAsciiFieldsProduceLiteralText() = withEditor(qwerty = true) { editor, scenario ->
        fun start(type: Int, options: Int = 0) {
            scenario.onActivity { activity ->
                editor.setText("")
                editor.inputType = type
                editor.imeOptions = options
                val manager = activity.getSystemService(InputMethodManager::class.java)
                manager.restartInput(editor)
                manager.showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
            }
            awaitEditorReady(editor, UI_TIMEOUT_MS)
        }
        try {
            start(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED or InputType.TYPE_NUMBER_FLAG_DECIMAL)
            key("QWERTYへ切替")
            key("文字種切替", ready = { it.stateDescription == "半角" })
            tap("1")
            awaitText(editor, "1")
            composition(editor, false)
            start(InputType.TYPE_CLASS_TEXT)
            key("10キーへ切替")
            for ((type, options) in listOf(
                (InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS) to 0,
                (InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS) to 0,
                (InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI) to 0,
                InputType.TYPE_CLASS_TEXT to android.view.inputmethod.EditorInfo.IME_FLAG_FORCE_ASCII,
            )) {
                start(type, options)
                key("10キーへ切替")
                tap("k")
                tap("a")
                awaitText(editor, "ka")
                composition(editor, false)
            }
        } finally {
            start(InputType.TYPE_CLASS_TEXT)
            key("10キーへ切替")
            tap("10キーへ切替")
        }
    }

    @Test fun longShiftPressRemembersEachFaceWithoutStartingAnEmptyReading() = withEditor { editor, _ ->
        fun face(next: String) {
            repeat(3) {
                val current = when (key("入力面切替").stateDescription?.toString()) {
                    "かな面" -> "ABC"
                    "英字面" -> "123"
                    "数字面" -> "かな"
                    else -> error("文字面の状態が不明です")
                }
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

    @Test fun candidateAnnotationPreservesKeyboardAndEditorGeometry() = withExtendedPredictionThroughSettings(instrumentation, block = ::checkCandidateAnnotationGeometry)

    private fun checkCandidateAnnotationGeometry() = withEditor { editor, scenario ->
        gesture("た", listOf(1 to 0), hold = true)
        // ホールドで読み入力に入ったことを、入力先の本文と未確定範囲で待ちます。
        awaitComposedText(editor, "て")
        gesture("さ", listOf(0 to -1))
        gesture("た", listOf(0 to 1))
        awaitComposedText(editor, "てすと")
        val prediction = key("候補1", timeoutMessage = {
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
        awaitConversionCandidate("候補1", prediction)
        capture("candidate-outlines-conversion")
        val keyboardBefore = Rect().also(key("入力面切替")::getBoundsInScreen)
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
        val bounds = touchBounds("候補1")
        val down = SystemClock.uptimeMillis()
        fun inject(action: Int) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                bounds.exactCenterX(), bounds.exactCenterY(), 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            try { assertTrue(automation.injectInputEvent(event, true)) } finally { event.recycle() }
        }
        inject(MotionEvent.ACTION_DOWN)
        try { key("注釈1") } finally { inject(MotionEvent.ACTION_UP) }
        key("注釈1")
        capture("candidate-outlines-annotation")
        assertEquals(imeBefore, imeBounds())
        val editorAfter = Rect()
        scenario.onActivity { editor.getGlobalVisibleRect(editorAfter) }
        assertEquals(editorBefore, editorAfter)
        awaitText(editor, "てすと")
        composition(editor, true)
        automation.injectAnnotationBack()
        awaitAnnotationClosed()
        key("候補1")
        awaitText(editor, "てすと")
        composition(editor, true)
        assertEquals(keyboardBefore, Rect().also(key("入力面切替")::getBoundsInScreen))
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

    @Test fun outsideAnnotationTouchPassesTheFirstTapHoldAndFlick() = withExtendedPredictionThroughSettings(instrumentation) {
        repeat(3) { operation -> withEditor { editor, _ ->
            gesture("た", listOf(1 to 0), hold = true)
            awaitComposedText(editor, "て")
            gesture("さ", listOf(0 to -1))
            awaitComposedText(editor, "てす")
            gesture("た", listOf(0 to 1))
            awaitComposedText(editor, "てすと")
            val prediction = key("候補1")
            tap("変換")
            val bounds = Rect().also(awaitConversionCandidate("候補1", prediction)::getBoundsInScreen)
            val down = SystemClock.uptimeMillis()
            fun inject(action: Int) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    bounds.exactCenterX(), bounds.exactCenterY(), 0).apply {
                    source = InputDevice.SOURCE_TOUCHSCREEN
                }
                try { assertTrue(automation.injectInputEvent(event, true)) } finally { event.recycle() }
            }
            inject(MotionEvent.ACTION_DOWN)
            try { key("注釈1") } finally { inject(MotionEvent.ACTION_UP) }
            key("注釈1")
            if (operation == 0) capture("annotation-text-only")
            when (operation) {
                0 -> tap("あ")
                1 -> gesture("あ", emptyList(), hold = true)
                else -> gesture("か", listOf(0 to -1))
            }
            if (operation == 1) {
                awaitComposedText(editor, "候補1あ", start = "候補1".length)
            } else {
                awaitText(editor, if (operation == 2) "候補1く" else "候補1あ")
                composition(editor, false)
            }
            awaitAnnotationClosed()
        } }
    }

    private fun awaitConversionCandidate(label: String, prediction: AccessibilityNodeInfo): AccessibilityNodeInfo {
        // 予測と通常変換に同じ表記があるため、予測の項目が差し替わってから新しい座標を取得します。
        return key(label, ready = { node ->
            node != prediction && !prediction.refresh() && node.isClickable &&
                !Rect().also(node::getBoundsInScreen).isEmpty
        }, timeoutMessage = { "予測から通常変換へ遷移した後の候補「$label」が操作可能になる" })
    }

    private fun awaitAnnotationClosed() = awaitUi("操作後に注釈「注釈1」が閉じる") {
        automation.windows.mapNotNull { it.root }.none { root ->
            root.findAccessibilityNodeInfosByText("注釈1").any { it.isVisibleToUser }
        }
    }

    private fun awaitCandidateWindow(label: String) =
        awaitUi("候補窓の内容に「$label」が引き継がれる") {
            // API 30 では配列変更後、窓は公開済みでも候補ノードに変更前の座標が残ります。
            automation.windows.any { window ->
                val root = window.root
                val bounds = Rect().also(window::getBoundsInScreen)
                window.title?.toString() == "SKK 候補" && !bounds.isEmpty &&
                    root?.packageName?.toString() == "se.haya.skk" &&
                    root.findAccessibilityNodeInfosByText(label).any { it.hasKeyLabel(label, true) }
            }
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
        cancelRegistration("りy")
        awaitText(editor, "りよ")
        composition(editor, true)
        tap("あ")
        awaitText(editor, "りよあ")
        composition(editor, true)
        tap("変換")
        cancelRegistration("りよあ")
        awaitText(editor, "りよあ")
        assertNoAction(scenario)
    }

    private fun cancelRegistration(reading: String) {
        val expectedTitle = "単語登録：$reading"
        val position = device.awaitUiStep(UI_TIMEOUT_MS, "単語登録モーダル",
            "「$expectedTitle」の取消ボタンが操作可能になる", observe = ::registrationObservation) {
            it.title == expectedTitle && it.cancelBounds?.isEmpty == false
        }
        val cancel = checkNotNull(position.cancelBounds)
        assertTrue("「$expectedTitle」の取消ボタンをタップできません: $cancel",
            device.click(cancel.centerX(), cancel.centerY()))
        device.awaitUiStep(UI_TIMEOUT_MS, "単語登録モーダル", "「$expectedTitle」の取消後に登録モーダルが閉じる",
            observe = ::registrationObservation) { !it.visible }
    }

    private data class RegistrationObservation(val visible: Boolean, val title: String?, val cancelBounds: Rect?) {
        override fun toString() = "モーダル表示=$visible、見出し=$title、操作可能な取消ボタンの座標=$cancelBounds、" +
            "窓=${automation.windowObservation()}"
    }

    private fun registrationObservation(): RegistrationObservation {
        val modal = registrationModal()
        val title = modal?.findAccessibilityNodeInfosByViewId("se.haya.skk:id/registration_title")
            ?.firstOrNull { it.isVisibleToUser }?.text?.toString()
        val cancel = modal?.findAccessibilityNodeInfosByViewId("se.haya.skk:id/registration_cancel")
            ?.firstOrNull { it.isVisibleToUser && it.isEnabled && it.isClickable }
            ?.let { Rect().also(it::getBoundsInScreen) }
        return RegistrationObservation(modal != null, title, cancel)
    }

    private fun registrationModal(): AccessibilityNodeInfo? {
        val configurator = Configurator.getInstance()
        val idleTimeout = configurator.waitForIdleTimeout
        // API 30 で古い窓キャッシュを更新するため UI Automator を使います。
        // 窓取得に付随するアイドル待機を省き、モーダルの状態は手順の期限内で観測します。
        configurator.setWaitForIdleTimeout(0)
        return try {
            device.windowRoots.firstOrNull {
                it.isVisibleToUser && it.packageName?.toString() == "se.haya.skk" &&
                    it.contentDescription?.toString() == "単語登録モーダル"
            }
        } finally {
            configurator.setWaitForIdleTimeout(idleTimeout)
        }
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
        val imeWindow = AccessibilityWindowInfo.TYPE_INPUT_METHOD
        fun openAdjustment(guideScreenshot: String? = "layout-switch-guide") {
            gesture("QWERTYへ切替", listOf(0 to -1), hold = true, captureHeld = guideScreenshot)
            key("サイズ・位置を調整")
        }
        fun restoreGeometry() {
            val previous = key("10キーの幅")
            tap("サイズ・位置を標準に戻す")
            key("10キーの幅", ready = { node ->
                node != previous && !previous.refresh() && node.rangeInfo?.let { it.current == it.max } == true
            }, timeoutMessage = { "幅の調整が標準値で再表示される" })
        }
        try {
            // 前回の試験が途中終了しても、公開操作で標準形状から始めます。
            openAdjustment()
            restoreGeometry()
            tap("調整を閉じる")
            tap("⇧")
            tap("か", imeWindow)
            awaitText(editor, "か")
            composition(editor, true)
            val before = touchBounds("か", imeWindow)
            val originalBottom = touchBounds("わ", imeWindow).bottom
            capture("geometry-initial")
            fun setSlider(label: String, fraction: Float) {
                val node = key(label)
                val range = checkNotNull(node.rangeInfo)
                val progress = range.min + (range.max - range.min) * fraction
                val arguments = Bundle().apply {
                    putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, progress)
                }
                assertTrue("「$label」の調整を配送できません: ${range.current} → $progress",
                    node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, arguments))
                var observed: Float? = null
                key(label, ready = { slider ->
                    observed = slider.rangeInfo?.current
                    observed?.let { kotlin.math.abs(it - progress) < 1f } == true
                }, timeoutMessage = { "「$label」の値=$progress、最終観測=$observed" })
            }
            openAdjustment()
            val openedBottom = awaitGeometryKey("わ", "調整を開いた後も下端が $originalBottom") {
                it.bottom == originalBottom
            }.bottom
            capture("geometry-opened")
            setSlider("10キーの幅", 0f)
            setSlider("10キーの左右位置", 1f)
            setSlider("10キーの高さ", 0f)
            awaitGeometryKey("か", "幅が ${before.width()} 未満になり、左端が ${before.left} より右に移動") {
                it.width() < before.width() && it.left > before.left
            }
            val bottomBeforeMargin = touchBounds("わ", imeWindow).bottom
            capture("geometry-resized")
            assertEquals("高さを下げるとキーボードの下端が移動しました（調整開始直後: $openedBottom）", originalBottom, bottomBeforeMargin)
            setSlider("10キーの下の余白", .25f)
            val bottomAfterMargin = awaitGeometryKey("わ", "下の余白を増やすと下端が $bottomBeforeMargin より上へ移動") {
                it.bottom < bottomBeforeMargin
            }.bottom
            tap("調整を閉じる")
            awaitGeometryKey("わ", "調整を閉じても下端が $bottomAfterMargin") { it.bottom == bottomAfterMargin }
            awaitText(editor, "か")
            composition(editor, true)
            tap("か", imeWindow)
            awaitText(editor, "かか")
            openAdjustment()
            restoreGeometry()
            tap("調整を閉じる")
            awaitText(editor, "かか")
            composition(editor, true)
            assertNoAction(scenario)
        } catch (error: Throwable) {
            // 入力欄を閉じる前に、元の失敗を記録して標準形状と閉じた状態に戻します。
            runCatching { capture("geometry-failure") }.onFailure(error::addSuppressed)
            runCatching { openAdjustment(guideScreenshot = null) }.onFailure(error::addSuppressed)
            runCatching { restoreGeometry() }.onFailure(error::addSuppressed)
            runCatching { tap("調整を閉じる") }.onFailure(error::addSuppressed)
            throw error
        }
    }

    private fun awaitGeometryKey(label: String, expected: String, condition: (Rect) -> Boolean): Rect {
        var last = Rect()
        key(label, windowType = AccessibilityWindowInfo.TYPE_INPUT_METHOD, ready = { node ->
            last = Rect().also(node::getBoundsInScreen)
            node.className?.toString() == "android.widget.Button" && node.isEnabled && !last.isEmpty && condition(last)
        }, timeoutMessage = { "$expected、最終観測=$last" })
        return last
    }

    @Test fun paletteInsertsEmojiSequencesIntoTheSameReading() = withEditor { editor, scenario ->
        tap("⇧")
        tap("か")
        awaitComposedText(editor, "か")
        tap("記号")
        key("記号・絵文字")
        val category = By.pkg("se.haya.skk").text("顔・人").enabled(true)
        if (!device.hasObject(category)) {
            val tabs = device.wait(Until.findObject(By.pkg("se.haya.skk").clazz("android.widget.HorizontalScrollView")),
                UI_TIMEOUT_MS) ?: throw AssertionError("記号・絵文字の分類タブがありません")
            checkNotNull(tabs.scrollUntil(Direction.RIGHT, Until.findObject(category))) {
                "記号・絵文字の分類タブを「顔・人」まで移動できません"
            }
        }
        tap("顔・人")
        tap("笑顔")
        awaitText(editor, "か😀")
        tap("考える顔")
        awaitText(editor, "か😀🤔")
        composition(editor, true)
        tap("記号・絵文字を閉じる")
        tap("読みの変換確定")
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
                for (label in listOf("か", "文字種切替", "わ")) assertFlickGuideCentered(label, fill)
                awaitText(editor, "")
                composition(editor, false)
            }
        } finally { configureOperation(holdMillis = 350) }
    }

    private fun assertFlickGuideCentered(label: String, fill: Int) {
        val source = touchBounds(label, AccessibilityWindowInfo.TYPE_INPUT_METHOD)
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
        }
        fun lightness(dark: Boolean, vararg labels: String): List<Float> {
            val bounds = labels.map { touchBounds(it) }
            return device.awaitUiStep(UI_TIMEOUT_MS, "配色の描画", "キー=${labels.toList()}、夜間=$dark",
                observe = {
                    automation.takeScreenshot()?.let { bitmap ->
                        try {
                            bounds.map { box ->
                                android.graphics.Color.luminance(
                                    bitmap.getPixel(box.left + box.width() / 5, box.top + box.height() / 5))
                            }
                        } finally {
                            bitmap.recycle()
                        }
                    }
                }) { values -> values != null && values.all { (it < .5f) == dark } }
                ?: error("配色を確認する画面を取得できません")
        }
        val colors = mutableListOf<List<Float>>()
        try {
            for (dark in listOf(false, true)) {
                night(dark)
                withEditor { _, _ ->
                    val keyboard = lightness(dark, "か", "入力面切替")
                    assertTrue("文字キーが機能キーより明るくありません", keyboard[0] > keyboard[1])
                    capture(if (dark) "keyboard-night" else "keyboard-day")
                    tap("⇧")
                    tap("は")
                    key("読みの変換確定")
                    capture(if (dark) "reading-conversion-night" else "reading-conversion-day")
                    tap("読みの変換確定")
                    key("文字種切替")
                    tap("記号")
                    colors += keyboard + lightness(dark, "記号・絵文字を閉じる")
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
        tap("文字種切替")
        tap("abc")
        tap("空白")
        awaitText(editor, "ａ　")
        tap("文字種切替")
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
        tap("文字種切替")
        tap("変換")
        key("日本", exact = false)
        tap("確定")
        awaitText(editor, "ａ　 日本")
        composition(editor, false)
        assertNoAction(scenario)
        // 面と幅は入力欄をまたいで保持されるため、次の試験へ標準状態を戻します。
        tap("文字種切替")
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
        for ((direction, expected) in listOf(emptyList<Pair<Int, Int>>() to "APIカ", listOf(0 to -1) to "APIｶ")) {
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
                gesture("読みの変換確定", direction)
                awaitText(editor, expected)
                composition(editor, false)
                assertNoAction(scenario)
            }
        }
    }

    @Test fun readingConversionKeyTracksReadingAndReturnsToNormal() {
        for (katakana in listOf(false, true)) {
            for (halfWidth in listOf(false, true)) {
                withEditor { editor, _ ->
                    if (katakana) tap("文字種切替")
                    tap("⇧")
                    key("文字種切替", ready = { it.stateDescription == if (katakana) "カタカナ" else "ひらがな" })
                    tap(if (katakana) "ハ" else "は")
                    tap(if (katakana) "ナ" else "な")
                    awaitComposedText(editor, if (katakana) "ハナ" else "はな")
                    val expectedAction = if (katakana) "ひらがな" else "カタカナ"
                    val conversion = key("読みの変換確定", ready = {
                        it.stateDescription == "タップで${expectedAction}に変換して確定、上フリックで半角カタカナに変換して確定"
                    })
                    assertEquals(if (katakana) "かな" else "カナ", conversion.text.toString())
                    gesture("読みの変換確定", listOf(1 to 0))
                    awaitComposedText(editor, if (katakana) "ハナ" else "はな")
                    gesture("読みの変換確定", if (halfWidth) listOf(0 to -1) else emptyList())
                    awaitText(editor, if (halfWidth) "ﾊﾅ" else if (katakana) "はな" else "ハナ")
                    composition(editor, false)
                    key("文字種切替", ready = { it.stateDescription == if (katakana) "カタカナ" else "ひらがな" })
                    if (katakana) tap("文字種切替")
                }
            }
        }
    }

    @Test fun readingConversionKeyWorksDuringCandidateSelection() = withEditor { editor, _ ->
        tap("⇧")
        gesture("な", listOf(-1 to 0))
        gesture("は", listOf(0 to 1))
        gesture("わ", listOf(0 to -1))
        awaitComposedText(editor, "にほん")
        tap("変換")
        key("日本", exact = false)
        tap("読みの変換確定")
        awaitText(editor, "ニホン")
        composition(editor, false)
        key("文字種切替", ready = { it.stateDescription == "ひらがな" })
    }

    @Test fun modeKeysShowCurrentChoices() = withEditor { _, _ ->
        fun label(name: String, state: String, expected: String) {
            assertEquals(expected, key(name, ready = { it.stateDescription == state }).text.toString())
        }
        label("入力面切替", "かな面", "あ A 1")
        label("文字種切替", "ひらがな", "あ ア")
        tap("文字種切替")
        label("文字種切替", "カタカナ", "あ ア")
        tap("文字種切替")
        switchFace("ABC")
        label("入力面切替", "英字面", "あ A 1")
        label("文字種切替", "半角", "半 全")
        tap("文字種切替")
        label("文字種切替", "全角", "半 全")
        tap("文字種切替")
        switchFace("123")
        label("入力面切替", "数字面", "あ A 1")
        label("文字種切替", "半角", "半 全")
        switchFace("かな")
    }

    @Test fun qwertyModeKeyShowsSelectedMode() = withEditor(qwerty = true) { _, _ ->
        for ((state, label) in listOf("ひらがな" to "あ A", "カタカナ" to "ア A",
            "半角カナ" to "ｱ A", "直接英数" to "あ A", "全角英数" to "あ Ａ",
            "ひらがな" to "あ A")) {
            gesture("入力モード切替", emptyList(), hold = true)
            tap(state)
            assertEquals(label, key("入力モード切替", ready = { it.stateDescription == state }).text.toString())
        }
    }

    private fun cycleFaces() { listOf("ABC", "123", "かな").forEach(::switchFace) }

    private fun switchFace(label: String) {
        val (current, next) = when (label) {
            "ABC" -> "かな面" to "英字面"
            "123" -> "英字面" to "数字面"
            "かな" -> "数字面" to "かな面"
            else -> error("文字面を切り替えるキーが不明です: $label")
        }
        key("入力面切替", ready = { it.stateDescription == current })
        tap("入力面切替")
        key("入力面切替", ready = { it.stateDescription == next })
    }

    private fun gesture(label: String, path: List<Pair<Int, Int>>, hold: Boolean = false, cancel: Boolean = false,
        stepMillis: Long = 0, holdMillis: Long = 450, captureHeld: String? = null,
        settleMotion: Boolean = true, useKeyWidth: Boolean = false, useKeyHeight: Boolean = false) {
        val box = touchBounds(label, AccessibilityWindowInfo.TYPE_INPUT_METHOD)
        val context = instrumentation.targetContext
        val density = context.resources.displayMetrics.density
        // 最小のキー高でもフリック開始距離を越えるようにします。
        val distance = if (useKeyWidth) box.width().toFloat() else if (useKeyHeight) box.height().toFloat() else maxOf(box.height() * .7f, 32f * density,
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
                // 通常のホールドでは移動予測を収束させる静止サンプルを送ります。接触時間そのものを指定する場合は省きます。
                if (settleMotion) repeat(3) {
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
    private fun awaitComposedText(editor: EditText, expected: String, start: Int = 0) =
        expectEditorState(editor, UI_TIMEOUT_MS, "読み入力", "本文=「$expected」、未確定範囲=$start:${expected.length}") {
            editor.text.toString() == expected && BaseInputConnection.getComposingSpanStart(editor.text) == start &&
                BaseInputConnection.getComposingSpanEnd(editor.text) == expected.length
        }

    private fun composition(editor: EditText, expected: Boolean) =
        expectEditorState(editor, UI_TIMEOUT_MS, "入力欄の未確定状態", "未確定範囲あり=$expected") {
            (BaseInputConnection.getComposingSpanStart(editor.text) >= 0) == expected
        }
    private fun descendants(node: AccessibilityNodeInfo): List<AccessibilityNodeInfo> = listOf(node) +
        (0 until node.childCount).flatMap { index -> node.getChild(index)?.let(::descendants).orEmpty() }

    companion object {
        private const val UI_TIMEOUT_MS = 8_000L
        // API 30 では、表示要求から IME 窓のアクセシビリティ通知まで約 12 秒かかった事例があります（#23）。
        private const val INITIAL_SEND_TIMEOUT_MS = 20_000L
        private const val INITIAL_SEND_POLL_MS = 100L
        private const val INITIAL_SEND_FAILURE = "IMEに「送信」がありません"
        private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
        private val device by lazy { UiDevice.getInstance(instrumentation) }
        private val automation by lazy { instrumentation.awaitUiAutomation() }
        private var keyboardSettingsReady = false
        private val failureRun by lazy {
            InstrumentationRegistry.getArguments().getString("tenKeyFailureRun")
                ?.takeIf { it.matches(Regex("[A-Za-z0-9-]{1,64}")) } ?: UUID.randomUUID().toString()
        }
        private var failureSequence = 0

        private fun touchBounds(label: String, windowType: Int? = null) = Rect().apply {
            key(label, windowType = windowType, ready = { node ->
                node.getBoundsInScreen(this)
                node.isEnabled && !isEmpty
            })
        }

        private fun tap(label: String, windowType: Int? = null) {
            val previousKind = if (label == "文字種切替") key(label, windowType = windowType).stateDescription?.toString() else null
            val box = touchBounds(label, windowType)
            assertTrue("「$label」のタップを配送できません: $box", device.click(box.centerX(), box.centerY()))
            if (previousKind != null) key(label, windowType = windowType, ready = { it.stateDescription?.toString() != previousKind })
            // 同じ位置に次のキーが現れる場合も、入れ替わった面の座標が取れるまで待ちます。
            val nextLabel = when (label) {
                "a/A" -> "A/a"
                "A/a" -> "a/A"
                "QWERTYへ切替" -> "10キーへ切替"
                "10キーへ切替" -> "QWERTYへ切替"
                else -> null
            }
            nextLabel?.let { touchBounds(it, AccessibilityWindowInfo.TYPE_INPUT_METHOD) }
            if (label in listOf("調整を閉じる", "記号・絵文字を閉じる")) {
                awaitUi("「$label」の操作後に画面が閉じる") {
                    automation.windows.mapNotNull { it.root }.none { root ->
                        root.findAccessibilityNodeInfosByText(label).any { it.isVisibleToUser && it.hasKeyLabel(label, true) }
                    }
                }
            }
        }

        private fun withEditor(qwerty: Boolean = false, captureScope: String = "editor",
            block: (EditText, ActivityScenario<InputTestActivity>) -> Unit) {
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
                    var connection = "未観測"
                    setupStage("入力欄の接続") {
                        val connected = awaitEditorState(editor, UI_TIMEOUT_MS,
                            action = { scenario.onActivity { editor.requestFocus() } },
                        ) {
                            val windowFocused = editor.hasWindowFocus()
                            val focused = editor.hasFocus()
                            val active = manager.isActive(editor)
                            val acceptingText = manager.isAcceptingText
                            connection = "窓フォーカス=$windowFocused、欄フォーカス=$focused、" +
                                "入力欄が有効=$active、テキスト入力受付=$acceptingText"
                            windowFocused && focused && active && acceptingText
                        }
                        check(connected) { "SKKと入力欄の接続が準備できません（最終観測: $connection）" }
                    }
                    var showRequested = false
                    setupStage("IMEの表示要求") {
                        scenario.onActivity { showRequested = manager.showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT) }
                    }
                    val imeWindow = AccessibilityWindowInfo.TYPE_INPUT_METHOD
                    // 送信キーが有効になってから、この入力欄で必要な場合だけ配列を切り替えます。
                    awaitInitialSendKey(editor, showRequested)
                    val switchTo = if (qwerty) "QWERTYへ切替" else "10キーへ切替"
                    val switchBack = if (qwerty) "10キーへ切替" else "QWERTYへ切替"
                    val layoutKey = key(switchTo, switchBack, windowType = imeWindow, ready = { node ->
                        node.isEnabled && !Rect().also(node::getBoundsInScreen).isEmpty
                    })
                    if (layoutKey.hasKeyLabel(switchTo, exact = true)) tap(switchTo, imeWindow)
                    block(editor, scenario)
                } catch (error: Throwable) {
                    captureFailure(captureScope, error)
                    throw error
                }
            }
        }

        private fun awaitInitialSendKey(editor: EditText, showRequested: Boolean) {
            val started = SystemClock.elapsedRealtime()
            val deadline = started + INITIAL_SEND_TIMEOUT_MS
            var lastWindows = "未取得"
            var windowFailure: Exception? = null
            var failedObservation = ""
            do {
                val observed = SystemClock.elapsedRealtime()
                val windows = try {
                    automation.windows
                } catch (failure: Exception) {
                    windowFailure = failure
                    failedObservation = "、${observed}〜${SystemClock.elapsedRealtime()}ms に窓一覧の取得に失敗" +
                        "（${failure.javaClass.simpleName}）"
                    break
                }
                val imeWindows = mutableListOf<String>()
                for (window in windows) {
                    if (window.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
                    val root = window.root
                    val app = root?.packageName?.toString()
                    val keys = mutableListOf<String>()
                    if (app == "se.haya.skk") {
                        for (node in checkNotNull(root).findAccessibilityNodeInfosByText("送信")) {
                            if (!node.hasKeyLabel("送信", exact = true)) continue
                            val visible = node.isVisibleToUser
                            val refreshed = node.refresh()
                            if (!refreshed) {
                                keys.add("更新前の可視=$visible、更新=false、更新後の状態=不明")
                                continue
                            }
                            val stillMatches = node.hasKeyLabel("送信", exact = true)
                            val stillVisible = node.isVisibleToUser
                            val enabled = node.isEnabled
                            val bounds = Rect().also(node::getBoundsInScreen)
                            val actionable = visible && stillMatches && stillVisible && enabled && !bounds.isEmpty
                            val candidateObserved = SystemClock.elapsedRealtime()
                            if (actionable && candidateObserved <= deadline) return
                            val late = if (actionable) "、操作可能を期限後の ${candidateObserved}ms に観測" else ""
                            keys.add("更新前の可視=$visible、更新=true、更新後の一致=$stillMatches、" +
                                "可視=$stillVisible、有効=$enabled、座標=${bounds.toShortString()}、空=${bounds.isEmpty}$late")
                        }
                    }
                    val keyState = if (app == "se.haya.skk") "${keys.size}件 $keys" else "未観測"
                    imeWindows.add("ID=${window.id}、ルート取得=${root != null}、" +
                        "パッケージ=${app ?: "不明"}、送信キー=$keyState")
                }
                val completed = SystemClock.elapsedRealtime()
                lastWindows = "${observed}〜${completed}ms、全窓=${windows.size}件、IME窓=${imeWindows.size}件 $imeWindows"
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0) break
                SystemClock.sleep(minOf(INITIAL_SEND_POLL_MS, remaining))
            } while (SystemClock.elapsedRealtime() < deadline)
            val finished = SystemClock.elapsedRealtime()
            // 窓一覧と入力欄の Insets は別の時点で取得します。Insets の取得で試験を停止させません。
            val imeVisibility = readEditorImeVisibility(editor)
            throw IllegalStateException(
                "$INITIAL_SEND_FAILURE（初回の操作可能なキーの待機=${finished - started}ms、" +
                    "elapsedRealtime 開始=${started}ms、期限=${deadline}ms、待機終了=${finished}ms、" +
                    "UiAutomation接続済み、設定完了、入力欄接続確認済み、表示要求の戻り値=$showRequested、" +
                    "入力欄のIME可視=$imeVisibility、アクセシビリティの最終観測: $lastWindows$failedObservation）",
                windowFailure,
            )
        }

        private fun readEditorImeVisibility(editor: EditText): String {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return "不明（API 30 未満）"
            val requested = SystemClock.elapsedRealtime()
            fun unknown(reason: String) = "不明（$reason、${requested}〜${SystemClock.elapsedRealtime()}ms）"
            val snapshot = FutureTask {
                val observed = SystemClock.elapsedRealtime()
                val visible = editor.rootWindowInsets?.isVisible(WindowInsets.Type.ime())
                "${visible ?: "不明（Insetsなし）"}（${observed}ms）"
            }
            Handler(Looper.getMainLooper()).post(snapshot)
            return try {
                snapshot.get(1, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                unknown("入力欄の状態を取得する期限を超えました")
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                unknown("入力欄の状態の取得を中断しました")
            } catch (failure: Exception) {
                unknown(failure.javaClass.simpleName)
            } finally {
                snapshot.cancel(false)
            }
        }

        private fun captureFolder() = File(instrumentation.targetContext.filesDir, "ten-key-ui-polish")

        private fun captureFailure(scope: String, failure: Throwable) {
            val started = SystemClock.elapsedRealtime()
            runCatching {
                val group = "failures/$failureRun/$scope-$started-${++failureSequence}"
                val folder = File(captureFolder(), group)
                check(folder.mkdirs()) { "診断用の保存先を作成できません ($group)" }
                val timing = File(folder, "timing.txt")
                fun record(line: String) {
                    runCatching { timing.appendText("$line\n") }.onFailure(failure::addSuppressed)
                }
                record("失敗診断の開始=${started}ms (elapsedRealtime)、段階=$scope")
                failure.message?.let(::record)
                record("各区間は失敗後の取得処理です。区間内のどの時点の状態かは特定できません。")
                capture("failure", folder, collect = { file, action ->
                    val from = SystemClock.elapsedRealtime()
                    record("${file.name}: ${from}ms に取得開始（完了記録がなければ結果は不明です）")
                    val result = runCatching {
                        action(file)
                        check(file.length() > 0) { "保存ファイルがありません" }
                    }
                    val to = SystemClock.elapsedRealtime()
                    record("${file.name}: ${from}〜${to}ms " +
                        if (result.isSuccess) "保存済み" else "取得失敗（ファイルは欠落または不完全です）")
                    result.onFailure {
                        failure.addSuppressed(IllegalStateException("$group/${file.name} を取得できません", it))
                    }
                })
            }.onFailure(failure::addSuppressed)
        }

        private fun capture(name: String, failureFolder: File? = null,
            collect: (File, (File) -> Unit) -> Unit = { file, action -> action(file) }) {
            val folder = failureFolder ?: captureFolder().apply { mkdirs() }
            collect(File(folder, "$name.png")) { file ->
                val saved = saveScreenshot(file)
                check(failureFolder == null || saved) { "スクリーンショットを書き出せません" }
            }
            collect(File(folder, "$name.xml")) { file ->
                device.dumpWindowHierarchy(file)
            }
            collect(File(folder, "$name-window.txt")) { file ->
                val command = if (failureFolder == null) "dumpsys window windows" else "dumpsys -t 3 window windows"
                val descriptor = automation.executeShellCommand(command)
                android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
                    file.outputStream().use(input::copyTo)
                }
            }
        }

        private fun saveScreenshot(file: File): Boolean {
            val screenshot = automation.takeScreenshot() ?: return false
            return file.outputStream().use { screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }

        private fun descendants(view: View): List<View> = listOf(view) +
            if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

        // 設定を退避するランナーを経由せずに実行した場合も、配列は一度だけ QWERTY に戻します。
        @JvmStatic
        @AfterClass
        fun restoreQwerty() {
            if (keyboardSettingsReady) withEditor(qwerty = true, captureScope = "restore") { _, _ -> }
        }

        @JvmStatic
        @BeforeClass
        fun configureKeyboardSettings() {
            keyboardSettingsReady = false
            setupStage("UiAutomationの接続と窓取得設定") {
                automation.apply {
                    serviceInfo = serviceInfo.apply {
                        flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                    }
                }
            }
            try {
                setupStage("画面の文字キーの設定") { enableTouchKeysThroughSettings(instrumentation) }
                setupStage("10キー操作方式とホールド時間の設定") { configureOperation(holdMillis = 350) }
            } catch (error: Throwable) {
                captureFailure("settings", error)
                throw error
            }
            keyboardSettingsReady = true
        }

        private fun setupStage(stage: String, action: () -> Unit) {
            runCatching(action).onFailure { throw IllegalStateException("10キー入力の準備に失敗しました（$stage）", it) }
        }

        private fun configureOperation(holdMillis: Int?, operation: String = "ホールド＋往復") {
            device.executeShellCommand("am start -W -a android.intent.action.VIEW -f 0x14000000 -n se.haya.skk/.SettingsActivity")
            openTouchKeyboardSettings()
            settingsButton("10キーの操作")
            settingsButton("操作方式")
            settingsButton(operation)
            holdMillis?.let(::setHoldMillis)
            settingsButton("保存", className = "android.widget.Button")
            key("10キーの大きさと位置", windowType = AccessibilityWindowInfo.TYPE_APPLICATION)
        }

        private fun openTouchKeyboardSettings() {
            val label = "画面キーボード"
            val titleId = "android:id/title"
            val selector = UiSelector().packageName("se.haya.skk").text(label).resourceId(titleId).enabled(true)
            if (!device.findObject(selector).waitForExists(1000)) {
                val list = UiSelector().packageName("se.haya.skk").scrollable(true)
                val started = SystemClock.elapsedRealtime()
                if (!device.findObject(list).waitForExists(UI_TIMEOUT_MS)) {
                    throw AssertionError(stepTimeout("設定一覧の表示", "スクロール可能な設定一覧",
                        automation.windowObservation(), started, UI_TIMEOUT_MS))
                }
                UiScrollable(list).scrollIntoView(selector)
            }
            val bounds = Rect()
            key(label, windowType = AccessibilityWindowInfo.TYPE_APPLICATION, ready = { row ->
                row.getBoundsInScreen(bounds)
                row.viewIdResourceName == titleId && row.isEnabled && !bounds.isEmpty && row.window?.isFocused == true
            }, timeoutMessage = { "フォーカスのある設定窓で「$label」の行が操作可能になる" })
            // タップの配送を確認し、クリック通知の代わりに遷移先の窓を待ちます。
            assertTrue("設定の「$label」のタップを配送できません: ${bounds.toShortString()}",
                device.click(bounds.centerX(), bounds.centerY()))
            key("10キーの大きさと位置", windowType = AccessibilityWindowInfo.TYPE_APPLICATION,
                ready = { it.isEnabled && it.window?.isFocused == true },
                timeoutMessage = { "フォーカスのある設定窓に「10キーの大きさと位置」が表示される" })
        }

        private fun settingsButton(label: String, className: String? = null) {
            val selector = UiSelector().packageName("se.haya.skk").text(label).enabled(true).let {
                if (className == null) it else it.className(className)
            }
            val button = device.findObject(selector)
            awaitUi("設定の「$label」が有効になる") { button.exists() }
            assertTrue("設定の「$label」を操作できません", button.click())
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
            key("$millis ms", windowType = AccessibilityWindowInfo.TYPE_APPLICATION)
        }

        private fun key(vararg labels: String, exact: Boolean = true, windowType: Int? = null,
            ready: ((AccessibilityNodeInfo) -> Boolean)? = null, timeoutMessage: (() -> String)? = null): AccessibilityNodeInfo {
            var result: AccessibilityNodeInfo? = null
            var observed = emptyList<String>()
            awaitUi("IMEで「${labels.joinToString("」「")}」が表示される", timeoutMessage, {
                "一致ラベル=$observed、窓=${automation.windowObservation()}"
            }) {
                val candidates = mutableListOf<String>()
                result = automation.windows.asSequence().filter { windowType == null || it.type == windowType }
                    .mapNotNull { it.root }
                    .filter { it.packageName?.toString() == "se.haya.skk" }
                    .flatMap { root -> labels.asSequence().flatMap { label ->
                        root.findAccessibilityNodeInfosByText(label).asSequence().filter { node ->
                            if (node.hasKeyLabel(label, exact)) {
                                candidates += "ID=${node.windowId}、可視=${node.isVisibleToUser}、" +
                                    "有効=${node.isEnabled}、座標=${Rect().also(node::getBoundsInScreen)}"
                            }
                            fun matchesLabel() = node.isVisibleToUser && node.hasKeyLabel(label, exact)
                            matchesLabel() && (ready == null || (node.refresh() && matchesLabel() && ready(node)))
                        }
                    } }
                    .firstOrNull()
                observed = candidates
                result != null
            }
            return checkNotNull(result)
        }

        private fun AccessibilityNodeInfo.hasKeyLabel(label: String, exact: Boolean) =
            sequenceOf(text, contentDescription).any {
                if (exact) it?.toString() == label else it?.toString()?.startsWith(label) == true
            }

        private fun awaitUi(
            expected: String,
            timeoutMessage: (() -> String)? = null,
            last: () -> String = { automation.windowObservation() },
            condition: () -> Boolean,
        ) {
            val started = SystemClock.elapsedRealtime()
            if (!device.waitForUiState(UI_TIMEOUT_MS, condition)) {
                throw AssertionError(stepTimeout("10キーの画面状態", timeoutMessage?.invoke() ?: expected,
                    last(), started, UI_TIMEOUT_MS))
            }
        }
    }
}
