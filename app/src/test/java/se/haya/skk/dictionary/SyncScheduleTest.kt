package se.haya.skk.dictionary

import android.content.Context
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.haya.skk.core.dictionary.SkkDictionaryCandidate
import se.haya.skk.core.dictionary.SkkDictionaryCodec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class SyncScheduleTest {
    private val context = RuntimeEnvironment.getApplication()
    private val name = "schedule-${UUID.randomUUID()}.db"

    private fun open(failpoint: DictionaryWriteFailpoint = DictionaryWriteFailpoint {}) =
        SQLiteDictionaryRepository(context, name, failpoint, DictionaryDatabaseConfigurator {}, syncEnabled = { true })

    @After fun cleanup() { context.deleteDatabase(name) }

    @Test fun `再起動後も連続学習で延期せず明示登録で前倒しする`() {
        val candidate = SkkDictionaryCandidate("仮名")
        val start = System.currentTimeMillis()
        val first = open().use {
            it.promotePersonalCandidate("かな", candidate)
            it.syncSchedule()
        }
        assertTrue(first.earliest!! in start + 3600000..System.currentTimeMillis() + 3600000)
        open().use {
            it.promotePersonalCandidate("かな", candidate)
            assertEquals(first, it.syncSchedule())
            it.promotePersonalCandidate("かな", candidate, explicitlyRegistered = true)
            assertEquals(1, it.syncSchedule().count)
            assertTrue(it.syncSchedule().earliest!! in start + 900000..System.currentTimeMillis() + 900000)
            val inserted = it.recordPredictionHistory("かな", "仮名", "前", false) { true }
            val repeated = it.recordPredictionHistory("かな", "仮名", "前", false) { true }
            val schedule = it.syncSchedule()
            assertEquals(3, schedule.count)
            assertEquals(schedule.reservation(), inserted)
            assertEquals(schedule.reservation(), repeated)
            it.clearPredictionHistory()
            assertEquals(0L, it.syncSchedule().deadline(start))
        }
    }

    @Test fun `確定後の学習を次回に残し個別削除と全置換を区別する`() {
        open().use {
            it.promotePersonalCandidate("かな", SkkDictionaryCandidate("仮名"))
            val sent = it.syncSnapshot()
            it.recordPredictionHistory("べつ", "別", null, false) { true }
            assertTrue(it.acknowledgeSyncSnapshot(sent.revision, "account", byteArrayOf(1)))
            assertEquals(1, it.syncSchedule().count)
            val generation = it.listSources().single().generation
            val start = System.currentTimeMillis()
            it.deleteCandidate(DeleteCandidateRequest(generation, listOf(
                StoredCandidateOriginRef("personal", generation, CandidateOriginKind.PERSONAL, "かな", "仮名", null),
            )), emptyMap())
            assertTrue(it.syncSchedule().earliest!! in start + 900000..System.currentTimeMillis() + 900000)
            it.replacePersonal(SkkDictionaryCodec.parseText("かな /仮名/"))
            assertEquals(0L, it.syncSchedule().deadline(start))
        }
    }

    @Test fun `統合が競合したら元の期限を保ち確定した公開待ちだけを再起動で回収する`() {
        open().use { db ->
            val stale = db.syncSnapshot()
            db.promotePersonalCandidate("かな", SkkDictionaryCandidate("仮名"))
            val pending = db.syncSchedule()
            assertTrue(pending.earliest!! > System.currentTimeMillis())
            assertEquals(false, db.applySyncSnapshot(stale.revision, stale.data, "account", byteArrayOf(1), stale.data))
            assertEquals(pending, db.syncSchedule())
            val current = db.syncSnapshot()
            assertTrue(db.applySyncSnapshot(current.revision, current.data, "account", byteArrayOf(1)))
            assertEquals(false, db.applySyncSnapshot(stale.revision, stale.data, "account", byteArrayOf(1), stale.data))
        }
        open().use { db ->
            assertEquals(0L, db.syncSchedule().earliest)
            db.promotePersonalCandidate("べつ", SkkDictionaryCandidate("別"))
            db.finishPublication()
            assertEquals(1, db.syncSchedule().count)
            assertTrue(db.syncSchedule().earliest!! > System.currentTimeMillis())
        }
    }

    @Test fun `統合の確定直前に失敗しても新たな公開待ちを残さない`() {
        val pending = open().use { db ->
            db.promotePersonalCandidate("かな", SkkDictionaryCandidate("仮名"))
            db.syncSchedule()
        }
        open { if (it == DictionaryWritePoint.BEFORE_PUBLICATION) error("確定失敗") }.use { db ->
            val current = db.syncSnapshot()
            assertThrows(IllegalStateException::class.java) {
                db.applySyncSnapshot(current.revision, current.data, "account", byteArrayOf(1))
            }
            assertEquals(pending, db.syncSchedule())
        }
    }

    @Test fun `保存失敗時は未送信集計も戻す`() {
        open { error("保存中断") }.use {
            assertThrows(IllegalStateException::class.java) {
                it.promotePersonalCandidate("かな", SkkDictionaryCandidate("仮名"))
            }
            assertNull(it.syncSchedule().earliest)
        }
    }

    @Test fun `公開中に学習した千件をすべて数え上限後の版も公開完了後に残す`() {
        open().use { db ->
            val current = db.syncSnapshot()
            assertTrue(db.applySyncSnapshot(current.revision, current.data, "account", byteArrayOf(1)))
            val start = System.currentTimeMillis()
            repeat(1000) { db.recordPredictionHistory("かな", "仮名$it", null, false) { true } }
            assertEquals(0L, db.syncSchedule().earliest)
            val sent = db.syncSnapshot()
            db.promotePersonalCandidate("べつ", SkkDictionaryCandidate("別"))
            db.finishPublication()
            assertEquals(1000, db.syncSchedule().count)
            assertEquals(start + 900000, db.syncSchedule().deadline(start))
            assertTrue(db.acknowledgeSyncSnapshot(sent.revision, "account", byteArrayOf(2)))
            assertEquals(1, db.syncSchedule().count)
        }
    }

    @Test fun `千件または一MiBで前倒しし前回開始から十五分を確保する`() {
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            db.createSyncSchedule()
            val batch = SyncBatch(db, 1, LEARNING_DELAY)
            val start = System.currentTimeMillis()
            repeat(999) { batch.record("履歴", it.toString()) }
            assertTrue(db.syncSchedule().deadline(start)!! > start + 900000)
            assertEquals(db.syncSchedule().reservation(), batch.reservation())
            batch.record("履歴", "999")
            assertEquals(start + 900000, db.syncSchedule().deadline(start))
            assertEquals(db.syncSchedule().reservation(), batch.reservation())
            val explicit = SyncBatch(db, 2, EXPLICIT_DELAY)
            assertEquals(db.syncSchedule().reservation(), explicit.reservation())
            db.delete("sync_schedule", null, null)
            SyncBatch(db, 2, LEARNING_DELAY).record("候補", "a".repeat(1024 * 1024))
            assertEquals(start + 900000, db.syncSchedule().deadline(start))
        }
    }

    @Test fun `同一候補の注釈更新で容量上限が不明なら保存後に集計する`() {
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            db.createSyncSchedule()
            val annotation = "a".repeat(600 * 1024)
            val initial = SyncBatch(db, 1, LEARNING_DELAY)
            initial.record("候補", annotation = annotation)
            val before = db.syncSchedule()
            assertEquals(before.reservation(), initial.reservation())

            val sameSize = SyncBatch(db, 2, LEARNING_DELAY)
            sameSize.record("候補", annotation = annotation)
            assertNull(sameSize.reservation())
            assertEquals(before, db.syncSchedule())

            val larger = SyncBatch(db, 3, EXPLICIT_DELAY)
            larger.record("候補", annotation = "a".repeat(1024 * 1024))
            assertNull(larger.reservation())
            val updated = db.syncSchedule()
            assertEquals(1, updated.count)
            assertEquals(1024 * 1024L + 32 + "候補".toByteArray().size, updated.bytes)
            assertTrue(updated.full)
            assertTrue(updated.earliest!! < before.earliest!!)
        }
    }

    @Test fun `版十の同期中の辞書は未送信分の確認を予約する`() {
        open().use {
            it.promotePersonalCandidate("かな", SkkDictionaryCandidate("仮名"))
            it.acknowledgeSyncSnapshot(it.syncSnapshot().revision, "account", byteArrayOf(1))
        }
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use {
            it.execSQL("DROP TABLE sync_schedule")
            it.version = 10
        }
        open().use {
            assertEquals("account", it.syncSnapshot().accountBinding)
            assertEquals(0L, it.syncSchedule().earliest)
        }
    }
}
