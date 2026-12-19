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
    updateTouchKeyVisibility(instrumentation, "se.haya.skk", hide = false)

/** 文字キーを一時的に有効にし、試験後に変更前の表示設定へ戻します。 */
internal fun withTouchKeysThroughSettings(
    instrumentation: Instrumentation,
    imePackage: String = "se.haya.skk",
    block: () -> Unit,
) {
    var toggled = false
    java.io.Closeable {
        if (toggled) updateTouchKeyVisibility(instrumentation, imePackage, hide = true)
    }.use {
        updateTouchKeyVisibility(instrumentation, imePackage, hide = false) { toggled = true }
        block()
    }
}

private fun updateTouchKeyVisibility(
    instrumentation: Instrumentation,
    imePackage: String,
    hide: Boolean,
    beforeChange: () -> Unit = {},
) {
    val automation = instrumentation.awaitUiAutomation()
    val device = UiDevice.getInstance(instrumentation)
    val serviceInfo = automation.serviceInfo
    val flags = serviceInfo.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
    if (serviceInfo.flags != flags) {
        serviceInfo.flags = flags
        automation.serviceInfo = serviceInfo
    }
    device.executeShellCommand("am start -W -a android.intent.action.VIEW -f 0x14000000 -n $imePackage/se.haya.skk.SettingsActivity")
    val list = device.wait(Until.findObject(By.res(imePackage, "recycler_view")), 8000)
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
            .filter { it.packageName?.toString() == imePackage }
        for (root in roots) {
            var node = root.findAccessibilityNodeInfosByText(label).firstOrNull { it.text?.toString() == label }
            while (node != null) {
                descendants(node).firstOrNull { it.isCheckable }?.let { return it }
                node = node.parent
            }
        }
        return null
    }
    val initial = device.awaitUiStep(8000, "文字キーの表示設定", "設定の切替操作が有効", observe = {
        switch()?.let { it.isEnabled to it.isChecked }
    }) { it?.first == true }
    if (initial?.second != hide) {
        beforeChange()
        val title = device.wait(Until.findObject(By.pkg(imePackage).text(label).enabled(true)), 8000)
            ?: error("文字キーの設定を操作できません")
        title.click()
        device.awaitUiStep(8000, "文字キーの表示設定を編集", "文字キー非表示=$hide",
            observe = { switch()?.isChecked }) { it == hide }
    }
    val save = device.wait(Until.findObject(By.res(imePackage, "settings_save").enabled(true)), 8000)
        ?: error("文字キー設定の保存ボタンがありません")
    device.awaitUiStep(8000, "文字キーの表示設定を保存", "アクティブな設定窓が保存後に「設定」へ戻る",
        action = save::click, observe = {
            val root = automation.rootInActiveWindow?.takeIf { it.packageName?.toString() == imePackage }
            root?.findAccessibilityNodeInfosByViewId("$imePackage:id/settings_top_bar").orEmpty()
                .filter { it.isVisibleToUser }.flatMap { toolbar ->
                    toolbar.findAccessibilityNodeInfosByText("設定").filter { it.isVisibleToUser }.map { it.text.toString() }
                }
        }) { "設定" in it }
}

/** 拡張予測が必要な試験だけ、対象キーボードの方式を切り替えます。 */
internal fun withExtendedPredictionThroughSettings(
    instrumentation: Instrumentation,
    physical: Boolean = false,
    imePackage: String = "se.haya.skk",
    block: () -> Unit,
) {
    var previous: String? = null
    java.io.Closeable {
        previous?.let { updatePredictionProfile(instrumentation, physical, imePackage, it) }
    }.use {
        updatePredictionProfile(instrumentation, physical, imePackage, "拡張予測") { previous = it }
        block()
    }
}

private fun updatePredictionProfile(
    instrumentation: Instrumentation,
    physical: Boolean,
    imePackage: String,
    profile: String,
    beforeChange: (String) -> Unit = {},
) {
    val device = UiDevice.getInstance(instrumentation)
    device.executeShellCommand("am start -W -a android.intent.action.VIEW -f 0x14000000 -n $imePackage/se.haya.skk.SettingsActivity")
    fun toolbar(title: String) = By.res(imePackage, "settings_top_bar").hasDescendant(By.text(title))
    val entry = By.text("予測入力")
    check(device.wait(Until.hasObject(toolbar("設定")), 8000)) {
        "通常の設定画面がありません"
    }
    val list = device.findObject(By.res(imePackage, "recycler_view")) ?: error("設定一覧がありません")
    val link = list.findObject(entry) ?: list.findInVerticalList(Direction.DOWN) { it.findObject(entry) }
        ?: error("予測入力の設定項目がありません")
    link.click()

    val label = if (physical) "物理キーボードの予測方式" else "画面キーボードの予測方式"
    check(device.wait(Until.hasObject(toolbar("予測入力")), 8000)) { "予測入力設定が開きません" }
    val profiles = device.findObject(By.res(imePackage, "recycler_view")) ?: error("予測方式の一覧がありません")
    val selector = By.text(label)
    val title = profiles.findObject(selector) ?: profiles.findInVerticalList(Direction.DOWN) { it.findObject(selector) }
        ?: error("「$label」がありません")
    val original = title.parent.findObject(By.res("android", "summary"))?.text
        ?: error("「$label」の現在値がありません")
    if (original != profile) {
        beforeChange(original)
        title.click()
        val choice = device.wait(Until.findObject(By.text(profile).checkable(true)), 8000)
            ?: error("予測方式「$profile」が選べません")
        choice.click()
    }
    val save = device.wait(Until.findObject(By.res(imePackage, "settings_save").enabled(true)), 8000)
        ?: error("予測入力設定の保存ボタンがありません")
    save.click()
    check(device.wait(Until.hasObject(toolbar("設定")), 8000)) {
        "予測入力設定を保存できません"
    }
    check(device.pressBack() && device.wait(Until.gone(By.res(imePackage, "settings_top_bar")), 8000)) {
        "保存後に設定画面を閉じられません"
    }
}
