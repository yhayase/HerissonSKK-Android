package se.haya.skk

import android.text.InputType
import android.text.Selection
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import java.io.File
import java.util.concurrent.Executor
import se.haya.skk.core.BasicSkkAction
import se.haya.skk.core.DictionaryQuery
import se.haya.skk.settings.BasicSetting
import se.haya.skk.core.dictionary.*
import se.haya.skk.dictionary.BuiltinDictionary
import se.haya.skk.dictionary.DictionaryManager
import se.haya.skk.dictionary.SQLiteDictionaryRepository
import se.haya.skk.input.EditorSession
import se.haya.skk.settings.CustomizationStore
import se.haya.skk.settings.KeyboardPredictionSettings
import se.haya.skk.settings.PredictionKeyboard
import se.haya.skk.settings.PredictionProfile
import se.haya.skk.settings.PredictionSettingsStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class CandidateLearningPersistenceServiceTest {
    @Test fun `二本を確定すると同じ入力欄と辞書再起動後の入力欄で先頭になり書出しに注釈を残す`() =
        withService(personal = "にほん /日本;第一注釈/二本;第二注釈/") { service, manager, name ->
            val first = start(service)
            selectSecondAndCommit(first)
            first.handle(BasicSkkAction.Text("Nihon "))
            assertEquals("二本", first.view.candidate?.selected?.text)
            service.onFinishInput()

            val noLearning = start(service, EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
            noLearning.handle(BasicSkkAction.Text("Nihon "))
            assertEquals("二本", noLearning.view.candidate?.selected?.text)
            noLearning.handle(BasicSkkAction.Text(" "))
            assertEquals("日本", noLearning.view.candidate?.selected?.text)
            noLearning.handle(BasicSkkAction.Enter)
            val committed = checkNotNull(connection(service).editable)
            assertEquals("日本", committed.toString())
            assertEquals(-1, BaseInputConnection.getComposingSpanStart(committed))
            assertEquals(-1, BaseInputConnection.getComposingSpanEnd(committed))
            assertEquals(committed.length, Selection.getSelectionStart(committed))
            assertEquals(committed.length, Selection.getSelectionEnd(committed))
            service.onFinishInput()
            manager.close()

            // DB を開き直し、メモリー内の辞書や入力セッションに依存せず順位が残ることを確認します。
            SQLiteDictionaryRepository(RuntimeEnvironment.getApplication(), name).use { repository ->
                assertEquals(
                    "にほん /二本;第二注釈/日本;第一注釈/",
                    repository.exportPersonal().decodeToString().lineSequence().single { it.startsWith("にほん ") },
                )
            }
            val reopened = manager(name)
            try {
                assertEquals(listOf("二本", "日本"), reopened.lookup(DictionaryQuery("にほん")).map { it.text })
                ReflectionHelpers.setField(service, "dictionaries", reopened)
                val restarted = start(service)
                restarted.handle(BasicSkkAction.Text("Nihon "))
                assertEquals("二本", restarted.view.candidate?.selected?.text)
                service.onFinishInput()
            } finally {
                reopened.close()
            }
        }

    @Test fun `数値候補を確定しても元の見出しと再検索テンプレートと注釈を書き出す`() {
        val fixture = """
            na# /第#0;数値注釈/
            ne# /地域:#4;外側注釈/
            314 /北区;内側注釈/
        """.trimIndent()
        withService(systems = emptyList(), personal = fixture) { service, manager, name ->
            val session = start(service)
            session.setTouchCandidatePresentation(false)
            val editable = checkNotNull(connection(service).editable)
            var expectedText = ""
            for ((reading, result) in listOf("na12" to "第12", "ne314" to "地域:北区")) {
                session.handle(BasicSkkAction.StartAbbrev)
                session.handle(BasicSkkAction.Text("$reading "))
                expectedText += result
                assertEquals(expectedText, editable.toString())
                assertTrue(BaseInputConnection.getComposingSpanStart(editable) >= 0)
                session.handle(BasicSkkAction.Enter)
                assertNull(session.notice)
                assertEquals(expectedText, editable.toString())
                assertEquals(-1, BaseInputConnection.getComposingSpanStart(editable))
                assertEquals(-1, BaseInputConnection.getComposingSpanEnd(editable))
                assertEquals(editable.length, Selection.getSelectionStart(editable))
                assertEquals(editable.length, Selection.getSelectionEnd(editable))
            }
            service.onFinishInput()
            manager.close()
            SQLiteDictionaryRepository(RuntimeEnvironment.getApplication(), name).use { repository ->
                assertEquals(3L, repository.listSources().single().generation)
                val exported = repository.exportPersonal().decodeToString().lineSequence()
                    .filter { it.isNotBlank() && !it.startsWith(";;") }.toSet()
                assertEquals(fixture.lineSequence().toSet(), exported)
            }
        }
    }

    @Test fun `入力先の学習禁止フラグがある場合は確定しても順位と永続辞書を変更しない`() = withService { service, manager, name ->
        val session = start(service, EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
        selectSecondAndCommit(session)
        session.handle(BasicSkkAction.Text("Nihon "))
        assertEquals("日本", session.view.candidate?.selected?.text)
        service.onFinishInput()
        manager.close()
        val reopened = manager(name)
        try {
            assertEquals("日本", reopened.lookup(DictionaryQuery("にほん")).first().text)
        } finally {
            reopened.close()
        }
    }

    @Test fun `予測の記録だけを止めると個人辞書だけが学習し全体停止と学習禁止欄では両方の履歴を保持する`() {
        for (mode in listOf("予測のみ停止", "全体停止", "入力先の学習禁止")) {
            withService { service, manager, _ ->
                val profiles = PredictionSettingsStore.readProfiles(service)
                val extended = KeyboardPredictionSettings(PredictionProfile.EXTENDED)
                service.getSharedPreferences("settings", 0).edit()
                    .putBoolean(BasicSetting.RECORD_PREDICTION_STATS.preferenceKey, mode != "予測のみ停止").commit()
                assertTrue(PredictionSettingsStore.save(service, profiles,
                    profiles + (PredictionKeyboard.PHYSICAL to extended)))
                manager.recordPredictionHistory("れぷら", "レプラ", null, true, true,
                    manager.captureInputWriteContext()) {}
                val before = manager.allPredictionHistory()
                assertEquals("レプラ", before.single().surface)
                manager.personalDataPolicy.setAllowed(mode != "全体停止")
                val flags = if (mode == "入力先の学習禁止") EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING else 0
                val session = start(service, flags)
                session.handle(BasicSkkAction.Text("Repura "))
                assertEquals(mode, "レプラ", session.view.candidate?.selected?.text)
                session.handle(BasicSkkAction.Enter)
                selectSecondAndCommit(session)
                service.onFinishInput()
                assertEquals(mode, before, manager.allPredictionHistory())
                val expected = if (mode == "予測のみ停止") "二本" else "日本"
                assertEquals(mode, expected, manager.lookup(DictionaryQuery("にほん")).first().text)
            }
        }
    }

    @Test fun `個人データ保存を無効にした場合は順位を変更しない`() = withService { service, manager, _ ->
        manager.personalDataPolicy.setAllowed(false)
        val session = start(service)
        selectSecondAndCommit(session)
        session.handle(BasicSkkAction.Text("Nihon "))
        assertEquals("日本", session.view.candidate?.selected?.text)
        assertNull(session.notice)
        service.onFinishInput()
    }

    @Test fun `確定と学習は改行 個人注釈と宣言した区分を保持する`() {
        val source = SkkDictionarySource("preservation-service", 0, listOf(SkkDictionaryEntry(
            "にほん", listOf(SkkDictionaryCandidate("独立確定一行目\n独立確定二行目", "独立確定注釈\r追記", annotationIsPersonal = true)),
            SkkDictionarySection.OKURI_ARI,
        )))
        withService(listOf(source)) { service, manager, name ->
            val session = start(service)
            session.handle(BasicSkkAction.Text("Nihon "))
            session.handle(BasicSkkAction.Enter)
            assertNull(session.notice)
            val connection: BaseInputConnection = ReflectionHelpers.getField(service, "mInputConnection")
            assertEquals("独立確定一行目\n独立確定二行目", connection.editable.toString())
            service.onFinishInput()
            manager.close()
            SQLiteDictionaryRepository(RuntimeEnvironment.getApplication(), name).use { repository ->
                val entry = SkkDictionaryCodec.parse(repository.exportPersonal()).entries.single()
                assertEquals(SkkDictionarySection.OKURI_ARI, entry.section)
                assertEquals("独立確定一行目\n独立確定二行目", entry.candidates.single().text)
                assertEquals("独立確定注釈\r追記", entry.candidates.single().annotation)
                assertTrue(entry.candidates.single().annotationIsPersonal)
            }
        }
    }

    private fun selectSecondAndCommit(session: EditorSession) {
        session.handle(BasicSkkAction.Text("Nihon  "))
        assertEquals("二本", session.view.candidate?.selected?.text)
        session.handle(BasicSkkAction.Enter)
        assertNull(session.notice)
    }

    private fun start(service: SkkInputMethodService, options: Int = 0): EditorSession {
        val connection = object : BaseInputConnection(View(RuntimeEnvironment.getApplication()), true) {
            init { Selection.setSelection(editable, 0) }
        }
        ReflectionHelpers.setField(service, "mInputConnection", connection)
        ReflectionHelpers.setField(service, "mStartedInputConnection", connection)
        service.onStartInput(EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = options
            initialSelStart = 0
            initialSelEnd = 0
        }, false)
        return ReflectionHelpers.getField(service, "session")
    }

    private fun connection(service: SkkInputMethodService): BaseInputConnection =
        ReflectionHelpers.getField(service, "mInputConnection")

    private fun manager(name: String, systems: List<SkkDictionarySource> = listOf(BuiltinDictionary.source)): DictionaryManager {
        val direct = Executor { it.run() }
        return DictionaryManager(SQLiteDictionaryRepository(RuntimeEnvironment.getApplication(), name),
            direct, direct, fallbackSystems = systems, deferReads = false).also { it.loadAsync() }
    }

    private fun withService(
        systems: List<SkkDictionarySource> = listOf(BuiltinDictionary.source),
        personal: String? = null,
        test: (SkkInputMethodService, DictionaryManager, String) -> Unit,
    ) {
        val context = RuntimeEnvironment.getApplication()
        val name = "learning-persistence-${System.nanoTime()}.db"
        if (personal != null) {
            SQLiteDictionaryRepository(context, name).use {
                it.replacePersonal(SkkDictionaryCodec.parseText(personal), 0)
            }
        }
        val manager = manager(name, systems)
        val path = File(context.cacheDir, "$name.json")
        val direct = Executor { it.run() }
        val custom = CustomizationStore(path, direct, direct).also { it.loadAsync() }
        val controller = Robolectric.buildService(SkkInputMethodService::class.java).create()
        val service = controller.get()
        ReflectionHelpers.setField(service, "dictionaries", manager)
        ReflectionHelpers.setField(service, "customization", custom)
        try {
            test(service, manager, name)
        } finally {
            controller.destroy()
            manager.close()
            custom.close()
            context.deleteDatabase(name)
            listOf(path, File(path.path + ".bak"), File(path.path + ".new")).forEach { it.delete() }
        }
    }
}
