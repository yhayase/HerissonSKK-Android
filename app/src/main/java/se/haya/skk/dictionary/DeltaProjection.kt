package se.haya.skk.dictionary

import android.database.sqlite.SQLiteDatabase
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.dictionary.BackupRecord.Usage
import se.haya.skk.core.sync.checkpoint.CheckpointRow.*
import se.haya.skk.core.sync.rows.RowMerge
import se.haya.skk.core.sync.rows.RowStamp
import se.haya.skk.core.sync.rows.SyncRow

// 保存先は降順、共有側は昇順です。両端に余地を残し、追加のたびに全件を振り直しません。
internal const val INITIAL_ORDER = 1L shl 60
internal fun entryOrder(rank: Long) =
    if (rank < INITIAL_ORDER / 2) INITIAL_ORDER - rank else (2 * INITIAL_ORDER - rank).coerceAtLeast(0L)
internal const val USAGE_GAP = 1L shl 24

/** 上書きする読みだけを索引で取り出し、全置換と初回参加の場合だけすべての読みを反映します。 */
internal fun SQLiteDatabase.projectWords(all: Boolean) {
    if (all) {
        delete("dictionary_candidates", "source_id='personal'", null)
        execSQL("""INSERT OR IGNORE INTO delta_affected SELECT DISTINCT reading FROM delta_rows
            WHERE bucket='live' AND kind=$WORD AND deleted=0""")
    }
    rawQuery("SELECT reading FROM delta_affected", null).use { cursor ->
        while (cursor.moveToNext()) {
            val reading = cursor.getString(0)
            if (!all) delete("dictionary_candidates", "source_id='personal' AND entry_key=?", arrayOf(reading))
            val filter = "kind=$WORD AND deleted=0 AND reading=?"
            val section = rawQuery("""SELECT section FROM delta_rows INDEXED BY delta_reading WHERE bucket='live' AND $filter
                ORDER BY clock DESC,actor DESC,key LIMIT 1""", arrayOf(reading)).use {
                if (it.moveToFirst()) it.getString(0) else null
            } ?: continue
            val order = scalar("SELECT MAX(ordering) FROM delta_rows INDEXED BY delta_reading WHERE bucket='live' AND $filter", reading)
            val rank = (2 * INITIAL_ORDER - order).coerceAtLeast(0L)
            var ordinal = 0
            forRows(LIVE, filter, "ordinal,clock DESC,actor DESC,key", reading) { row ->
                val word = (row.record as Word).value
                execSQL("""INSERT INTO dictionary_candidates(source_id,entry_key,ordinal,candidate_text,annotation,
                    okuri_condition,entry_section,entry_rank,annotation_is_personal,date_expression)
                    VALUES('personal',?,?,?,?,?,?,?,?,?)""", arrayOf<Any?>(
                    word.entryKey, ordinal++, word.text, word.annotation, word.okuriCondition, section, rank,
                    if (word.annotationIsPersonal) 1 else 0, if (word.dateExpression) 1 else 0,
                ))
                if (word.entryKey.length + word.text.length + word.annotation.orEmpty().length +
                    word.okuriCondition.orEmpty().length >= 64 * 1024) verifyProjection("dictionary_candidates")
            }
        }
    }
    delete("delta_affected", null, null)
}

internal fun SQLiteDatabase.forgetUsage(value: Usage) {
    delete("candidate_usage", """entry_key=? AND template_text=? AND okuri_condition=?
        AND committed_text=? AND date_expression=?""",
        arrayOf(value.readingKey, value.templateText, value.okuriCondition.orEmpty(), value.committedText,
            if (value.dateExpression) "1" else "0"))
}

private fun SQLiteDatabase.projectUse(row: SyncRow, rank: Long) {
    val value = (row.record as Use).value
    execSQL("UPDATE delta_rows SET projected_rank=? WHERE bucket='live' AND key=?", arrayOf<Any>(rank, row.key))
    execSQL("""INSERT INTO candidate_usage(entry_key,template_text,okuri_condition,committed_text,
        last_used_sequence,date_expression) VALUES(?,?,?,?,?,?)""", arrayOf<Any>(
        value.readingKey, value.templateText, value.okuriCondition.orEmpty(), value.committedText,
        rank, if (value.dateExpression) 1 else 0,
    ))
    if (value.readingKey.length + value.templateText.length + value.okuriCondition.orEmpty().length +
        value.committedText.length >= 64 * 1024) verifyProjection("candidate_usage")
}

private fun SQLiteDatabase.neighbor(row: SyncRow, earlier: Boolean): Long? {
    val op = if (earlier) "<" else ">"
    val dir = if (earlier) "DESC" else "ASC"
    return rawQuery("""SELECT projected_rank FROM delta_rows
        WHERE bucket='live' AND kind=$USAGE AND deleted=0 AND projected_rank IS NOT NULL
        AND (clock,actor,ordering,basic,key) $op (?,?,?,0,?)
        ORDER BY clock $dir,actor $dir,ordering $dir,basic $dir,key $dir LIMIT 1""",
        arrayOf(row.stamp.clock.toString(), row.stamp.actor,
            (row.record as Use).value.lastUsedSequence.toString(), row.key)).use {
        if (it.moveToFirst()) it.getLong(0) else null
    }
}

/** 論理時刻・端末・端末内順位・キーで前後を探し、隙間が尽きた場合だけ全体を振り直します。 */
internal fun SQLiteDatabase.projectUsage(all: Boolean) {
    var rebuild = all
    while (!rebuild) {
        val row = rawQuery("""SELECT rowid,length(body),substr(body,1,262144) FROM delta_rows
            WHERE bucket='live' AND kind=$USAGE AND deleted=0 AND projected_rank IS NULL
            ORDER BY clock,actor,ordering,key LIMIT 1""", null).use {
            if (it.moveToFirst()) decodeRow(it) else null
        } ?: break
        val low = neighbor(row, true) ?: 0L
        val high = neighbor(row, false) ?: Long.MAX_VALUE
        if (high <= low || high - low <= 1) rebuild = true
        else projectUse(row, low + minOf(USAGE_GAP, (high - low) / 2))
    }
    if (rebuild) {
        delete("candidate_usage", null, null)
        var rank = 0L
        forRows(LIVE, "kind=$USAGE AND deleted=0", "clock,actor,ordering,basic,key") { row ->
            rank = Math.addExact(rank, USAGE_GAP)
            projectUse(row, rank)
        }
    }
    execSQL("""UPDATE dictionary_metadata SET usage_sequence=
        (SELECT COALESCE(MAX(last_used_sequence),0) FROM candidate_usage)""")
}

private fun SQLiteDatabase.verifyProjection(table: String) {
    rawQuery("SELECT *,0 FROM $table WHERE rowid=last_insert_rowid()", null).use {
        check(it.moveToFirst()) { "同期した行を読み取れません" }
    }
}

internal fun SQLiteDatabase.projectHistory() {
    delete("prediction_history", null, null)
    var stamp: RowStamp? = null
    var last = 0L
    var sequence = PredictionHistoryEntry.MAX_ENTRIES.toLong() + 1L
    // 同じ確定で記録した単語と文脈は同順位にし、上限では単語を優先します。
    forRows(LIVE, "kind=$HISTORY AND deleted=0",
        "clock DESC,actor DESC,ordering DESC,basic DESC,key DESC LIMIT ${PredictionHistoryEntry.MAX_ENTRIES}") { row ->
        val entry = (row.record as History).value
        if (stamp != row.stamp || last != entry.lastUsedSequence) {
            sequence--
            stamp = row.stamp
            last = entry.lastUsedSequence
        }
        insertHistory(entry.copy(lastUsedSequence = sequence))
        execSQL("UPDATE prediction_history SET delta_key=? WHERE rowid=last_insert_rowid()", arrayOf(row.key))
    }
}

internal fun SQLiteDatabase.historyCutoff(bucket: String): SyncRow? =
    rawQuery("""SELECT rowid,length(body),substr(body,1,262144) FROM delta_rows
        WHERE bucket=? AND kind=$CUTOFF""", arrayOf(bucket)).use {
        if (it.moveToFirst()) decodeRow(it) else null
    }

internal fun SQLiteDatabase.discardThrough(bucket: String, row: SyncRow) {
    val boundary = row.record as HistoryCutoff
    execSQL("""DELETE FROM delta_rows WHERE bucket=? AND kind=$HISTORY AND deleted=0
        AND (clock,actor,ordering,basic,key) <= (?,?,?,?,?)""", arrayOf<Any>(
        bucket, row.stamp.clock, row.stamp.actor, boundary.sequence, if (boundary.basic) 1 else 0, boundary.historyKey))
    // 新しい使用で残る語にも、別の端末の境界以前の集計が含まれる場合があります。
    forRows(bucket, "multi_actor=1") { history ->
        val retained = RowMerge.prune(history, row)
        if (retained == null) delete("delta_rows", "bucket=? AND key=?", arrayOf(bucket, history.key))
        else if (retained != history) putDeltaRow(bucket, retained)
    }
}

/** 上限を越えた先頭の順位までを削除し、後の個別削除で空きができても古い履歴を戻しません。 */
internal fun SQLiteDatabase.trimHistory(bucket: String): SyncRow? {
    val discarded = rawQuery("""SELECT rowid,length(body),substr(body,1,262144) FROM delta_rows
        WHERE bucket=? AND kind=$HISTORY AND deleted=0
        ORDER BY clock DESC,actor DESC,ordering DESC,basic DESC,key DESC
        LIMIT 1 OFFSET ${PredictionHistoryEntry.MAX_ENTRIES}""", arrayOf(bucket)).use {
        if (!it.moveToFirst()) return null
        decodeRow(it)
    }
    val cutoff = RowMerge.cutoff(discarded)
    putDeltaRow(bucket, cutoff)
    discardThrough(bucket, cutoff)
    return cutoff
}
