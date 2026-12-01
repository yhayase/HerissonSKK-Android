package se.haya.skk.testeditor

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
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
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import org.junit.Assert.assertArrayEquals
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
    private val device = UiDevice.getInstance(instrumentation)
    private val automation: UiAutomation = instrumentation.uiAutomation.apply {
        serviceInfo = serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
    }

    @Test fun replacePersonalThroughSafPublishesToImeAndExportsThenRestoresBackup() {
        val id = "skk-saf-e2e-${UUID.randomUUID()}"
        // text/plain の CREATE_DOCUMENT が拡張子を補わない名前を使い、shell 側の検証名と一致させます。
        val backup = "$DOWNLOADS/$id-backup.utf8.txt"
        val fixture = "$DOWNLOADS/$id-fixture.utf8.txt"
        val learned = "$DOWNLOADS/$id-learned.utf8.txt"
        val exported = "$DOWNLOADS/$id-exported.utf8.txt"
        val restored = "$DOWNLOADS/$id-restored.utf8.txt"
        val systemFixture = "$DOWNLOADS/$id-system.utf8.txt"
        val recovery = "$DOWNLOADS/$id-recovery.json"
        val systemSourceName = fileName(systemFixture)
        val uniqueReadingSuffix = id.filter(Char::isLetterOrDigit).takeLast(12).map { character ->
            if (character.isDigit()) 'g' + (character - '0') else character
        }.joinToString("")
        val registrationReading = "zr$uniqueReadingSuffix"
        val deletionReading = "zz$uniqueReadingSuffix"
        val deletionCandidate = "削除検証候補" + id.takeLast(8)
        val fixtureBytes = """
            てすと /統合候補;E2E注釈/
            に /二/
            にほん /日本;第一注釈/二本;第二注釈/
            na# /第#0;数値注釈/
            nb# /#1/
            nc# /#2/
            nd# /#3/
            ne# /地域:#4;外側注釈/
            nf# /#5/
            ng# /#8/
            nh# /#9/
            314 /北区;内側注釈/
        """.trimIndent().plus("\n").toByteArray(StandardCharsets.UTF_8)
        var backupBytes: ByteArray? = null
        var recoveryWritten = false
        var systemImported = false
        var suppressionCreated = false
        var suppressionRestored = false
        var systemRemoved = false
        var originalDynamicCompletion: Boolean? = null
        var dynamicSettingTouched = false
        var dynamicSettingRestored = false
        var bodyFailure: Throwable? = null

        try {
            writeFile(fixture, fixtureBytes)
            writeFile(systemFixture, "$deletionReading /$deletionCandidate/\n".toByteArray(StandardCharsets.UTF_8))
            openLearningSettings()
            originalDynamicCompletion = dynamicCompletionEnabled()
            openDictionarySettings()

            exportPersonal(fileName(backup))
            backupBytes = readFile(backup)
            assertTrue("バックアップを書き出せません", backupBytes.isNotEmpty())
            writeFile(recovery, recoveryJson(
                id, backup, fixture, learned, exported, restored,
                systemFixture, systemSourceName, deletionReading, deletionCandidate,
                checkNotNull(originalDynamicCompletion),
            ).toByteArray(StandardCharsets.UTF_8))
            recoveryWritten = true

            openLearningSettings()
            // 操作後の表示確認に失敗しても元の設定へ戻すため、クリック前に復元対象として記録します。
            dynamicSettingTouched = true
            setDynamicCompletion(true)
            openDictionarySettings()
            replacePersonal(fileName(fixture))
            // この呼出し中に永続化して後続の UI 検証だけが失敗しても、finally で必ず探索します。
            systemImported = true
            addSystemDictionary(systemSourceName)
            applyDictionaryChanges()

            val noLearningIntent = android.content.Intent(instrumentation.targetContext, InputTestActivity::class.java)
                .putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true)
            ActivityScenario.launch<InputTestActivity>(noLearningIntent).use { scenario ->
                val editor = scenario.editorStartingWith("複数行 A")
                scenario.onActivity { editor.requestFocus() }
                awaitIme(editor)
                key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
                type("Ni")
                awaitTextVisible("補完候補: に【ほん】")
                key(KeyEvent.KEYCODE_SPACE)
                confirmCandidate()
                awaitText(editor, "二")
            }

            // 新しい入力欄は設定を読み直し、Right で受諾した場合だけ補完後の読みを変換します。
            ActivityScenario.launch<InputTestActivity>(noLearningIntent).use { scenario ->
                val editor = scenario.editorStartingWith("複数行 A")
                scenario.onActivity { editor.requestFocus() }
                awaitIme(editor)
                key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
                type("Ni")
                awaitTextVisible("補完候補: に【ほん】")
                key(KeyEvent.KEYCODE_DPAD_RIGHT)
                key(KeyEvent.KEYCODE_SPACE)
                confirmCandidate()
                awaitText(editor, "日本")
            }

            ActivityScenario.launch(InputTestActivity::class.java).use { scenario ->
                val editor = scenario.editorStartingWith("複数行 A")
                scenario.onActivity { editor.requestFocus() }
                awaitIme(editor)
                key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
                type("Tesuto ")
                confirmCandidate()
                awaitText(editor, "統合候補")
            }

            // 同じ入力欄の setText に伴う選択通知が遅れて次の打鍵へ混ざらないよう、新しい入力欄で検証します。
            ActivityScenario.launch(InputTestActivity::class.java).use { scenario ->
                val editor = scenario.editorStartingWith("複数行 A")
                scenario.onActivity { editor.requestFocus() }
                awaitIme(editor)
                key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
                type("Nihon")
                key(KeyEvent.KEYCODE_SPACE)
                key(KeyEvent.KEYCODE_SPACE)
                confirmCandidate()
                awaitText(editor, "二本")
                // 保存完了待ちや別セッションを挟まず、直後の変換でも選択結果を優先します。
                type("Nihon ")
                awaitText(editor, "二本二本")
                confirmCandidate()
                awaitText(editor, "二本二本")
            }

            ActivityScenario.launch(InputTestActivity::class.java).use { scenario ->
                val registrationEditor = scenario.editorStartingWith("複数行 B")
                scenario.onActivity { registrationEditor.requestFocus() }
                awaitIme(registrationEditor)
                key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
                // 自動導入された一般辞書と衝突しない英字見出しで、単語登録への遷移を検証します。
                type("/$registrationReading ")
                type("tango")
                // 単語登録の本文確定は登録状態の Enter として検証します。
                key(KeyEvent.KEYCODE_ENTER)
                awaitText(registrationEditor, "たんご")
            }

            ActivityScenario.launch(InputTestActivity::class.java).use { scenario ->
                val editor = scenario.editorStartingWith("複数行 A")
                scenario.onActivity { editor.requestFocus() }
                awaitIme(editor)
                key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
                type("/$deletionReading ")
                awaitText(editor, deletionCandidate)

                key(KeyEvent.KEYCODE_X, KeyEvent.META_SHIFT_ON)
                awaitTextVisible("削除確認: $deletionReading → $deletionCandidate")
                type("n")
                awaitText(editor, deletionCandidate)
                awaitTextNotVisible("削除確認: $deletionReading → $deletionCandidate")

                key(KeyEvent.KEYCODE_X, KeyEvent.META_SHIFT_ON)
                awaitTextVisible("削除確認: $deletionReading → $deletionCandidate")
                // y の保存完了直後に表示検証が失敗しても、復元対象を見失わないよう先に記録します。
                suppressionCreated = true
                type("y")
                awaitText(editor, deletionReading)
                awaitTextNotVisible("単語登録")
            }

            openDictionarySettings()
            assertTrue(
                "削除したシステム候補の非表示指定が一覧にありません",
                restoreSuppressionIfPresent(systemSourceName, deletionReading, deletionCandidate),
            )
            suppressionRestored = true
            awaitTextVisible("非表示の指定を解除しました")

            val deletionVerificationIntent = android.content.Intent(
                instrumentation.targetContext, InputTestActivity::class.java,
            ).putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true)
            ActivityScenario.launch<InputTestActivity>(deletionVerificationIntent).use { scenario ->
                val editor = scenario.editorStartingWith("複数行 A")
                scenario.onActivity { editor.requestFocus() }
                awaitIme(editor)
                key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
                type("/$deletionReading ")
                awaitText(editor, deletionCandidate)
                confirmCandidate()
                awaitText(editor, deletionCandidate)
            }

            openDictionarySettings()
            exportPersonal(fileName(learned))
            val learnedText = readFile(learned).toString(StandardCharsets.UTF_8)
            assertTrue("選択候補が先頭へ学習されません", learnedText.contains("にほん /二本;第二注釈/日本;第一注釈/"))

            ActivityScenario.launch(InputTestActivity::class.java).use { scenario ->
                val editor = scenario.editorStartingWith("複数行 A")
                scenario.onActivity { editor.requestFocus() }
                awaitIme(editor)
                key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
                type("Nihon ")
                confirmCandidate()
                awaitText(editor, "二本")
            }

            ActivityScenario.launch<InputTestActivity>(noLearningIntent).use { scenario ->
                val editor = scenario.editorStartingWith("複数行 A")
                scenario.onActivity { editor.requestFocus() }
                awaitIme(editor)
                key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
                type("Nihon")
                key(KeyEvent.KEYCODE_SPACE)
                key(KeyEvent.KEYCODE_SPACE)
                confirmCandidate()
                awaitText(editor, "日本")
            }

            ActivityScenario.launch(InputTestActivity::class.java).use { scenario ->
                val editor = scenario.editorStartingWith("複数行 A")
                val numericCases = listOf(
                    "na12" to "第12", "nb2048" to "２０４８", "nc2048" to "二〇四八",
                    "nd2048" to "二千四十八", "ne314" to "地域:北区", "nf10000" to "壱萬",
                    "ng7654321" to "7,654,321", "nh73" to "７三",
                )
                scenario.onActivity { editor.requestFocus() }
                awaitIme(editor)
                var expectedText = ""
                // 変換候補の表示でも本文が一致するため、確定とカーソル位置を確認してから次を入力します。
                for ((reading, expected) in numericCases) {
                    key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
                    type("/$reading ")
                    confirmCandidate()
                    expectedText += expected
                    awaitCommittedText(editor, expectedText)
                }
            }

            openDictionarySettings()
            exportPersonal(fileName(exported))
            val exportedText = readFile(exported).toString(StandardCharsets.UTF_8)
            assertTrue("SAF 書き出しに見出し語がありません", exportedText.contains("てすと /統合候補;E2E注釈/"))
            assertTrue("物理キー登録が個人辞書へ保存されません",
                exportedText.contains("$registrationReading /たんご/"))
            assertTrue("学習候補または注釈が SAF 書き出しで失われました", exportedText.contains("にほん /二本;第二注釈/日本;第一注釈/"))
            assertTrue("数値学習で元テンプレートが失われました", exportedText.contains("na# /第#0;数値注釈/"))
            assertTrue("数値の展開済み本文を別見出しへ学習しました", !exportedText.lineSequence().any { it.startsWith("na12 ") })
            assertTrue("再検索で外側テンプレートの注釈が失われました", exportedText.contains("ne# /地域:#4;外側注釈/"))
            assertTrue("システム候補の削除確認で個人辞書へ登録または学習しました",
                exportedText.lineSequence().none { it.startsWith("$deletionReading ") || it.contains(deletionCandidate) })
        } catch (failure: Throwable) {
            bodyFailure = failure
            throw failure
        } finally {
            if (recoveryWritten) {
                val dictionaryRestoreFailure = runCatching {
                    openDictionarySettings()
                    if (!suppressionRestored) {
                        val restoredSuppression = restoreSuppressionIfPresent(
                            systemSourceName, deletionReading, deletionCandidate,
                        )
                        if (suppressionCreated && !restoredSuppression) {
                            throw AssertionError("作成した非表示指定を復元できません")
                        }
                        suppressionRestored = true
                    }
                    if (!systemRemoved) {
                        val removedSystem = removeSystemIfPresent(systemSourceName)
                        if (systemImported && !removedSystem) {
                            throw AssertionError("追加した試験辞書を削除できません")
                        }
                        systemRemoved = true
                    }
                    replacePersonal(fileName(backup))
                    applyDictionaryChanges()
                    openDictionarySettings()
                    exportPersonal(fileName(restored))
                    assertArrayEquals("個人辞書を開始時の内容へ戻せません", checkNotNull(backupBytes), readFile(restored))
                }.exceptionOrNull()
                val settingRestoreFailure = runCatching {
                    if (dynamicSettingTouched) {
                        openLearningSettings()
                        setDynamicCompletion(checkNotNull(originalDynamicCompletion))
                        dynamicSettingRestored = true
                    }
                }.exceptionOrNull()
                val restoreFailures = listOfNotNull(dictionaryRestoreFailure, settingRestoreFailure)
                if (restoreFailures.isEmpty()) {
                    removeFiles(backup, fixture, learned, exported, restored, systemFixture, recovery)
                } else {
                    val recoveryError = AssertionError(
                        "辞書状態の復元に失敗しました。復旧情報を残しました: $recovery " +
                            "(systemImported=$systemImported, suppressionCreated=$suppressionCreated, " +
                            "suppressionRestored=$suppressionRestored, systemRemoved=$systemRemoved, " +
                            "dynamicSettingRestored=$dynamicSettingRestored)",
                        restoreFailures.first(),
                    )
                    restoreFailures.drop(1).forEach(recoveryError::addSuppressed)
                    if (bodyFailure == null) throw recoveryError else bodyFailure!!.addSuppressed(recoveryError)
                }
            } else {
                removeFiles(backup, fixture, learned, exported, restored, systemFixture, recovery)
            }
        }
    }

    private fun openDictionarySettings() {
        openMainSettings()
        clickAppPreference("辞書の管理")
        awaitNode("辞書管理の読込が完了しません") { root ->
            root.takeIf { it.packageName?.toString() == SKK_PACKAGE }?.takeIf {
                val nodes = descendants(it)
                nodes.any { node -> node.text?.toString() == "辞書の管理" } &&
                    nodes.none { node -> node.viewIdResourceName == "$SKK_PACKAGE:id/settings_status" && node.isVisibleToUser } &&
                    nodes.any { node -> node.viewIdResourceName == "$SKK_PACKAGE:id/settings_save" && node.isEnabled }
            }
        }
    }

    private fun openLearningSettings() {
        openMainSettings()
        clickAppPreference("学習と補完")
        awaitTextVisible("学習と補完")
        awaitTextVisible(DYNAMIC_COMPLETION_LABEL)
    }

    private fun openMainSettings() {
        // 前回失敗した SAF picker がタスク先頭に残っていても、設定画面まで確実に戻します。
        shell("am start -W -a android.intent.action.VIEW -f 0x14000000 -n $SKK_PACKAGE/.SettingsActivity")
        awaitTextVisible("設定")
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
            clickAppViewId("$SKK_PACKAGE:id/settings_save", "学習と補完の保存ボタンがありません")
            awaitTextVisible("設定")
        } else {
            openMainSettings()
        }
    }

    private fun dynamicCompletionSwitch(): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + UI_TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            findNodeNow { root ->
                root.takeIf { it.packageName?.toString() == SKK_PACKAGE }
                    ?.let { findPreferenceSwitch(it, DYNAMIC_COMPLETION_LABEL) }
            }?.let { return it }
            // 小さい API 26 画面でも、公開設定の三つ目のスイッチを実際に表示してから操作します。
            device.swipe(device.displayWidth / 2, device.displayHeight * 4 / 5,
                device.displayWidth / 2, device.displayHeight / 5, 16)
            device.waitForIdle()
        }
        throw AssertionError("動的補完の設定がありません")
    }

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
        clickDocumentsViewId("android:id/button1", "DocumentsUI の保存ボタンがありません")
        awaitDocumentsUiClosed()
        awaitTextVisible("個人辞書を書き出しました。")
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
        clickText("保存")
        awaitTextVisible("設定")
    }

    /** 一意な由来・読み・候補がそろう行だけを復元します。存在しなければ何も変更しません。 */
    private fun restoreSuppressionIfPresent(sourceName: String, reading: String, candidate: String): Boolean {
        val detail = "$sourceName　読み: $reading　送り: なし"
        val row = findPreferenceWithScroll(candidate, detail) ?: return false
        assertTrue("対象の非表示候補を選べません", clickNodeOrParent(row))
        awaitTextVisible("候補を再表示する")
        awaitTextVisible(sourceName)
        awaitTextVisible("読み: $reading")
        awaitTextVisible("候補: $candidate")
        clickAppDialogPositive("再表示する")
        awaitTextVisible("非表示の指定を解除しました")
        return true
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
        val deadline = SystemClock.uptimeMillis() + UI_TIMEOUT_MS
        var direction = Direction.UP
        var beforeScroll: List<Pair<String, Rect>>? = null
        while (SystemClock.uptimeMillis() < deadline) {
            val list = device.findObject(By.res(SKK_PACKAGE, "recycler_view"))
            val viewport = list?.accessibilityNodeInfo
            // RecyclerView がレイアウト更新中は、スクロール方向や行数の情報が得られません。
            if (viewport == null || viewport.collectionInfo == null) {
                SystemClock.sleep(POLL_MS)
                continue
            }
            val visible = descendants(viewport).filter { it.isVisibleToUser }
            find(viewport, visible)?.let { return it }
            if (visible.any { it.text?.toString() == "候補の状態を確認しています。" }) {
                SystemClock.sleep(POLL_MS)
                continue
            }

            val action = if (direction == Direction.UP) AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            if (viewport.actionList.none { it.id == action }) {
                if (direction == Direction.DOWN) return null
                direction = Direction.DOWN
                beforeScroll = null
                continue
            }

            val position = visible.mapNotNull { node ->
                val text = node.text?.toString() ?: node.contentDescription?.toString() ?: return@mapNotNull null
                text to Rect().also(node::getBoundsInScreen)
            }
            if (position == beforeScroll) {
                SystemClock.sleep(POLL_MS)
                continue
            }
            beforeScroll = position
            // 一覧内で表示を重ねながら移動し、次の操作前に行の位置の変化を確かめます。
            list.scroll(direction, 0.5f)
        }
        throw AssertionError("設定一覧の探索を完了できません: $label")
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
        sequenceOf("List view", "リスト表示")
            .mapNotNull { device.findObject(By.desc(it)) }
            .firstOrNull()
            ?.let { toggle ->
                toggle.click()
                device.waitForIdle()
            }
        val file = device.wait(
            Until.findObject(By.res("android", "title").text(fileName)),
            UI_TIMEOUT_MS,
        ) ?: throw AssertionError("Downloads に fixture が表示されません: $fileName")
        file.click()
        device.waitForIdle()
        findNodeNow { root ->
            sequenceOf("開く", "Open", "OPEN").flatMap { root.findAccessibilityNodeInfosByText(it).asSequence() }
                .firstOrNull { it.isEnabled && it.text?.toString() in setOf("開く", "Open", "OPEN") }
        }?.let { assertTrue("fixture を開けません", it.performAction(AccessibilityNodeInfo.ACTION_CLICK)) }
    }

    private fun selectDownloads() {
        val initial = awaitDocumentsNode("DocumentsUI が開きません") { it }
        if (isDownloadsDirectory(initial)) return
        assertTrue(
            "DocumentsUI のストレージ一覧を開けません",
            clickNow("ストレージを表示", "Show roots", "ナビゲーション ドロワーを開く"),
        )
        clickAnyText("ダウンロード", "Downloads")
        awaitDocumentsNode("Downloads へ移動できません") { root -> root.takeIf { isDownloadsDirectory(it) } }
    }

    private fun clickSourceDialogItem(text: String) {
        awaitTextVisible("辞書の追加元")
        val deadline = SystemClock.uptimeMillis() + UI_TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            val root = automation.windows.asSequence().mapNotNull { it.root }
                .firstOrNull { it.packageName?.toString() == SKK_PACKAGE &&
                    descendants(it).any { node -> node.text?.toString() == "辞書の追加元" } }
            val list = root?.let { descendants(it).firstOrNull { node ->
                node.className?.toString() == "android.widget.ListView" && node.isVisibleToUser
            } }
            if (list != null) {
                val item = descendants(list).firstOrNull { it.isVisibleToUser && it.text?.toString() == text }
                if (item != null && clickNodeOrParent(item)) return
                // 標準ダイアログの一覧が画面に収まらない場合も、一覧内をスクロールして選びます。
                list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            }
            SystemClock.sleep(POLL_MS)
        }
        throw AssertionError("辞書の追加元を選択できません: $text")
    }

    private fun clickText(text: String) = clickAnyText(text)

    private fun clickAppPreference(text: String) {
        val node = findExactAppTextWithScroll(text)
            ?: throw AssertionError("設定項目がありません: $text")
        assertTrue("設定項目を操作できません: $text", clickNodeOrParent(node))
    }

    private fun clickAnyText(vararg labels: String) {
        val deadline = SystemClock.uptimeMillis() + UI_TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            automation.windows.asSequence().mapNotNull { it.root }.forEach { root ->
                labels.asSequence().flatMap { root.findAccessibilityNodeInfosByText(it).asSequence() }
                    .filter { it.isEnabled && (it.text?.toString() in labels || it.contentDescription?.toString() in labels) }
                    .forEach { if (clickNodeOrParent(it)) return }
            }
            SystemClock.sleep(POLL_MS)
        }
        throw AssertionError("操作できません: ${labels.joinToString()}")
    }

    private fun clickNow(vararg labels: String): Boolean {
        automation.windows.asSequence().mapNotNull { it.root }.forEach { root ->
            labels.asSequence().flatMap { root.findAccessibilityNodeInfosByText(it).asSequence() }
                .filter { it.isEnabled && (it.text?.toString() in labels || it.contentDescription?.toString() in labels) }
                .forEach { if (clickNodeOrParent(it)) return true }
        }
        return false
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
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isEnabled && current.isClickable &&
                current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            current = current.parent
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun awaitTextVisible(text: String) {
        awaitNode("表示が更新されません: $text") { root ->
            root.takeIf { it.packageName?.toString() == SKK_PACKAGE }
                ?.findAccessibilityNodeInfosByText(text)?.firstOrNull()
        }
    }

    private fun awaitTextNotVisible(text: String) {
        val deadline = SystemClock.uptimeMillis() + UI_TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            val visible = automation.windows.asSequence().mapNotNull { it.root }
                .flatMap { it.findAccessibilityNodeInfosByText(text).asSequence() }
                .any { it.text?.toString()?.contains(text) == true }
            if (!visible) return
            SystemClock.sleep(POLL_MS)
        }
        throw AssertionError("表示が消えません: $text")
    }

    private fun awaitDocumentsUiClosed() {
        val deadline = SystemClock.uptimeMillis() + UI_TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            if (automation.windows.none { isDocumentsUi(it.root) }) return
            SystemClock.sleep(POLL_MS)
        }
        throw AssertionError("DocumentsUI が結果を返しません")
    }

    private fun awaitDocumentsNode(
        message: String,
        find: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?,
    ): AccessibilityNodeInfo = awaitNode(message) { root ->
        root.takeIf(::isDocumentsUi)?.let(find)
    }

    private fun isDocumentsUi(root: AccessibilityNodeInfo?): Boolean =
        root?.packageName?.toString() in DOCUMENTS_UI_PACKAGES

    private fun clickDocumentsViewId(id: String, message: String) {
        val node = awaitDocumentsNode(message) { root ->
            root.findAccessibilityNodeInfosByViewId(id).firstOrNull { it.isEnabled && it.isClickable }
        }
        assertTrue(message, node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun clickAppViewId(id: String, message: String) {
        val node = awaitNode(message) { root ->
            root.takeIf { it.packageName?.toString() == SKK_PACKAGE }
                ?.findAccessibilityNodeInfosByViewId(id)
                ?.firstOrNull { it.isEnabled && it.isClickable }
        }
        assertTrue(message, node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun awaitNode(message: String, find: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + UI_TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            automation.windows.asSequence().mapNotNull { it.root }.mapNotNull(find).firstOrNull()?.let { return it }
            SystemClock.sleep(POLL_MS)
        }
        throw AssertionError(message + "\n" + automation.windows.joinToString { window ->
            "package=${window.root?.packageName}, nodes=${descendants(window.root).map { node ->
                "${node.viewIdResourceName}:${node.text}:editable=${node.isEditable}"
            }.take(16)}"
        })
    }

    private fun findNodeNow(find: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?): AccessibilityNodeInfo? =
        automation.windows.asSequence().mapNotNull { it.root }.mapNotNull(find).firstOrNull()

    private fun awaitIme(editor: EditText) {
        instrumentation.waitForIdleSync()
        val deadline = SystemClock.uptimeMillis() + UI_TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            if (selectedIme() == SKK_IME && isServedEditor(editor)) return
            SystemClock.sleep(POLL_MS)
        }
        throw AssertionError("SKK と入力欄の接続が準備できません。selected=${selectedIme()}, " +
            "served=${isServedEditor(editor)}")
    }

    private fun selectedIme(): String = shell("settings get secure default_input_method").trim()

    private fun isServedEditor(editor: EditText): Boolean {
        var served = false
        instrumentation.runOnMainSync {
            served = editor.hasFocus() && editor.isAttachedToWindow &&
                editor.context.getSystemService(InputMethodManager::class.java).isActive(editor)
        }
        return served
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
        val events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(value.toCharArray())!!
        events.forEach { instrumentation.sendKeySync(it) }
        instrumentation.waitForIdleSync()
    }

    private fun key(code: Int, meta: Int = 0) {
        val now = SystemClock.uptimeMillis()
        instrumentation.sendKeySync(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        instrumentation.sendKeySync(KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, meta,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        instrumentation.waitForIdleSync()
    }

    /** 候補確定だけを行い、入力先の改行・送信設定には依存しません。 */
    private fun confirmCandidate() = key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)

    private fun awaitText(view: TextView, expected: String) {
        val deadline = SystemClock.uptimeMillis() + UI_TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline && text(view) != expected) SystemClock.sleep(POLL_MS)
        assertTrue("期待した変換結果ではありません: ${text(view)}", text(view) == expected)
    }

    private fun awaitCommittedText(editor: EditText, expected: String) {
        val deadline = SystemClock.uptimeMillis() + UI_TIMEOUT_MS
        var actual = ""
        var committedAtEnd = false
        do {
            instrumentation.runOnMainSync {
                val editable = editor.text
                actual = editable.toString()
                committedAtEnd = BaseInputConnection.getComposingSpanStart(editable) == -1 &&
                    BaseInputConnection.getComposingSpanEnd(editable) == -1 &&
                    editor.selectionStart == editable.length && editor.selectionEnd == editable.length
            }
            if (actual == expected && committedAtEnd) return
            SystemClock.sleep(POLL_MS)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("変換結果を確定できません: 期待=$expected、実際=$actual、確定して末尾にカーソル=$committedAtEnd")
    }

    private fun text(view: TextView): String {
        var value = ""
        instrumentation.runOnMainSync { value = view.text.toString() }
        return value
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

    private fun recoveryJson(
        id: String,
        backup: String,
        fixture: String,
        learned: String,
        exported: String,
        restored: String,
        systemFixture: String,
        systemSourceName: String,
        deletionReading: String,
        deletionCandidate: String,
        originalDynamicCompletion: Boolean,
    ) = """{"test":"$id","backup":"$backup","fixture":"$fixture","learned":"$learned","exported":"$exported","restored":"$restored","systemFixture":"$systemFixture","systemSourceName":"$systemSourceName","deletionReading":"$deletionReading","deletionCandidate":"$deletionCandidate","originalDynamicCompletion":$originalDynamicCompletion}""" + "\n"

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
        const val POLL_MS = 25L
    }
}
