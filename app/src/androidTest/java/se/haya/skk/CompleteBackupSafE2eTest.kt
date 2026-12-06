package se.haya.skk

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.IdlingRegistry
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.idling.CountingIdlingResource
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import se.haya.skk.core.DictionaryQuery
import se.haya.skk.core.dictionary.SkkDictionaryCodec
import se.haya.skk.dictionary.CandidateOriginKind
import se.haya.skk.dictionary.CandidateSuppressionSnapshot
import se.haya.skk.dictionary.DeleteCandidateRequest
import se.haya.skk.dictionary.DictionaryManager
import se.haya.skk.dictionary.DictionaryManagerStatus
import se.haya.skk.dictionary.DictionaryManagerWriteResult
import se.haya.skk.dictionary.DictionarySourceInfo
import se.haya.skk.dictionary.SQLiteDictionaryRepository
import se.haya.skk.dictionary.StoredCandidateOriginRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 専用エミュレーターの実 DocumentsUI を通して完全バックアップを往復します。 */
@RunWith(AndroidJUnit4::class)
class CompleteBackupSafE2eTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)
    private val automation: UiAutomation = instrumentation.uiAutomation.apply {
        serviceInfo = serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
    }

    @Test
    fun completeBackupRoundTripCancelAndMalformedInputKeepAtomicState() {
        val id = "skk-complete-backup-e2e-${UUID.randomUUID()}"
        val databaseName = "$id.db"
        val backupPath = "$DOWNLOADS/$id.skkbackup"
        val malformedPath = "$DOWNLOADS/$id-malformed.skkbackup"
        val repository = SQLiteDictionaryRepository(context, databaseName)
        val serial = Executors.newSingleThreadExecutor()
        val mainHandler = Handler(Looper.getMainLooper())
        val work = CountingIdlingResource("バックアップの辞書処理")
        IdlingRegistry.getInstance().register(work)
        val manager = DictionaryManager(
            repository = repository,
            serialExecutor = work.track(serial),
            callbackExecutor = work.track(Executor { check(mainHandler.post(it)) }),
            ownedExecutor = serial,
        )
        var scenario: ActivityScenario<CompleteDictionaryBackupActivity>? = null

        try {
            seedBackupState(repository)
            loadManager(manager)
            CompleteDictionaryBackupActivity.managerFactoryForTest = { manager }
            scenario = ActivityScenario.launch(CompleteDictionaryBackupActivity::class.java)
            assertAppStatus("保存または復元を選択してください。")

            clickAppText("完全辞書バックアップを保存")
            selectDownloads()
            setFileName(fileName(backupPath))
            clickDocumentsViewId("android:id/button1", "DocumentsUI の保存ボタンがありません")
            awaitDocumentsUiClosed()
            assertAppStatus("完全辞書バックアップを保存しました。")
            assertTrue("完全バックアップが作成されません", readFile(backupPath).isNotEmpty())

            mutateAfterExport(repository)
            loadManager(manager)
            assertEquals(listOf("変更後"), manager.readBlocking { manager.lookup(DictionaryQuery("かな")) }.map { it.text })

            restoreFrom(fileName(backupPath), confirm = true)
            assertAppStatus("辞書全体を復元し、入力へ反映しました。")
            assertRestoredState(manager)

            val restoredRevision = repository.dictionaryRevision()
            val restoredCandidates = manager.readBlocking { manager.lookup(DictionaryQuery("かな")) }.map { it.text }

            clickAppText("完全辞書バックアップから復元")
            awaitDocumentsNode("DocumentsUI が開きません") { it }
            assertTrue("DocumentsUI の戻る操作を送信できません", device.pressBack())
            awaitDocumentsUiClosed()
            assertAppStatus("ファイルの選択を取り消しました。辞書は変更していません。")
            assertEquals(restoredRevision, repository.dictionaryRevision())

            restoreFrom(fileName(backupPath), confirm = false)
            assertAppStatus("復元を取り消しました。辞書は変更していません。")
            assertEquals(restoredRevision, repository.dictionaryRevision())
            assertEquals(restoredCandidates, manager.readBlocking { manager.lookup(DictionaryQuery("かな")) }.map { it.text })

            writeFile(malformedPath, "{\"type\":\"header\"}\n".toByteArray(StandardCharsets.UTF_8))
            clickAppText("完全辞書バックアップから復元")
            selectDownloads()
            openFile(fileName(malformedPath))
            awaitDocumentsUiClosed()
            assertAppStatus("バックアップの形式または内容が不正です。 辞書は変更していません。")
            assertEquals(restoredRevision, repository.dictionaryRevision())
            assertEquals(restoredCandidates, manager.readBlocking { manager.lookup(DictionaryQuery("かな")) }.map { it.text })
        } finally {
            var cleanupFailure: Throwable? = null
            fun cleanup(action: () -> Unit) {
                try { action() } catch (failure: Throwable) {
                    if (cleanupFailure == null) cleanupFailure = failure else cleanupFailure!!.addSuppressed(failure)
                }
            }
            IdlingRegistry.getInstance().unregister(work)
            cleanup { scenario?.close() }
            CompleteDictionaryBackupActivity.managerFactoryForTest = null
            cleanup { manager.close() }
            cleanup {
                serial.shutdown()
                assertTrue("辞書管理器を終了できません", serial.awaitTermination(10, TimeUnit.SECONDS))
            }
            cleanup { context.deleteDatabase(databaseName) }
            cleanup { removeFiles(backupPath, malformedPath) }
            cleanupFailure?.let { throw it }
        }
    }

    private fun seedBackupState(repository: SQLiteDictionaryRepository) {
        repository.replacePersonal(SkkDictionaryCodec.parseText("かな /個人元;注釈/\n"))
        val first = repository.importSystem(
            "system-first", "第一辞書",
            SkkDictionaryCodec.parseText("じゅん /第一/\nかくす /非表示候補/\n"),
        )
        repository.importSystem(
            "system-priority", "優先辞書",
            SkkDictionaryCodec.parseText("じゅん /優先/\n"),
        )
        repository.importSystem(
            "system-disabled", "無効辞書",
            SkkDictionaryCodec.parseText("むこう /無効候補/\n"),
        )
        repository.setSystemOrder(listOf("system-priority", "system-first", "system-disabled"))
        repository.setSourceEnabled("system-disabled", false)
        val personal = repository.listSources().single { it.id == "personal" }
        repository.deleteCandidate(
            DeleteCandidateRequest(
                personal.generation,
                listOf(
                    StoredCandidateOriginRef(
                        sourceId = first.id,
                        sourceGeneration = first.generation,
                        kind = CandidateOriginKind.STORED_SYSTEM,
                        entryKey = "かくす",
                        templateText = "非表示候補",
                        okuriCondition = null,
                    ),
                ),
            ),
            approvedImmutableSources = emptyMap(),
        )
    }

    private fun mutateAfterExport(repository: SQLiteDictionaryRepository) {
        repository.replacePersonal(SkkDictionaryCodec.parseText("かな /変更後/\n"))
        repository.listCandidateSuppressions().let { snapshot ->
            snapshot.suppressions.forEach {
                repository.restoreCandidateSuppression(it.key, repository.listCandidateSuppressions().personalGeneration)
            }
        }
        repository.listSources().filter { it.id != "personal" }.forEach {
            repository.removeSystem(it.id, it.generation)
        }
        repository.importSystem("replacement", "置換後辞書", SkkDictionaryCodec.parseText("じゅん /置換後/\n"))
    }

    private fun assertRestoredState(manager: DictionaryManager) {
        assertEquals(listOf("個人元"), manager.readBlocking { manager.lookup(DictionaryQuery("かな")) }.map { it.text })
        assertEquals(listOf("優先", "第一"), manager.readBlocking { manager.lookup(DictionaryQuery("じゅん")) }.map { it.text })
        assertTrue("抑止した候補が復活しています", manager.readBlocking { manager.lookup(DictionaryQuery("かくす")) }.isEmpty())
        assertTrue("無効辞書の候補が検索結果へ現れています", manager.readBlocking { manager.lookup(DictionaryQuery("むこう")) }.isEmpty())

        val sources = managerSources(manager)
        assertEquals(
            listOf("personal", "system-priority", "system-first", "system-disabled"),
            sources.map { it.id },
        )
        assertFalse(sources.single { it.id == "system-disabled" }.enabled)
        val suppressions = managerSuppressions(manager)
        assertEquals(1, suppressions.suppressions.size)
        assertEquals("system-first", suppressions.suppressions.single().key.sourceId)
        assertEquals("非表示候補", suppressions.suppressions.single().key.templateText)
    }

    private fun loadManager(manager: DictionaryManager) {
        val latch = CountDownLatch(1)
        var status: DictionaryManagerStatus? = null
        manager.loadAsync { status = it; latch.countDown() }
        assertTrue("辞書管理器の読込が完了しません", latch.await(CALLBACK_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        assertTrue("辞書管理器の読込に失敗しました: $status", status is DictionaryManagerStatus.Ready)
    }

    private fun managerSources(manager: DictionaryManager): List<DictionarySourceInfo> {
        val latch = CountDownLatch(1)
        var result: DictionaryManagerWriteResult<List<DictionarySourceInfo>>? = null
        manager.listSources { result = it; latch.countDown() }
        assertTrue("辞書一覧の取得が完了しません", latch.await(CALLBACK_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        return (result as DictionaryManagerWriteResult.Applied).value
    }

    private fun managerSuppressions(manager: DictionaryManager): CandidateSuppressionSnapshot {
        val latch = CountDownLatch(1)
        var result: DictionaryManagerWriteResult<CandidateSuppressionSnapshot>? = null
        manager.listSuppressions { result = it; latch.countDown() }
        assertTrue("非表示指定の取得が完了しません", latch.await(CALLBACK_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        return (result as DictionaryManagerWriteResult.Applied).value
    }

    private fun restoreFrom(fileName: String, confirm: Boolean) {
        clickAppText("完全辞書バックアップから復元")
        selectDownloads()
        openFile(fileName)
        awaitDocumentsUiClosed()
        onView(withText("現在の辞書全体を置き換えます")).inRoot(isDialog()).check(matches(isDisplayed()))
        val action = if (confirm) withText("辞書全体を置き換える") else withId(android.R.id.button2)
        onView(action).inRoot(isDialog()).perform(click())
    }

    private fun selectDownloads() {
        val initial = awaitDocumentsNode("DocumentsUI が開きません") { it }
        if (isDownloadsDirectory(initial)) return
        clickDocumentsLabel("ストレージを表示", "Show roots", "ナビゲーション ドロワーを開く")
        clickDocumentsLabel("ダウンロード", "Downloads")
        awaitDocumentsNode("Downloads へ移動できません") { root -> root.takeIf(::isDownloadsDirectory) }
    }

    private fun setFileName(fileName: String) {
        val edit = awaitDocumentsNode("DocumentsUI の保存名欄がありません") { root ->
            root.findAccessibilityNodeInfosByViewId("android:id/title").firstOrNull {
                it.className?.toString() == EditText::class.java.name
            }
        }
        assertTrue(
            "DocumentsUI の保存名を設定できません",
            edit.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, fileName)
                },
            ),
        )
        awaitDocumentsNode("DocumentsUI の保存名が更新されません") { root ->
            root.findAccessibilityNodeInfosByViewId("android:id/title").firstOrNull {
                it.className?.toString() == EditText::class.java.name && it.text?.toString() == fileName
            }
        }
    }

    private fun openFile(fileName: String) {
        val picker = awaitDocumentsNode("DocumentsUI が開きません") { it }.packageName.toString()
        device.findObject(By.pkg(picker).desc(Pattern.compile("List view|リスト表示")))?.click()
        val selector = By.pkg(picker).res("android", "title").text(fileName)
        val list = device.wait(Until.findObject(By.res(picker, "dir_list")), UI_TIMEOUT_MS)
            ?: throw AssertionError("Downloads のファイル一覧がありません")
        val file = list.findObject(selector)
            ?: list.scrollUntil(Direction.UP, Until.findObject(selector))
            ?: list.scrollUntil(Direction.DOWN, Until.findObject(selector))
            ?: throw AssertionError("Downloads にファイルが表示されません: $fileName")
        file.click()
        // ファイル行を選んだ時点で確定する端末と、「開く」が表示される端末があります。
        val open = By.pkg(picker).text(Pattern.compile("開く|Open|OPEN")).enabled(true)
        assertTrue("ファイル選択後の画面を識別できません: $fileName",
            device.wait(Condition<UiDevice, Boolean> {
                automation.windows.none { isDocumentsUi(it.root) } || device.hasObject(open)
            }, UI_TIMEOUT_MS))
        device.findObject(open)?.click()
    }

    private fun isDownloadsDirectory(root: AccessibilityNodeInfo): Boolean {
        val labels = setOf("ダウンロード", "Downloads")
        return descendants(root).any { node ->
            node.text?.toString() in labels && node.viewIdResourceName?.endsWith(":id/breadcrumb_text") == true
        } || root.findAccessibilityNodeInfosByText("FILES IN DOWNLOADS").any {
            it.text?.toString() == "FILES IN DOWNLOADS"
        } || DOCUMENTS_UI_PACKAGES.any { packageName ->
            root.findAccessibilityNodeInfosByViewId("$packageName:id/toolbar").any { toolbar ->
                descendants(toolbar).any { it.isVisibleToUser && it.text?.toString() in labels }
            }
        }
    }

    private fun clickAppText(text: String) {
        onView(withText(text)).perform(click())
    }

    private fun assertAppStatus(text: String) {
        val status = withId(R.id.settings_status)
        // 保存先へのストリーム書き込みは Activity の別 executor で実行されます。
        awaitSettingsDraw(status, text) { (it as TextView).text.toString() == text }
        onView(status).check(matches(withText(text))).check(matches(isDisplayed()))
    }

    private fun clickDocumentsLabel(vararg labels: String) {
        val message = "DocumentsUI の操作対象がありません: ${labels.joinToString()}"
        val target = awaitDocumentsNode(message) { root ->
            labels.asSequence().flatMap { root.findAccessibilityNodeInfosByText(it).asSequence() }
                .filter { it.isVisibleToUser && (it.text?.toString() in labels || it.contentDescription?.toString() in labels) }
                .mapNotNull { node -> generateSequence(node) { it.parent }.firstOrNull { it.isEnabled && it.isClickable } }
                .firstOrNull()
        }
        assertTrue(message, target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun clickDocumentsViewId(id: String, message: String) {
        val node = awaitDocumentsNode(message) { root ->
            root.findAccessibilityNodeInfosByViewId(id).firstOrNull { it.isEnabled && it.isClickable }
        }
        assertTrue(message, node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun awaitDocumentsUiClosed() {
        assertTrue("DocumentsUI が結果を返しません", device.wait(
            Condition<UiDevice, Boolean> { automation.windows.none { isDocumentsUi(it.root) } }, UI_TIMEOUT_MS,
        ))
    }

    private fun awaitDocumentsNode(
        message: String,
        find: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?,
    ): AccessibilityNodeInfo = device.wait(Condition<UiDevice, AccessibilityNodeInfo?> {
        automation.windows.asSequence().mapNotNull { it.root }
            .filter(::isDocumentsUi).mapNotNull(find).firstOrNull()
    }, UI_TIMEOUT_MS) ?: throw AssertionError(message + "\n" + automation.windows.joinToString { window ->
        "package=${window.root?.packageName}, nodes=${descendants(window.root).map { node ->
            "${node.viewIdResourceName}:${node.text}:editable=${node.isEditable}"
        }.take(16)}"
    })

    private fun isDocumentsUi(root: AccessibilityNodeInfo?): Boolean =
        root?.packageName?.toString() in DOCUMENTS_UI_PACKAGES

    private fun writeFile(path: String, bytes: ByteArray) {
        shell("printf %s ${Base64.getEncoder().encodeToString(bytes)} | base64 -d > $path")
    }

    private fun readFile(path: String): ByteArray = Base64.getMimeDecoder().decode(shell("base64 $path"))

    private fun removeFiles(vararg paths: String) {
        paths.forEach { path ->
            check(path.startsWith("$DOWNLOADS/skk-complete-backup-e2e-"))
            shell("rm -f -- $path")
        }
    }

    /** UiAutomation の空白分割を避け、終了状態を確認してから結果を返します。 */
    private fun shell(command: String): String {
        val marker = "__SKK_COMPLETE_BACKUP_EXIT__="
        val wrapped = "{ $command; } 2>&1; status=\$?; printf \"\\n$marker%s\\n\" \"\$status\""
        val encoded = Base64.getEncoder().encodeToString(wrapped.toByteArray(StandardCharsets.UTF_8))
        val raw = ParcelFileDescriptor.AutoCloseInputStream(
            automation.executeShellCommand("sh -c printf\${IFS}%s\${IFS}$encoded|base64\${IFS}-d|sh"),
        ).bufferedReader().use { it.readText() }
        val markerIndex = raw.lastIndexOf(marker)
        check(markerIndex >= 0) { "シェルの終了状態を取得できません: $command\n$raw" }
        val status = raw.substring(markerIndex + marker.length).lineSequence().firstOrNull().orEmpty()
        check(status == "0") { "シェル操作に失敗しました(status=$status): $command\n${raw.take(markerIndex)}" }
        return raw.substring(0, markerIndex)
    }

    private fun fileName(path: String): String = path.substringAfterLast('/')

    private fun descendants(node: AccessibilityNodeInfo?): List<AccessibilityNodeInfo> = when (node) {
        null -> emptyList()
        else -> listOf(node) + (0 until node.childCount).flatMap { descendants(node.getChild(it)) }
    }

    private companion object {
        val DOCUMENTS_UI_PACKAGES = setOf("com.google.android.documentsui", "com.android.documentsui")
        const val DOWNLOADS = "/sdcard/Download"
        const val UI_TIMEOUT_MS = 20_000L
        const val CALLBACK_TIMEOUT_SECONDS = 20L
    }
}
