package se.haya.skk.dictionary

import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.PredictionHistoryTarget
import se.haya.skk.core.dictionary.BackupRecord.Candidate
import se.haya.skk.core.dictionary.BackupRecord.Usage
import se.haya.skk.core.dictionary.SkkDictionaryCandidate
import se.haya.skk.core.dictionary.SkkDictionaryCodec
import se.haya.skk.core.sync.checkpoint.CheckpointRow.*
import se.haya.skk.core.sync.delta.*
import se.haya.skk.core.sync.rows.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class SQLiteDeltaStoreTest {
    private val context = RuntimeEnvironment.getApplication()
    private val name = "delta-${UUID.randomUUID()}.db"
    private val members = Membership(setOf("A", "B", "C"))
    private val empty = ReplicaState(members)
    private val defaults = emptyMap<String, String>()
    private val word = Word(Candidate("personal", "かな", 0, "仮名", null, null))
    private val history = History(PredictionHistoryEntry("かな", "仮名", lastUsedSequence = 2))

    @After fun cleanup() { context.deleteDatabase(name) }

    private fun open(failpoint: DictionaryWriteFailpoint = DictionaryWriteFailpoint {}) =
        SQLiteDictionaryRepository(context, name, failpoint, DictionaryDatabaseConfigurator {}, syncEnabled = { true })

    private fun SQLiteDictionaryRepository.store() = SQLiteDeltaStore(this, "group", "A")
    private fun SQLiteDictionaryRepository.initialize() = store().also {
        assertTrue(it.checkpoint(it.beginStage(), empty, RowEpochs(), defaults, DeltaJoin(false, syncSetupState().first)))
    }

    private fun SQLiteDeltaStore.staged(vararg rows: SyncRow) = beginStage().also { stage(it, rows.toList()) }
    private fun digest(header: DeltaHeader, epochs: RowEpochs, vararg rows: SyncRow): String {
        val hash = DeltaDigest.delta(header, epochs)
        rows.sortedBy { it.key }.forEach(hash::add)
        return hash.finish()
    }
    private fun SQLiteDeltaStore.receive(header: DeltaHeader, epochs: RowEpochs, vararg rows: SyncRow): Receipt =
        receive(staged(*rows), header, epochs, digest(header, epochs, *rows), defaults)

    private fun SQLiteDictionaryRepository.learn() {
        recordPredictionHistory("かな", "仮名", null, false) { true }
    }

    private fun SQLiteDictionaryRepository.remove() {
        val generation = listSources().single().generation
        deleteCandidate(DeleteCandidateRequest(generation, listOf(
            StoredCandidateOriginRef("personal", generation, CandidateOriginKind.PERSONAL, "かな", "仮名", null),
        )), emptyMap())
    }

    @Test fun `上限を超す変更を封印し再送中の学習を後続の差分に残す`() {
        val first = open().use { db ->
            val store = db.initialize()
            db.mergePersonal(SkkDictionaryCodec.parseText((0..1003).joinToString("\n") { "かな$it /語$it/" }))
            assertTrue(db.syncSchedule().full)
            val frozen = store.freeze(defaults)!!
            store.beginPublication(frozen.digest)
            assertNull(store.committedState())
            db.learn()
            frozen
        }
        open().use { db ->
            val store = db.store()
            assertEquals(first, store.freeze(defaults))
            val hash = DeltaDigest.delta(first.header, first.epochs)
            var last: String? = null
            var count = 0
            while (true) {
                val rows = store.frozenPage(last, 13)
                if (rows.isEmpty()) break
                assertTrue(rows.size <= 13)
                rows.forEach { hash.add(it) }
                last = rows.last().key
                count += rows.size
            }
            assertEquals(1004, count)
            assertEquals(first.digest, hash.finish())
            store.published(first.digest)
            assertEquals(1L, store.committedState()!!.applied["A"])
            assertEquals(1, db.syncSchedule().count)
            val second = store.freeze(defaults)!!
            assertEquals(2L, second.header.dot.sequence)
            assertTrue(store.frozenPage().single().record is History)
            store.published(second.digest)
            assertNull(store.freeze(defaults))
            assertEquals(0L, db.readStats.fullSnapshotReads)
        }
    }

    @Test fun `受信直前の学習は受信前の位置に属し再送や他端末の増分と重複しない`() {
        open().use { db ->
            val store = db.initialize()
            val b = empty.next("B")
            val row = RowMerge.local(history, RowStamp(1, "B"), RowEpochs(), increment = 7)!!
            val token = store.staged(row)
            db.learn()
            db.learn()
            assertTrue(store.receive(token, b, RowEpochs(), digest(b, RowEpochs(), row), defaults) is Receipt.Apply)
            assertEquals(9, db.allPredictionHistory(db.dictionaryRevision()).single().count)
            assertEquals(0L, store.frozen()!!.header.context["B"])
            assertEquals(2L, store.frozenPage().single().increments["A"])
            assertEquals(Receipt.Duplicate, store.receive(b, RowEpochs(), row))
            assertEquals(Receipt.Conflict, store.receive(b, RowEpochs()))
            assertEquals(9, db.allPredictionHistory(db.dictionaryRevision()).single().count)
            store.published(store.frozen()!!.digest)
            db.learn()
            store.freeze(defaults)
            val updated = store.frozenPage().single()
            assertEquals(3L, updated.increments["A"])
            assertEquals(7L, updated.increments["B"])
            assertEquals(10, (updated.record as History).value.count)
        }
    }

    @Test fun `確定に失敗すると設定と位置と辞書を戻し再起動後に設定の反映を再試行する`() {
        val original = mapOf("key" to "元")
        val changed = mapOf("key" to "新")
        val b = empty.next("B")
        val stamp = RowStamp(5, "B")
        val incoming = RowMerge.local(word, stamp, RowEpochs())!!
        val setting = RowMerge.local(Setting("key", "新"), stamp, RowEpochs())!!
        val digest = digest(b, RowEpochs(), incoming, setting)
        val token = open().use { db -> db.initialize().staged(incoming, setting) }
        open { if (it == DictionaryWritePoint.BEFORE_PUBLICATION) error("中断") }.use { db ->
            val store = db.store()
            assertThrows(IllegalStateException::class.java) {
                store.receive(token, b, RowEpochs(), digest, original)
            }
            assertEquals(empty, store.committedState())
            assertTrue(db.lookup("かな").personal!!.candidates("かな").isEmpty())
        }
        open().use { db ->
            val store = db.store()
            assertTrue(store.receive(token, b, RowEpochs(), digest, original) is Receipt.Apply)
            assertEquals("仮名", db.lookup("かな").personal!!.candidates("かな").single().text)
            assertThrows(IllegalStateException::class.java) { store.replaySettings { _, _ -> error("中断") } }
            assertNull(store.committedState())
        }
        open().use { db ->
            val store = db.store()
            var calls = 0
            repeat(2) { store.replaySettings { old, new -> assertEquals(original, old); assertEquals(changed, new); calls++ } }
            assertEquals(1, calls)
            store.published(store.frozen()!!.digest)
            assertEquals(1L, store.committedState()!!.applied["B"])
        }
    }

    @Test fun `公開前の履歴を消去し同時消去を受け取るまでの再学習も破棄する`() {
        open().use { db ->
            val store = db.initialize()
            db.learn()
            val first = store.freeze(defaults)!!
            db.clearPredictionHistory()
            assertTrue(store.frozenPage().isEmpty())
            assertNotEquals(first.digest, store.frozen()!!.digest)
            db.learn()
            store.freeze(defaults)
            store.published(store.frozen()!!.digest)
            val second = store.frozen()!!
            assertEquals(2L, second.header.clears["A"])
            assertEquals(1, (store.frozenPage().single().record as History).value.count)
            store.published(second.digest)
            val clear = empty.next("B", clear = true)
            assertTrue(store.receive(clear, RowEpochs(clears = clear.clears)) is Receipt.Apply)
            assertTrue(db.allPredictionHistory(db.dictionaryRevision()).isEmpty())
            db.learn()
            val next = store.freeze(defaults)!!
            assertEquals(mapOf("A" to 2L, "B" to 1L), next.header.clears.entries)
        }
    }

    @Test fun `個別削除は辞書の全置換を越えて展開と文脈を無効にする`() {
        open().use { db ->
            val store = db.initialize()
            db.promotePersonalCandidate("かな", SkkDictionaryCandidate("仮名"), PredictionHistoryTarget("かな", "仮名", null, "展開"))
            db.recordPredictionHistory("かな", "仮名", "前", false, suffix = "末尾") { true }
            store.published(store.freeze(defaults)!!.digest)
            db.remove()
            db.replacePersonal(SkkDictionaryCodec.parseText("べつ /別/"))
            store.published(store.freeze(defaults)!!.digest)
            val records = store.checkpointPage().map { it.record }
            assertTrue(records.any { it is Reset })
            assertFalse(records.any { it is Use || it is History })
            assertEquals("別", records.filterIsInstance<Word>().single().value.text)
        }
    }

    @Test fun `参加確認後に別端末で再登録した語には古い削除を適用しない`() {
        open().use { db ->
            db.promotePersonalCandidate("かな", SkkDictionaryCandidate("仮名"))
            val store = db.store()
            val first = RowMerge.local(word, RowStamp(1, "B"), RowEpochs())!!
            val preview = store.beginPreview(members)
            val b = empty.next("B")
            val received = store.mergeDelta(preview, store.staged(first), b, RowEpochs(), digest(b, RowEpochs(), first))
            assertTrue(received is Receipt.Apply)
            val proof = store.stagedPreview(preview, store.previewEpochs(preview))
            db.remove()
            val removed = RowMerge.local(word.copy(deleted = true), RowStamp(2, "B"), RowEpochs(), first)!!
            val renewed = RowMerge.local(word, RowStamp(3, "B"), RowEpochs(), removed, RowMerge.reset(removed), registered = true)!!
            val after = ReplicaState(members, VersionVector(mapOf("B" to 3L)))
            assertTrue(store.checkpoint(store.staged(renewed, RowMerge.reset(renewed)!!), after,
                RowEpochs(), defaults, DeltaJoin(false, proof.revision, proof.evidence)))
            assertEquals("仮名", db.lookup("かな").personal!!.candidates("かな").single().text)
            assertNull(store.frozen())
        }
    }

    @Test fun `初回の置換は確認後に辞書が変わると中止し統合は共有側の順位を守る`() {
        open().use { db ->
            val store = db.store()
            val first = RowMerge.local(word, RowStamp(1, "B"), RowEpochs())!!
            val token = store.staged(first)
            val preview = store.stagedPreview(token, RowEpochs())
            db.promotePersonalCandidate("かな", SkkDictionaryCandidate("かな"))
            assertFalse(store.checkpoint(token, empty, RowEpochs(), defaults, DeltaJoin(true, preview.revision)))
            assertTrue(store.checkpoint(token, empty, RowEpochs(), defaults, DeltaJoin(false, preview.revision, preview.evidence)))
            assertEquals(listOf("仮名", "かな"), db.lookup("かな").personal!!.candidates("かな").map { it.text })
        }
    }

    @Test fun `単一の差分では別の読みと使用履歴を再作成せず端末間の順位を保つ`() {
        open().use { db ->
            val store = db.initialize()
            val prior = PredictionHistoryTarget("ほか", "他", null, "他")
            db.promotePersonalCandidate("ほか", SkkDictionaryCandidate("他"), prior)
            store.published(store.freeze(defaults)!!.digest)
            db.deltaTransaction {
                execSQL("""CREATE TRIGGER keep_word BEFORE DELETE ON dictionary_candidates
                    WHEN OLD.entry_key='ほか' BEGIN SELECT RAISE(ABORT,'別の候補を消しました'); END""")
                execSQL("""CREATE TRIGGER keep_usage BEFORE DELETE ON candidate_usage
                    WHEN OLD.entry_key='ほか' BEGIN SELECT RAISE(ABORT,'別の履歴を消しました'); END""")
            }
            val stamp = RowStamp(4, "B")
            val row = RowMerge.local(word, stamp, RowEpochs())!!
            val use = RowMerge.local(Use(Usage("かな","仮名", null, "仮名", 1)), stamp, RowEpochs())!!
            assertTrue(store.receive(empty.next("B"), RowEpochs(), row, use) is Receipt.Apply)
            val between = RowMerge.local(Use(Usage("なか","中", null, "中", 1)), RowStamp(2, "C"), RowEpochs())!!
            assertTrue(store.receive(empty.next("C"), RowEpochs(), between) is Receipt.Apply)
            val revision = db.dictionaryRevision()
            val first = db.predictionUsage(prior, revision)!!
            val second = db.predictionUsage(PredictionHistoryTarget("なか", "中", null, "中"), revision)!!
            val third = db.predictionUsage(PredictionHistoryTarget("かな", "仮名", null, "仮名"), revision)!!
            assertTrue(first < second && second < third)
            assertEquals("他", db.lookup("ほか").personal!!.candidates("ほか").single().text)
        }
    }

    @Test fun `未送信の明示登録だけを同時の全置換に再適用し旧差分は変更しない`() {
        open().use { db ->
            val store = db.initialize()
            db.promotePersonalCandidate("かな", SkkDictionaryCandidate("仮名"), explicitlyRegistered = true)
            db.promotePersonalCandidate("よみ", SkkDictionaryCandidate("読み"))
            val original = store.freeze(defaults)!!
            store.beginPublication(original.digest)
            val epochs = RowEpochs(dictionary = RowStamp(4, "B"))
            assertTrue(store.receive(empty.next("B"), epochs) is Receipt.Apply)
            assertEquals(original, store.frozen())
            assertTrue(db.lookup("よみ").personal!!.candidates("よみ").isEmpty())
            assertEquals("仮名", db.lookup("かな").personal!!.candidates("かな").single().text)
            store.published(original.digest)
            val retry = store.frozen()!!
            assertEquals(1L, retry.header.context["B"])
            assertEquals(epochs, retry.epochs)
            assertEquals("仮名", (store.frozenPage().single().record as Word).value.text)
        }
    }

    @Test fun `別の参加先には停止と明示確認を求め旧参加先の送信を持ち越さない`() {
        open().use { db ->
            val current = db.initialize()
            db.learn()
            val previous = current.freeze(defaults)!!
            current.beginPublication(previous.digest)
            val other = SQLiteDeltaStore(db, "other", "C")
            val token = other.beginStage()
            val join = DeltaJoin(true, db.syncSetupState().first, switchBinding = true)
            assertFalse(other.checkpoint(token, empty, RowEpochs(), defaults, join))
            current.disable()
            assertFalse(other.checkpoint(token, empty, RowEpochs(), defaults, join.copy(switchBinding = false)))
            assertEquals(previous, current.frozen())
            assertTrue(other.checkpoint(token, empty, RowEpochs(), defaults, join))
            assertNull(current.state())
            assertEquals(empty, other.committedState())
            assertNull(other.freeze(defaults))
            assertTrue(db.allPredictionHistory(db.dictionaryRevision()).isEmpty())
        }
    }

    @Test fun `参加確認前に再登録済みの語は確認後に増えた回数だけを採用する`() {
        val (token, proof) = open().use { db ->
            db.promotePersonalCandidate("かな", SkkDictionaryCandidate("仮名"), PredictionHistoryTarget("かな", "仮名", null, "以前"))
            repeat(5) { db.recordPredictionHistory("かな", "仮名", "古い", false, suffix = "以前") { true } }
            val store = db.store()
            val deleted = RowMerge.local(word.copy(deleted = true), RowStamp(2, "B"), RowEpochs())!!
            val renewed = RowMerge.local(word, RowStamp(3, "B"), RowEpochs(), deleted,
                RowMerge.reset(deleted), registered = true)!!
            val token = store.staged(renewed, RowMerge.reset(renewed)!!)
            token to store.stagedPreview(token, RowEpochs())
        }
        open().use { db ->
            val store = db.store()
            repeat(2) { db.learn() }
            val fresh = PredictionHistoryTarget("かな", "仮名", null, "新しい")
            db.recordPredictionUsage(fresh) { true }
            val current = ReplicaState(members, VersionVector(mapOf("B" to 3L)))
            assertTrue(store.checkpoint(token, current, RowEpochs(), defaults, DeltaJoin(false, proof.revision, proof.evidence)))
            val revision = db.dictionaryRevision()
            assertNull(db.predictionUsage(PredictionHistoryTarget("かな", "仮名", null, "以前"), revision))
            assertNotNull(db.predictionUsage(fresh, revision))
            val retained = db.allPredictionHistory(revision).single()
            assertEquals(2, retained.count)
            assertNull(retained.previousWord)
            assertNull(retained.suffix)
            val history = store.frozenPage().single { it.record is History }
            assertEquals(2L, history.increments["A"])
        }
    }

    @Test fun `応答消失後の消去は送信済みかもしれない本文を変えず消去まで通知を保留する`() {
        val first = open().use { db ->
            val store = db.initialize()
            db.learn()
            val frozen = store.freeze(defaults)!!
            store.beginPublication(frozen.digest)
            db.clearPredictionHistory()
            assertTrue(db.allPredictionHistory(db.dictionaryRevision()).isEmpty())
            frozen
        }
        open().use { db ->
            val store = db.store()
            assertEquals(first, store.freeze(defaults))
            assertEquals(first.digest, digest(first.header, first.epochs, *store.frozenPage().toTypedArray()))
            store.published(first.digest)
            assertNull(store.committedState())
            val clear = store.frozen()!!
            assertTrue(store.frozenPage().isEmpty())
            assertEquals(2L, clear.header.clears["A"])
            store.published(clear.digest)
            assertTrue(store.checkpointPage().isEmpty())
            assertEquals(clear.header.clears, store.committedState()!!.clears)
        }
    }

    @Test fun `未確認の除外境界に抵触したら通知と再送を停止し再起動でも解除しない`() {
        open().use { db ->
            val store = db.initialize()
            assertTrue(store.receive(empty.next("B"), RowEpochs()) is Receipt.Apply)
            assertFalse(store.observe(Membership(setOf("B"), mapOf("B" to 0L))))
        }
        open().use { db ->
            val store = db.store()
            assertNull(store.committedState())
            assertFalse(store.observe(members))
            assertEquals(1L, store.state()!!.applied["B"])
            assertThrows(IllegalStateException::class.java) { store.freeze(defaults) }
        }
    }

    @Test fun `入力の保存失敗で未送信の履歴や候補を作らず確定後のページは追加入力で変わらない`() {
        open().use { it.initialize() }
        open { if (it == DictionaryWritePoint.AFTER_ROWS_CHANGED) error("中断") }.use { db ->
            assertThrows(IllegalStateException::class.java) { db.learn() }
            assertThrows(IllegalStateException::class.java) { db.promotePersonalCandidate("かな", SkkDictionaryCandidate("仮名")) }
        }
        open().use { db ->
            val store = db.store()
            assertNull(store.freeze(defaults))
            db.learn()
            store.published(store.freeze(defaults)!!.digest)
            val first = store.checkpointPage(limit = 1).single()
            db.learn()
            db.promotePersonalCandidate("かな", SkkDictionaryCandidate("仮名"))
            assertEquals(listOf(first), store.checkpointPage())
            val next = store.freeze(defaults)!!
            assertEquals(2, store.frozenPage().size)
            assertEquals(2L, next.header.dot.sequence)
        }
    }

    @Test fun `個別削除後の通常学習は表示にも送信にも戻さず明示登録で次の世代を作る`() {
        open().use { db ->
            val store = db.initialize()
            val candidate = SkkDictionaryCandidate("仮名")
            val target = PredictionHistoryTarget("かな", "仮名", null, "展開")
            db.promotePersonalCandidate("かな", candidate)
            db.remove()
            store.published(store.freeze(defaults)!!.digest)
            db.promotePersonalCandidate("かな", candidate, target)
            db.learn()
            assertNull(store.freeze(defaults))
            assertTrue(db.lookup("かな").personal!!.candidates("かな").isEmpty())
            assertNull(db.predictionUsage(target, db.dictionaryRevision()))
            assertTrue(db.allPredictionHistory(db.dictionaryRevision()).isEmpty())
            db.promotePersonalCandidate("かな", candidate, explicitlyRegistered = true)
            db.learn()
            assertNotNull(store.freeze(defaults))
            val words = store.frozenPage().map { it.record }.filterIsInstance<Word>()
            assertEquals(1L, words.single().generation)
            assertFalse(words.single().deleted)
            assertEquals(1, db.allPredictionHistory(db.dictionaryRevision()).single().count)
        }
    }

    @Test fun `完全復元の前に分岐した辞書置換は双方の統合順で同じ復元結果を残す`() {
        open().use { db ->
            val store = db.store()
            val restore = RowStamp(3, "B")
            val restored = RowEpochs(restore, restore, VersionVector(mapOf("B" to 1L)))
            val replaced = RowEpochs(dictionary = RowStamp(40, "C"))
            val restoredWord = RowMerge.local(word, restore, restored)!!
            val replacedWord = RowMerge.local(Word(word.value.copy(text = "古い")), replaced.dictionary, replaced)!!
            val b = ReplicaState(members, VersionVector(mapOf("B" to 1L)), restored.clears)
            val c = ReplicaState(members, VersionVector(mapOf("C" to 1L)))
            for (reverse in listOf(false, true)) {
                val preview = store.beginPreview(members)
                val roots = listOf(Triple(restoredWord, b, restored), Triple(replacedWord, c, replaced))
                for ((row, state, epochs) in if (reverse) roots.reversed() else roots) {
                    assertTrue(store.mergeCheckpoint(preview, store.staged(row), state, epochs))
                }
                assertEquals(restored, store.previewEpochs(preview))
                assertEquals(1L, store.stagedPreview(preview, restored).words)
                assertEquals(b.applied.merge(c.applied), store.previewState(preview).applied)
            }
        }
    }

    @Test fun `共有本文が三十二MiBを超えても行を分割して検証し端末の一覧に反映できる`() {
        open().use { db ->
            val store = db.store()
            val token = store.beginStage()
            // SKK_DELTA_SCALE=1 では大きな行の代わりに旧上限を超える行数で同じ経路を検証します。
            val scale = System.getenv("SKK_DELTA_SCALE") == "1"
            val records = if (scale) 100_001 else 115
            val note = "注".repeat(if (scale) 120 else 96 * 1024)
            val state = ReplicaState(members, VersionVector(mapOf("B" to 1L)))
            val hash = DeltaDigest.checkpoint(state, RowEpochs())
            (0 until records).asSequence().chunked(if (scale) 128 else 2).forEach { indices ->
                store.stage(token, indices.map { index ->
                    val value = word.value.copy(entryKey = "かな$index", annotation = note)
                    RowMerge.local(Word(value), RowStamp(1, "B"), RowEpochs())!!
                })
            }
            assertTrue(store.checkpoint(token, state, RowEpochs(), defaults, DeltaJoin(true, 0)))
            var after: String? = null
            var total = 0L
            var count = 0
            while (true) {
                val page = store.checkpointPage(after)
                if (page.isEmpty()) break
                assertTrue(page.size <= if (scale) 128 else 2)
                for (row in page) {
                    hash.add(row)
                    total += RowCodec.encode(row).size
                    count++
                }
                after = page.last().key
            }
            assertTrue(total > 32L * 1024 * 1024)
            assertEquals(records, count)
            assertEquals(note, db.lookup("かな${records - 1}").personal!!.candidates("かな${records - 1}").single().annotation)
            assertEquals(0L, db.readStats.fullSnapshotReads)
        }
    }

    @Test fun `削除と再登録の間の学習は同じ未送信期間でも再登録後に繰り越さない`() {
        open().use { db ->
            val store = db.initialize()
            val candidate = SkkDictionaryCandidate("仮名")
            val stale = PredictionHistoryTarget("かな", "仮名", null, "以前")
            val fresh = stale.copy(committedText = "登録時")
            db.promotePersonalCandidate("かな", candidate)
            db.remove()
            store.published(store.freeze(defaults)!!.digest)
            db.promotePersonalCandidate("かな", candidate, stale)
            db.recordPredictionHistory("かな", "仮名", "古い", false, suffix = "以前") { true }
            db.promotePersonalCandidate("かな", candidate, fresh, explicitlyRegistered = true)
            db.learn()
            db.promotePersonalCandidate("かな", candidate, explicitlyRegistered = true)
            assertNotNull(store.freeze(defaults))
            val records = store.frozenPage().map { it.record }
            assertEquals(1L, records.filterIsInstance<Word>().single().generation)
            assertEquals("登録時", records.filterIsInstance<Use>().single().value.committedText)
            assertEquals(1, records.filterIsInstance<History>().single().value.count)
            assertNull(db.predictionUsage(stale, db.dictionaryRevision()))
            assertNotNull(db.predictionUsage(fresh, db.dictionaryRevision()))
            assertEquals(1, db.allPredictionHistory(db.dictionaryRevision()).single().count)
        }
    }

    @Test fun `何度も先頭に移した読みを残してマージすると相手の書き出しも取込順になる`() {
        val peer = "peer-${UUID.randomUUID()}.db"
        try {
            open().use { db ->
                val store = db.initialize()
                SQLiteDictionaryRepository(context, peer).use { other ->
                    val receiver = SQLiteDeltaStore(other, "group", "B")
                    assertTrue(receiver.checkpoint(receiver.beginStage(), empty, RowEpochs(), defaults, DeltaJoin(false, 0)))
                    fun send() {
                        val delta = store.freeze(defaults)!!
                        val token = receiver.staged(*store.frozenPage().toTypedArray())
                        assertTrue(receiver.receive(token, delta.header, delta.epochs, delta.digest, defaults) is Receipt.Apply)
                        store.published(delta.digest)
                    }
                    repeat(4) { db.promotePersonalCandidate("あ", SkkDictionaryCandidate("甲")) }
                    send()
                    db.mergePersonal(SkkDictionaryCodec.parseText("い /乙/\nう /丙/"))
                    send()
                    val source = db.exportPersonal()
                    assertEquals(listOf("い", "う", "あ"), SkkDictionaryCodec.parseText(source.decodeToString()).entries.map { it.key })
                    assertArrayEquals(source, other.exportPersonal())
                }
            }
        } finally {
            context.deleteDatabase(peer)
        }
    }

    @Test fun `完全復元の後で削除して全置換した語に旧世代の削除を作らない`() {
        open().use { db ->
            val store = db.initialize()
            db.promotePersonalCandidate("かな", SkkDictionaryCandidate("仮名"))
            db.learn()
            store.published(store.freeze(defaults)!!.digest)
            val bytes = java.io.ByteArrayOutputStream()
            db.writeCompleteBackup(bytes, emptyList(), "試験")
            ValidatedDictionaryBackup.prepare(context, bytes.toByteArray().inputStream()).use {
                db.restoreComplete(it, db.dictionaryRevision())
            }
            db.remove()
            db.replacePersonal(SkkDictionaryCodec.parseText("かな /仮名/"))
            store.freeze(defaults)
            val records = store.frozenPage().map { it.record }
            assertEquals("仮名", records.filterIsInstance<Word>().single().value.text)
            assertFalse(records.any { it is History || it is Reset })
        }
    }

    @Test fun `再登録の確定待ちの間は対象の通常学習と使用と履歴だけを無効にする`() {
        open().use { db ->
            db.initialize()
            val tasks = LinkedBlockingQueue<Runnable>()
            val worker = Executors.newSingleThreadExecutor()
            fun next() = checkNotNull(tasks.poll(5, SECONDS))
            val manager = DictionaryManager(db, { tasks.add(it) }, { it.run() }, deferReads = false)
            manager.loadAsync()
            next().run()
            val input = manager.captureInputWriteContext()
            val store = manager.deltaStore("group", "A")
            val deleted = RowMerge.local(word.copy(deleted = true), RowStamp(1, "B"), RowEpochs())!!
            val renewed = RowMerge.local(word, RowStamp(2, "B"), RowEpochs(), deleted, RowMerge.reset(deleted), registered = true)!!
            val token = store.staged(renewed, RowMerge.reset(renewed)!!)
            val results = mutableListOf<PersonalWriteResult>()
            try {
                val apply = worker.submit<Boolean> {
                    store.checkpoint(token, ReplicaState(members, VersionVector(mapOf("B" to 2L))), RowEpochs(), defaults)
                }
                val commit = next()
                manager.saveConfirmedCandidate("かな", SkkDictionaryCandidate("仮名", "古い"),
                    PredictionHistoryTarget("かな", "仮名", null, "古い展開"), true, input, results::add)
                manager.recordPredictionHistory("かな", "仮名", null, false, true, input, callback = results::add)
                manager.saveConfirmedCandidate("べつ", SkkDictionaryCandidate("別"),
                    PredictionHistoryTarget("べつ", "別", null, "別"), true, input, results::add)
                manager.recordPredictionHistory("べつ", "別", null, false, true, input, callback = results::add)
                manager.savePersonalCandidate("かな", SkkDictionaryCandidate("仮名", "新しい"), true, input,
                    explicitlyRegistered = true, callback = results::add)
                commit.run()
                assertTrue(apply.get(5, SECONDS))
                repeat(5) { next().run() }
                assertEquals(listOf(false, false, true, true, true), results.map { it == PersonalWriteResult.Applied })
                assertNull(db.predictionUsage(PredictionHistoryTarget("かな", "仮名", null, "古い展開"), db.dictionaryRevision()))
                assertEquals("別", db.allPredictionHistory(db.dictionaryRevision()).single().surface)
                assertEquals("新しい", db.lookup("かな").personal!!.candidates("かな").single().annotation)
            } finally {
                worker.shutdownNow()
            }
        }
    }

    @Test fun `プレビューで初めて上限を超えたときは参加後に下限を送るまで確定しない`() {
        open().use { db ->
            val store = db.store()
            val preview = store.beginPreview(members)
            val epochs = RowEpochs()
            val token = store.beginStage()
            val stamp = RowStamp(1, "B")
            (1..PredictionHistoryEntry.MAX_ENTRIES).asSequence().chunked(128).forEach { batch ->
                store.stage(token, batch.map {
                    RowMerge.local(History(PredictionHistoryEntry("よみ", "語$it", lastUsedSequence = it.toLong())),
                        stamp, epochs, joining = true)!!
                })
            }
            val first = ReplicaState(members, VersionVector(mapOf("B" to 1L)))
            assertTrue(store.mergeCheckpoint(preview, token, first, epochs))
            val latest = RowMerge.local(history, RowStamp(1, "C"), epochs, increment = 1)!!
            val header = empty.next("C")
            assertTrue(store.mergeDelta(preview, store.staged(latest), header, epochs,
                digest(header, epochs, latest)) is Receipt.Apply)
            assertEquals(PredictionHistoryEntry.MAX_ENTRIES.toLong(), store.stagedPreview(preview, epochs).history)
            assertTrue(store.checkpoint(preview, store.previewState(preview), epochs, defaults, DeltaJoin(true, 0)))
            assertNull(store.committedState())
            val frozen = store.freeze(defaults)!!
            assertEquals(1L, (store.frozenPage().single().record as HistoryCutoff).sequence)
            store.published(frozen.digest)
            assertNotNull(store.committedState())
        }
    }

    @Test fun `上限を越えた履歴は個別削除で空きができても複製先や古い辞書の再統合で戻らない`() {
        val limit = PredictionHistoryEntry.MAX_ENTRIES
        val peer = "peer-${UUID.randomUUID()}.db"
        try {
            open().use { db ->
                db.deltaTransaction {
                    repeat(limit) { index ->
                        insertHistory(PredictionHistoryEntry("よみ", "語$index", lastUsedSequence = index + 1L))
                    }
                }
                val store = db.initialize()
                store.published(store.frozen()!!.digest)
                val original = store.committedState()!!
                val oldest = RowMerge.local(History(PredictionHistoryEntry("よみ", "語0", lastUsedSequence = 1)),
                    RowStamp(1, "A"), RowEpochs(), joining = true)!!
                db.promotePersonalCandidate("かな", SkkDictionaryCandidate("仮名"))
                db.learn()
                val delta = store.freeze(defaults)!!
                val cutoff = store.frozenPage().single { it.record is HistoryCutoff }
                assertTrue(RowMerge.discarded(oldest, cutoff))
                store.published(delta.digest)
                db.remove()
                store.published(store.freeze(defaults)!!.digest)
                assertEquals(limit - 1, db.allPredictionHistory(db.dictionaryRevision()).size)
                SQLiteDictionaryRepository(context, peer).use { other ->
                    val receiver = SQLiteDeltaStore(other, "group", "B")
                    val token = receiver.beginStage()
                    var after: String? = null
                    var count = 0
                    while (true) {
                        val rows = store.checkpointPage(after)
                        if (rows.isEmpty()) break
                        count += rows.count { it.record is History }
                        assertFalse(rows.any { it.key == oldest.key })
                        receiver.stage(token, rows)
                        after = rows.last().key
                    }
                    assertEquals(limit - 1, count)
                    assertEquals(limit - 1L, receiver.stagedPreview(token, store.epochs()).history)
                    assertTrue(receiver.checkpoint(token, store.committedState()!!, store.epochs(), defaults, DeltaJoin(true, 0)))
                    assertTrue(receiver.checkpoint(receiver.staged(oldest), original, RowEpochs(), defaults))
                    val retained = other.allPredictionHistory(other.dictionaryRevision())
                    assertEquals(limit - 1, retained.size)
                    assertFalse(retained.any { it.surface == "語0" })
                    other.clearPredictionHistory()
                    receiver.published(receiver.freeze(defaults)!!.digest)
                    assertFalse(receiver.checkpointPage().any { it.record is HistoryCutoff })
                }
            }
        } finally {
            context.deleteDatabase(peer)
        }
    }

    @Test fun `空の二端末で同じ順位に加えた読みは交換後と再起動後に同じ順で書き出す`() {
        val peer = "peer-${UUID.randomUUID()}.db"
        try {
            val exported = open().use { db ->
                SQLiteDictionaryRepository(context, peer).use { other ->
                    val a = db.initialize()
                    val b = SQLiteDeltaStore(other, "group", "B")
                    assertTrue(b.checkpoint(b.beginStage(), empty, RowEpochs(), defaults, DeltaJoin(false, 0)))
                    db.mergePersonal(SkkDictionaryCodec.parseText("あ /甲/"))
                    other.mergePersonal(SkkDictionaryCodec.parseText("い /乙/"))
                    val first = a.freeze(defaults)!!
                    val second = b.freeze(defaults)!!
                    val tokenA = a.staged(*b.frozenPage().toTypedArray())
                    val tokenB = b.staged(*a.frozenPage().toTypedArray())
                    a.published(first.digest)
                    b.published(second.digest)
                    assertTrue(a.receive(tokenA, second.header, second.epochs, second.digest, defaults) is Receipt.Apply)
                    assertTrue(b.receive(tokenB, first.header, first.epochs, first.digest, defaults) is Receipt.Apply)
                    db.exportPersonal().also {
                        assertEquals(listOf("あ", "い"), SkkDictionaryCodec.parseText(it.decodeToString()).entries.map { e -> e.key })
                        assertArrayEquals(it, other.exportPersonal())
                    }
                }
            }
            open().use { assertArrayEquals(exported, it.exportPersonal()) }
            SQLiteDictionaryRepository(context, peer).use { assertArrayEquals(exported, it.exportPersonal()) }
        } finally {
            context.deleteDatabase(peer)
        }
    }

    @Test fun `完全復元した履歴にも次の押し出しに必要な同期キーを付ける`() {
        open().use { db ->
            val store = db.initialize()
            db.learn()
            store.published(store.freeze(defaults)!!.digest)
            val bytes = java.io.ByteArrayOutputStream()
            db.writeCompleteBackup(bytes, emptyList(), "試験")
            ValidatedDictionaryBackup.prepare(context, bytes.toByteArray().inputStream()).use {
                db.restoreComplete(it, db.dictionaryRevision())
            }
            store.published(store.freeze(defaults)!!.digest)
            val expected = store.checkpointPage().single { it.record is History }.key
            db.deltaTransaction {
                rawQuery("SELECT delta_key FROM prediction_history", null).use {
                    assertTrue(it.moveToFirst())
                    assertEquals(expected, it.getString(0))
                }
            }
        }
    }

    @Test fun `押し出した直後に新しい語を削除しても次の確定で下限を共有し古い辞書から戻さない`() {
        val limit = PredictionHistoryEntry.MAX_ENTRIES
        val oldest = RowMerge.local(History(PredictionHistoryEntry("よみ", "語0", lastUsedSequence = 1)),
            RowStamp(1, "A"), RowEpochs(), joining = true)!!
        val original = open().use { db ->
            db.deltaTransaction {
                repeat(limit) { insertHistory(PredictionHistoryEntry("よみ", "語$it", lastUsedSequence = it + 1L)) }
            }
            val store = db.initialize()
            store.published(store.frozen()!!.digest)
            val before = store.committedState()!!
            db.promotePersonalCandidate("かな", SkkDictionaryCandidate("仮名"))
            db.learn()
            db.remove()
            assertEquals(limit - 1, db.allPredictionHistory(db.dictionaryRevision()).size)
            assertEquals(before, store.committedState())
            db.deltaTransaction { assertEquals(oldest, deltaRow(LIVE, oldest.key)) }
            before
        }
        val peer = "peer-${UUID.randomUUID()}.db"
        try {
            open().use { db ->
                val store = db.store()
                val delta = store.freeze(defaults)!!
                val rows = store.frozenPage()
                assertFalse(rows.any { it.record is History })
                assertEquals(RowMerge.cutoff(oldest), rows.single { it.record is HistoryCutoff })
                store.published(delta.digest)
                assertTrue(store.checkpoint(store.staged(oldest), original, RowEpochs(), defaults))
                db.deltaTransaction { assertNull(deltaRow(LIVE, oldest.key)) }
                assertEquals(limit - 1, db.allPredictionHistory(db.dictionaryRevision()).size)
                SQLiteDictionaryRepository(context, peer).use { other ->
                    val receiver = SQLiteDeltaStore(other, "group", "B")
                    assertTrue(receiver.checkpoint(receiver.staged(oldest), original, RowEpochs(), defaults, DeltaJoin(true, 0)))
                    assertTrue(receiver.receive(delta.header, delta.epochs, *rows.toTypedArray()) is Receipt.Apply)
                    assertTrue(receiver.checkpoint(receiver.staged(oldest), original, RowEpochs(), defaults))
                    assertTrue(other.allPredictionHistory(other.dictionaryRevision()).isEmpty())
                    assertFalse(receiver.checkpointPage().any { it.record is History })
                }
            }
        } finally {
            context.deleteDatabase(peer)
        }
    }

    @Test fun `同じ語の一部が下限以前なら差分の全順列と統合済み辞書で件数と照合値が一致する`() {
        val epochs = RowEpochs()
        val entry = PredictionHistoryEntry("かな", "カナ", lastUsedSequence = 1)
        val c = RowMerge.local(History(entry), RowStamp(1, "C"), epochs, increment = 1)!!
        val b = RowMerge.cutoff(RowMerge.local(history, RowStamp(1, "B"), epochs, increment = 1)!!)
        val results = mutableSetOf<String>()
        for (joining in listOf(true, false)) {
            val a = RowMerge.local(History(entry.copy(count = 7, katakana = true)), RowStamp(1, "A"), epochs,
                joining = joining, increment = if (joining) 0 else 7)!!
            val steps = mapOf('A' to a, 'B' to b, 'C' to c)
            val combined = RowMerge.merge(a, c, epochs)!!
            val checkpoint = ReplicaState(members, VersionVector(mapOf("A" to 1L, "C" to 1L)))
            for (order in listOf("ABC", "ACB", "BAC", "BCA", "CAB", "CBA", "MB", "BM")) {
                open().use { db ->
                    val store = SQLiteDeltaStore(db, "group", "D")
                    assertTrue(store.checkpoint(store.beginStage(), empty, epochs, defaults, DeltaJoin(true, 0)))
                    for (step in order) {
                        if (step == 'M') assertTrue(store.checkpoint(store.staged(combined), checkpoint, epochs, defaults))
                        else assertTrue(store.receive(empty.next(step.toString()), epochs, steps.getValue(step)) is Receipt.Apply)
                    }
                    val retained = db.allPredictionHistory(db.dictionaryRevision()).single()
                    assertEquals(1, retained.count)
                    assertFalse(retained.katakana)
                    val digest = DeltaDigest.checkpoint(store.committedState()!!, store.epochs())
                    val rows = store.checkpointPage()
                    assertEquals(c, rows.single { it.record is History })
                    rows.forEach(digest::add)
                    results.add(digest.finish())
                }
                context.deleteDatabase(name)
            }
        }
        assertEquals(1, results.size)
    }

    @Test fun `別の端末のカタカナ集計を表示中でも今回の確定だけを自端末に帰属させる`() {
        open().use { db ->
            val store = db.initialize()
            val epochs = RowEpochs()
            val remote = History(PredictionHistoryEntry("かな", "カナ", lastUsedSequence = 1, katakana = true))
            val learned = RowMerge.local(remote, RowStamp(1, "B"), epochs, increment = 1)!!
            assertTrue(store.receive(empty.next("B"), epochs, learned) is Receipt.Apply)
            db.recordPredictionHistory("かな", "カナ", null, false) { true }
            store.published(store.freeze(defaults)!!.digest)
            val cutoff = RowMerge.cutoff(RowMerge.local(history, RowStamp(1, "C"), epochs, increment = 1)!!)
            assertTrue(store.receive(empty.next("C"), epochs, cutoff) is Receipt.Apply)
            val retained = db.allPredictionHistory(db.dictionaryRevision()).single()
            assertFalse(retained.katakana)
            assertEquals(1, retained.count)
        }
    }

    @Test fun `上限で再学習した語が残った場合だけ以前の件数を引き継ぎ相手の再受信でも一致する`() {
        val peer = "peer-${UUID.randomUUID()}.db"
        try {
            open().use { db ->
                db.deltaTransaction {
                    repeat(PredictionHistoryEntry.MAX_ENTRIES) {
                        insertHistory(PredictionHistoryEntry("よみ", "語$it", count = 7, lastUsedSequence = it + 1L))
                    }
                }
                val store = db.initialize()
                store.published(store.frozen()!!.digest)
                SQLiteDictionaryRepository(context, peer).use { other ->
                    val receiver = SQLiteDeltaStore(other, "group", "B")
                    val token = receiver.beginStage()
                    var after: String? = null
                    while (true) {
                        val rows = store.checkpointPage(after)
                        if (rows.isEmpty()) break
                        receiver.stage(token, rows)
                        after = rows.last().key
                    }
                    assertTrue(receiver.checkpoint(token, store.committedState()!!, store.epochs(), defaults, DeltaJoin(true, 0)))
                    db.recordPredictionHistory("よみ", "語0", null, false) { true }
                    db.learn()
                    db.recordPredictionHistory("よみ", "語1", null, false) { true }
                    val delta = store.freeze(defaults)!!
                    val rows = store.frozenPage()
                    val counts = rows.mapNotNull { (it.record as? History)?.value }.associate { it.surface to it.count }
                    assertEquals(mapOf("語0" to 8, "語1" to 1, "仮名" to 1), counts)
                    assertEquals(3L, (rows.single { it.record is HistoryCutoff }.record as HistoryCutoff).sequence)
                    store.published(delta.digest)
                    assertTrue(receiver.receive(delta.header, delta.epochs, *rows.toTypedArray()) is Receipt.Apply)
                    assertEquals(Receipt.Duplicate, receiver.receive(delta.header, delta.epochs, *rows.toTypedArray()))
                    for (replica in listOf(db, other)) {
                        val retained = replica.allPredictionHistory(replica.dictionaryRevision()).associate { it.surface to it.count }
                        assertEquals(PredictionHistoryEntry.MAX_ENTRIES, retained.size)
                        assertEquals(8, retained["語0"])
                        assertEquals(1, retained["語1"])
                        assertNull(retained["語2"])
                    }
                }
            }
        } finally {
            context.deleteDatabase(peer)
        }
    }
}
