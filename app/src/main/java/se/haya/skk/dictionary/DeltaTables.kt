package se.haya.skk.dictionary

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.io.ByteArrayOutputStream
import se.haya.skk.core.sync.checkpoint.CheckpointRow.*
import se.haya.skk.core.sync.delta.Membership
import se.haya.skk.core.sync.delta.ReplicaState
import se.haya.skk.core.sync.delta.VersionVector
import se.haya.skk.core.sync.rows.RowCodec
import se.haya.skk.core.sync.rows.RowEpochs
import se.haya.skk.core.sync.rows.SyncRow

/** 予約の件数制限と無関係に、入力の保存と同時に変更箇所を記録します。 */
internal fun SQLiteDatabase.createDeltaTables() {
    execSQL("CREATE TABLE IF NOT EXISTS delta_cutoff_pending(bucket TEXT PRIMARY KEY)")
    execSQL("CREATE TABLE IF NOT EXISTS delta_rejected(kind INTEGER NOT NULL, id INTEGER NOT NULL, PRIMARY KEY(kind,id))")
    execSQL("CREATE TABLE IF NOT EXISTS delta_affected(reading TEXT PRIMARY KEY)")
    execSQL("CREATE TABLE IF NOT EXISTS delta_readings(reading TEXT PRIMARY KEY)")
    fun addColumn(table: String, column: String, type: String = "INTEGER NOT NULL DEFAULT 0") {
        val existing = rawQuery("PRAGMA table_info($table)", null).use {
            while (it.moveToNext()) if (it.getString(1) == column) return@use true
            false
        }
        if (!existing) execSQL("ALTER TABLE $table ADD COLUMN $column $type")
    }
    fun track(table: String, column: String) {
        addColumn(table, column)
        execSQL("CREATE INDEX IF NOT EXISTS ${table}_pending ON $table($column) WHERE $column>0")
    }
    track("candidate_usage", "delta_revision")
    track("prediction_history", "delta_increments")
    addColumn("prediction_history", "delta_katakana")
    addColumn("prediction_history", "delta_key", "TEXT")
    execSQL("""CREATE TABLE IF NOT EXISTS delta_state(
        bucket TEXT PRIMARY KEY, binding TEXT NOT NULL, actor TEXT NOT NULL,
        epochs BLOB NOT NULL, clock INTEGER NOT NULL, blocked INTEGER NOT NULL DEFAULT 0, paused INTEGER NOT NULL DEFAULT 0)""")
    execSQL("""CREATE TABLE IF NOT EXISTS delta_members(
        bucket TEXT NOT NULL, actor TEXT NOT NULL, boundary INTEGER, applied INTEGER NOT NULL,
        PRIMARY KEY(bucket,actor))""")
    execSQL("""CREATE TABLE IF NOT EXISTS delta_receipts(
        bucket TEXT NOT NULL, actor TEXT NOT NULL, seq INTEGER NOT NULL, digest TEXT NOT NULL,
        PRIMARY KEY(bucket,actor,seq))""")
    execSQL("""CREATE TABLE IF NOT EXISTS delta_outbox(
        seq INTEGER PRIMARY KEY, context BLOB NOT NULL, epochs BLOB NOT NULL,
        digest TEXT NOT NULL, revision INTEGER NOT NULL, attempted INTEGER NOT NULL DEFAULT 0)""")
    execSQL("""CREATE TABLE IF NOT EXISTS delta_rows(
        bucket TEXT NOT NULL, key TEXT NOT NULL, kind INTEGER NOT NULL, origin TEXT,
        clock INTEGER NOT NULL, actor TEXT NOT NULL, deleted INTEGER NOT NULL,
        reading TEXT, ordering INTEGER, ordinal INTEGER, basic INTEGER, section TEXT,
        body BLOB NOT NULL, projected_rank INTEGER, reset_revision INTEGER NOT NULL, multi_actor INTEGER NOT NULL, PRIMARY KEY(bucket,key))""")
    execSQL("""CREATE INDEX IF NOT EXISTS delta_unranked ON delta_rows(bucket,clock,actor,ordering,key)
        WHERE kind=2 AND deleted=0 AND projected_rank IS NULL""")
    execSQL("CREATE INDEX IF NOT EXISTS delta_kind ON delta_rows(bucket,kind,key)")
    execSQL("CREATE INDEX IF NOT EXISTS delta_contributors ON delta_rows(bucket,key) WHERE multi_actor=1")
    execSQL("CREATE INDEX IF NOT EXISTS delta_origin ON delta_rows(bucket,origin,kind,key)")
    execSQL("""CREATE INDEX IF NOT EXISTS delta_reading ON delta_rows(
        bucket,kind,deleted,reading,ordinal,clock DESC,actor DESC,key)""")
    execSQL("""CREATE INDEX IF NOT EXISTS delta_rank ON delta_rows(
        bucket,kind,deleted,clock,actor,ordering,basic,key)""")
    execSQL("CREATE TABLE IF NOT EXISTS delta_fence(actor TEXT PRIMARY KEY, boundary INTEGER NOT NULL)")
    execSQL("CREATE TABLE IF NOT EXISTS delta_registered(key TEXT PRIMARY KEY, seq INTEGER NOT NULL, reset_clock INTEGER NOT NULL, reset_actor TEXT NOT NULL)")
    execSQL("""CREATE TABLE IF NOT EXISTS delta_settings(
        name TEXT NOT NULL, part INTEGER NOT NULL, original BLOB NOT NULL, PRIMARY KEY(name,part))""")
    execSQL("""CREATE TABLE IF NOT EXISTS delta_history_evidence(
        token TEXT NOT NULL, key TEXT NOT NULL, increments INTEGER NOT NULL, PRIMARY KEY(token,key))""")
    execSQL("CREATE TABLE IF NOT EXISTS delta_stage(token TEXT PRIMARY KEY, binding TEXT NOT NULL, actor TEXT NOT NULL)")
    execSQL("CREATE TABLE IF NOT EXISTS delta_preview(token TEXT PRIMARY KEY, binding TEXT NOT NULL, epochs BLOB NOT NULL)")
    execSQL("""CREATE TABLE IF NOT EXISTS delta_evidence(
        token TEXT NOT NULL, origin TEXT NOT NULL, clock INTEGER NOT NULL, actor TEXT NOT NULL,
        PRIMARY KEY(token,origin))""")
}

internal fun SQLiteDatabase.dirtyReading(key: String) {
    execSQL("""INSERT OR IGNORE INTO delta_readings SELECT ?
        WHERE EXISTS(SELECT 1 FROM delta_state WHERE bucket='live')""", arrayOf(key))
}

internal const val LIVE = "live"
internal const val EVICTION = "eviction"
internal const val WORD = 1
internal const val USAGE = 2
internal const val HISTORY = 3
internal const val SETTING = 4
internal const val RESET = 5
internal const val CUTOFF = 6

internal fun SQLiteDatabase.scalar(query: String, vararg args: String): Long =
    rawQuery(query, args).use { check(it.moveToFirst()); it.getLong(0) }

internal fun SQLiteDatabase.deltaRow(bucket: String, key: String): SyncRow? =
    rawQuery("SELECT rowid,length(body),substr(body,1,262144) FROM delta_rows WHERE bucket=? AND key=?",
        arrayOf(bucket, key)).use { if (it.moveToFirst()) decodeRow(it) else null }

// 大きな注記を含む行を CursorWindow に収まる断片に分けて読みます。
internal fun SQLiteDatabase.decodeRow(cursor: Cursor): SyncRow {
    val size = cursor.getInt(1)
    val first = cursor.getBlob(2)
    if (size == first.size) return RowCodec.decode(first)
    val bytes = ByteArrayOutputStream(size)
    bytes.write(first)
    while (bytes.size() < size) {
        rawQuery("SELECT substr(body,?,262144) FROM delta_rows WHERE rowid=?",
            arrayOf((bytes.size() + 1).toString(), cursor.getString(0))).use {
            check(it.moveToFirst())
            val part = it.getBlob(0)
            check(part.isNotEmpty())
            bytes.write(part)
        }
    }
    return RowCodec.decode(bytes.toByteArray())
}

internal fun SQLiteDatabase.deltaPage(
    bucket: String, after: String?, limit: Int, condition: String = "1", vararg args: String, byOrigin: Boolean = false,
): List<SyncRow> {
    require(limit > 0)
    val index = if (byOrigin) "INDEXED BY delta_origin" else ""
    return rawQuery("""SELECT rowid,length(body),substr(body,1,262144) FROM delta_rows $index
        WHERE bucket=? AND key>? AND $condition ORDER BY key LIMIT ?""",
        arrayOf(bucket, after.orEmpty(), *args, limit.coerceAtMost(512).toString())).use { cursor ->
        buildList {
            var bytes = 0
            while (bytes < 512 * 1024 && cursor.moveToNext()) {
                add(decodeRow(cursor))
                bytes += cursor.getInt(1)
            }
        }
    }
}

internal fun SQLiteDatabase.forRows(bucket: String, condition: String = "1", order: String = "key", vararg args: String, byOrigin: Boolean = false, action: (SyncRow) -> Unit) {
    if (order == "key") {
        var after: String? = null
        while (true) {
            val rows = deltaPage(bucket, after, 128, condition, *args, byOrigin = byOrigin)
            if (rows.isEmpty()) return
            rows.forEach(action)
            after = rows.last().key
        }
    }
    rawQuery("""SELECT rowid,length(body),substr(body,1,262144) FROM delta_rows
        WHERE bucket=? AND $condition ORDER BY $order""", arrayOf(bucket, *args)).use { cursor ->
        while (cursor.moveToNext()) action(decodeRow(cursor))
    }
}

internal fun SQLiteDatabase.putDeltaRow(bucket: String, row: SyncRow, replace: Boolean = true, projected: Boolean = false) {
    val word = row.record as? Word
    val use = row.record as? Use
    val history = row.record as? History
    val kind = when (row.record) {
        is Word -> WORD
        is Use -> USAGE
        is History -> HISTORY
        is HistoryCutoff -> CUTOFF
        is Setting -> SETTING
        is Reset -> RESET
        is Versioned -> error("同期行が入れ子です")
    }
    val deleted = word?.deleted ?: use?.deleted ?: history?.deleted ?: false
    val basic = history?.value?.run { previousWord == null && suffix == null && !opening } ?: false
    val conflict = if (replace) "OR REPLACE" else ""
    execSQL("INSERT $conflict INTO delta_rows VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", arrayOf<Any?>(
        bucket, row.key, kind, row.originKey, row.stamp.clock, row.stamp.actor, if (deleted) 1 else 0,
        word?.value?.entryKey, word?.value?.entryOrder ?: use?.value?.lastUsedSequence ?: history?.value?.lastUsedSequence,
        word?.value?.ordinal, if (basic) 1 else 0, word?.value?.section?.serializedName, RowCodec.encode(row),
        if (projected) use?.value?.lastUsedSequence else null,
        if (!projected && bucket == LIVE && kind == RESET) scalar("SELECT revision+1 FROM dictionary_metadata") else 0L,
        if (row.historyActors.size > 1) 1 else 0,
    ))
}

internal fun SQLiteDatabase.resetFor(bucket: String, origin: String?): SyncRow? {
    if (origin == null) return null
    return rawQuery("""SELECT rowid,length(body),substr(body,1,262144) FROM delta_rows
        WHERE bucket=? AND origin=? AND kind=$RESET""", arrayOf(bucket, origin)).use {
        if (it.moveToFirst()) decodeRow(it) else null
    }
}

internal data class DeltaPosition(val state: ReplicaState, val epochs: RowEpochs, val clock: Long)

internal fun SQLiteDatabase.position(bucket: String, binding: String, actor: String): DeltaPosition? {
    val (epochs, clock) = rawQuery("SELECT epochs,clock FROM delta_state WHERE bucket=? AND binding=? AND actor=?",
        arrayOf(bucket, binding, actor)).use {
        if (!it.moveToFirst()) return null
        RowCodec.decodeEpochs(it.getBlob(0)) to it.getLong(1)
    }
    val joined = mutableSetOf<String>()
    val cuts = mutableMapOf<String, Long>()
    val applied = mutableMapOf<String, Long>()
    rawQuery("SELECT actor,boundary,applied FROM delta_members WHERE bucket=?", arrayOf(bucket)).use {
        while (it.moveToNext()) {
            val id = it.getString(0)
            joined.add(id)
            if (!it.isNull(1)) cuts[id] = it.getLong(1)
            if (it.getLong(2) > 0) applied[id] = it.getLong(2)
        }
    }
    return DeltaPosition(ReplicaState(Membership(joined, cuts), VersionVector(applied), epochs.clears), epochs, clock)
}

internal fun SQLiteDatabase.savePosition(bucket: String, binding: String, actor: String, position: DeltaPosition) {
    val (state, epochs, clock) = position
    require(state.clears == epochs.clears)
    execSQL("""INSERT OR REPLACE INTO delta_state(bucket,binding,actor,epochs,clock,paused)
        VALUES(?,?,?,?,?,COALESCE((SELECT paused FROM delta_state WHERE bucket=? AND binding=? AND actor=?),0))""",
        arrayOf<Any>(bucket, binding, actor, RowCodec.encodeEpochs(epochs), clock, bucket, binding, actor))
    delete("delta_members", "bucket=?", arrayOf(bucket))
    for (id in state.membership.joined) {
        execSQL("INSERT INTO delta_members VALUES(?,?,?,?)",
            arrayOf<Any?>(bucket, id, state.membership.cuts[id], state.applied[id]))
    }
}
