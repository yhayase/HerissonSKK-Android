package se.haya.skk

import android.graphics.Point
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onIdle
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.IdlingRegistry
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.idling.CountingIdlingResource
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isChecked
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.hamcrest.Matchers.not
import se.haya.skk.core.dictionary.SkkDictionaryCodec
import se.haya.skk.dictionary.DictionaryManager
import se.haya.skk.dictionary.DictionaryManagerStatus
import se.haya.skk.dictionary.DictionarySettingsDraft
import se.haya.skk.dictionary.DictionarySourceKind
import se.haya.skk.dictionary.SQLiteDictionaryRepository

/** 専用DBで実際のドラッグ、確認、保存を検証し、利用中の辞書には触れません。 */
@RunWith(AndroidJUnit4::class)
class DictionarySettingsUiTest {
    @Test fun predictionOnlySingleDictionaryUsesDraftAndSurvivesRecreation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = "dictionary-ui-prediction-${UUID.randomUUID()}.db"
        val repository = SQLiteDictionaryRepository(context, database)
        val executor = Executors.newSingleThreadExecutor()
        val handler = Handler(Looper.getMainLooper())
        val work = CountingIdlingResource("辞書管理の処理")
        IdlingRegistry.getInstance().register(work)
        val manager = DictionaryManager(repository, work.track(executor),
            work.track(Executor { check(handler.post(it)) }), ownedExecutor = executor)
        var scenario: ActivityScenario<DictionarySettingsActivity>? = null
        try {
            repository.importSystem("single", "試験辞書", SkkDictionaryCodec.parseText("かな /甲/\n"))
            manager.loadAsync()
            onIdle()
            DictionarySettingsActivity.managerFactoryForTest = { manager }
            scenario = ActivityScenario.launch(DictionarySettingsActivity::class.java)
            val checkbox = withContentDescription("試験辞書を拡張予測専用にする")
            onView(checkbox).check(matches(not(isChecked()))).perform(click())
            assertFalse(repository.listSources().first { it.id == "single" }.predictionOnly)
            scenario.onActivity { activity ->
                val field = DictionarySettingsActivity::class.java.getDeclaredField("draft").apply { isAccessible = true }
                assertTrue((field.get(activity) as DictionarySettingsDraft).hasChanges)
            }
            scenario.recreate()
            onView(checkbox).check(matches(isChecked())).perform(click())
            scenario.onActivity { activity ->
                val field = DictionarySettingsActivity::class.java.getDeclaredField("draft").apply { isAccessible = true }
                assertFalse((field.get(activity) as DictionarySettingsDraft).hasChanges)
            }
            onView(checkbox).perform(click())
            awaitSettingsFinished(DictionarySettingsActivity::class.java, "辞書管理の保存後") {
                onView(withId(R.id.settings_save)).perform(click())
            }
            assertTrue(repository.listSources().first { it.id == "single" }.predictionOnly)
        } finally {
            IdlingRegistry.getInstance().unregister(work)
            scenario?.close()
            DictionarySettingsActivity.managerFactoryForTest = null
            manager.close()
            assertTrue(executor.awaitTermination(15, TimeUnit.SECONDS))
            context.deleteDatabase(database)
        }
    }

    @Test fun multirowDragKeepsPreferenceAdapterAndDraftOrderInSync() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val database = "dictionary-ui-multirow-${UUID.randomUUID()}.db"
        val repository = SQLiteDictionaryRepository(context, database)
        val executor = Executors.newSingleThreadExecutor()
        val handler = Handler(Looper.getMainLooper())
        val work = CountingIdlingResource("辞書管理の処理")
        IdlingRegistry.getInstance().register(work)
        val manager = DictionaryManager(
            repository,
            work.track(executor),
            work.track(Executor { check(handler.post(it)) }),
            ownedExecutor = executor,
        )
        var scenario: ActivityScenario<DictionarySettingsActivity>? = null
        try {
            repository.importSystem("first", "試験辞書A", SkkDictionaryCodec.parseText("かな /甲/\n"))
            repository.importSystem("second", "試験辞書B", SkkDictionaryCodec.parseText("かな /乙/\n"))
            repository.importSystem("third", "試験辞書C", SkkDictionaryCodec.parseText("かな /丙/\n"))
            val original = repository.listSources()
                .filter { it.kind == DictionarySourceKind.SYSTEM }
                .sortedBy { it.order }
                .map { it.id }
            assertEquals(3, original.size)
            val names = mapOf("first" to "試験辞書A", "second" to "試験辞書B", "third" to "試験辞書C")
            manager.loadAsync()
            onIdle()
            assertTrue("辞書管理画面を開く前の読込の期待値=Ready、最後の観測値=${manager.status}",
                manager.status is DictionaryManagerStatus.Ready)
            DictionarySettingsActivity.managerFactoryForTest = { manager }
            scenario = ActivityScenario.launch(DictionarySettingsActivity::class.java)
            val active = scenario

            fun handle(id: String) = "${names.getValue(id)}の優先順位を変更"
            fun assertVisibleAndDraftOrder(expected: List<String>) {
                onIdle()
                active.onActivity { activity ->
                    assertEquals("画面用の並び順", expected, activity.visibleSources().map { it.id })
                    val field = DictionarySettingsActivity::class.java.getDeclaredField("draft").apply {
                        isAccessible = true
                    }
                    val draft = field.get(activity) as DictionarySettingsDraft
                    assertEquals(
                        "保存前の下書きの並び順",
                        expected,
                        draft.sources.filter { it.kind == DictionarySourceKind.SYSTEM }
                            .sortedBy { it.order }.map { it.id },
                    )
                }
                assertEquals(
                    "Preference 行の表示順",
                    expected,
                    expected.map { it to center(handle(it)).y }.sortedBy { it.second }.map { it.first },
                )
            }

            fun assertUnchangedRepositoryOrder() {
                assertEquals(
                    "保存前に永続化済みの順序を変更しません",
                    original,
                    repository.listSources().filter { it.kind == DictionarySourceKind.SYSTEM }
                        .sortedBy { it.order }.map { it.id },
                )
            }

            assertVisibleAndDraftOrder(original)
            val first = center(handle(original[0]))
            val second = center(handle(original[1]))
            val third = center(handle(original[2]))
            // 指を離す前に最終行の移動判定を越えるよう、実際の行間隔から終点を決めます。
            drag(active, handle(original[0]), first, Point(third.x, third.y + (third.y - second.y) / 2))
            assertVisibleAndDraftOrder(listOf(original[1], original[2], original[0]))
            assertUnchangedRepositoryOrder()

            val bottom = center(handle(original[0]))
            val middle = center(handle(original[2]))
            val top = center(handle(original[1]))
            drag(active, handle(original[0]), bottom, Point(top.x, top.y - (middle.y - top.y) / 2))
            assertVisibleAndDraftOrder(original)
            assertUnchangedRepositoryOrder()
        } finally {
            IdlingRegistry.getInstance().unregister(work)
            scenario?.close()
            DictionarySettingsActivity.managerFactoryForTest = null
            manager.close()
            val terminated = executor.awaitTermination(15, TimeUnit.SECONDS)
            assertTrue("辞書管理の DB を削除する前の期待値=ワーカー終了、最後の観測値=$executor", terminated)
            context.deleteDatabase(database)
        }
    }

    @Test fun dragRotationAccessibleMoveDeleteAndAddKeepDraftContract() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val database = "dictionary-ui-${UUID.randomUUID()}.db"
        val repository = SQLiteDictionaryRepository(context, database)
        val executor = Executors.newSingleThreadExecutor()
        val handler = Handler(Looper.getMainLooper())
        val work = CountingIdlingResource("辞書管理の処理")
        IdlingRegistry.getInstance().register(work)
        val manager = DictionaryManager(
            repository,
            work.track(executor),
            work.track(Executor { check(handler.post(it)) }),
            ownedExecutor = executor,
        )
        var scenario: ActivityScenario<DictionarySettingsActivity>? = null
        try {
            repository.importSystem("first", "試験辞書A", SkkDictionaryCodec.parseText("かな /甲/\n"))
            repository.importSystem("second", "試験辞書B", SkkDictionaryCodec.parseText("かな /乙/\n"))
            val original = repository.listSources().filter { it.kind == DictionarySourceKind.SYSTEM }.map { it.id }
            manager.loadAsync()
            onIdle()
            assertTrue("辞書管理画面を開く前の読込の期待値=Ready、最後の観測値=${manager.status}",
                manager.status is DictionaryManagerStatus.Ready)
            DictionarySettingsActivity.managerFactoryForTest = { manager }
            scenario = ActivityScenario.launch(DictionarySettingsActivity::class.java)
            val active = scenario
            fun assertOrder(expected: List<String>) {
                onIdle()
                active.onActivity { activity ->
                    assertEquals(expected, activity.visibleSources().map { it.id })
                }
            }

            assertOrder(original)
            val topName = if (original.first() == "first") "試験辞書A" else "試験辞書B"
            val bottomName = if (original.last() == "first") "試験辞書A" else "試験辞書B"
            val topHandle = "${topName}の優先順位を変更"
            val bottomHandle = "${bottomName}の優先順位を変更"
            val top = center(topHandle)
            val bottom = center(bottomHandle)
            // ACTION_MOVE で下段の移動判定を越えてから指を離します。
            drag(active, topHandle, top, Point(bottom.x, bottom.y + (bottom.y - top.y) / 2))
            assertOrder(original.reversed())
            assertEquals(original, repository.listSources().filter { it.kind == DictionarySourceKind.SYSTEM }.map { it.id })
            active.recreate()
            assertOrder(original.reversed())

            // ACTION_CLICK を送り、タッチドラッグ以外の並べ替え経路も検査します。
            onView(withContentDescription(bottomHandle)).perform(object : ViewAction {
                override fun getConstraints() = isDisplayed()
                override fun getDescription() = "優先順位ハンドルのアクセシビリティ操作"
                override fun perform(uiController: UiController, view: View) {
                    assertTrue(view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                }
            })
            // Activity からフォーカスが移る前でも、操作対象をアプリ内のダイアログに限定します。
            onView(withText("下へ移動")).inRoot(isDialog()).perform(click())
            assertOrder(original)
            assertTrue("移動メニューの結果が表示順に反映されません", center(topHandle).y < center(bottomHandle).y)
            val screenshot = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
            try {
                File(context.getExternalFilesDir(null), "dictionary-settings-ui.png").outputStream().use {
                    assertTrue(screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally {
                screenshot.recycle()
            }
            onView(withContentDescription("${topName}を削除")).perform(click())
            onView(withId(android.R.id.button2)).inRoot(isDialog()).perform(click())
            assertOrder(original)
            onView(withContentDescription("辞書を追加")).perform(click())
            onView(withText("SKK-JISYO.L")).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withId(android.R.id.button2)).inRoot(isDialog()).perform(click())
            onView(withContentDescription("${topName}を削除")).perform(click())
            onView(withText("追加辞書の削除")).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
            assertOrder(original.drop(1))
            assertEquals(original, repository.listSources().filter { it.kind == DictionarySourceKind.SYSTEM }.map { it.id })
            awaitSettingsFinished(DictionarySettingsActivity::class.java, "辞書管理の保存後") {
                onView(withId(R.id.settings_save)).check(matches(withText("保存"))).perform(click())
            }
            assertEquals(original.drop(1), repository.listSources().filter { it.kind == DictionarySourceKind.SYSTEM }.map { it.id })
        } finally {
            IdlingRegistry.getInstance().unregister(work)
            scenario?.close()
            DictionarySettingsActivity.managerFactoryForTest = null
            manager.close()
            val terminated = executor.awaitTermination(15, TimeUnit.SECONDS)
            assertTrue("辞書管理の DB を削除する前の期待値=ワーカー終了、最後の観測値=$executor", terminated)
            context.deleteDatabase(database)
        }
    }

    private fun center(description: String): Point {
        lateinit var center: Point
        onView(withContentDescription(description)).check { view, error ->
            error?.let { throw it }
            val visibleBounds = Rect()
            assertTrue("優先順位ハンドルが表示されていません: $description", view.getLocalVisibleRect(visibleBounds))
            val screen = IntArray(2).also(view::getLocationOnScreen)
            visibleBounds.offset(screen[0], screen[1])
            center = Point(visibleBounds.centerX(), visibleBounds.centerY())
        }
        return center
    }

    private fun drag(
        scenario: ActivityScenario<DictionarySettingsActivity>,
        description: String,
        start: Point,
        end: Point,
    ) {
        lateinit var fragment: DictionarySettingsFragment
        lateinit var before: androidx.preference.PreferenceScreen
        scenario.onActivity { activity ->
            fragment = activity.supportFragmentManager.findFragmentById(R.id.settings_content) as DictionarySettingsFragment
            before = requireNotNull(fragment.preferenceScreen)
        }
        onView(withContentDescription(description)).perform(swipeOnce(
            "優先順位ハンドルをドラッグします",
            { floatArrayOf(start.x.toFloat(), start.y.toFloat()) },
            { floatArrayOf(end.x.toFloat(), end.y.toFloat()) },
        ))
        // ドラッグの終了アニメーション後に Preference が再構築されます。
        awaitSettingsDraw(withId(R.id.settings_content), "ドラッグ後の辞書行の再構築", "新しい PreferenceScreen",
            observe = { "screen=${fragment.preferenceScreen}, before=$before, 同一=${fragment.preferenceScreen === before}" }) {
            fragment.preferenceScreen !== before
        }
    }
}
