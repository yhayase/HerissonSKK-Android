package se.haya.skk.dictionary

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.text.Normalizer
import se.haya.skk.core.PredictionCancellation
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.sync.checkpoint.CheckpointRow.History
import se.haya.skk.core.sync.rows.RowMerge

internal fun SQLiteDatabase.createPredictionHistory() {
    execSQL("""
        CREATE TABLE prediction_history (
            reading TEXT NOT NULL, surface TEXT NOT NULL, previous_word TEXT NOT NULL,
            uses INTEGER NOT NULL, sequence INTEGER NOT NULL, katakana INTEGER NOT NULL,
            suffix TEXT NOT NULL, opening INTEGER NOT NULL CHECK(opening IN (0,1)),
            PRIMARY KEY(reading,surface,previous_word,suffix,opening),
            CHECK((previous_word != '') + (suffix != '') + opening <= 1),
            CHECK(suffix = '' OR length(suffix) BETWEEN 1 AND ${PredictionHistoryEntry.MAX_SUFFIX_CODE_POINTS}),
            CHECK(katakana = 0 OR (katakana = 1 AND previous_word = '' AND suffix = '' AND opening = 0))
        )
    """.trimIndent())
    execSQL("CREATE INDEX history_recency ON prediction_history(sequence DESC)")
}

internal fun SQLiteDatabase.migratePredictionHistoryFromV8() {
    execSQL("ALTER TABLE prediction_history RENAME TO legacy_prediction_history")
    execSQL("DROP INDEX history_recency")
    createPredictionHistory()
    execSQL("""
        INSERT INTO prediction_history (rowid,reading,surface,previous_word,uses,sequence,katakana,suffix,opening)
        SELECT rowid,reading,surface,previous_word,uses,sequence,katakana,'',0 FROM legacy_prediction_history
    """.trimIndent())
    execSQL("DROP TABLE legacy_prediction_history")
}

internal fun SQLiteDatabase.insertHistory(entry: PredictionHistoryEntry) {
    execSQL("""
        INSERT INTO prediction_history(reading,surface,previous_word,uses,sequence,katakana,suffix,opening)
        VALUES(?,?,?,?,?,?,?,?)
    """.trimIndent(), arrayOf<Any>(
        entry.reading, entry.surface, entry.previousWord.orEmpty(), entry.count, entry.lastUsedSequence,
        if (entry.katakana) 1 else 0, entry.suffix.orEmpty(), if (entry.opening) 1 else 0,
    ))
}

internal fun Cursor.historyEntry(offset: Int = 0) = PredictionHistoryEntry(
    getString(offset), getString(offset + 1), getString(offset + 2).ifEmpty { null }, getInt(offset + 3),
    getLong(offset + 4), getInt(offset + 5) != 0, getString(offset + 6).ifEmpty { null }, getInt(offset + 7) != 0,
)

internal class HistoryDeltaCapture(val excludeSuppressed: String) {
    val removed = mutableListOf<PredictionHistoryEntry>()
    var upserts = emptyList<PredictionHistoryEntry>()
    var invalidate = false
}

private fun SQLiteDatabase.nextHistorySequence(capture: HistoryDeltaCapture?): Long {
    val latest = rawQuery("SELECT COALESCE(MAX(sequence),0) FROM prediction_history", null).use {
        check(it.moveToFirst())
        it.getLong(0)
    }
    if (latest < Long.MAX_VALUE) return latest + 1

    capture?.invalidate = true
    // 正の値を昇順に詰めるため、未更新の値とは衝突しません。同じ確定の集計を同順位に保ちます。
    val sequences = rawQuery("SELECT DISTINCT sequence FROM prediction_history ORDER BY sequence", null).use {
        buildList { while (it.moveToNext()) add(it.getLong(0)) }
    }
    sequences.forEachIndexed { index, old ->
        val rank = index + 1L
        if (rank != old) execSQL("UPDATE prediction_history SET sequence=? WHERE sequence=?", arrayOf(rank, old))
    }
    return sequences.size + 1L
}

internal fun SQLiteDatabase.recordHistory(
    reading: String, surface: String, previousWord: String?, katakana: Boolean, suffix: String?, opening: Boolean,
    syncEnabled: Boolean, capture: HistoryDeltaCapture? = null,
): SyncDeadline? {
    val revision = advanceSyncRevision()
    val batch = if (syncEnabled) SyncBatch(this, revision, LEARNING_DELAY) else null
    val next = nextHistorySequence(capture)
    val delta = capture?.takeUnless { it.invalidate }
    val joined by lazy(LazyThreadSafetyMode.NONE) {
        scalar("SELECT EXISTS(SELECT 1 FROM delta_state WHERE bucket='live')") != 0L
    }
    fun increment(entry: PredictionHistoryEntry) {
        require(entry.isValid())
        batch?.record("history", reading, surface, entry.previousWord, entry.suffix, entry.opening.toString())
        val openingFlag = if (entry.opening) 1 else 0
        val replayFlag = if (entry.katakana) 1 else 0
        compileStatement("""
            UPDATE prediction_history SET uses=MIN(uses+1,2147483647), sequence=?, katakana=MAX(katakana,?),
                delta_increments=MIN(delta_increments+1,2147483647), delta_katakana=MAX(delta_katakana,?)
            WHERE reading=? AND surface=? AND previous_word=? AND suffix=? AND opening=?
        """.trimIndent()).use {
            it.bindLong(1, next)
            it.bindLong(2, replayFlag.toLong())
            val katakanaRevision = if (entry.katakana) revision else 0L
            it.bindLong(3, katakanaRevision)
            it.bindString(4, reading)
            it.bindString(5, surface)
            it.bindString(6, entry.previousWord.orEmpty())
            it.bindString(7, entry.suffix.orEmpty())
            it.bindLong(8, openingFlag.toLong())
            if (it.executeUpdateDelete() == 0) {
                insertHistory(entry)
                execSQL("""UPDATE prediction_history SET inserted_revision=?,delta_increments=1,delta_katakana=?,delta_key=?
                    WHERE rowid=last_insert_rowid()""", arrayOf<Any?>(revision, katakanaRevision,
                    if (joined) RowMerge.key(History(entry)) else null))
            }
        }
    }
    val single = PredictionHistoryEntry(reading, surface, lastUsedSequence = next)
    increment(single.copy(katakana = katakana))
    if (previousWord != null) increment(single.copy(previousWord = previousWord))
    if (suffix != null) {
        require(suffix.codePointCount(0, suffix.length) in 1..PredictionHistoryEntry.MAX_SUFFIX_CODE_POINTS)
        val normalized = Normalizer.normalize(suffix, Normalizer.Form.NFC)
        val lengths = minOf(PredictionHistoryEntry.MAX_SUFFIX_CODE_POINTS, normalized.codePointCount(0, normalized.length))
        for (length in 1..lengths) {
            val key = normalized.substring(normalized.offsetByCodePoints(normalized.length, -length))
            if (PredictionHistoryEntry.validSuffix(key)) increment(single.copy(suffix = key))
        }
    }
    if (opening) increment(single.copy(opening = true))
    val excess = scalar("SELECT COUNT(*) FROM prediction_history") - PredictionHistoryEntry.MAX_ENTRIES
    if (excess > 0) {
        // 上限を超えた件数だけ、保持順位の低い側から取得します。
        val capturedColumns = if (delta == null) "" else
            ", $HISTORY_ENTRY_COLUMNS, (h.inserted_revision<>? AND ${delta.excludeSuppressed})"
        val args = if (delta == null) arrayOf(excess.toString()) else arrayOf(revision.toString(), excess.toString())
        val victims = rawQuery("""SELECT h.rowid,h.delta_key$capturedColumns FROM prediction_history h
            ORDER BY sequence ASC, (previous_word='' AND suffix='' AND opening=0) ASC, delta_key ASC, rowid ASC
            LIMIT ?""", args).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val key = if (cursor.isNull(1)) null else cursor.getString(1)
                    if (delta != null && cursor.getInt(10) != 0) delta.removed.add(cursor.historyEntry(offset = 2))
                    add(cursor.getString(0) to key)
                }
            }
        }
        // 保持順位の高い側から処理し、送信前の個別削除で押し出した履歴の順位を失わないようにします。
        for ((rowid, key) in victims.asReversed()) {
            if (key != null && joined) {
                val evicted = deltaRow(LIVE, key)
                if (evicted != null) {
                    val prior = historyCutoff(EVICTION)
                    if (prior == null || !RowMerge.discarded(evicted, prior)) {
                        putDeltaRow(EVICTION, RowMerge.cutoff(evicted))
                    }
                }
            }
            delete("prediction_history", "rowid=?", arrayOf(rowid))
        }
    }
    if (delta != null) {
        // この確定で更新し、押し出し後も残る可視行だけを取得します。
        delta.upserts = rawQuery("""
            SELECT $HISTORY_ENTRY_COLUMNS FROM prediction_history h
            WHERE h.reading=? AND h.surface=? AND h.sequence=? AND ${delta.excludeSuppressed}
        """.trimIndent(), arrayOf(reading, surface, next.toString())).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.historyEntry()) }
        }
    }
    return batch?.reservation()
}

// historyEntry() が位置で読み取る順序に揃えます。
private const val HISTORY_ENTRY_COLUMNS =
    "h.reading, h.surface, h.previous_word, h.uses, h.sequence, h.katakana, h.suffix, h.opening"

internal fun SQLiteDatabase.readHistory(
    prefix: String, previousWord: String?, exact: Boolean, excludeSuppressed: String,
): List<PredictionHistoryEntry> {
    if (prefix.isEmpty() && previousWord.isNullOrEmpty()) return emptyList()
    val condition = when {
        prefix.isEmpty() -> """EXISTS (SELECT 1 FROM prediction_history p
            WHERE p.reading=h.reading AND p.surface=h.surface AND p.previous_word=?)"""
        exact -> "reading=?"
        else -> "instr(reading,?)=1"
    }
    val args = arrayOf(previousWord.orEmpty(), prefix.ifEmpty { previousWord.orEmpty() })
    return rawQuery("""
        SELECT $HISTORY_ENTRY_COLUMNS FROM prediction_history h
        WHERE suffix='' AND opening=0 AND previous_word IN ('',?) AND $condition AND $excludeSuppressed
        ORDER BY sequence DESC, reading, surface, previous_word
    """.trimIndent(), args).use { it.readHistoryEntries() }
}

internal fun SQLiteDatabase.readAllHistory(excludeSuppressed: String): List<PredictionHistoryEntry> =
    rawQuery("""
        SELECT $HISTORY_ENTRY_COLUMNS FROM prediction_history h WHERE $excludeSuppressed
        ORDER BY sequence DESC, reading, surface, previous_word, suffix, opening
        LIMIT ${PredictionHistoryEntry.MAX_ENTRIES}
    """.trimIndent(), null).use { it.readHistoryEntries() }

internal fun SQLiteDatabase.readKatakanaHistory(
    prefix: String, exact: Boolean, excludeSuppressed: String,
): List<PredictionHistoryEntry> {
    if (prefix.isEmpty()) return emptyList()
    val readingCondition = if (exact) "reading=?" else "instr(reading,?)=1"
    return rawQuery("""
        SELECT $HISTORY_ENTRY_COLUMNS FROM prediction_history h WHERE katakana=1 AND $readingCondition AND $excludeSuppressed
        ORDER BY sequence DESC, reading, surface
        LIMIT ${PredictionHistoryEntry.MAX_ENTRIES}
    """.trimIndent(), arrayOf(prefix)).use { it.readHistoryEntries() }
}

private fun Cursor.readHistoryEntries(): List<PredictionHistoryEntry> =
    buildList {
        while (moveToNext()) {
            PredictionCancellation.check()
            add(historyEntry())
        }
    }
