package se.haya.skk.dictionary

import android.database.sqlite.SQLiteDatabase
import se.haya.skk.core.dictionary.BackupRecord.Candidate
import se.haya.skk.core.dictionary.BackupRecord.Usage
import se.haya.skk.core.dictionary.SkkDictionaryCandidate
import se.haya.skk.core.dictionary.SkkDictionarySection
import se.haya.skk.core.sync.checkpoint.CheckpointRow
import se.haya.skk.core.sync.checkpoint.CheckpointRow.*
import se.haya.skk.core.sync.delta.DeltaHeader
import se.haya.skk.core.sync.delta.Dot
import se.haya.skk.core.sync.delta.Receipt
import se.haya.skk.core.sync.rows.*

internal data class FrozenDelta(val header: DeltaHeader, val epochs: RowEpochs, val digest: String, val revision: Long)

internal data class DeltaJoin(
    val takeShared: Boolean,
    val confirmedRevision: Long,
    val evidence: String? = null,
    val settingsGeneration: Long? = null,
    val switchBinding: Boolean = false,
)

internal fun SQLiteDatabase.firstFrozen(actor: String): FrozenDelta? =
    rawQuery("SELECT seq,context,epochs,digest,revision FROM delta_outbox ORDER BY seq LIMIT 1", null).use {
        if (!it.moveToFirst()) return null
        val epochs = RowCodec.decodeEpochs(it.getBlob(2))
        val header = DeltaHeader(Dot(actor, it.getLong(0)), RowCodec.decodeEpochs(it.getBlob(1)).clears, epochs.clears)
        FrozenDelta(header, epochs, it.getString(3), it.getLong(4))
    }

/** 未送信分は消去し、公開した可能性がある差分だけは同じ本文で再送します。 */
internal fun SQLiteDatabase.clearDeltaHistory() {
    val actor = rawQuery("SELECT actor FROM delta_state WHERE bucket='live'", null).use {
        if (!it.moveToFirst()) return
        it.getString(0)
    }
    execSQL("DELETE FROM delta_rows WHERE kind IN ($HISTORY,$CUTOFF) AND bucket NOT IN (SELECT 'out:'||seq FROM delta_outbox WHERE attempted=1)")
    rawQuery("SELECT seq,context,epochs FROM delta_outbox WHERE attempted=0", null).use {
        while (it.moveToNext()) {
            val seq = it.getLong(0)
            val epochs = RowCodec.decodeEpochs(it.getBlob(2))
            val header = DeltaHeader(Dot(actor, seq), RowCodec.decodeEpochs(it.getBlob(1)).clears, epochs.clears)
            val digest = DeltaDigest.delta(header, epochs)
            forRows("out:$seq", action = digest::add)
            val value = digest.finish()
            execSQL("UPDATE delta_outbox SET digest=? WHERE seq=?", arrayOf<Any>(value, seq))
            execSQL("UPDATE delta_receipts SET digest=? WHERE bucket='live' AND actor=? AND seq=?", arrayOf<Any>(value, actor, seq))
        }
    }
}

internal fun SQLiteDatabase.revivesDeletedWord(reading: String, candidate: SkkDictionaryCandidate): Boolean {
    val replacement = scalar("SELECT replace_revision FROM sync_metadata")
    rawQuery("""SELECT registered,revision FROM sync_candidate_changes
        WHERE reading=? AND candidate=? AND okuri=? AND date_expression=? ORDER BY registered DESC LIMIT 1""",
        arrayOf(reading, candidate.text, candidate.okuriCondition.orEmpty(), if (candidate.dateExpression) "1" else "0")).use {
        if (it.moveToFirst()) return it.getInt(0) == 0 && it.getLong(1) > replacement
    }
    if (replacement != 0L || scalar("SELECT COUNT(*) FROM delta_state WHERE bucket='live'") == 0L) return false
    val key = RowMerge.key(Word(Candidate("personal", reading, 0, candidate.text, null, candidate.okuriCondition,
        dateExpression = candidate.dateExpression)))
    return scalar("SELECT EXISTS(SELECT 1 FROM delta_rows WHERE bucket='live' AND key=? AND deleted=1)", key) != 0L
}

internal fun SQLiteDatabase.dropLearning(bucket: String, origin: String) {
    delete("delta_rows", "bucket=? AND origin=? AND kind IN ($USAGE,$HISTORY)", arrayOf(bucket, origin))
}

internal fun SQLiteDatabase.cleanJournal(revision: Long, binding: String) {
    delete("delta_readings", null, null)
    delete("delta_rows", "bucket=?", arrayOf(EVICTION))
    execSQL("UPDATE candidate_usage SET delta_revision=0 WHERE delta_revision>0")
    execSQL("UPDATE prediction_history SET delta_increments=0,delta_katakana=0 WHERE delta_increments>0")
    acknowledgeSyncChanges(revision, binding, byteArrayOf())
    if (scalar("SELECT EXISTS(SELECT 1 FROM delta_outbox)") != 0L) {
        execSQL("INSERT OR REPLACE INTO sync_schedule VALUES(X'01',?,0,0)", arrayOf(revision))
    }
}

/** 受信する直前までの編集を、受信前の位置と一緒に一度だけ封印します。 */
internal class DeltaJournal(
    private val db: SQLiteDatabase, private val binding: String, private val actor: String,
    private val before: DeltaPosition, private val join: DeltaJoin? = null,
) {
    var projectionChanged = false
        private set
    private val confirmed = join?.confirmedRevision ?: 0L
    private val revision = db.syncRevision()
    private val restore = db.scalar("SELECT restore_revision FROM sync_metadata") > confirmed
    private val replacement = db.scalar("SELECT replace_revision FROM sync_metadata")
    private val replace = replacement > confirmed
    private val clear = db.scalar("SELECT clear_revision FROM sync_metadata") > confirmed
    private val stamp = RowStamp(Math.addExact(before.clock, 1L), actor)
    private val header = before.state.next(actor, clear)
    private val target = "out:${header.dot.sequence}"
    private val epochs = RowEpochs(if (replace) stamp else before.epochs.dictionary,
        if (restore) stamp else before.epochs.restore, header.clears)
    private val observed = join?.evidence?.let { token ->
        db.rawQuery("SELECT epochs FROM delta_preview WHERE token=? AND binding=?", arrayOf(token, binding)).use {
            check(it.moveToFirst()) { "参加時に確認した世代がありません" }
            RowCodec.decodeEpochs(it.getBlob(0))
        }
    } ?: before.epochs

    private fun observedReset(key: String, marker: SyncRow?): RowStamp {
        val token = join?.evidence
        if (token == null || marker?.stamp == stamp || restore) return marker?.stamp ?: RowStamp()
        return db.rawQuery("SELECT clock,actor FROM delta_evidence WHERE token=? AND origin=?", arrayOf(token, key)).use {
            if (it.moveToFirst()) RowStamp(it.getLong(0), it.getString(1)) else RowStamp()
        }
    }

    private fun put(row: SyncRow) {
        db.putDeltaRow(LIVE, row, projected = true)
        db.putDeltaRow(target, row)
    }

    private fun edit(record: CheckpointRow, registered: Boolean = false, increment: Int = 0, katakanaLearned: Boolean = false,
                     at: RowEpochs = epochs, append: Boolean = false, localId: Long? = null, priorEpochs: RowEpochs? = null) {
        val key = RowMerge.key(record)
        val origin = if (record is Word) key else RowMerge.originKey(record)
        val marker = db.resetFor(LIVE, origin)
        val previous = db.deltaRow(LIVE, key)
        val inputEpochs = if (restore) at else observed.copy(
            dictionary = if (replace) at.dictionary else observed.dictionary,
            clears = if (clear && observed.clears == before.epochs.clears) at.clears else observed.clears)
        val result = RowMerge.local(record, stamp, at, previous, marker, registered, append, increment,
            priorEpochs ?: inputEpochs, if (origin == null) RowStamp() else observedReset(origin, marker),
            katakanaLearned = katakanaLearned)
        if (join == null && record is Word && !record.deleted && (result?.record as? Word)?.deleted != false) {
            db.execSQL("INSERT OR IGNORE INTO delta_affected VALUES(?)", arrayOf(record.value.entryKey))
            projectionChanged = true
        }
        if (join == null && localId != null && result == null) {
            db.execSQL("INSERT OR IGNORE INTO delta_rejected VALUES(?,?)",
                arrayOf<Any>(if (record is Use) USAGE else HISTORY, localId))
            projectionChanged = true
        }
        if (result == null || result == previous) return
        put(result)
        if (record is Word) {
            if (registered) {
                val observed = if (result.reset == stamp) stamp else marker?.stamp ?: RowStamp()
                db.execSQL("INSERT OR REPLACE INTO delta_registered VALUES(?,?,?,?)",
                    arrayOf<Any>(key, header.dot.sequence, observed.clock, observed.actor))
            }
            if (record.deleted) db.delete("delta_registered", "key=?", arrayOf(key))
            val reset = RowMerge.reset(result)
            if (reset != null && reset.stamp == stamp) {
                put(reset)
                db.dropLearning(LIVE, key)
            }
        }
    }

    private fun deletions() = with(db) {
        rawQuery("""SELECT reading,candidate,okuri,date_expression,annotation,annotation_is_personal,section,revision
            FROM sync_candidate_changes WHERE registered=0 AND revision>?""", arrayOf(confirmed.toString())).use {
            while (it.moveToNext()) {
                val candidate = Candidate("personal", it.getString(0), 0, it.getString(1), it.getString(4),
                    it.getString(2).ifEmpty { null }, section(it.getString(6)), annotationIsPersonal = it.getInt(5) != 0,
                    dateExpression = it.getInt(3) != 0)
                if (replace && it.getLong(7) <= replacement) {
                    // 完全復元後の履歴は現存分だけを読み直すため、置換前の削除を旧世代で作り直しません。
                    if (restore) continue
                    // 辞書の全置換より前の削除は、元の語に紐付く学習だけを無効にします。
                    val row = Word(candidate, deleted = true)
                    edit(row, at = before.epochs)
                    val key = RowMerge.key(row)
                    delete("delta_rows", "bucket=? AND key=?", arrayOf(target, key))
                    delete("delta_rows", "bucket=? AND key=?", arrayOf(LIVE, key))
                } else edit(Word(candidate, deleted = true))
            }
        }
    }

    private fun words() = with(db) {
        val append = join != null && !replace
        val dirty = if (join == null && !replace) "AND c.entry_key IN (SELECT reading FROM delta_readings)" else ""
        val index = if (dirty.isEmpty()) "" else "INDEXED BY candidates_key_lookup"
        var lastOrder = if (append) scalar("SELECT COALESCE(MAX(ordering),$INITIAL_ORDER) FROM delta_rows WHERE bucket='live' AND kind=$WORD AND deleted=0") else 0L
        var reading: String? = null
        var ordinal = -1
        var order = 0L
        rawQuery("""SELECT c.entry_key,c.ordinal,c.candidate_text,c.annotation,c.okuri_condition,c.entry_section,
            c.entry_rank,c.annotation_is_personal,c.date_expression,COALESCE(r.revision,0)
            FROM dictionary_candidates c $index LEFT JOIN sync_candidate_changes r
            ON r.reading=c.entry_key AND r.candidate=c.candidate_text AND r.okuri=COALESCE(c.okuri_condition,'')
                AND r.date_expression=c.date_expression AND r.registered=1
            WHERE c.source_id='personal' $dirty ORDER BY c.entry_rank DESC,c.entry_key,c.ordinal""", null).use {
            while (it.moveToNext()) {
                val key = it.getString(0)
                if (append && key != reading) {
                    reading = key
                    rawQuery("""SELECT MAX(ordinal),MAX(ordering) FROM delta_rows
                        WHERE bucket='live' AND kind=$WORD AND deleted=0 AND reading=?""", arrayOf(key)).use { ranks ->
                        check(ranks.moveToFirst())
                        ordinal = if (ranks.isNull(0)) -1 else ranks.getInt(0)
                        order = if (ranks.isNull(1)) Math.addExact(lastOrder, 1L).also { n -> lastOrder = n } else ranks.getLong(1)
                    }
                }
                val candidate = Candidate("personal", key, if (append) Math.addExact(ordinal, 1).also { n -> ordinal = n } else it.getInt(1),
                    it.getString(2), it.getString(3), it.getString(4), section(it.getString(5)),
                    if (append) order else entryOrder(it.getLong(6)), it.getInt(7) != 0, it.getInt(8) != 0)
                edit(Word(candidate), registered = it.getLong(9) > confirmed, append = append)
            }
        }
        // 空の辞書に付けた順位も、同時に同順位を付けた別端末の読みと同じ尺度に揃えます。
        if (join == null) {
            val filter = if (replace) "" else "AND entry_key IN (SELECT reading FROM delta_readings)"
            execSQL("""UPDATE dictionary_candidates $index SET entry_rank=entry_rank+$INITIAL_ORDER
                WHERE source_id='personal' AND entry_rank<${INITIAL_ORDER / 2} $filter""")
        }
    }

    private fun resetBeforeJoin(record: CheckpointRow): Boolean =
        join != null && !restore && db.resetFor(LIVE, RowMerge.originKey(record)) != null

    private fun learning(eviction: SyncRow?) = with(db) {
        val full = join != null || restore
        val useFilter = if (full) "" else "WHERE delta_revision>0"
        rawQuery("""SELECT entry_key,template_text,okuri_condition,committed_text,last_used_sequence,date_expression,delta_revision,rowid
            FROM candidate_usage $useFilter""", null).use {
            while (it.moveToNext()) {
                val usage = Usage(it.getString(0), it.getString(1), it.getString(2).ifEmpty { null },
                    it.getString(3), it.getLong(4), it.getInt(5) != 0)
                val record = Use(usage)
                val reset = resetBeforeJoin(record)
                if (!reset || it.getLong(6) > confirmed) edit(record, append = full && !reset, localId = it.getLong(7))
            }
        }
        if (eviction == null) {
            history(full, if (full) "" else "WHERE delta_increments>0")
        } else {
            // 残り続けた語は先に最終順位を進めます。押し出した後に再び加わった語には以前の累計を渡しません。
            history(false, "WHERE delta_increments>0 AND inserted_revision=0")
            put(eviction)
            discardThrough(LIVE, eviction)
            discardThrough(target, eviction)
            history(false, "WHERE delta_increments>0 AND inserted_revision>0")
        }
    }

    private fun history(full: Boolean, filter: String) = with(db) {
        rawQuery("SELECT *,rowid AS local_id FROM prediction_history $filter", null).use {
            val localId = it.getColumnIndexOrThrow("local_id")
            val pending = it.getColumnIndexOrThrow("delta_increments")
            val katakana = it.getColumnIndexOrThrow("delta_katakana")
            val inserted = it.getColumnIndexOrThrow("inserted_revision")
            while (it.moveToNext()) {
                val record = History(it.historyEntry())
                // 完全バックアップには共有用のキーを含めないので、初回の確定時に補います。
                if (restore && join == null) {
                    execSQL("UPDATE prediction_history SET delta_key=? WHERE rowid=?",
                        arrayOf<Any>(RowMerge.key(record), it.getLong(localId)))
                }
                val reset = resetBeforeJoin(record)
                var increment = it.getInt(pending)
                if (reset) {
                    // 参加確認時に既に再登録済みでも、昔の端末履歴が再登録後の学習とは限りません。
                    if (it.getLong(inserted) <= confirmed) {
                        val token = join?.evidence ?: continue
                        val prior = rawQuery("SELECT increments FROM delta_history_evidence WHERE token=? AND key=?",
                            arrayOf(token, RowMerge.key(record))).use { c -> if (c.moveToFirst()) c.getInt(0) else null }
                        increment -= prior ?: continue
                    }
                    if (increment <= 0) continue
                }
                edit(record, increment = if (full && !reset) 0 else increment, append = full && !reset,
                    katakanaLearned = if (full && !reset) record.value.katakana else it.getLong(katakana) > confirmed,
                    localId = it.getLong(localId))
            }
        }
    }

    fun capture(settings: Map<String, String>): DeltaPosition = with(db) {
        if (replace) {
            delete("delta_registered", null, null)
            delete("delta_rows", "bucket='live' AND kind=$WORD", null)
        }
        if (restore) delete("delta_rows", "bucket='live' AND kind!=$SETTING", null)
        if (clear) delete("delta_rows", "bucket='live' AND kind IN ($HISTORY,$CUTOFF)", null)
        deletions()
        words()
        val eviction = if (join == null && !restore && !clear) historyCutoff(EVICTION) else null
        learning(eviction)
        if (projectionChanged) {
            // 個別削除後の通常学習では、共有側だけでなく入力に使う辞書でも削除を維持します。
            projectWords(false)
            execSQL("DELETE FROM candidate_usage WHERE rowid IN (SELECT id FROM delta_rejected WHERE kind=$USAGE)")
            execSQL("DELETE FROM prediction_history WHERE rowid IN (SELECT id FROM delta_rejected WHERE kind=$HISTORY)")
            delete("delta_rejected", null, null)
        }
        val trimmed = if (scalar("SELECT EXISTS(SELECT 1 FROM delta_rows WHERE bucket=? AND kind=$HISTORY)", target) != 0L)
            trimHistory(LIVE) else null
        if (trimmed != null) {
            putDeltaRow(target, trimmed)
            discardThrough(target, trimmed)
        }
        if (join == null && (trimmed != null || eviction != null)) {
            projectHistory()
            projectionChanged = true
        }
        if (delete("delta_cutoff_pending", "bucket='live'", null) != 0) {
            historyCutoff(LIVE)?.let { putDeltaRow(target, it) }
        }
        for ((name, value) in settings) {
            val record = Setting(name, value)
            if (deltaRow(LIVE, RowMerge.key(record))?.record != record) edit(record, append = join != null)
        }
        seal()
    }

    fun reapplyRegistrations(): DeltaPosition = with(db) {
        rawQuery("SELECT key,seq,reset_clock,reset_actor FROM delta_registered ORDER BY key", null).use {
            while (it.moveToNext()) {
                val row = checkNotNull(deltaRow("out:${it.getLong(1)}", it.getString(0)))
                val marker = resetFor(LIVE, row.key)
                val observed = RowStamp(it.getLong(2), it.getString(3))
                if (row.epochs.restore != epochs.restore || (marker?.stamp ?: RowStamp()) != observed) continue
                edit(row.record, registered = true, priorEpochs = row.epochs)
            }
        }
        seal()
    }

    private fun seal(): DeltaPosition = with(db) {
        val changed = before.epochs != epochs || scalar("SELECT EXISTS(SELECT 1 FROM delta_rows WHERE bucket=?)", target) != 0L
        if (!changed) {
            cleanJournal(revision, binding)
            return before
        }
        val digest = DeltaDigest.delta(header, epochs)
        forRows(target, action = digest::add)
        val value = digest.finish()
        val after = (before.state.decide(header, value) as Receipt.Apply).state
        execSQL("INSERT INTO delta_outbox(seq,context,epochs,digest,revision) VALUES(?,?,?,?,?)", arrayOf<Any>(
            header.dot.sequence, RowCodec.encodeEpochs(RowEpochs(clears = header.context)), RowCodec.encodeEpochs(epochs), value, revision))
        execSQL("INSERT INTO delta_receipts VALUES('live',?,?,?)", arrayOf<Any>(actor, header.dot.sequence, value))
        val result = DeltaPosition(after, epochs, stamp.clock)
        savePosition(LIVE, binding, actor, result)
        cleanJournal(revision, binding)
        result
    }

    private fun section(value: String) = SkkDictionarySection.entries.single { it.serializedName == value }
}
