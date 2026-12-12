package se.haya.skk.testeditor

import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Firefox導入済み端末で10キーを有効にし、-e firefox true を付けて実行します。 */
@RunWith(AndroidJUnit4::class)
class FirefoxTenKeyDeletionTest {
    @Test fun selectedAddressDeletesWithOneTenKeyBackspace() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("firefox") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.awaitUiAutomation().apply {
            serviceInfo = serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
        }
        val device = UiDevice.getInstance(instrumentation)
        val packages = device.executeShellCommand("pm list packages org.mozilla.firefox")
        assumeTrue(packages.lineSequence().any { it == "package:org.mozilla.firefox" })
        val launch = device.executeShellCommand("am start -W -a android.intent.action.VIEW -d about:blank -p org.mozilla.firefox")
        assertTrue("Firefox を起動できません: $launch", launch.contains("Status: ok"))
        val toolbar = device.wait(
            Until.findObject(By.res("org.mozilla.firefox", "mozac_browser_toolbar_url_view").enabled(true)),
            UI_TIMEOUT_MS,
        ) ?: throw AssertionError("Firefox のアドレス欄がありません: ${automation.windowObservation()}")
        toolbar.click()

        fun editor(): AccessibilityNodeInfo? =
            (sequenceOf(automation.rootInActiveWindow) + automation.windows.asSequence().map { it.root })
                .filterNotNull()
                .filter { it.packageName?.toString() == "org.mozilla.firefox" }
                .flatMap { root ->
                    sequence {
                        suspend fun SequenceScope<AccessibilityNodeInfo>.visit(node: AccessibilityNodeInfo) {
                            yield(node)
                            for (index in 0 until node.childCount) node.getChild(index)?.let { visit(it) }
                        }
                        visit(root)
                    }
                }
                .firstOrNull { it.isEditable && it.isFocused && it.isVisibleToUser }

        fun awaitEditor(step: String, expected: String, ready: (AccessibilityNodeInfo) -> Boolean = { true }): AccessibilityNodeInfo {
            val started = SystemClock.elapsedRealtime()
            var last = "フォーカス中の入力欄なし"
            return device.wait(Condition<UiDevice, AccessibilityNodeInfo?> {
                val field = editor()
                last = field?.let { "本文「${it.text}」、選択 ${it.textSelectionStart}:${it.textSelectionEnd}、ヒント表示=${it.isShowingHintText}" }
                    ?: "フォーカス中の入力欄なし"
                field?.takeIf(ready)
            }, UI_TIMEOUT_MS) ?: throw AssertionError(
                stepTimeout(step, expected, last, started, UI_TIMEOUT_MS) + "\n" + automation.windowObservation(),
            )
        }

        val url = "https://example.invalid/selected-address"
        for (reversed in listOf(false, true)) {
            val field = awaitEditor("Firefox のアドレス欄を開く", "アドレス欄にフォーカス")
            assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, url)
            }))
            val address = awaitEditor("Firefox に URL を入力", "本文「$url」") { it.text?.toString() == url }
            assertTrue(address.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, if (reversed) url.length else 0)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, if (reversed) 0 else url.length)
            }))
            awaitEditor("Firefox の URL を選択", "本文「$url」、選択全体 0:${url.length}、逆方向=$reversed") {
                val start = it.textSelectionStart
                val end = it.textSelectionEnd
                it.text?.toString() == url && minOf(start, end) == 0 && maxOf(start, end) == url.length
            }
            val key = device.wait(Until.findObject(By.pkg("se.haya.skk").text("⌫")), UI_TIMEOUT_MS)
                ?: throw AssertionError("10キーの削除キーが表示されません: ${automation.windowObservation()}")
            val bounds = Rect().also(key.accessibilityNodeInfo::getBoundsInScreen)
            assertTrue(device.click(bounds.centerX(), bounds.centerY()))
            awaitEditor("10キーで Firefox の選択範囲を削除", "空欄、選択 0:0、逆方向=$reversed") {
                (it.text.isNullOrEmpty() || it.isShowingHintText) &&
                    it.textSelectionStart == 0 && it.textSelectionEnd == 0
            }
        }
        assertTrue("Firefox の入力欄から戻れません", device.pressBack())
        val started = SystemClock.elapsedRealtime()
        val key = By.pkg("se.haya.skk").text("⌫")
        check(device.wait(Until.gone(key), UI_TIMEOUT_MS)) {
            stepTimeout("Firefox の入力を終了", "10キーが閉じる", automation.windowObservation(), started, UI_TIMEOUT_MS)
        }
    }

    private companion object {
        const val UI_TIMEOUT_MS = 5_000L
    }
}
