package se.haya.skk.dictionary

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.util.UUID
import java.util.concurrent.Executor
import se.haya.skk.core.CompletionQuery
import se.haya.skk.core.DictionaryQuery
import se.haya.skk.core.PredictionQuery
import se.haya.skk.core.PredictionHistoryTarget
import se.haya.skk.core.PredictionSearchFailure
import se.haya.skk.core.PredictionSearchResult
import se.haya.skk.core.dictionary.DeferredDictionaryReadException
import se.haya.skk.core.dictionary.DictionaryUnavailableException
import se.haya.skk.core.dictionary.SkkDictionaryCandidate
import se.haya.skk.core.dictionary.SkkDictionaryCodec
import se.haya.skk.core.dictionary.SkkDictionarySource
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class BoundedSQLiteDictionaryTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val names = mutableListOf<String>()
    private val direct = Executor { it.run() }
    private fun repository(): SQLiteDictionaryRepository {
        val name = "bounded-${UUID.randomUUID()}.db"
        names += name
        return SQLiteDictionaryRepository(context, name)
    }
    @After fun clean() { names.forEach(context::deleteDatabase) }

    @Test fun `専用辞書を同じ読みの通常検索上限から除外し空判定も検索範囲ごとにキャッシュする`() {
        val repository = repository()
        repository.importSystem("special", "専用", document(
            "あい /候;${"注".repeat(300)}/\nえい /英/\nおい /追/\nかい /回;専用の注釈/界/",
        ))
        repository.importSystem("normal", "通常", document("あい /愛/\nあお /青/\nかい /回;通常の注釈/"))
        val draft = DictionarySettingsDraft(repository.listSources())
        draft.stagePredictionOnly("special", true)
        repository.applySettingsEdits(draft.snapshot(), draft.baselineSystems)
        repository.recordPredictionUsage(PredictionHistoryTarget("かい", "界", null, "履".repeat(300))) { true }
        DictionaryManager(repository, direct, direct).use { manager ->
            manager.loadAsync()
            assertEquals(listOf("愛"), manager.readBlocking { manager.lookup(DictionaryQuery("あい")) }.map { it.text })
            assertEquals(listOf("あい", "あお"), manager.readBlocking { manager.complete(CompletionQuery("あ")) })
            val normal = PredictionQuery("あ", totalResultCharsLimit = 200)
            assertEquals(setOf("愛", "青"), (manager.readBlocking { manager.predict(normal) } as PredictionSearchResult.Ready)
                .items.map { it.committedText }.toSet())
            assertEquals(PredictionSearchResult.Indeterminate(PredictionSearchFailure.RESULT_LIMIT),
                manager.readBlocking { manager.predict(normal.copy(includePredictionOnlySources = true)) })
            val duplicate = PredictionQuery("か", totalResultCharsLimit = 300, includePredictionOnlySources = true)
            val expanded = manager.readBlocking { manager.predict(duplicate) } as PredictionSearchResult.Ready
            assertEquals("通常の注釈", expanded.items.single { it.committedText == "回" }.candidate.annotation)
            assertTrue(expanded.items.single { it.committedText == "界" }.candidate.predictionOnlySource)
            assertEquals(listOf("回"), (manager.readBlocking { manager.predict(duplicate.copy(includePredictionOnlySources = false)) }
                as PredictionSearchResult.Ready).items.map { it.committedText })

            val first = PredictionQuery("え")
            val second = PredictionQuery("お")
            val extendedFirst = first.copy(includePredictionOnlySources = true)
            val extendedSecond = second.copy(includePredictionOnlySources = true)
            assertEquals(setOf(first), manager.readBlocking { manager.confirmedEmptyPredictions(listOf(first, extendedFirst)) })
            assertEquals(PredictionSearchResult.ConfirmedEmpty, manager.predict(first))
            assertTrue(manager.readBlocking { manager.predict(extendedFirst) } is PredictionSearchResult.Ready)
            assertEquals(setOf(second), manager.readBlocking { manager.confirmedEmptyPredictions(listOf(extendedSecond, second)) })
            assertTrue(manager.readBlocking { manager.predict(extendedSecond) } is PredictionSearchResult.Ready)
            assertEquals(PredictionSearchResult.ConfirmedEmpty, manager.predict(second))
        }
    }

    @Test fun `用途変更の前に選んだ出典から学習も削除も保存できない`() {
        val repository = repository()
        val source = repository.importSystem("system", "通常", document("かな /仮名/"))
        DictionaryManager(repository, direct, direct).use { manager ->
            manager.loadAsync()
            val selection = checkNotNull(manager.readBlocking { manager.lookup(DictionaryQuery("かな")) }.single().selection)
            val publication = manager.conversionScopePublication
            val draft = manager.createSettingsDraft(repository.listSources())
            draft.stagePredictionOnly("system", true)
            manager.applySettingsDraft(draft.id) { assertEquals(DictionaryManagerWriteResult.Applied(Unit), it) }
            assertNotSame(publication, manager.conversionScopePublication)
            assertEquals(source.generation, repository.listSources().single { it.id == "system" }.generation)
            val outcomes = mutableListOf<PersonalWriteResult>()
            val input = manager.captureInputWriteContext()
            manager.savePersonalCandidate("かな", SkkDictionaryCandidate("仮名"), true, input,
                PredictionHistoryTarget("かな", "仮名", null, "仮名"), selection = selection) { outcomes += it }
            manager.deleteSelection(selection, true, input) { outcomes += it }
            assertEquals(List(2) { PersonalWriteResult.Failed(PersonalWriteFailure.CONFLICT) }, outcomes)
            assertTrue(repository.listCandidateSuppressions().suppressions.isEmpty())
            assertEquals(null, repository.predictionUsage(PredictionHistoryTarget("かな", "仮名", null, "仮名"),
                repository.dictionaryRevision()))
            assertTrue(manager.readBlocking { manager.lookup(DictionaryQuery("かな")) }.isEmpty())
        }
    }

    @Test fun `検索対象外の更新と順序変更は変換を再取得せず拡張予測を更新する`() {
        val repository = repository()
        val special = repository.importSystem("special", "拡張予測専用", document("かな /旧/"))
        repository.importSystem("first", "通常一", document("かな /甲/"))
        repository.importSystem("second", "通常二", document("かな /乙/"))
        repository.importSystem("disabled", "無効", document("かな /無効/"))
        repository.setSourceEnabled("disabled", false)
        val initial = DictionarySettingsDraft(repository.listSources())
        initial.stagePredictionOnly("special", true)
        repository.applySettingsEdits(initial.snapshot(), initial.baselineSystems)

        DictionaryManager(repository, direct, direct).use { manager ->
            manager.loadAsync()
            val conversion = manager.conversionScopePublication
            val prediction = manager.predictionPublication
            manager.importSystem("special", special.name, document("かな /新/"), special.generation) {
                assertTrue(it is DictionaryManagerWriteResult.Applied)
            }
            assertSame(conversion, manager.conversionScopePublication)
            assertNotSame(prediction, manager.predictionPublication)
            val query = PredictionQuery("か", includePredictionOnlySources = true)
            val expanded = manager.readBlocking { manager.predict(query) } as PredictionSearchResult.Ready
            assertEquals(setOf("新", "甲", "乙"), expanded.items.map { it.committedText }.toSet())

            val reorder = manager.createSettingsDraft(repository.listSources())
            reorder.stageOrder(listOf("disabled", "first", "second", "special"))
            manager.applySettingsDraft(reorder.id) { assertEquals(DictionaryManagerWriteResult.Applied(Unit), it) }
            assertSame(conversion, manager.conversionScopePublication)
            val lookup = DictionaryQuery("かな")
            assertEquals(listOf("甲", "乙"), manager.readBlocking { manager.lookup(lookup) }.map { it.text })

            val ordinary = manager.createSettingsDraft(repository.listSources())
            ordinary.stageOrder(listOf("disabled", "second", "first", "special"))
            manager.applySettingsDraft(ordinary.id) { assertEquals(DictionaryManagerWriteResult.Applied(Unit), it) }
            assertNotSame(conversion, manager.conversionScopePublication)
            assertEquals(listOf("乙", "甲"), manager.readBlocking { manager.lookup(lookup) }.map { it.text })
        }
    }

    @Test fun `起動はメタデータだけを読み検索ミスを遅延し空検索も上限内へ追い出す`() {
        val repository = repository()
        repository.importSystem("large", "辞書", document((0..999).joinToString("\n") { "見出し${(0x4000 + it).toChar()} /候補/" }))
        val manager = DictionaryManager(repository, direct, direct)
        manager.loadAsync()
        assertEquals(DictionaryReadStats(1, 0, 0, 0), repository.readStats)
        assertEquals(0, manager.cacheStats.entries)
        val first = DictionaryQuery("未登録あ")
        assertThrows(DeferredDictionaryReadException::class.java) { manager.lookup(first) }
        assertEquals(0, repository.readStats.keyReads)
        assertTrue(manager.readBlocking { manager.lookup(first) }.isEmpty())
        val reads = repository.readStats.keyReads
        assertTrue(manager.lookup(first).isEmpty())
        assertEquals(reads, repository.readStats.keyReads)
        repeat(300) { index ->
            manager.readBlocking { manager.lookup(DictionaryQuery("未登録${(0x4000 + index).toChar()}")) }
            assertBounded(manager)
        }
        assertEquals(DictionaryCacheStats.MAX_ENTRIES, manager.cacheStats.entries)
        assertThrows(DeferredDictionaryReadException::class.java) { manager.lookup(first) }
        assertEquals(0, repository.readStats.fullSnapshotReads)
        manager.close()
    }

    @Test fun `候補レコード数と文字数の上限で最近使わない検索を追い出す`() {
        val repository = repository()
        repository.replacePersonal(document((0..60).joinToString("\n") { index ->
            "見出し${(0x4000 + index).toChar()} /" + (0..99).joinToString("/") { "候補$it" + "長".repeat(200) } + "/"
        }))
        val manager = DictionaryManager(repository, direct, direct)
        manager.loadAsync()
        repeat(60) { index ->
            assertEquals(100, manager.readBlocking { manager.lookup(DictionaryQuery("見出し${(0x4000 + index).toChar()}")) }.size)
            assertBounded(manager)
        }
        assertTrue(manager.cacheStats.entries < 60)
        assertEquals(0, repository.readStats.fullSnapshotReads)
        manager.close()
    }

    @Test fun `短い候補でもレコード数の上限を超える前に追い出す`() {
        val repository = repository()
        repository.replacePersonal(document((0..60).joinToString("\n") { index ->
            "見出し${(0x4000 + index).toChar()} /" + (0..99).joinToString("/") { "候補$it" } + "/"
        }))
        val manager = DictionaryManager(repository, direct, direct)
        manager.loadAsync()
        repeat(60) { index ->
            manager.readBlocking { manager.lookup(DictionaryQuery("見出し${(0x4000 + index).toChar()}")) }
            assertBounded(manager)
        }
        assertEquals(40, manager.cacheStats.entries)
        assertEquals(4_000, manager.cacheStats.candidateRecords)
        manager.close()
    }

    @Test fun `学習は対象見出し以外の行を書き換えず全件読み込みなしで世代と順位を更新する`() {
        val repository = repository()
        repository.replacePersonal(document("にほん /日本/二本/\nかんじ /漢字/"))
        val manager = DictionaryManager(repository, direct, direct)
        manager.loadAsync()
        val old = manager.readBlocking { manager.lookup(DictionaryQuery("にほん")) }
        SQLiteDatabase.openDatabase(context.getDatabasePath(names.last()).path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("CREATE TRIGGER guard_other_delete BEFORE DELETE ON dictionary_candidates WHEN OLD.entry_key != 'にほん' BEGIN SELECT RAISE(ABORT, '他の見出し'); END")
            db.execSQL("CREATE TRIGGER guard_other_insert BEFORE INSERT ON dictionary_candidates WHEN NEW.entry_key != 'にほん' BEGIN SELECT RAISE(ABORT, '他の見出し'); END")
            db.execSQL("CREATE TRIGGER guard_other_update BEFORE UPDATE ON dictionary_candidates WHEN OLD.entry_key != 'にほん' BEGIN SELECT RAISE(ABORT, '他の見出し'); END")
        }
        var outcome: PersonalWriteResult? = null
        manager.savePersonalCandidate("にほん", SkkDictionaryCandidate("二本"), true) { outcome = it }
        assertEquals(PersonalWriteResult.Applied, outcome)
        val next = manager.readBlocking { manager.lookup(DictionaryQuery("にほん")) }
        assertEquals(listOf("二本", "日本"), next.map { it.text })
        assertTrue(next.first().selection!!.personalGeneration > old.first().selection!!.personalGeneration)
        assertEquals("漢字", manager.readBlocking { manager.lookup(DictionaryQuery("かんじ")) }.single().text)
        assertEquals(0, repository.readStats.fullSnapshotReads)
        assertEquals(2, repository.readStats.metadataReads)
        manager.close()
    }

    @Test fun `公開失敗ではキャッシュした旧世代だけを利用し未読キーへ新しい内容を混ぜない`() {
        val repository = repository()
        repository.replacePersonal(document("にほん /日本/\nかんじ /漢字/"))
        var failMetadata = false
        val manager = DictionaryManager(repository, direct, direct, loadMetadata = {
            if (failMetadata) error("公開失敗") else repository.loadMetadata()
        })
        manager.loadAsync()
        val before = manager.readBlocking { manager.lookup(DictionaryQuery("にほん")) }
        failMetadata = true
        var outcome: PersonalWriteResult? = null
        manager.savePersonalCandidate("にほん", SkkDictionaryCandidate("二本"), true) { outcome = it }
        assertEquals(PersonalWriteResult.SavedButNotApplied, outcome)
        val cached = manager.lookup(DictionaryQuery("にほん"))
        assertEquals(before.map { it.text }, cached.map { it.text })
        assertEquals(before.single().selection!!.personalGeneration, cached.single().selection!!.personalGeneration)
        assertEquals(before.single().selection!!.origins, cached.single().selection!!.origins)
        assertThrows(DictionaryUnavailableException::class.java) {
            manager.readBlocking { manager.lookup(DictionaryQuery("かんじ")) }
        }
        failMetadata = false
        manager.loadAsync()
        assertEquals("二本", manager.readBlocking { manager.lookup(DictionaryQuery("にほん")) }.first().text)
        assertEquals(0, repository.readStats.fullSnapshotReads)
        manager.close()
    }

    @Test fun `空の個人辞書でも由来世代を保持し無効化された同名保存辞書は代替辞書を隠す`() {
        val repository = repository()
        val stored = repository.importSystem("system", "辞書", document("にほん /日本/"))
        val manager = DictionaryManager(repository, direct, direct,
            fallbackSystems = listOf(SkkDictionarySource("system", 1, document("にほん /代替/" ).entries)))
        manager.loadAsync()
        val candidate = manager.readBlocking { manager.lookup(DictionaryQuery("にほん")) }.single()
        assertEquals(0, candidate.selection!!.personalGeneration)
        assertEquals(stored.generation, candidate.selection!!.origins.single().generation)
        manager.setSourceEnabled("system", false) { assertTrue(it is DictionaryManagerWriteResult.Applied) }
        assertTrue(manager.readBlocking { manager.lookup(DictionaryQuery("にほん")) }.isEmpty())
        manager.close()
    }

    @Test fun `補完は抑止と数値正規化を検索世代へ結びコードポイント順で返す`() {
        val repository = repository()
        repository.importSystem("system", "辞書", document("にほん /日本/\nにほんご /日本語/\nあ😀 /補助/\nあ\uE000 /私用/\nだい# /第#0/"))
        val manager = DictionaryManager(repository, direct, direct)
        manager.loadAsync()
        val selection = manager.readBlocking { manager.lookup(DictionaryQuery("にほん")) }.single().selection!!
        manager.deleteSelection(selection, true) { assertEquals(PersonalWriteResult.Applied, it) }
        assertEquals(listOf("にほんご"), manager.readBlocking { manager.complete(CompletionQuery("に")) })
        assertEquals(listOf("あ\uE000", "あ😀"), manager.readBlocking { manager.complete(CompletionQuery("あ")) })
        val numeric = manager.readBlocking { manager.lookup(DictionaryQuery("だい12")) }.single()
        assertEquals("第12", numeric.text)
        assertEquals("だい#", numeric.selection!!.origins.single().entryKey)
        assertEquals(1, numeric.selection!!.personalGeneration)
        assertEquals(0, repository.readStats.fullSnapshotReads)
        manager.close()
    }

    @Test fun `キャッシュ上限を超える数値テンプレートと内側候補は操作内で保持し終了後に解放する`() {
        val repository = repository()
        val annotation = "a".repeat(600_000)
        repository.replacePersonal(document("だい# /第#4;$annotation/\n12 /十二;$annotation/"))
        val manager = DictionaryManager(repository, direct, direct)
        manager.loadAsync()
        val result = manager.readBlocking { manager.lookup(DictionaryQuery("だい12")) }.single()
        assertEquals("第十二", result.text)
        assertEquals(2, repository.readStats.keyReads)
        assertEquals(0, manager.cacheStats.entries)
        assertEquals("第十二", manager.readBlocking { manager.lookup(DictionaryQuery("だい12")) }.single().text)
        assertEquals(4, repository.readStats.keyReads)
        assertBounded(manager)
        manager.close()
    }

    @Test fun `採用済み見出しに多数の候補があっても残りを走査せず次の補完へ進む`() {
        val repository = repository()
        val many = (0..CompletionQuery.MAX_WORK_ITEMS).joinToString("/") { "候補$it" }
        repository.importSystem("system", "辞書", document("かなあ /$many/\nかない /次候補/"))
        val manager = DictionaryManager(repository, direct, direct)
        manager.loadAsync()
        assertEquals(listOf("かなあ", "かない"), manager.readBlocking { manager.complete(CompletionQuery("かな")) })
        assertEquals(0, repository.readStats.keyReads)
        assertEquals(0, repository.readStats.fullSnapshotReads)
        manager.close()
    }

    @Test fun `復元は旧キャッシュと入力許可を失効させ保存されていない代替辞書を戻さない`() {
        val repository = repository()
        repository.replacePersonal(document("にほん /保存候補/"))
        val bytes = java.io.ByteArrayOutputStream().also { repository.writeCompleteBackup(it, emptyList(), "test") }.toByteArray()
        val manager = DictionaryManager(repository, direct, direct, fallbackSystems = listOf(BuiltinDictionary.source))
        manager.loadAsync()
        val oldContext = manager.captureInputWriteContext()
        manager.savePersonalCandidate("にほん", SkkDictionaryCandidate("直前候補"), true) { assertEquals(PersonalWriteResult.Applied, it) }
        val old = manager.readBlocking { manager.lookup(DictionaryQuery("にほん")) }.first()
        assertEquals("直前候補", old.text)
        var prepared: PreparedDictionaryRestore? = null
        manager.prepareCompleteRestore(context, { bytes.inputStream() }) { prepared = (it as CompleteBackupResult.Applied).value }
        manager.restoreComplete(checkNotNull(prepared)) { assertTrue(it is CompleteBackupResult.Applied) }
        assertEquals(0, manager.cacheStats.entries)
        assertFalse(manager.isInputWriteContextCurrent(oldContext))
        val restored = manager.readBlocking { manager.lookup(DictionaryQuery("にほん")) }.single()
        assertEquals("保存候補", restored.text)
        assertTrue(restored.selection!!.personalGeneration > old.selection!!.personalGeneration)
        assertTrue(manager.readBlocking { manager.lookup(DictionaryQuery("API", abbrev = true)) }.isEmpty())
        manager.savePersonalCandidate("にほん", SkkDictionaryCandidate("古い操作"), true, oldContext) {
            assertEquals(PersonalWriteResult.Failed(PersonalWriteFailure.CONFLICT), it)
        }
        assertEquals(0, repository.readStats.fullSnapshotReads)
        manager.close()
    }

    @Test fun `閉じた後に遅延読込が実行されても保管庫を開き直さない`() {
        val repository = repository()
        val manager = DictionaryManager(repository, direct, direct)
        manager.loadAsync()
        val pending = assertThrows(DeferredDictionaryReadException::class.java) { manager.lookup(DictionaryQuery("かな")) }
        manager.close()
        pending.load()
        assertEquals(0, repository.readStats.keyReads)
        assertThrows(IllegalStateException::class.java) { repository.lookup("かな") }
        assertThrows(IllegalStateException::class.java) { repository.loadMetadata() }
    }

    private fun assertBounded(manager: DictionaryManager) {
        val stats = manager.cacheStats
        assertTrue(stats.entries <= DictionaryCacheStats.MAX_ENTRIES)
        assertTrue(stats.candidateRecords <= DictionaryCacheStats.MAX_CANDIDATE_RECORDS)
        assertTrue(stats.retainedChars <= DictionaryCacheStats.MAX_RETAINED_CHARS)
    }
    private fun document(text: String) = SkkDictionaryCodec.parseText(text + "\n")
    @Test fun `予測のキャッシュミスは遅延読込し完了空と未判定を混同しない`() {
        val repository = repository()
        repository.importSystem("system", "辞書", document("かな /仮名/\nかなう /叶う/"))
        val manager = DictionaryManager(repository, direct, direct)
        manager.loadAsync()
        assertThrows(DeferredDictionaryReadException::class.java) { manager.predict(PredictionQuery("かな")) }
        val loaded = manager.readBlocking { manager.predict(PredictionQuery("かな")) }
        assertEquals(listOf("仮名", "叶う"), (loaded as PredictionSearchResult.Ready).items.map { it.committedText })
        val reads = repository.readStats.prefixReads
        assertTrue(manager.predict(PredictionQuery("かな")) is PredictionSearchResult.Ready)
        assertEquals(reads, repository.readStats.prefixReads)
        assertEquals(PredictionSearchResult.ConfirmedEmpty,
            manager.readBlocking { manager.predict(PredictionQuery("なし")) })
        manager.close()
    }

    @Test fun `保存済みシステム辞書がなくても許可された代替辞書から予測する`() {
        val repository = repository()
        val fallback = SkkDictionarySource("builtin", 1, document("かな /仮名/").entries)
        val manager = DictionaryManager(repository, direct, direct, fallbackSystems = listOf(fallback))
        manager.loadAsync()

        val result = manager.readBlocking { manager.predict(PredictionQuery("か")) }
            as PredictionSearchResult.Ready
        assertEquals(listOf("仮名"), result.items.map { it.committedText })
        assertEquals("かな", result.items.single().historyTarget.readingKey)
        assertEquals(0, repository.readStats.fullSnapshotReads)
        manager.close()
    }

    @Test fun `一文字予測はUIスレッドで走査せず五万件を超える資料を作業上限で未判定にする`() {
        val repository = repository()
        repository.importSystem("large", "辞書", document(
            (0..PredictionQuery.MAX_WORK_ITEMS).joinToString("\n") { index ->
                "あ${index.toString().padStart(5, '0')} /候/"
            },
        ))
        val manager = DictionaryManager(repository, direct, direct)
        manager.loadAsync()

        assertThrows(DeferredDictionaryReadException::class.java) {
            manager.predict(PredictionQuery("あ", limit = 7))
        }
        assertEquals(0, repository.readStats.prefixReads)

        val started = System.nanoTime()
        val result = manager.readBlocking { manager.predict(PredictionQuery("あ", limit = 7)) }
        val elapsedMillis = (System.nanoTime() - started) / 1_000_000
        assertEquals(
            PredictionSearchResult.Indeterminate(PredictionSearchFailure.WORK_LIMIT),
            result,
        )
        assertEquals(1, repository.readStats.prefixReads)
        assertEquals(0, repository.readStats.fullSnapshotReads)
        assertBounded(manager)
        println("one-character prediction: ${PredictionQuery.MAX_WORK_ITEMS + 1} rows, ${elapsedMillis}ms")
        manager.close()
    }

    @Test fun `予測は候補または履歴の巨大な文字列を蓄積する前に未判定にする`() {
        repository().use { candidates ->
            candidates.importSystem("large", "辞書", document(
                "あ /候;${"注".repeat(PredictionQuery.MAX_TOTAL_RESULT_CHARS)}/",
            ))
            assertEquals(
                PredictionSearchResult.Indeterminate(PredictionSearchFailure.RESULT_LIMIT),
                candidates.predict(PredictionQuery("あ"), candidates.dictionaryRevision()),
            )
        }

        repository().use { history ->
            history.promotePersonalCandidate(
                "あ",
                SkkDictionaryCandidate("候"),
                PredictionHistoryTarget(
                    "あ",
                    "候",
                    null,
                    "履".repeat(PredictionQuery.MAX_TOTAL_RESULT_CHARS),
                ),
            )
            assertEquals(
                PredictionSearchResult.Indeterminate(PredictionSearchFailure.RESULT_LIMIT),
                history.predict(PredictionQuery("あ"), history.dictionaryRevision()),
            )
        }
    }
    @Test fun `一文字予測は全読みの文字数を蓄積せず末尾の最新履歴を先頭へ返す`() {
        repository().use { repository ->
            repository.importSystem("large", "辞書", document((0 until 6_000).joinToString("\n") { index ->
                "あ${index.toString().padStart(5, '0')} /候補$index/"
            }))
            val target = PredictionHistoryTarget("あ05999", "候補5999", null, "候補5999")
            repository.promotePersonalCandidate("あ05999", SkkDictionaryCandidate("候補5999"), target)
            val result = repository.predict(PredictionQuery("あ"), repository.dictionaryRevision()) as PredictionSearchResult.Ready
            assertEquals(64, result.items.size)
            assertTrue(result.hasMore)
            assertEquals("候補5999", result.items.first().committedText)
            assertEquals(listOf(true, false), result.items.first().candidate.selection!!.origins.map { it.personal })
            assertEquals(0, repository.readStats.fullSnapshotReads)
        }
    }

    @Test fun `孤立した履歴と抑止も読み単位で文字数を制限し全件で作業数を制限する`() {
        repository().use { repository ->
            repository.dictionaryRevision()
            SQLiteDatabase.openDatabase(context.getDatabasePath(names.last()).path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.beginTransaction()
                try {
                    repeat(2_000) { index ->
                        val key = "あ${index.toString().padStart(5, '0')}"
                        db.execSQL("INSERT INTO candidate_usage(entry_key,template_text,okuri_condition,committed_text,last_used_sequence) VALUES(?,?,'',?,?)",
                            arrayOf<Any>(key, "履歴".repeat(10), "確定".repeat(10), index))
                        db.execSQL("INSERT INTO candidate_suppressions(source_id,entry_key,candidate_text,okuri_condition) VALUES('removed',?,?,'')",
                            arrayOf(key, "抑止".repeat(10)))
                    }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }
            assertEquals(PredictionSearchResult.ConfirmedEmpty,
                repository.predict(PredictionQuery("あ"), repository.dictionaryRevision()))
            assertEquals(PredictionSearchResult.Indeterminate(PredictionSearchFailure.WORK_LIMIT),
                repository.predict(PredictionQuery("あ", workLimit = 3_999), repository.dictionaryRevision()))
        }
    }

    @Test fun `同じ読みの候補作業領域は候補が採用されなくても文字上限を守る`() {
        repository().use { repository ->
            repository.importSystem("system", "辞書", document("あ /一/二/三/四/五/"))
            assertEquals(PredictionSearchResult.Indeterminate(PredictionSearchFailure.RESULT_LIMIT),
                repository.predict(PredictionQuery("あ", limit = 1, totalResultCharsLimit = 20), repository.dictionaryRevision()))
        }
    }

    @Test fun `読みを持たない辞書も予測の辞書順位に含める`() {
        repository().use { repository ->
            repository.importSystem("first", "辞書", document("い /別候補/"))
            repository.importSystem("second", "辞書", document("あ /候補/"))
            val result = repository.predict(PredictionQuery("あ"), repository.dictionaryRevision()) as PredictionSearchResult.Ready
            assertEquals(2, result.items.single().dictionaryOrder)
        }
    }

}
