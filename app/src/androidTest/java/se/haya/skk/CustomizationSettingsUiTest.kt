package se.haya.skk

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.widget.ListView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onIdle
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.IdlingRegistry
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.contrib.RecyclerViewActions
import androidx.test.espresso.idling.CountingIdlingResource
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.hasDescendant
import androidx.test.espresso.matcher.ViewMatchers.hasErrorText
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.isClickable
import androidx.test.espresso.matcher.ViewMatchers.isDescendantOfA
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isEnabled
import androidx.test.espresso.matcher.ViewMatchers.isRoot
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.io.File
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.hamcrest.Matcher
import org.hamcrest.Matchers.allOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import se.haya.skk.settings.AppEmacsEditingStore
import se.haya.skk.settings.CustomizationProfile
import se.haya.skk.settings.CustomizationSettings
import se.haya.skk.settings.CustomizationStore
import se.haya.skk.settings.CustomizationStoreStatus

/** 設定画面の操作と、保存・破棄による永続値の違いを確認します。 */
@RunWith(AndroidJUnit4::class)
class CustomizationSettingsUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val preferenceList = isAssignableFrom(RecyclerView::class.java)
    private val work = CountingIdlingResource("カスタマイズ設定の処理")
    private val executor = Executors.newSingleThreadExecutor()
    private val worker = work.track(executor)
    private val handler = Handler(Looper.getMainLooper())
    private val callback = work.track(Executor { check(handler.post(it)) })
    private val fixture = File(context.cacheDir, "customization-ui-${UUID.randomUUID()}")
    private val preferences = fixture.name
    private val settingsFile = File(fixture, "settings.json")
    private lateinit var store: CustomizationStore
    private lateinit var scenario: ActivityScenario<SettingsActivity>

    @Before fun launchSettings() {
        check(fixture.mkdir())
        store = CustomizationStore(settingsFile, worker, callback)
        val appEmacs = AppEmacsEditingStore(context.getSharedPreferences(preferences, 0), worker, callback)
        CustomizationSettingsActivity.storeFactoryForTest = { store }
        CustomizationSettingsActivity.appEmacsStoreFactoryForTest = { appEmacs }
        CustomizationSettingsActivity.validationFactoryForTest = {
            val executor = Executors.newSingleThreadExecutor()
            val validate = work.track(executor)
            object : ExecutorService by executor {
                override fun execute(command: Runnable) = validate.execute(command)
            }
        }
        IdlingRegistry.getInstance().register(work)
        scenario = ActivityScenario.launch(Intent(Intent.ACTION_VIEW).setClass(context, SettingsActivity::class.java))
        assertTitle("設定")
    }

    @After fun closeSettings() {
        var failure: Throwable? = null
        fun cleanup(action: () -> Unit): Boolean = try {
            action()
            true
        } catch (error: Throwable) {
            val first = failure
            if (first == null) failure = error else if (first !== error) first.addSuppressed(error)
            false
        }

        cleanup { onIdle() }
        val customizationClosed = cleanup {
            instrumentation.runOnMainSync {
                val lifecycle = ActivityLifecycleMonitorRegistry.getInstance()
                val activities = Stage.values().filterNot { it == Stage.DESTROYED }
                    .flatMap(lifecycle::getActivitiesInStage)
                    .filterIsInstance<CustomizationSettingsActivity>()
                activities.forEach { it.finish() }
                check(activities.all { it.isFinishing || it.isDestroyed }) {
                    "カスタマイズ設定画面を閉じられません"
                }
            }
        }
        val indexClosed = cleanup { if (::scenario.isInitialized) scenario.close() }
        cleanup { IdlingRegistry.getInstance().unregister(work) }
        CustomizationSettingsActivity.validationFactoryForTest = null
        CustomizationSettingsActivity.appEmacsStoreFactoryForTest = null
        CustomizationSettingsActivity.storeFactoryForTest = null

        // 保存元の画面を閉じたら、設定一覧の終了結果にかかわらずワーカーの終了を待ちます。
        if (customizationClosed) {
            cleanup { if (::store.isInitialized) store.close() }
            val drained = cleanup {
                executor.shutdown()
                val terminated = executor.awaitTermination(10, TimeUnit.SECONDS)
                assertTrue("${fixture.path} の後始末の期待値=書き込み終了、最後の観測値=$executor", terminated)
            }
            if (indexClosed && drained) {
                cleanup { context.deleteSharedPreferences(preferences) }
                cleanup { fixture.deleteRecursively() }
            }
        }
        failure?.let { throw it }
    }

    @Test fun keyboardOnlyCandidateLabelsSaveDiscardAndReset() {
        openCandidatesWithKeyboard()
        assertCandidateLabels("asdfjkl")
        chooseCandidateLabelsWithKeyboard("1234567")
        assertStatus("変更はまだ保存されていません")
        assertEquals("asdfjkl", savedSettings().candidateDisplay.labels)
        returnToSettings("候補ラベルの保存後") { activateWithKeyboard(withId(R.id.settings_save)) }
        assertTitle("設定")
        assertEquals("1234567", savedSettings().candidateDisplay.labels)

        openCandidatesWithKeyboard()
        assertCandidateLabels("1234567")
        chooseCandidateLabelsWithKeyboard("asdfjkl")
        assertStatus("変更はまだ保存されていません")
        key(KeyEvent.KEYCODE_BACK)
        assertDialogText("変更を保存しますか？")
        returnToSettings("候補ラベルの変更の破棄後") {
            activateWithKeyboard(allOf(withId(android.R.id.button2), withText("破棄")), dialog = true)
        }
        assertTitle("設定")
        assertEquals("1234567", savedSettings().candidateDisplay.labels)

        openCandidatesWithKeyboard()
        assertCandidateLabels("1234567")
        activateWithKeyboard(withId(R.id.settings_defaults))
        assertResetDialog()
        activateWithKeyboard(allOf(withId(android.R.id.button1), withText("標準に戻す")), dialog = true)
        assertStatus("標準値を表示しています。保存すると反映します。")
        assertCandidateLabels("asdfjkl")
        assertEquals("1234567", savedSettings().candidateDisplay.labels)
        returnToSettings("候補ラベルの標準値の保存後") { activateWithKeyboard(withId(R.id.settings_save)) }
        assertTitle("設定")

        openCandidatesWithKeyboard()
        assertCandidateLabels("asdfjkl")
        assertEquals("asdfjkl", savedSettings().candidateDisplay.labels)
        returnToSettings("未変更の候補設定を閉じた後") { key(KeyEvent.KEYCODE_BACK) }
        assertTitle("設定")
    }

    @Test fun romajiRuleEditValidationCancelSaveAndReset() {
        openPage("ローマ字の打ち方")
        tapPreference("ローマ字規則")
        onView(withText("カスタム")).inRoot(isDialog()).perform(click())
        tapPreference("標準規則をコピーして編集")
        tapPreference("ka → か")
        val input = onView(withContentDescription("打つ文字")).inRoot(isDialog())
        val output = onView(withContentDescription("入力される文字")).inRoot(isDialog())
        input.check(matches(withText("ka")))
        output.check(matches(withText("か")))
        input.perform(replaceText(""))
        pressDialogButton(android.R.id.button1, "変更")
        input.check(matches(hasErrorText("打つ文字を入力してください")))
        pressDialogButton(android.R.id.button2, context.getString(android.R.string.cancel))
        tapPreference("ka → か")
        input.check(matches(withText("ka")))
        output.perform(replaceText("か゚"))
        pressDialogButton(android.R.id.button1, "変更")
        scrollToPreference("ka → か゚")
        onView(withText("ka → か゚")).check(matches(isDisplayed()))

        pressBack()
        assertDialogText("変更を保存しますか？")
        pressDialogButton(android.R.id.button3, "キャンセル")
        onView(withText("ka → か゚")).check(matches(isDisplayed()))
        assertEquals(CustomizationProfile.STANDARD, savedSettings().profile)
        returnToSettings("ローマ字規則の保存後") { onView(withId(R.id.settings_save)).perform(click()) }
        assertTitle("設定")

        openPage("ローマ字の打ち方")
        scrollToPreference("ka → か゚")
        onView(withText("ka → か゚")).check(matches(isDisplayed()))
        assertEquals("か゚", savedSettings().customRules.single { it.input == "ka" }.output)
        onView(withId(R.id.settings_defaults)).perform(click())
        assertResetDialog()
        pressDialogButton(android.R.id.button2, "キャンセル")
        onView(withText("ka → か゚")).check(matches(isDisplayed()))

        onView(withId(R.id.settings_defaults)).perform(click())
        pressDialogButton(android.R.id.button1, "標準に戻す")
        assertStatus("標準値を表示しています。保存すると反映します。")
        onView(withText("ka → か゚")).check(doesNotExist())
        assertEquals(CustomizationProfile.CUSTOM, savedSettings().profile)
        returnToSettings("ローマ字規則の標準値の保存後") { onView(withId(R.id.settings_save)).perform(click()) }
        assertTitle("設定")
        assertEquals(CustomizationProfile.STANDARD, savedSettings().profile)
        assertTrue(savedSettings().customRules.isEmpty())
    }

    private fun openCandidatesWithKeyboard() {
        val title = "候補の表示と選び方"
        activateWithKeyboard(preferenceRow(title))
        // Enter の処理が終わっても、遷移先の Activity が表示されるまで時間がかかることがあります。
        awaitCustomizationWindow(title)
        assertTitle(title)
        onView(withId(R.id.settings_save)).check(matches(isEnabled()))
    }

    private fun awaitCustomizationWindow(title: String) {
        val lifecycle = ActivityLifecycleMonitorRegistry.getInstance()
        val timeoutMillis = 15_000L
        val startedAt = SystemClock.uptimeMillis()
        val deadline = startedAt + timeoutMillis
        var observed = ""
        do {
            var ready = false
            instrumentation.runOnMainSync {
                val resumed = lifecycle.getActivitiesInStage(Stage.RESUMED)
                val focused = resumed.any { it is CustomizationSettingsActivity && it.hasWindowFocus() }
                val observedAt = SystemClock.uptimeMillis()
                ready = focused && observedAt <= deadline
                observed = resumed.joinToString(prefix = "[", postfix = "]") {
                    "${it.javaClass.simpleName}(windowFocus=${it.hasWindowFocus()})"
                } + "（開始から ${observedAt - startedAt} ms）"
            }
            if (ready) return
            val remaining = deadline - SystemClock.uptimeMillis()
            if (remaining > 0) SystemClock.sleep(minOf(50L, remaining))
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError(
            "「$title」への遷移の期待値=${timeoutMillis} ms 以内に CustomizationSettingsActivity が RESUMED かつウィンドウにフォーカスあり、" +
                "最後の RESUMED の観測値=$observed",
        )
    }

    private fun chooseCandidateLabelsWithKeyboard(expected: String) {
        activateWithKeyboard(preferenceRow("候補の選択キー"))
        assertDialogText("候補の選択キー")
        val list = isAssignableFrom(ListView::class.java)
        focusWithTab(list, dialog = true)
        fun selected(): String? {
            var text: String? = null
            onView(list).inRoot(isDialog()).check { view, error ->
                error?.let { throw it }
                text = (view as ListView).selectedItem?.toString()
            }
            return text
        }

        val direction = if (expected == "1234567") KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP
        // 一覧は2件です。選択行がまだなければ、最初の方向キーで行へ移ります。
        if (selected() != expected) key(direction)
        if (selected() != expected) key(direction)
        assertEquals("方向キーで候補ラベルへ移動できません", expected, selected())
        key(KeyEvent.KEYCODE_ENTER)
        assertCandidateLabels(expected)
    }

    private fun activateWithKeyboard(target: Matcher<View>, dialog: Boolean = false) {
        focusWithTab(target, dialog)
        key(KeyEvent.KEYCODE_ENTER)
    }

    private fun focusWithTab(target: Matcher<View>, dialog: Boolean) {
        val interaction = onView(isRoot()).let { if (dialog) it.inRoot(isDialog()) else it }
        val visited = mutableSetOf<View?>()
        while (true) {
            var focused: View? = null
            var matched = false
            interaction.check { view, error ->
                error?.let { throw it }
                focused = view.findFocus()
                // 親のパネルにフォーカスがあっても、その中のボタンを選択したことにはなりません。
                matched = focused?.let { target.matches(it) && it.isFocused && it.isShown && it.isEnabled } == true
            }
            if (matched) return
            check(visited.size < 40 && visited.add(focused)) {
                "Tab のフォーカスの期待値=$target、最後の観測値=$focused、確認済み=${visited.size} 件、ダイアログ=$dialog"
            }
            key(KeyEvent.KEYCODE_TAB)
        }
    }

    private fun key(code: Int) {
        val now = SystemClock.uptimeMillis()
        instrumentation.sendKeySync(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        instrumentation.sendKeySync(KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        onIdle()
    }

    private fun assertCandidateLabels(expected: String) =
        onView(allOf(withId(android.R.id.summary), withText(expected), isDescendantOfA(preferenceList)))
            .check(matches(isDisplayed()))

    private fun openPage(title: String) {
        tapPreference(title)
        assertTitle(title)
        onView(withId(R.id.settings_save)).check(matches(isEnabled()))
    }

    private fun preferenceRow(title: String): Matcher<View> =
        allOf(isClickable(), hasDescendant(withText(title)), isDescendantOfA(preferenceList))

    private fun scrollToPreference(title: String) {
        onView(preferenceList).perform(
            RecyclerViewActions.scrollTo<RecyclerView.ViewHolder>(hasDescendant(withText(title))),
        )
    }

    private fun tapPreference(title: String) {
        scrollToPreference(title)
        onView(allOf(withText(title), isDescendantOfA(preferenceList))).perform(click())
    }

    private fun assertTitle(title: String) =
        onView(allOf(withText(title), isDescendantOfA(withId(R.id.settings_top_bar))))
            .check(matches(isDisplayed()))

    private fun assertStatus(text: String) =
        onView(withId(R.id.settings_status)).check(matches(allOf(withText(text), isDisplayed())))

    private fun returnToSettings(stage: String, action: () -> Unit) {
        awaitSettingsFinished(CustomizationSettingsActivity::class.java, stage, action)
    }

    private fun assertDialogText(text: String) = onView(withText(text)).inRoot(isDialog()).check(matches(isDisplayed()))

    private fun assertResetDialog() {
        assertDialogText("標準に戻しますか？")
        assertDialogText("この画面の設定を標準値に戻します。保存するまでは反映されません。")
    }

    private fun pressDialogButton(id: Int, text: String) =
        onView(allOf(withId(id), withText(text))).inRoot(isDialog()).perform(click())

    private fun savedSettings(): CustomizationSettings {
        // 別インスタンスから実ファイルを読み、画面の下書きやメモリー上の値と区別します。
        return CustomizationStore(settingsFile, worker, callback).use { persisted ->
            persisted.loadAsync()
            onIdle()
            assertEquals("保存済み設定 ${settingsFile.path} の再読込", CustomizationStoreStatus.Ready::class.java,
                persisted.status.javaClass)
            persisted.snapshot
        }
    }
}
