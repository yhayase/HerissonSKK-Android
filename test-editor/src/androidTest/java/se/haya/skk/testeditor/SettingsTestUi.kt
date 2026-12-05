package se.haya.skk.testeditor

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Instrumentation
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiScrollable
import androidx.test.uiautomator.UiSelector

/** 公開設定画面から文字キーを有効にし、保存の完了を待ちます。 */
internal fun enableTouchKeysThroughSettings(instrumentation: Instrumentation) =
    updateTouchKeyVisibility(instrumentation, hide = false)

/** 文字キーを一時的に有効にし、試験後に変更前の表示設定へ戻します。 */
internal fun withTouchKeysThroughSettings(instrumentation: Instrumentation, block: () -> Unit) {
    var restore = false
    try {
        updateTouchKeyVisibility(instrumentation, hide = false) { restore = true }
        block()
    } finally {
        if (restore) updateTouchKeyVisibility(instrumentation, hide = true)
    }
}

private fun updateTouchKeyVisibility(
    instrumentation: Instrumentation,
    hide: Boolean,
    beforeChange: () -> Unit = {},
) {
    val device = UiDevice.getInstance(instrumentation)
    val automation = instrumentation.uiAutomation
    val serviceInfo = automation.serviceInfo
    val flags = serviceInfo.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
    if (serviceInfo.flags != flags) {
        serviceInfo.flags = flags
        automation.serviceInfo = serviceInfo
    }
    device.executeShellCommand("am start -W -a android.intent.action.VIEW -f 0x14000000 -n se.haya.skk/.SettingsActivity")
    device.waitForIdle()
    val page = "画面キーボードとモード表示"
    UiScrollable(UiSelector().scrollable(true)).scrollIntoView(UiSelector().text(page))
    check(device.findObject(UiSelector().text(page)).click()) { "画面キーボードの設定を開けません" }
    val label = "物理キーボード接続中は画面の文字キーを隠す"
    fun descendants(node: AccessibilityNodeInfo): List<AccessibilityNodeInfo> = buildList {
        add(node)
        for (i in 0 until node.childCount) node.getChild(i)?.let { addAll(descendants(it)) }
    }
    fun switch(): AccessibilityNodeInfo? {
        val roots = automation.windows.mapNotNull { it.root }
            .filter { it.packageName?.toString() == "se.haya.skk" }
        for (root in roots) {
            var node = root.findAccessibilityNodeInfosByText(label).firstOrNull { it.text?.toString() == label }
            while (node != null) {
                descendants(node).firstOrNull { it.isCheckable }?.let { return it }
                node = node.parent
            }
        }
        return null
    }
    fun await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 8000
        while (!condition()) {
            check(SystemClock.uptimeMillis() < deadline) { message }
            SystemClock.sleep(25)
        }
    }
    await("文字キーの設定を読み込めません") { switch()?.isEnabled == true }
    if (switch()?.isChecked != hide) {
        beforeChange()
        check(device.findObject(UiSelector().text(label)).click())
        await("文字キー非表示の下書きを変更できません") { switch()?.isChecked == hide }
    }
    check(device.findObject(UiSelector().text("保存").className("android.widget.Button")).click())
    await("文字キー設定の保存が完了しません") {
        automation.windows.mapNotNull { it.root }.any {
            it.packageName?.toString() == "se.haya.skk" &&
                it.findAccessibilityNodeInfosByText("設定").any { node -> node.text?.toString() == "設定" }
        }
    }
}
