package se.haya.skk.dictionary

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import se.haya.skk.core.PredictionCancellation
import se.haya.skk.core.PredictionHistoryEntry

internal fun SQLiteDatabase.createPredictionHistory() {
    execSQL("""
        CREATE TABLE prediction_history (
            reading TEXT NOT NULL, surface TEXT NOT NULL, previous_word TEXT NOT NULL,
            uses INTEGER NOT NULL, sequence INTEGER NOT NULL, katakana INTEGER NOT NULL,
            PRIMARY KEY(reading,surface,previous_word)
        )
    """.trimIndent())
    execSQL("CREATE INDEX history_recency ON prediction_history(sequence DESC)")
}

internal fun SQLiteDatabase.insertHistory(entry: PredictionHistoryEntry) {
    execSQL("INSERT INTO prediction_history VALUES(?,?,?,?,?,?)", arrayOf<Any>(
        entry.reading, entry.surface, entry.previousWord.orEmpty(), entry.count, entry.lastUsedSequence,
        if (entry.katakana) 1 else 0,
    ))
}

internal fun Cursor.historyEntry() = PredictionHistoryEntry(
    getString(0), getString(1), getString(2).ifEmpty { null }, getInt(3), getLong(4), getInt(5) != 0,
)

private fun SQLiteDatabase.nextHistorySequence(): Long {
    val latest = rawQuery("SELECT COALESCE(MAX(sequence),0) FROM prediction_history", null).use {
        check(it.moveToFirst())
        it.getLong(0)
    }
    if (latest < Long.MAX_VALUE) return latest + 1

    // 正の値を昇順に詰めるため、未更新の値とは衝突しません。同じ確定の単語と組も同順位に保ちます。
    val sequences = rawQuery("SELECT DISTINCT sequence FROM prediction_history ORDER BY sequence", null).use {
        buildList { while (it.moveToNext()) add(it.getLong(0)) }
    }
    sequences.forEachIndexed { index, old ->
        val rank = index + 1L
        if (rank != old) execSQL("UPDATE prediction_history SET sequence=? WHERE sequence=?", arrayOf(rank, old))
    }
    return sequences.size + 1L
}

internal fun SQLiteDatabase.recordHistory(reading: String, surface: String, previousWord: String?, katakana: Boolean) {
    val next = nextHistorySequence()
    fun increment(previous: String?, replay: Boolean) {
        val entry = PredictionHistoryEntry(reading, surface, previous, lastUsedSequence = next, katakana = replay)
        require(entry.isValid())
        val key = arrayOf(reading, surface, previous.orEmpty())
        val old = rawQuery("SELECT * FROM prediction_history WHERE reading=? AND surface=? AND previous_word=?", key).use {
            if (it.moveToFirst()) it.historyEntry() else null
        }
        if (old == null) insertHistory(entry) else {
            execSQL("""
                UPDATE prediction_history SET uses=MIN(uses+1,2147483647), sequence=?, katakana=MAX(katakana,?)
                WHERE reading=? AND surface=? AND previous_word=?
            """.trimIndent(), arrayOf<Any>(next, if (replay) 1 else 0, *key))
        }
    }
    increment(null, katakana)
    if (previousWord != null) increment(previousWord, false)
    execSQL("""
        DELETE FROM prediction_history WHERE rowid IN (
            SELECT rowid FROM prediction_history ORDER BY sequence DESC, previous_word='' DESC, rowid DESC
            LIMIT -1 OFFSET ${PredictionHistoryEntry.MAX_ENTRIES}
        )
    """.trimIndent())
}

internal fun SQLiteDatabase.readHistory(prefix: String, previousWord: String?, exact: Boolean): List<PredictionHistoryEntry> {
    if (prefix.isEmpty() && previousWord.isNullOrEmpty()) return emptyList()
    val condition = when {
        prefix.isEmpty() -> """EXISTS (SELECT 1 FROM prediction_history p
            WHERE p.reading=h.reading AND p.surface=h.surface AND p.previous_word=?)"""
        exact -> "reading=?"
        else -> "instr(reading,?)=1"
    }
    val args = arrayOf(previousWord.orEmpty(), prefix.ifEmpty { previousWord.orEmpty() })
    return rawQuery("""
        SELECT * FROM prediction_history h WHERE previous_word IN ('',?) AND $condition
        ORDER BY sequence DESC, reading, surface, previous_word
    """.trimIndent(), args).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                PredictionCancellation.check()
                add(cursor.historyEntry())
            }
        }
    }
}
