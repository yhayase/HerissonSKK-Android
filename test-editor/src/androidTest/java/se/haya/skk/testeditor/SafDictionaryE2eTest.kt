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
import android.view.accessibility.AccessibilityWindowInfo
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
            ne# /地域:#4;外側注釈/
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
                val numericCases = listOf("na12" to "第12", "ne314" to "地域:北区")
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
                    openDictionarySettingsFromMain()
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

    @Test fun touchCandidatesFillTheViewportAndPagePastTheFirstPredictionBatch() =
        withTouchKeysThroughSettings(instrumentation, ::checkTouchCandidatePages)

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
                type("Numeso")
                awaitText(editor, "ぬめそ")
                tapConversionSpace()
                // より長い読みを含む予測を終え、完全一致候補だけになってから選びます。
                awaitNode("完全一致候補の末尾へ切り替わりません") { root ->
                    descendants(touchCandidateContainer(root)).firstOrNull {
                        it.isVisibleToUser && !it.isEnabled && it.contentDescription == "次の候補ページ"
                    }
                }
                assertEquals(exact, awaitTouchCandidatePage(short, short.first()))
                tapTouchCandidate(short[7])
                awaitCommittedText(editor, short[7])
            }

            withTouchEditor { editor ->
                type("Nume")
                awaitText(editor, "ぬめ")
                firstShortPage()
                tapTouchCandidate(short[7])
                awaitCommittedText(editor, short[7])
            }

            withTouchEditor { editor ->
                type("Nume")
                awaitText(editor, "ぬめ")
                val first = firstShortPage()
                tapImeNode(awaitTouchControl("次の候補ページ"))
                val next = awaitTouchCandidatePage(short, short[first.size])
                assertEquals("1回の次ページ操作で順位を保ち、取得範囲をまたいで表示します",
                    short.drop(first.size).take(first.size), next)
                tapImeNode(awaitTouchControl("前の候補ページ"))
                assertEquals(first, awaitTouchCandidatePage(short, short.first()))
            }

            withTouchEditor { editor ->
                type("Rameso")
                awaitText(editor, "らめそ")
                tapConversionSpace()
                assertEquals(long.take(2), awaitTouchCandidatePage(long, long.first()))
                tapConversionSpace()
                assertEquals(long.drop(2), awaitTouchCandidatePage(long, long[2]))
                tapTouchCandidate(long[2])
                awaitCommittedText(editor, long[2])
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
            scenario.onActivity { editor.requestFocus() }
            awaitIme(editor)
            scenario.onActivity {
                editor.context.getSystemService(InputMethodManager::class.java)
                    .showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
            }
            awaitTouchControl("10キーへ切替", "QWERTYへ切替")
            block(editor)
        }
    }

    private fun awaitTouchCandidatePage(words: List<String>, head: String): List<String> {
        var page = emptyList<String>()
        awaitNode("候補ページの先頭が $head になりません") { root ->
            val container = touchCandidateContainer(root) ?: return@awaitNode null
            val viewport = Rect().also(container::getBoundsInScreen)
            val tiles = descendants(container).mapNotNull { node ->
                val word = node.contentDescription?.toString()
                if (word !in words || !node.isVisibleToUser || !node.isClickable) return@mapNotNull null
                val bounds = Rect().also(node::getBoundsInScreen)
                if (bounds.isEmpty || !viewport.contains(bounds)) null else checkNotNull(word) to bounds
            }
            // 2段表示は列の上から下へ順位順に並びます。
            page = tiles.sortedWith(compareBy({ it.second.left }, { it.second.top })).map { it.first }
            container.takeIf { page.firstOrNull() == head }
        }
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
        device.waitForIdle()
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
        instrumentation.waitForIdleSync()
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
        clickAppViewId("$SKK_PACKAGE:id/settings_save", "辞書管理の保存ボタンがありません")
        awaitMainSettingsAfterDictionarySave()
    }

    private fun awaitMainSettingsAfterDictionarySave() {
        val deadline = SystemClock.uptimeMillis() + UI_TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            val active = automation.rootInActiveWindow
            if (hasMainSettingsTitle(active)) return

            // 一覧では、ダイアログの背後にある設定画面を除くため、手前の操作対象だけを調べます。
            val listed = automation.windows.firstOrNull {
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION && (it.isActive || it.isFocused)
            }?.root
            if (listed?.windowId != active?.windowId && hasMainSettingsTitle(listed)) return
            SystemClock.sleep(POLL_MS)
        }
        throw AssertionError("辞書管理の保存後に設定画面へ戻りません\n${settingsWindowSummary()}")
    }

    private fun hasMainSettingsTitle(root: AccessibilityNodeInfo?): Boolean =
        root?.takeIf { it.isVisibleToUser && it.packageName?.toString() == SKK_PACKAGE }
            ?.findAccessibilityNodeInfosByViewId("$SKK_PACKAGE:id/settings_top_bar")
            ?.any { toolbar ->
                toolbar.isVisibleToUser && toolbar.findAccessibilityNodeInfosByText("設定").any {
                    it.isVisibleToUser && it.text?.toString() == "設定"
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

    private fun awaitNode(
        message: String,
        windowType: Int? = null,
        find: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?,
    ): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + UI_TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            automation.windows.asSequence().filter { windowType == null || it.type == windowType }
                .mapNotNull { it.root }.mapNotNull(find).firstOrNull()?.let { return it }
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
