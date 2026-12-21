package se.haya.skk

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.util.Log
import android.view.Display
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.SeekBar
import android.widget.Spinner
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.GeneralLocation
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.contrib.RecyclerViewActions
import androidx.test.espresso.matcher.ViewMatchers.hasDescendant
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.isChecked
import androidx.test.espresso.matcher.ViewMatchers.isCompletelyDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isDescendantOfA
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isEnabled
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withParent
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.espresso.util.TreeIterables
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.hamcrest.Matcher
import org.hamcrest.Matchers.allOf
import org.hamcrest.Matchers.not
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import se.haya.skk.settings.TenKeyOperation
import se.haya.skk.settings.TouchKeyboardSettingsStore
import java.io.File
import kotlin.math.abs

/** 実機の標準 Preference 画面で、設定ページの固定操作部と表示文言を確認します。 */
@RunWith(AndroidJUnit4::class)
class SettingsLayoutTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val preferenceList = isAssignableFrom(RecyclerView::class.java)
    private val toolbar = withId(R.id.settings_top_bar)
    private val backButton = allOf(withContentDescription("戻る"), isDescendantOfA(toolbar))
    private lateinit var scenario: ActivityScenario<SettingsActivity>

    @After fun closeSettings() {
        if (::scenario.isInitialized) scenario.close()
    }

    @Test fun romajiAndPunctuationPagesUseNativeRowsWithoutCategorySpinner() {
        openSettings()
        openPage("ローマ字の打ち方")
        assertVisibleText("ローマ字規則")
        val romajiChrome = assertChrome("ローマ字の打ち方")
        assertVisibleText("入力方式")
        assertNoCategorySpinner()
        assertChrome("ローマ字の打ち方", romajiChrome)
        capture("settings-romaji")
        backToSettings()

        openPage("句読点と記号")
        val punctuationChrome = assertChrome("句読点と記号")
        assertVisibleText("かな入力で使う記号")
        assertVisibleText("句点")
        assertVisibleText("読点")
        assertNoCategorySpinner()
        assertChrome("句読点と記号", punctuationChrome)
        capture("settings-punctuation")
        backToSettings()
    }

    @Test fun longKeyBindingsPageActuallyScrollsWhileChromeAndContentColumnStayFixed() {
        openSettings()
        openPage("キー操作とEmacs編集")
        val anchorText = "Emacs キーバインド"
        val beforeAnchor = bounds(withText(anchorText))
        val beforeChrome = assertChrome("キー操作とEmacs編集")
        assertContentColumn()

        onView(preferenceList).perform(swipeOnce(
            "設定本文を上にスワイプします",
            GeneralLocation.BOTTOM_CENTER::calculateCoordinates,
            GeneralLocation.TOP_CENTER::calculateCoordinates,
        ))
        onView(preferenceList).check { view, error ->
            error?.let { throw it }
            val anchor = TreeIterables.breadthFirstViewTraversal(view).firstOrNull {
                withText(anchorText).matches(it) && isDisplayed().matches(it)
            }
            val afterAnchor = anchor?.let(::screenBounds)
            assertTrue("一度のスワイプ後の期待値=$beforeAnchor から移動、最後の観測値=$afterAnchor",
                afterAnchor != beforeAnchor)
        }
        assertContentColumn()
        assertChrome("キー操作とEmacs編集", beforeChrome)
        capture("settings-keys-after-scroll")
        backToSettings()
    }

    @Test fun basicPagesUseNativePreferenceRowsAndKeepFixedActions() {
        openSettings()
        assertBasicPage(
            page = "確定と改行",
            label = "Enterで確定だけ行う",
            summary = "変換の読み・略語・候補を物理Enterで確定したとき、改行・送信・検索を行いません",
        )
        assertBasicPage(
            page = "画面キーボードとモード表示",
            label = "物理キーボード接続中は画面の文字キーを隠す",
            summary = "候補とモードはポップアップで表示します",
        )
        assertBasicPage(
            page = "学習と補完",
            label = "追加学習を停止する",
            summary = instrumentation.targetContext.getString(R.string.save_personal_data_explanation),
            additionalLabel = "予測用の個人統計を記録する",
        )
    }

    @Test fun pauseLearningTemporarilyUnchecksAndDisablesStatistics() {
        openSettings()
        openPage("学習と補完")
        val pause = onView(withText("追加学習を停止する"))
        val title = withText("予測用の個人統計を記録する")
        val row = allOf(withParent(preferenceList), hasDescendant(title))
        val statistics = onView(allOf(withId(androidx.preference.R.id.switchWidget), isDescendantOfA(row)))
        statistics.check(matches(allOf(isEnabled(), isChecked())))
        pause.perform(click())
        statistics.check(matches(allOf(not(isEnabled()), not(isChecked()))))
        pause.perform(click())
        statistics.check(matches(allOf(isEnabled(), isChecked())))
        onView(title).perform(click())
        pause.perform(click())
        statistics.check(matches(allOf(not(isEnabled()), not(isChecked()))))
        pause.perform(click())
        statistics.check(matches(allOf(isEnabled(), not(isChecked()))))
    }

    @Test fun systemAndToolbarBackPreserveUnsavedSettingsUntilDiscard() {
        openSettings()
        openPage("確定と改行")
        onView(withText("Enterで確定だけ行う")).perform(click())
        pressBack()
        assertVisibleText("変更を保存しますか？")
        assertVisibleText("保存して閉じる")
        assertVisibleText("破棄")
        onView(withText("キャンセル")).perform(click())
        assertVisibleText("Enterで確定だけ行う")
        onView(backButton).perform(click())
        assertVisibleText("変更を保存しますか？")
        onView(withText("破棄")).perform(click())
        assertIndexVisible()
    }

    @Test fun holdTimeSliderSavesAndReloadsBothEndpoints() {
        val context = instrumentation.targetContext
        val previous = TouchKeyboardSettingsStore.read(context)
        val page = Intent(context, TouchKeyboardSettingsActivity::class.java)
            .putExtra(TouchKeyboardSettingsActivity.EXTRA_PAGE, TouchKeyboardSettingsActivity.PAGE_OPERATION)
        val slider = isAssignableFrom(SeekBar::class.java)
        try {
            assertTrue(TouchKeyboardSettingsStore.saveOperation(
                context, previous.copy(operation = TenKeyOperation.HOLD_AND_RETURN, holdMillis = 350),
            ))
            for (millis in listOf(100, 1000)) {
                ActivityScenario.launch<TouchKeyboardSettingsActivity>(page).use {
                    onView(withText("ホールド判定")).check(matches(isDisplayed()))
                    onView(slider).perform(object : ViewAction {
                        override fun getConstraints() = allOf(slider, isDisplayed(), isEnabled())
                        override fun getDescription() = "ホールド判定を $millis ms に変更します"
                        override fun perform(uiController: UiController, view: View) {
                            assertEquals(900, (view as SeekBar).max)
                            val progress = Bundle().apply {
                                putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, (millis - 100).toFloat())
                            }
                            assertTrue(view.performAccessibilityAction(
                                AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, progress,
                            ))
                        }
                    })
                    onView(withText("$millis ms")).check(matches(isDisplayed()))
                    awaitSettingsFinished(TouchKeyboardSettingsActivity::class.java, "ホールド判定を $millis ms で保存した後") {
                        onView(withId(R.id.settings_save)).perform(click())
                    }
                }
                ActivityScenario.launch<TouchKeyboardSettingsActivity>(page).use {
                    onView(withText("$millis ms")).check(matches(isDisplayed()))
                    onView(slider).check { view, error ->
                        error?.let { throw it }
                        assertEquals(millis - 100, (view as SeekBar).progress)
                    }
                }
            }
        } finally {
            assertTrue(TouchKeyboardSettingsStore.saveOperation(context, previous))
        }
    }

    private fun assertBasicPage(page: String, label: String, summary: String, additionalLabel: String? = null) {
        openPage(page)
        val chrome = assertChrome(page)
        assertVisibleText(label)
        assertVisibleText(summary)
        additionalLabel?.let(::assertVisibleText)
        assertNoCategorySpinner()
        assertChrome(page, chrome)
        capture("settings-basic-${page.hashCode()}")
        backToSettings()
    }

    /** ACTION_VIEW で初期設定への自動遷移を避けます。 */
    private fun openSettings() {
        scenario = ActivityScenario.launch(
            Intent(Intent.ACTION_VIEW).setClass(instrumentation.targetContext, SettingsActivity::class.java),
        )
        assertIndexVisible()
        assertVisibleText("ローマ字の打ち方")
    }

    private fun openPage(title: String) {
        onView(preferenceList).perform(
            RecyclerViewActions.scrollTo<RecyclerView.ViewHolder>(hasDescendant(withText(title))),
        )
        onView(allOf(withText(title), isDescendantOfA(preferenceList))).perform(click())
        // 非同期読込が終わると操作ボタンが有効になります。初回描画済みの場合も同じ条件を確認します。
        awaitSettingsDraw(withId(R.id.settings_save), "「$title」の読み込み", "保存ボタンが有効") { it.isEnabled }
        onView(withId(R.id.settings_save)).check(matches(isEnabled()))
    }

    private fun backToSettings() {
        pressBack()
        // 一覧は直前のスクロール位置を保持するため、固定ヘッダーで復帰を確認します。
        assertIndexVisible()
    }

    private fun assertIndexVisible() = onView(allOf(withText("設定"), isDescendantOfA(toolbar)))
        .check(matches(isCompletelyDisplayed()))

    private data class ChromeBounds(val title: Rect, val back: Rect, val save: Rect, val defaults: Rect)

    private fun assertChrome(title: String, expected: ChromeBounds? = null): ChromeBounds {
        val actual = ChromeBounds(
            bounds(allOf(withText(title), isDescendantOfA(toolbar))),
            bounds(backButton),
            buttonBounds(R.id.settings_save, "保存"),
            buttonBounds(R.id.settings_defaults, "標準に戻す"),
        )
        expected?.let {
            assertEquals("スクロールで固定ヘッダーの位置が変わりました", it.title, actual.title)
            assertEquals("スクロールで戻るボタンの位置が変わりました", it.back, actual.back)
            assertEquals("スクロールで保存ボタンの位置が変わりました", it.save, actual.save)
            assertEquals("スクロールで標準に戻すボタンの位置が変わりました", it.defaults, actual.defaults)
        }
        return actual
    }

    private fun buttonBounds(id: Int, text: String): Rect =
        bounds(allOf(withId(id), withText(text), isAssignableFrom(Button::class.java), isEnabled()))

    private fun assertVisibleText(text: String) = onView(withText(text)).check { view, error ->
        error?.let { throw it }
        matches(isCompletelyDisplayed()).check(view, null)
        var parent = view.parent
        while (parent is View && parent !is RecyclerView) parent = parent.parent
        if (parent is RecyclerView) {
            val content = screenBounds(view)
            val viewport = screenBounds(parent)
            assertTrue("$text が設定本文の表示領域からはみ出しています: $content / $viewport",
                isDisplayed().matches(parent) && viewport.contains(content))
        }
    }

    private fun assertNoCategorySpinner() {
        onView(isAssignableFrom(Spinner::class.java)).check(doesNotExist())
    }

    private fun bounds(matcher: Matcher<View>): Rect {
        lateinit var bounds: Rect
        onView(matcher).check { view, error ->
            error?.let { throw it }
            matches(isCompletelyDisplayed()).check(view, null)
            bounds = screenBounds(view)
        }
        return bounds
    }

    private fun screenBounds(view: View): Rect {
        val location = IntArray(2).also(view::getLocationOnScreen)
        return Rect(location[0], location[1], location[0] + view.width, location[1] + view.height)
    }

    private fun assertContentColumn() {
        val available = bounds(toolbar)
        onView(preferenceList).check { view, error ->
            error?.let { throw it }
            val content = screenBounds(view)
            val maximum = (720 * view.resources.displayMetrics.density).toInt()
            val expectedWidth = minOf(available.width(), maximum)
            assertTrue("設定本文の幅が min(利用可能幅, 720dp) ではありません: $content / $available / max=$maximum",
                abs(content.width() - expectedWidth) <= 2)
            assertTrue("設定本文が利用可能領域の中央にありません: $content / $available",
                abs(content.centerX() - available.centerX()) <= 2)
        }
    }

    private fun capture(name: String) {
        val directory = instrumentation.targetContext.getExternalFilesDir(null) ?: run {
            Log.w(TAG, "スクリーンショット保存先がありません: $name")
            return
        }
        val image = File(directory, "$name.png")
        val metadata = File(directory, "$name.metadata.txt")
        image.delete()
        val configuration = instrumentation.targetContext.resources.configuration
        val capturedAt = System.currentTimeMillis()
        val display = instrumentation.targetContext.getSystemService(DisplayManager::class.java)
            .getDisplay(Display.DEFAULT_DISPLAY)
        val displaySize = Point().also(display::getRealSize)
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        metadata.outputStream().bufferedWriter().use { output ->
            output.appendLine("capturedAtMillis=$capturedAt")
            output.appendLine("screenWidthDp=${configuration.screenWidthDp}")
            output.appendLine("screenHeightDp=${configuration.screenHeightDp}")
            output.appendLine("fontScale=${configuration.fontScale}")
            output.appendLine("orientation=${configuration.orientation}")
            output.appendLine("deviceDisplayWidthPx=${displaySize.x}")
            output.appendLine("deviceDisplayHeightPx=${displaySize.y}")
            output.appendLine("screenshotWidthPx=${bitmap?.width ?: "null"}")
            output.appendLine("screenshotHeightPx=${bitmap?.height ?: "null"}")
            output.appendLine("screenshot=${if (bitmap == null) "null" else image.name}")
        }
        if (bitmap == null) {
            Log.w(TAG, "スクリーンショットを取得できませんでした: $name")
            return
        }
        image.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private companion object {
        const val TAG = "SettingsLayoutTest"
    }
}
