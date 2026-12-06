package se.haya.skk.testeditor

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Instrumentation
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.Until
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.UiDevice

/** 一覧の端ではスクロールイベントが発生しないため、公開された移動方向の範囲で行を探します。 */
internal fun <T : Any> UiObject2.findInVerticalList(direction: Direction, match: (UiObject2) -> T?): T? {
    val scrollAction = when (direction) {
        Direction.UP -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        Direction.DOWN -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        else -> error("縦スクロールの方向を指定してください")
    }
    var found: T? = null
    scrollUntil(direction, Condition<UiObject2, Boolean> { viewport ->
        found = match(viewport)
        found != null || viewport.accessibilityNodeInfo?.actionList.orEmpty().none { it.id == scrollAction }
    })
    return found
}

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
    val list = device.wait(Until.findObject(By.res("se.haya.skk", "recycler_view")), 8000)
        ?: error("設定一覧がありません")
    val page = By.text("画面キーボードとモード表示")
    val item = list.findObject(page) ?: list.scrollUntil(Direction.DOWN, Until.findObject(page))
        ?: error("画面キーボードの設定項目がありません")
    item.click()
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
        check(device.wait(Condition<UiDevice, Boolean> { condition() }, 8000)) { message }
    }
    await("文字キーの設定を読み込めません") { switch()?.isEnabled == true }
    if (switch()?.isChecked != hide) {
        beforeChange()
        val title = device.wait(Until.findObject(By.pkg("se.haya.skk").text(label).enabled(true)), 8000)
            ?: error("文字キーの設定を操作できません")
        title.click()
        await("文字キー非表示の下書きを変更できません") { switch()?.isChecked == hide }
    }
    val save = device.wait(Until.findObject(By.res("se.haya.skk", "settings_save").enabled(true)), 8000)
        ?: error("文字キー設定の保存ボタンがありません")
    automation.executeAndWaitForEvent({ save.click() }, { event ->
        val root = automation.rootInActiveWindow
        event.packageName?.toString() == "se.haya.skk" && root?.packageName?.toString() == "se.haya.skk" &&
            root.findAccessibilityNodeInfosByViewId("se.haya.skk:id/settings_top_bar").any { toolbar ->
                toolbar.isVisibleToUser && toolbar.findAccessibilityNodeInfosByText("設定").any { title ->
                    title.isVisibleToUser && title.text?.toString() == "設定"
                }
            }
    }, 8000).recycle()
}
