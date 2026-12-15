package se.haya.skk.testeditor

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.Switch
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.waitForStable
import androidx.test.uiautomator.Until
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * K13 の SAF 経路を専用エミュレーターだけで検証します。
 *
 * 失敗時は Downloads の recovery JSON と backup を残します。通常の接続試験には含めません。
 */
@RunWith(AndroidJUnit4::class)
class SafDictionaryE2eTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation: UiAutomation = instrumentation.awaitUiAutomation().apply {
        serviceInfo = serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
    }

    private val device = UiDevice.getInstance(instrumentation)

    @Test fun replacePersonalThroughSafPublishesToImeAndExportsThenRestoresBackup() =
        withDictionaryRecovery(enableDynamicCompletion = true) { files ->
            val personalReading = "zp${files.readingSuffix}"
            val personalCandidate = "統合候補${files.readingSuffix}"
            val fixtureBytes = """
                ;; -*- coding: utf-8 -*-
                ;; okuri-ari entries.
                ;; okuri-nasi entries.
                $personalReading /$personalCandidate;E2E注釈/
                に /二/
                にほん /日本;第一注釈/二本;第二注釈/
            """.trimIndent().plus("\n").toByteArray(StandardCharsets.UTF_8)
            writeFile(files.fixture, fixtureBytes)
            replacePersonal(fileName(files.fixture))
            importSystemFixture(files)
            applyDictionaryChanges()

            withPhysicalEditor { editor ->
                awaitComposingText(editor, "", "n") { type("N") }
                awaitComposingText(editor, "", "に") { type("i") }
                awaitTextVisible("補完候補: に【ほん】")
                awaitComposingText(editor, "", "にほん") { key(KeyEvent.KEYCODE_DPAD_RIGHT) }
                awaitComposingText(editor, "", "日本") { key(KeyEvent.KEYCODE_SPACE) }
                awaitCommittedText(editor, "日本") { confirmCandidate() }
                convertAbbreviation(editor, "日本", personalReading, personalCandidate) { type("/$personalReading") }
                awaitCommittedText(editor, "日本$personalCandidate") { confirmCandidate() }
                convertAbbreviation(editor, "日本$personalCandidate", files.systemReading, files.systemCandidate) {
                    type("/${files.systemReading}")
                }
                awaitCommittedText(editor, "日本$personalCandidate${files.systemCandidate}") { confirmCandidate() }
            }

            openDictionarySettings()
            exportPersonal(fileName(files.exported))
            assertArrayEquals("置換した個人辞書と SAF 出力が一致しません", fixtureBytes, readFile(files.exported))
        }

    @Test fun physicalInputRegistersPersonalWordAndRestoresSuppressedSystemCandidate() =
        withDictionaryRecovery { files ->
            val registrationReading = "zr${files.readingSuffix}"
            importSystemFixture(files)
            applyDictionaryChanges()

            withPhysicalEditor(suppressLearning = false) { editor ->
                // 一般辞書と衝突しない英字見出しから単語登録へ進みます。
                awaitComposingText(editor, "", registrationReading) { type("/$registrationReading") }
                key(KeyEvent.KEYCODE_SPACE)
                awaitImeLabel("registration_title", "単語登録：$registrationReading")
                type("tango")
                awaitImeLabel("registration_editor", "たんご")
                awaitCommittedText(editor, "たんご") { key(KeyEvent.KEYCODE_ENTER) }
                awaitTextNotVisible("単語登録：$registrationReading")
            }

            val prompt = "削除確認: ${files.systemReading} → ${files.systemCandidate}"
            withPhysicalEditor(suppressLearning = false) { editor ->
                convertAbbreviation(editor, "", files.systemReading, files.systemCandidate) {
                    type("/${files.systemReading}")
                }

                key(KeyEvent.KEYCODE_X, KeyEvent.META_SHIFT_ON)
                awaitTextVisible(prompt)
                type("n")
                awaitTextNotVisible(prompt)
                awaitComposingText(editor, "", files.systemCandidate)

                key(KeyEvent.KEYCODE_X, KeyEvent.META_SHIFT_ON)
                awaitTextVisible(prompt)
                // y の後続確認に失敗しても、復元時に対象の非表示指定を探します。
                files.suppressionMayExist = true
                awaitComposingText(editor, "", files.systemReading) { type("y") }
                awaitTextNotVisible(prompt)
                check(!device.hasObject(By.pkg(SKK_PACKAGE).textContains("単語登録"))) {
                    "削除後に単語登録が開きました: ${files.systemReading}\n${settingsWindowSummary()}"
                }
            }

            openDictionarySettings()
            restoreSuppression(files)

            withPhysicalEditor { editor ->
                convertAbbreviation(editor, "", files.systemReading, files.systemCandidate) {
                    type("/${files.systemReading}")
                }
                awaitCommittedText(editor, files.systemCandidate) { confirmCandidate() }
            }

            openDictionarySettings()
            exportPersonal(fileName(files.exported))
            val exported = readFile(files.exported).toString(StandardCharsets.UTF_8)
            assertTrue(
                "物理キー登録が個人辞書へ保存されません",
                exported.lineSequence().any { it == "$registrationReading /たんご/" },
            )
            assertTrue(
                "システム候補の削除確認で個人辞書へ登録または学習しました",
                exported.lineSequence().none {
                    it.startsWith("${files.systemReading} ") || it.contains(files.systemCandidate)
                },
            )
        }

    private fun withPhysicalEditor(suppressLearning: Boolean = true, action: (EditText) -> Unit) {
        val intent = Intent(instrumentation.targetContext, InputTestActivity::class.java)
            .putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, suppressLearning)
        ActivityScenario.launch<InputTestActivity>(intent).use { scenario ->
            val editor = scenario.editorStartingWith("複数行 A")
            awaitPhysicalEditorReady(editor, UI_TIMEOUT_MS) { scenario.onActivity { editor.requestFocus() } }
            key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
            action(editor)
        }
    }

    private fun importSystemFixture(files: DictionaryFiles) {
        writeFile(
            files.systemFixture,
            "${files.systemReading} /${files.systemCandidate}/\n".toByteArray(StandardCharsets.UTF_8),
        )
        // 保存後の画面確認だけが失敗した場合も、復元時に対象の辞書を探します。
        files.systemImportStarted = true
        addSystemDictionary(files.systemSourceName)
    }

    private fun withDictionaryRecovery(
        enableDynamicCompletion: Boolean = false,
        action: (DictionaryFiles) -> Unit,
    ) {
        val files = DictionaryFiles()
        val originalDynamicCompletion = if (enableDynamicCompletion) {
            openLearningSettings()
            dynamicCompletionEnabled()
        } else null

        val backupBytes = try {
            openDictionarySettings()
            exportPersonal(fileName(files.backup))
            val bytes = readFile(files.backup)
            assertTrue("バックアップを書き出せません", bytes.isNotEmpty())
            writeFile(files.recovery, files.recoveryJson(originalDynamicCompletion).toByteArray(StandardCharsets.UTF_8))
            bytes
        } catch (failure: Throwable) {
            // 設定や辞書を変更する前なので、この試験が作成した退避ファイルだけを片づけます。
            for (path in listOf(files.backup, files.recovery)) {
                runCatching { removeFiles(path) }.exceptionOrNull()?.let(failure::addSuppressed)
            }
            throw failure
        }

        var bodyFailure: Throwable? = null
        try {
            if (enableDynamicCompletion) {
                openLearningSettings()
                setDynamicCompletion(true)
                openDictionarySettingsFromMain()
            }
            action(files)
        } catch (failure: Throwable) {
            bodyFailure = failure
            throw failure
        } finally {
            val restoreFailures = restoreOriginalDictionaries(files, backupBytes, originalDynamicCompletion)
            if (restoreFailures.isEmpty()) {
                removeFiles(files.backup, files.fixture, files.exported, files.restored, files.systemFixture, files.recovery)
            } else {
                val recoveryError = AssertionError(
                    "辞書状態の復元に失敗しました。復旧情報を残しました: ${files.recovery}",
                    restoreFailures.first(),
                )
                restoreFailures.drop(1).forEach(recoveryError::addSuppressed)
                if (bodyFailure == null) throw recoveryError else bodyFailure.addSuppressed(recoveryError)
            }
        }
    }

    private fun restoreOriginalDictionaries(
        files: DictionaryFiles,
        backupBytes: ByteArray,
        originalDynamicCompletion: Boolean?,
    ): List<Throwable> {
        val suppressionFailure = runCatching {
            if (files.suppressionMayExist) {
                openDictionarySettings()
                restoreSuppression(files)
            }
        }.exceptionOrNull()

        // 非表示指定を解除できなければ、手動復旧に必要な由来を残します。
        val canRemoveSystem = files.systemImportStarted && !files.suppressionMayExist
        val systemRemovalFailure = runCatching {
            if (canRemoveSystem) {
                openDictionarySettings()
                check(removeSystemIfPresent(files.systemSourceName)) { "追加した試験辞書を削除できません" }
            }
        }.exceptionOrNull()

        val dictionaryRestoreFailure = runCatching {
            // 辞書の削除に失敗しても、開始時の個人辞書は可能な限り復元します。
            if (!canRemoveSystem || systemRemovalFailure != null) openDictionarySettings()
            replacePersonal(fileName(files.backup))
            applyDictionaryChanges()
            openDictionarySettingsFromMain()
            exportPersonal(fileName(files.restored))
            assertArrayEquals(
                "復元後の SAF 出力が開始時の個人辞書と一致しません: ${files.restored}\n${settingsWindowSummary()}",
                backupBytes,
                readFile(files.restored),
            )
        }.exceptionOrNull()

        val settingRestoreFailure = runCatching {
            if (originalDynamicCompletion != null) {
                openLearningSettings()
                setDynamicCompletion(originalDynamicCompletion)
            }
        }.exceptionOrNull()
        return listOfNotNull(suppressionFailure, systemRemovalFailure, dictionaryRestoreFailure, settingRestoreFailure)
    }

    private class DictionaryFiles {
        val id = "skk-saf-e2e-${UUID.randomUUID()}"
        private val prefix = "$DOWNLOADS/$id"
        // text/plain の CREATE_DOCUMENT が拡張子を補わない名前を使います。
        val backup = "$prefix-backup.utf8.txt"
        val fixture = "$prefix-fixture.utf8.txt"
        val exported = "$prefix-exported.utf8.txt"
        val restored = "$prefix-restored.utf8.txt"
        val systemFixture = "$prefix-system.utf8.txt"
        val recovery = "$prefix-recovery.json"
        val systemSourceName = "$id-system.utf8.txt"
        val readingSuffix = id.takeLast(12).map { character ->
            if (character.isDigit()) 'g' + (character - '0') else character
        }.joinToString("")
        val systemReading = "zz$readingSuffix"
        val systemCandidate = "試験システム候補${id.takeLast(8)}"
        var systemImportStarted = false
        var suppressionMayExist = false

        fun recoveryJson(originalDynamicCompletion: Boolean?) =
            JSONObject().put("test", id)
                .put("backup", backup)
                .put("fixture", fixture)
                .put("exported", exported)
                .put("restored", restored)
                .put("systemFixture", systemFixture)
                .put("systemSourceName", systemSourceName)
                .put("deletionReading", systemReading)
                .put("deletionCandidate", systemCandidate)
                .put("originalDynamicCompletion", originalDynamicCompletion ?: JSONObject.NULL)
                .toString() + "\n"
    }

    @Test fun touchCandidatesFillTheViewportAndPagePastTheFirstPredictionBatch() =
        withTouchKeysThroughSettings(instrumentation) {
            withExtendedPredictionThroughSettings(instrumentation, physical = true, block = ::checkTouchCandidatePages)
        }

    private fun checkTouchCandidatePages() {
        val path = "$DOWNLOADS/skk-saf-e2e-${UUID.randomUUID()}-pages.utf8.txt"
        val source = fileName(path)
        // 同じ幅の短い候補を、初回の予測取得件数を超えるように並べます。
        val short = "天地玄黄宇宙洪荒日月盈昃辰宿列張寒来暑往秋収冬蔵閏余成歳律呂調陽".map { "試験$it" }
        // 1列に2件収まり、本文を折り返さずにページ送りを確認できる幅にします。
        val long = listOf("甲", "乙", "丙").map { it.repeat(16) }
        val exact = short.take(9)
        val dictionary = listOf(
            "ぬめそ /${exact.joinToString("/")}/",
            "ぬめそら /${short.drop(exact.size).joinToString("/")}/",
            "らめそ /${long.joinToString("/")}/",
        ).joinToString("\n", postfix = "\n")
        var importStarted = false
        try {
            writeFile(path, dictionary.toByteArray(StandardCharsets.UTF_8))
            openDictionarySettings()
            importStarted = true
            addSystemDictionary(source)
            applyDictionaryChanges()

            fun firstShortPage(): List<String> {
                val page = awaitTouchCandidatePage(short, short.first())
                assertTrue("初回取得の残りが1ページ未満になる試験幅が必要です: $page", page.size in 9..15)
                assertEquals(short.take(page.size), page)
                return page
            }

            withTouchEditor { editor ->
                awaitComposingText(editor, "", "ぬめそ") { type("Numeso") }
                tapConversionSpace()
                // より長い読みを含む予測を終え、完全一致候補だけになってから選びます。
                awaitNode("完全一致候補の末尾へ切り替わりません") { root ->
                    descendants(touchCandidateContainer(root)).firstOrNull {
                        it.isVisibleToUser && !it.isEnabled && it.contentDescription == "次の候補ページ"
                    }
                }
                assertEquals(exact, awaitTouchCandidatePage(short, short.first()))
                awaitCommittedText(editor, short[7]) { tapTouchCandidate(short[7]) }
            }

            withTouchEditor { editor ->
                awaitComposingText(editor, "", "ぬめ") { type("Nume") }
                firstShortPage()
                awaitCommittedText(editor, short[7]) { tapTouchCandidate(short[7]) }
            }

            withTouchEditor { editor ->
                awaitComposingText(editor, "", "ぬめ") { type("Nume") }
                val first = firstShortPage()
                tapImeNode(awaitTouchControl("次の候補ページ"))
                val next = awaitTouchCandidatePage(short, short[first.size])
                assertEquals("1回の次ページ操作で順位を保ち、取得範囲をまたいで表示します",
                    short.drop(first.size).take(first.size), next)
                tapImeNode(awaitTouchControl("前の候補ページ"))
                assertEquals(first, awaitTouchCandidatePage(short, short.first()))
            }

            withTouchEditor { editor ->
                awaitComposingText(editor, "", "らめそ") { type("Rameso") }
                tapConversionSpace()
                assertEquals(long.take(2), awaitTouchCandidatePage(long, long.first()))
                tapConversionSpace()
                assertEquals(long.drop(2), awaitTouchCandidatePage(long, long[2]))
                awaitCommittedText(editor, long[2]) { tapTouchCandidate(long[2]) }
            }
        } finally {
            try {
                if (importStarted) {
                    openDictionarySettings()
                    check(removeSystemIfPresent(source)) { "試験用辞書を削除できません: $source" }
                    applyDictionaryChanges()
                }
            } finally {
                removeFiles(path)
            }
        }
    }

    private fun withTouchEditor(block: (EditText) -> Unit) {
        val intent = android.content.Intent(instrumentation.targetContext, InputTestActivity::class.java)
            .putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true)
        ActivityScenario.launch<InputTestActivity>(intent).use { scenario ->
            val editor = scenario.editorStartingWith("送信")
            awaitIme(editor) { scenario.onActivity { editor.requestFocus() } }
            scenario.onActivity {
                editor.context.getSystemService(InputMethodManager::class.java)
                    .showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
            }
            awaitTouchControl("10キーへ切替", "QWERTYへ切替")
            block(editor)
        }
    }

    private fun awaitTouchCandidatePage(words: List<String>, head: String): List<String> {
        val containerSelector = By.res(SKK_PACKAGE, "candidate_status_container").hasDescendant(By.desc(head))
        val container = device.wait(Until.findObject(containerSelector), UI_TIMEOUT_MS)
            ?: throw AssertionError("候補ページに $head が現れません\n${settingsWindowSummary()}")
        val stable = container.waitForStable(UI_TIMEOUT_MS, requireStableScreenshot = false)
        check(!stable.isTimeout) { "候補ページの配置が安定しません: $head\n${settingsWindowSummary()}" }
        var page = emptyList<String>()
        val started = SystemClock.elapsedRealtime()
        val reached = device.waitForUiState(UI_TIMEOUT_MS) {
            val candidateView = automation.windows.asSequence().mapNotNull { it.root }
                .firstNotNullOfOrNull(::touchCandidateContainer)
            val viewport = Rect().also { candidateView?.getBoundsInScreen(it) }
            val tiles = descendants(candidateView).mapNotNull { node ->
                val word = node.contentDescription?.toString()
                if (word == null || word !in words || !node.isVisibleToUser || !node.isClickable) return@mapNotNull null
                val bounds = Rect().also(node::getBoundsInScreen)
                if (bounds.isEmpty || !viewport.contains(bounds)) null else word to bounds
            }
            // 2段表示は列の上から下へ順位順に並びます。
            page = tiles.sortedWith(compareBy({ it.second.left }, { it.second.top })).map { it.first }
            page.firstOrNull() == head
        }
        if (!reached) throw AssertionError(stepTimeout("候補ページ送り", "可視の先頭候補「$head」",
            page.toString(), started, UI_TIMEOUT_MS) + "\n" + settingsWindowSummary())
        return page
    }

    private fun touchCandidateContainer(root: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        root.takeIf { it.packageName?.toString() == SKK_PACKAGE }
            ?.findAccessibilityNodeInfosByViewId("$SKK_PACKAGE:id/candidate_status_container")
            ?.firstOrNull { it.isVisibleToUser }

    private fun tapTouchCandidate(word: String) = tapImeNode(awaitNode("候補をタップできません: $word") { root ->
        descendants(touchCandidateContainer(root)).firstOrNull {
            it.isVisibleToUser && it.isClickable && it.contentDescription?.toString() == word
        }
    })

    private fun tapConversionSpace() {
        tapImeNode(awaitTouchControl("変換", "空白", "␣", windowType = AccessibilityWindowInfo.TYPE_INPUT_METHOD))
    }

    private fun awaitTouchControl(vararg labels: String, windowType: Int? = null): AccessibilityNodeInfo =
        awaitNode("画面キーボードの操作がありません: ${labels.joinToString()}", windowType) { root ->
            root.takeIf { it.packageName?.toString() == SKK_PACKAGE }?.let { descendants(it) }?.firstOrNull { node ->
                node.isVisibleToUser && node.isEnabled && node.isClickable &&
                    listOf(node.text, node.contentDescription).any { it?.toString() in labels }
            }
        }

    private fun tapImeNode(node: AccessibilityNodeInfo) {
        val bounds = Rect().also(node::getBoundsInScreen)
        assertTrue("タップ可能な範囲がありません: ${node.contentDescription}", !bounds.isEmpty)
        assertTrue(device.click(bounds.centerX(), bounds.centerY()))
    }

    private fun openDictionarySettings() {
        openMainSettings()
        openDictionarySettingsFromMain()
    }

    private fun openDictionarySettingsFromMain() {
        clickAppPreference("辞書の管理")
        awaitNode("辞書管理の読込が完了しません") { root ->
            root.takeIf { it.packageName?.toString() == SKK_PACKAGE }?.takeIf {
                val nodes = descendants(it)
                hasSettingsTitle(it, "辞書の管理") &&
                    nodes.none { node -> node.viewIdResourceName == "$SKK_PACKAGE:id/settings_status" && node.isVisibleToUser } &&
                    nodes.any { node -> node.viewIdResourceName == "$SKK_PACKAGE:id/settings_save" && node.isVisibleToUser && node.isEnabled }
            }
        }
    }

    private fun openLearningSettings() {
        openMainSettings()
        clickAppPreference("学習と補完")
        awaitNode("学習と補完の設定が開きません") { root -> root.takeIf { hasSettingsTitle(it, "学習と補完") } }
    }

    private fun openMainSettings() {
        // 前回失敗した SAF picker がタスク先頭に残っていても、設定画面まで確実に戻します。
        shell("am start -W -a android.intent.action.VIEW -f 0x14000000 -n $SKK_PACKAGE/.SettingsActivity")
        check(device.wait(Condition<UiDevice, Boolean> { mainSettingsVisible() }, UI_TIMEOUT_MS)) {
            "設定の起動後にメイン画面がありません\n${settingsWindowSummary()}"
        }
    }

    private fun dynamicCompletionEnabled(): Boolean = dynamicCompletionSwitch().isChecked

    private fun setDynamicCompletion(enabled: Boolean) {
        val current = dynamicCompletionSwitch()
        val changed = current.isChecked != enabled
        if (changed) {
            assertTrue("動的補完の設定を変更できません", clickNodeOrParent(current))
        }
        awaitNode("動的補完の設定が反映されません: $enabled") { root ->
            root.takeIf { it.packageName?.toString() == SKK_PACKAGE }
                ?.let { findPreferenceSwitch(it, DYNAMIC_COMPLETION_LABEL) }
                ?.takeIf { it.isChecked == enabled }
        }
        if (changed) {
            awaitMainSettingsAfterAction("学習と補完の保存") {
                clickAppViewId("$SKK_PACKAGE:id/settings_save", "学習と補完の保存ボタンがありません")
            }
        } else {
            openMainSettings()
        }
    }

    private fun dynamicCompletionSwitch(): AccessibilityNodeInfo =
        findSettingsPreference(DYNAMIC_COMPLETION_LABEL) { list, _ -> findPreferenceSwitch(list, DYNAMIC_COMPLETION_LABEL) }
            ?: throw AssertionError("動的補完の設定がありません")

    private fun findPreferenceSwitch(root: AccessibilityNodeInfo, title: String): AccessibilityNodeInfo? {
        val titleNode = descendants(root).firstOrNull {
            it.isVisibleToUser && it.text?.toString() == title
        } ?: return null
        var row: AccessibilityNodeInfo? = titleNode
        while (row != null) {
            descendants(row).firstOrNull {
                it.isCheckable && it.isVisibleToUser
            }?.let { return it }
            row = row.parent
        }
        return null
    }

    private fun exportPersonal(fileName: String) {
        clickAppPreference("個人辞書をファイルに保存")
        selectDownloads()
        awaitEditableFileName(fileName)
        val save = awaitDocumentsNode("DocumentsUI の保存ボタンがありません: $fileName") { root ->
            root.findAccessibilityNodeInfosByViewId("android:id/button1").firstOrNull { it.isEnabled && it.isClickable }
        }
        assertTrue("ファイルを保存できません: $fileName", save.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        awaitSettingsState("SAF 書き出し: $fileName", "辞書管理に戻り、書き出し完了を表示") {
            val root = foregroundAppRoot()
            val status = root?.findAccessibilityNodeInfosByViewId("$SKK_PACKAGE:id/settings_status").orEmpty()
            hasSettingsTitle(root, "辞書の管理") && status.any {
                it.isVisibleToUser && it.text?.startsWith("個人辞書を書き出しました。") == true
            }
        }
        check(fileExists("$DOWNLOADS/$fileName")) { "書き出したファイルがありません: $fileName" }
    }

    private fun replacePersonal(fileName: String) {
        clickAppPreference("個人辞書をファイルで置き換える")
        selectDownloads()
        awaitFileAndOpen(fileName)
        awaitDocumentsUiClosed()
        awaitTextVisible("適用前の確認")
        clickText("適用する")
        awaitTextVisible("変更はまだ保存されていません")
    }

    private fun addSystemDictionary(fileName: String) {
        clickText("辞書を追加")
        clickSourceDialogItem("ファイル")
        selectDownloads()
        awaitFileAndOpen(fileName)
        awaitDocumentsUiClosed()
        awaitTextVisible("適用前の確認")
        clickText("適用する")
        awaitTextVisible("変更はまだ保存されていません")
        if (findExactAppTextWithScroll(fileName) == null) {
            throw AssertionError("追加辞書が一覧へ現れません: $fileName")
        }
    }

    private fun applyDictionaryChanges() {
        awaitMainSettingsAfterAction("辞書管理の保存") {
            clickAppViewId("$SKK_PACKAGE:id/settings_save", "辞書管理の保存ボタンがありません")
        }
    }

    // 保存後の通知とアクセシビリティの窓一覧は、異なる順序で更新される場合があります。
    private fun awaitMainSettingsAfterAction(stage: String, action: () -> Unit) {
        action()
        awaitSettingsState(stage, "前面の設定一覧「設定」") { mainSettingsVisible() }
    }

    private fun awaitSettingsState(step: String, expected: String, matches: () -> Boolean) {
        val started = SystemClock.elapsedRealtime()
        if (!device.waitForUiState(UI_TIMEOUT_MS, matches)) {
            throw AssertionError(stepTimeout(step, expected, settingsWindowSummary(), started, UI_TIMEOUT_MS))
        }
    }

    private fun mainSettingsVisible(): Boolean = hasSettingsTitle(foregroundAppRoot(), "設定")

    private fun foregroundAppRoot(): AccessibilityNodeInfo? {
        val active = automation.rootInActiveWindow
        if (active?.packageName?.toString() == SKK_PACKAGE && active.isVisibleToUser) return active
        return automation.windows.firstOrNull {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION && (it.isActive || it.isFocused)
        }?.root?.takeIf { it.packageName?.toString() == SKK_PACKAGE && it.isVisibleToUser }
    }

    private fun hasSettingsTitle(root: AccessibilityNodeInfo?, title: String): Boolean =
        root?.takeIf { it.isVisibleToUser && it.packageName?.toString() == SKK_PACKAGE }
            ?.findAccessibilityNodeInfosByViewId("$SKK_PACKAGE:id/settings_top_bar")
            ?.any { toolbar ->
                toolbar.isVisibleToUser && toolbar.findAccessibilityNodeInfosByText(title).any {
                    it.isVisibleToUser && it.text?.toString() == title
                }
            } == true

    private fun settingsWindowSummary(): String {
        fun summary(root: AccessibilityNodeInfo?): String {
            val views = descendants(root).asSequence()
                .filter { it.isVisibleToUser && (it.text != null || it.contentDescription != null) }
                .take(16).map { "${it.viewIdResourceName}:${it.text ?: it.contentDescription}" }.toList()
            return "id=${root?.windowId}, package=${root?.packageName}, views=$views"
        }
        val active = summary(automation.rootInActiveWindow)
        val listed = automation.windows.joinToString { window ->
            "id=${window.id}, type=${window.type}, active=${window.isActive}, focused=${window.isFocused}, " +
                summary(window.root)
        }
        return "rootInActiveWindow=[$active], windows=[$listed]"
    }

    /** 一意な由来・読み・候補がそろう行の解除を確認します。 */
    private fun restoreSuppression(files: DictionaryFiles) {
        val sourceName = files.systemSourceName
        val reading = files.systemReading
        val candidate = files.systemCandidate
        val detail = "$sourceName　読み: $reading　送り: なし"
        val row = findPreferenceWithScroll(candidate, detail)
            ?: throw AssertionError("削除したシステム候補の非表示指定が一覧にありません: $detail　候補: $candidate")
        assertTrue("対象の非表示候補を選べません", clickNodeOrParent(row))
        awaitTextVisible("候補を再表示する")
        awaitTextVisible(sourceName)
        awaitTextVisible("読み: $reading")
        awaitTextVisible("候補: $candidate")
        clickAppDialogPositive("再表示する")
        awaitTextVisible("非表示の指定を解除しました")
        files.suppressionMayExist = false
    }

    /** 一意なファイル名の追加辞書行だけを削除します。存在しなければ何も変更しません。 */
    private fun removeSystemIfPresent(sourceName: String): Boolean {
        val action = findExactAppTextWithScroll("${sourceName}を削除")
            // 追加途中の失敗では辞書自体が存在しない場合があります。個人辞書の復元を妨げません。
            ?: return findSystemSource(sourceName) == null
        assertTrue("対象の追加辞書を選べません", clickNodeOrParent(action))
        awaitTextVisible("追加辞書の削除")
        awaitTextVisible("「$sourceName」を削除します。個人辞書の登録・学習内容は削除されません。")
        clickAppDialogPositive("削除")
        awaitSettingsState("追加辞書の削除: $sourceName", "確認ダイアログを閉じ、未保存の変更を表示") {
            val root = foregroundAppRoot()
            hasSettingsTitle(root, "辞書の管理") &&
                descendants(root).any { it.isVisibleToUser && it.text?.toString() == "変更はまだ保存されていません" }
        }
        assertTrue("追加辞書を削除できません: $sourceName", findSystemSource(sourceName) == null)
        return true
    }

    private fun findPreferenceWithScroll(
        title: String,
        summary: String,
    ): AccessibilityNodeInfo? = findSettingsPreference(title) { list, visible ->
        visible.asSequence().filter { it.text?.toString() == title }.mapNotNull { anchor ->
            generateSequence(anchor.parent) { it.parent }.takeWhile { it != list }
                .firstOrNull { row -> descendants(row).any { it.text?.toString() == summary } }
        }.firstOrNull()
    }

    private fun findExactAppTextWithScroll(text: String): AccessibilityNodeInfo? =
        findSettingsPreference(text) { _, visible ->
            visible.firstOrNull { it.text?.toString() == text || it.contentDescription?.toString() == text }
        }

    private fun findSystemSource(sourceName: String): AccessibilityNodeInfo? =
        findSettingsPreference(sourceName) { _, visible ->
            visible.firstOrNull { isSourceLabel(it, sourceName) }
        }

    private fun findSettingsPreference(
        label: String,
        find: (AccessibilityNodeInfo, List<AccessibilityNodeInfo>) -> AccessibilityNodeInfo?,
    ): AccessibilityNodeInfo? {
        val list = device.wait(Until.findObject(By.res(SKK_PACKAGE, "recycler_view")), UI_TIMEOUT_MS)
            ?: throw AssertionError("設定一覧がありません: $label\n${settingsWindowSummary()}")
        check(list.wait(Condition<UiObject2, Boolean> {
            val viewport = it.accessibilityNodeInfo
            viewport?.collectionInfo != null && viewport.childCount > 0
        }, UI_TIMEOUT_MS)) { "設定一覧の行が表示されません: $label\n${settingsWindowSummary()}" }
        val loading = By.pkg(SKK_PACKAGE).text("候補の状態を確認しています。")
        fun match(list: UiObject2): AccessibilityNodeInfo? {
            // 非表示候補の行へスクロールした時点で、その行の読込完了を待ちます。
            if (list.hasObject(loading)) {
                check(device.wait(Until.gone(loading), UI_TIMEOUT_MS)) {
                    "非表示候補の読込が完了しません\n${settingsWindowSummary()}"
                }
            }
            val viewport = list.accessibilityNodeInfo ?: return null
            return find(viewport, descendants(viewport).filter { it.isVisibleToUser })
        }
        return list.findInVerticalList(Direction.UP, ::match) ?: list.findInVerticalList(Direction.DOWN, ::match)
    }

    private fun isSourceLabel(node: AccessibilityNodeInfo, sourceName: String): Boolean {
        val text = node.text?.toString()
        return text == sourceName || (
            node.className?.toString() == Switch::class.java.name &&
                (text == "$sourceName ON" || text == "$sourceName OFF")
            )
    }

    private fun clickAppDialogPositive(label: String) {
        val button = awaitNode("確認ダイアログの操作ボタンがありません: $label") { root ->
            root.takeIf { it.packageName?.toString() == SKK_PACKAGE }
                ?.findAccessibilityNodeInfosByViewId("android:id/button1")
                ?.firstOrNull { it.text?.toString() == label && it.isEnabled && it.isClickable }
        }
        assertTrue("確認ダイアログを操作できません: $label",
            button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun awaitEditableFileName(fileName: String) {
        awaitDocumentsNode("DocumentsUI の保存名欄がありません") { root ->
            root.findAccessibilityNodeInfosByViewId("android:id/title").firstOrNull {
                it.className?.toString() == EditText::class.java.name
            }
        }.also { node ->
            assertTrue("DocumentsUI の保存名を設定できません", node.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, fileName) },
            ))
        }
        awaitDocumentsNode("DocumentsUI の保存名が UUID fixture へ更新されません: $fileName") { root ->
            root.findAccessibilityNodeInfosByViewId("android:id/title").firstOrNull {
                it.className?.toString() == EditText::class.java.name && it.text?.toString() == fileName
            }
        }
    }

    private fun awaitFileAndOpen(fileName: String) {
        // Google 版 DocumentsUI は title/item_root を clickable=false として公開するため、
        // キャッシュ無効化と安定したジェスチャーを備える UIAutomator で完全一致の行を操作します。
        val root = awaitDocumentsNode("DocumentsUI のファイル一覧がありません") { it }
        val picker = root.packageName.toString()
        val toggle = device.findObject(By.pkg(picker).desc(java.util.regex.Pattern.compile("List view|リスト表示")))
        toggle?.click()
        val fileSelector = By.pkg(picker).res("android", "title").text(fileName)
        val list = device.wait(Until.findObject(By.res(picker, "dir_list")), UI_TIMEOUT_MS)
            ?: throw AssertionError("Downloads のファイル一覧がありません: $fileName\n${settingsWindowSummary()}")
        val file = list.findObject(fileSelector)
            ?: list.scrollUntil(Direction.UP, Until.findObject(fileSelector))
            ?: list.scrollUntil(Direction.DOWN, Until.findObject(fileSelector))
            ?: throw AssertionError("Downloads に fixture が表示されません: $fileName\n${settingsWindowSummary()}")
        file.click()
        // 端末によってファイル行のタップで確定する場合と、追加の「開く」が必要な場合があります。
        val open = By.pkg(picker).text(java.util.regex.Pattern.compile("開く|Open|OPEN")).enabled(true)
        check(device.wait(Condition<UiDevice, Boolean> {
            !device.hasObject(By.pkg(picker)) || device.hasObject(open)
        }, UI_TIMEOUT_MS)) { "ファイル選択後の画面を識別できません: $fileName\n${settingsWindowSummary()}" }
        device.findObject(open)?.click()
    }

    private fun selectDownloads() {
        val initial = awaitDocumentsNode("DocumentsUI が開きません") { it }
        if (isDownloadsDirectory(initial)) return
        clickAnyText(true, "ストレージを表示", "Show roots", "ナビゲーション ドロワーを開く")
        clickAnyText(true, "ダウンロード", "Downloads")
        awaitDocumentsNode("Downloads へ移動できません") { root -> root.takeIf { isDownloadsDirectory(it) } }
    }

    private fun clickSourceDialogItem(text: String) {
        awaitTextVisible("辞書の追加元")
        val list = device.wait(Until.findObject(By.pkg(SKK_PACKAGE).clazz("android.widget.ListView")), UI_TIMEOUT_MS)
            ?: throw AssertionError("辞書の追加元の一覧がありません")
        val selector = By.text(text)
        val item = list.findObject(selector) ?: list.scrollUntil(Direction.DOWN, Until.findObject(selector))
            ?: throw AssertionError("辞書の追加元に項目がありません: $text")
        item.click()
    }

    private fun clickText(text: String) = clickAnyText(false, text)

    private fun clickAppPreference(text: String) {
        val node = findExactAppTextWithScroll(text)
            ?: throw AssertionError("設定項目がありません: $text")
        assertTrue("設定項目を操作できません: $text", clickNodeOrParent(node))
    }

    private fun clickAnyText(picker: Boolean, vararg labels: String) {
        val node = awaitNode("操作対象がありません: ${labels.joinToString()}") { root ->
            val inTarget = if (picker) isDocumentsUi(root) else root.packageName?.toString() == SKK_PACKAGE
            if (!inTarget) return@awaitNode null
            labels.asSequence().flatMap { root.findAccessibilityNodeInfosByText(it).asSequence() }
                .firstOrNull { it.isVisibleToUser && it.isEnabled &&
                    (it.text?.toString() in labels || it.contentDescription?.toString() in labels) }
        }
        assertTrue("操作できません: ${labels.joinToString()}", clickNodeOrParent(node))
    }

    private fun isDownloadsDirectory(root: AccessibilityNodeInfo): Boolean {
        val labels = setOf("ダウンロード", "Downloads")
        return descendants(root).any { node ->
            node.text?.toString() in labels && node.viewIdResourceName?.endsWith(":id/breadcrumb_text") == true
        } || root.findAccessibilityNodeInfosByText("FILES IN DOWNLOADS")
            .any { it.text?.toString() == "FILES IN DOWNLOADS" } ||
            // API26 の Downloads は breadcrumb ではなく toolbar の直下に表示されます。
            DOCUMENTS_UI_PACKAGES.any { packageName ->
                root.findAccessibilityNodeInfosByViewId("$packageName:id/toolbar").any { toolbar ->
                    descendants(toolbar).any { it.isVisibleToUser && it.text?.toString() in labels }
                }
            }
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        val target = generateSequence(node) { it.parent }.firstOrNull { it.isEnabled && it.isClickable }
        return target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    private fun awaitImeLabel(id: String, text: String) {
        awaitNode("IME の表示を確認できません: $id / $text") { root ->
            root.findAccessibilityNodeInfosByViewId("$SKK_PACKAGE:id/$id").firstOrNull {
                it.isVisibleToUser && it.text?.toString() == text
            }
        }
    }

    private fun awaitTextVisible(text: String) {
        awaitNode("表示が更新されません: $text") { root ->
            root.takeIf { it.packageName?.toString() == SKK_PACKAGE }
                ?.findAccessibilityNodeInfosByText(text)?.firstOrNull { it.isVisibleToUser }
        }
    }

    private fun awaitTextNotVisible(text: String) {
        check(device.wait(Until.gone(By.pkg(SKK_PACKAGE).textContains(text)), UI_TIMEOUT_MS)) {
            "表示が消えません: $text\n${settingsWindowSummary()}"
        }
    }

    private fun awaitDocumentsUiClosed() {
        check(device.wait(Condition<UiDevice, Boolean> { automation.windows.none { isDocumentsUi(it.root) } }, UI_TIMEOUT_MS)) {
            "DocumentsUI が結果を返しません\n${settingsWindowSummary()}"
        }
    }

    private fun awaitDocumentsNode(
        message: String,
        find: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?,
    ): AccessibilityNodeInfo = awaitNode(message) { root ->
        root.takeIf(::isDocumentsUi)?.let(find)
    }

    private fun isDocumentsUi(root: AccessibilityNodeInfo?): Boolean =
        root?.packageName?.toString() in DOCUMENTS_UI_PACKAGES

    private fun clickAppViewId(id: String, message: String) {
        val node = awaitNode(message) { root ->
            root.takeIf { it.packageName?.toString() == SKK_PACKAGE }
                ?.findAccessibilityNodeInfosByViewId(id)
                ?.firstOrNull { it.isEnabled && it.isClickable }
        }
        assertTrue(message, node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun awaitNode(
        message: String,
        windowType: Int? = null,
        find: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?,
    ): AccessibilityNodeInfo {
        val started = SystemClock.elapsedRealtime()
        return device.wait(Condition<UiDevice, AccessibilityNodeInfo?> {
            val activeMatch = if (windowType == null) automation.rootInActiveWindow?.let(find) else null
            activeMatch ?: automation.windows.asSequence().filter { windowType == null || it.type == windowType }
                .mapNotNull { it.root }.firstNotNullOfOrNull(find)
        }, UI_TIMEOUT_MS) ?: throw AssertionError(
            stepTimeout(message, "対象の表示", settingsWindowSummary(), started, UI_TIMEOUT_MS),
        )
    }

    private fun awaitIme(editor: EditText, focus: () -> Unit) {
        assertEquals("選択された入力方法", SKK_IME, shell("settings get secure default_input_method").trim())
        awaitEditorReady(editor, UI_TIMEOUT_MS, action = focus)
    }

    private fun ActivityScenario<InputTestActivity>.editorStartingWith(hint: String): EditText {
        lateinit var editor: EditText
        onActivity { activity ->
            editor = descendants(activity.window.decorView).filterIsInstance<EditText>().first {
                it.hint.toString().startsWith(hint)
            }
        }
        return editor
    }

    private fun type(value: String) {
        instrumentation.sendStringSync(value)
    }

    private fun key(code: Int, meta: Int = 0) {
        val now = SystemClock.uptimeMillis()
        instrumentation.sendKeySync(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        instrumentation.sendKeySync(KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, meta,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
    }

    /** 候補確定だけを行い、入力先の改行・送信設定には依存しません。 */
    private fun confirmCandidate() = key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)

    private fun convertAbbreviation(editor: EditText, prefix: String, reading: String, candidate: String,
        action: () -> Unit) {
        awaitComposingText(editor, prefix, reading, action)
        awaitComposingText(editor, prefix, candidate) { key(KeyEvent.KEYCODE_SPACE) }
    }

    private fun awaitComposingText(editor: EditText, prefix: String, composing: String, action: () -> Unit = {}) {
        val expected = prefix + composing
        expectEditorState(editor, UI_TIMEOUT_MS, "読みまたは変換候補を表示", "本文「$expected」、未確定範囲 ${prefix.length}:${expected.length}", action = action) {
            val editable = editor.text
            editable.toString() == expected && BaseInputConnection.getComposingSpanStart(editable) == prefix.length &&
                BaseInputConnection.getComposingSpanEnd(editable) == expected.length
        }
    }

    private fun awaitCommittedText(editor: EditText, expected: String, action: () -> Unit) =
        expectEditorState(editor, UI_TIMEOUT_MS, "変換結果の確定", "本文「$expected」、未確定範囲なし、選択 ${expected.length}", action = action) {
            val editable = editor.text
            editable.toString() == expected && BaseInputConnection.getComposingSpanStart(editable) == -1 &&
                BaseInputConnection.getComposingSpanEnd(editable) == -1 &&
                editor.selectionStart == editable.length && editor.selectionEnd == editable.length
        }

    private fun writeFile(path: String, bytes: ByteArray) {
        shell("printf %s ${Base64.getEncoder().encodeToString(bytes)} | base64 -d > $path")
        assertArrayEquals("fixture を作成できません: $path", bytes, readFile(path))
    }

    private fun readFile(path: String): ByteArray = Base64.getMimeDecoder().decode(shell("base64 $path"))

    private fun removeFiles(vararg paths: String) {
        paths.forEach { path ->
            check(path.startsWith("$DOWNLOADS/skk-saf-e2e-"))
            shell("rm -f -- $path")
            check(!fileExists(path)) { "テスト用ファイルを削除できません: $path" }
        }
    }

    private fun fileExists(path: String): Boolean = shell("if test -e $path; then echo yes; fi").trim() == "yes"

    /** UiAutomation の空白分割を避け、復号したスクリプトを終了状態付きで sh へ渡します。 */
    private fun shell(command: String): String {
        val marker = "__SKK_SAF_EXIT__="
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

    private fun descendants(view: View?): List<View> = when (view) {
        null -> emptyList()
        is ViewGroup -> listOf(view) + (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) }
        else -> listOf(view)
    }

    private fun descendants(node: AccessibilityNodeInfo?): List<AccessibilityNodeInfo> = when (node) {
        null -> emptyList()
        else -> listOf(node) + (0 until node.childCount).flatMap { descendants(node.getChild(it)) }
    }

    private companion object {
        const val SKK_PACKAGE = "se.haya.skk"
        const val SKK_IME = "$SKK_PACKAGE/.SkkInputMethodService"
        const val DYNAMIC_COMPLETION_LABEL = "見出し語の補完"
        val DOCUMENTS_UI_PACKAGES = setOf("com.google.android.documentsui", "com.android.documentsui")
        const val DOWNLOADS = "/sdcard/Download"
        const val UI_TIMEOUT_MS = 10_000L
    }
}
