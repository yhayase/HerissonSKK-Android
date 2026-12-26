package se.haya.skk.dictionary

import android.database.sqlite.SQLiteDatabase
import java.io.ByteArrayOutputStream
import se.haya.skk.core.dictionary.BackupRecord
import se.haya.skk.core.dictionary.SkkDictionaryCandidate
import se.haya.skk.core.dictionary.SkkDictionarySection
import se.haya.skk.core.sync.SyncChanges
import se.haya.skk.core.sync.SyncData

/** 同じ SQLite 読み取り時点の同期対象と未送信変更です。 */
internal data class LocalSyncSnapshot(
    val data: SyncData,
    val changes: SyncChanges,
    val revision: Long,
    val accountBinding: String?,
    val baseline: ByteArray?,
    val changeRevisions: SyncChangeRevisions = SyncChangeRevisions(
        registered = changes.registered.associateWith { revision },
        deleted = changes.deleted.associateWith { revision },
        replaceDictionary = if (changes.replaceDictionary) revision else 0,
        clearHistory = if (changes.clearHistory) revision else 0,
        restore = if (changes.restore) revision else 0,
    ),
) {
    /** 確認時点より後に実行した操作だけを初回同期の変更として扱います。 */
    fun changesSince(confirmedRevision: Long): SyncChanges = SyncChanges(
        registered = changes.registered.filter { (changeRevisions.registered[it] ?: 0L) > confirmedRevision },
        deleted = changes.deleted.filter { (changeRevisions.deleted[it] ?: 0L) > confirmedRevision },
        replaceDictionary = changeRevisions.replaceDictionary > confirmedRevision,
        clearHistory = changeRevisions.clearHistory > confirmedRevision,
        restore = changeRevisions.restore > confirmedRevision,
        deletedAfterReplace = changeRevisions.deletedAfterReplace(confirmedRevision),
    )
}

internal data class SyncChangeRevisions(
    val registered: Map<BackupRecord.Candidate, Long> = emptyMap(),
    val deleted: Map<BackupRecord.Candidate, Long> = emptyMap(),
    val replaceDictionary: Long = 0,
    val clearHistory: Long = 0,
    val restore: Long = 0,
) {
    /** 置換後の削除は、その後の通常学習で候補が戻っても有効です。 */
    fun deletedAfterReplace(confirmedRevision: Long = 0): List<BackupRecord.Candidate> {
        val resetRevision = maxOf(replaceDictionary, restore)
        if (resetRevision <= confirmedRevision) return emptyList()
        return deleted.filterValues { it > resetRevision }.keys.toList()
    }
}

internal fun SQLiteDatabase.createSyncTracking() {
    // 上限で消えた履歴の文字列は残さず、現存する行の新規学習だけを追跡します。
    execSQL("ALTER TABLE prediction_history ADD COLUMN inserted_revision INTEGER NOT NULL DEFAULT 0")
    execSQL("""
        CREATE TABLE sync_metadata (
            singleton INTEGER PRIMARY KEY CHECK(singleton=1), revision INTEGER NOT NULL,
            replace_revision INTEGER NOT NULL, clear_revision INTEGER NOT NULL,
            restore_revision INTEGER NOT NULL, acknowledged_revision INTEGER NOT NULL,
            account_binding TEXT
        )
    """.trimIndent())
    execSQL("INSERT INTO sync_metadata VALUES(1,0,0,0,0,0,NULL)")
    execSQL("CREATE TABLE sync_baseline (chunk INTEGER PRIMARY KEY, data BLOB NOT NULL)")
    execSQL("""
        CREATE TABLE sync_candidate_changes (
            reading TEXT NOT NULL, candidate TEXT NOT NULL, okuri TEXT NOT NULL,
            date_expression INTEGER NOT NULL, annotation TEXT, annotation_is_personal INTEGER NOT NULL,
            section TEXT NOT NULL, registered INTEGER NOT NULL, revision INTEGER NOT NULL,
            PRIMARY KEY(reading,candidate,okuri,date_expression,registered)
        )
    """.trimIndent())
}

internal fun SQLiteDatabase.syncRevision(): Long =
    rawQuery("SELECT revision FROM sync_metadata", null).use {
        check(it.moveToFirst()); it.getLong(0)
    }

internal fun SQLiteDatabase.advanceSyncRevision(): Long {
    val next = Math.addExact(syncRevision(), 1L)
    execSQL("UPDATE sync_metadata SET revision=?", arrayOf(next))
    return next
}

internal fun SQLiteDatabase.trackSyncCandidate(
    revision: Long,
    registered: Boolean,
    reading: String,
    candidate: SkkDictionaryCandidate,
    section: SkkDictionarySection,
    trackDeletion: Boolean = false,
) {
    // 登録後に削除した場合は未送信登録を取り消します。再登録時も削除履歴は残します。
    if (!registered) {
        execSQL("DELETE FROM sync_candidate_changes WHERE reading=? AND candidate=? AND okuri=? AND date_expression=? AND registered=1",
            arrayOf<Any>(reading, candidate.text, candidate.okuriCondition.orEmpty(), if (candidate.dateExpression) 1 else 0))
        // 同期の有効化以前は削除済み候補を保存しません。
        val bound = rawQuery("SELECT account_binding IS NOT NULL FROM sync_metadata", null).use {
            check(it.moveToFirst()); it.getInt(0) != 0
        }
        if (!bound && !trackDeletion) return
    }
    execSQL("INSERT OR REPLACE INTO sync_candidate_changes VALUES(?,?,?,?,?,?,?,?,?)", arrayOf<Any?>(
        reading, candidate.text, candidate.okuriCondition.orEmpty(), if (candidate.dateExpression) 1 else 0,
        candidate.annotation, if (candidate.annotationIsPersonal) 1 else 0, section.serializedName,
        if (registered) 1 else 0, revision,
    ))
}

internal fun SQLiteDatabase.acknowledgeSyncChanges(
    revision: Long, accountBinding: String, baseline: ByteArray,
) {
    execSQL("DELETE FROM sync_schedule WHERE revision<=?", arrayOf(revision))
    execSQL("UPDATE prediction_history SET inserted_revision=0 WHERE inserted_revision BETWEEN 1 AND ?", arrayOf(revision))
    execSQL("DELETE FROM sync_candidate_changes WHERE revision<=?", arrayOf(revision))
    execSQL("""
        UPDATE sync_metadata SET acknowledged_revision=?, account_binding=?,
            replace_revision=CASE WHEN replace_revision<=? THEN 0 ELSE replace_revision END,
            clear_revision=CASE WHEN clear_revision<=? THEN 0 ELSE clear_revision END,
            restore_revision=CASE WHEN restore_revision<=? THEN 0 ELSE restore_revision END
    """.trimIndent(), arrayOf<Any>(revision, accountBinding, revision, revision, revision))
    writeSyncBaseline(baseline)
}

internal fun SQLiteDatabase.writeSyncBaseline(baseline: ByteArray) {
    delete("sync_baseline", null, null)
    // CursorWindow の上限より十分小さい行に分割して保存します。
    val chunkSize = 256 * 1024
    var offset = 0
    var index = 0
    while (offset < baseline.size) {
        val end = minOf(baseline.size, offset + chunkSize)
        execSQL("INSERT INTO sync_baseline VALUES(?,?)", arrayOf<Any>(index++, baseline.copyOfRange(offset, end)))
        offset = end
    }
}

internal fun SQLiteDatabase.readSyncBaseline(): ByteArray = ByteArrayOutputStream().apply {
    rawQuery("SELECT data FROM sync_baseline ORDER BY chunk", null).use { cursor ->
        while (cursor.moveToNext()) write(cursor.getBlob(0))
    }
}.toByteArray()
