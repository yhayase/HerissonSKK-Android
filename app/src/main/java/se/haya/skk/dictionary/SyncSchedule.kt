package se.haya.skk.dictionary

import android.database.sqlite.SQLiteDatabase
import java.security.MessageDigest
import se.haya.skk.core.dictionary.SkkDictionaryCandidate

internal const val EXPLICIT_DELAY = 15 * 60 * 1000L
internal const val LEARNING_DELAY = 60 * 60 * 1000L
private const val COUNT_LIMIT = 1000
private const val SIZE_LIMIT = 1024 * 1024

internal fun SQLiteDatabase.createSyncSchedule() {
    execSQL("""
        CREATE TABLE IF NOT EXISTS sync_schedule (
            identity BLOB PRIMARY KEY, revision INTEGER NOT NULL,
            deadline INTEGER NOT NULL, estimated_bytes INTEGER NOT NULL
        )
    """.trimIndent())
}

/** 期限を前倒しした後は追加の識別子を保存しません。公開待ちの印を除き、最大千件を集計します。 */
internal data class SyncSchedule(val earliest: Long?, val count: Int, val bytes: Long) {
    val full get() = count >= COUNT_LIMIT || bytes >= SIZE_LIMIT

    fun reservation() = SyncDeadline(earliest, full)

    fun deadline(lastStart: Long): Long? = reservation().deadline(lastStart)
}

internal data class SyncDeadline(val earliest: Long?, val full: Boolean) {
    fun deadline(lastStart: Long): Long? = earliest?.let {
        if (full) minOf(it, lastStart + EXPLICIT_DELAY) else it
    }
}

internal fun SQLiteDatabase.syncSchedule(): SyncSchedule =
    rawQuery("""
        SELECT MIN(deadline), COUNT(CASE WHEN identity != X'01' THEN 1 END), SUM(estimated_bytes)
        FROM sync_schedule
    """.trimIndent(), null).use {
        check(it.moveToFirst())
        SyncSchedule(if (it.isNull(0)) null else it.getLong(0), it.getInt(1), it.getLong(2))
    }

/** 候補や履歴の文字列を複製せず、同一項目への連続入力は一件として数えます。 */
internal class SyncBatch(private val database: SQLiteDatabase, private val revision: Long, delay: Long) {
    private val deadline = System.currentTimeMillis() + delay
    private val initial = database.syncSchedule()
    private var remaining = COUNT_LIMIT - initial.count
    private var earliest = initial.earliest
    private var bytesUpperBound = initial.bytes
    private var replaced = false

    init {
        if (initial.full) {
            // 上限到達後にも最新の未送信版を残し、古い版の受領で予約を失わないようにします。
            database.execSQL("""UPDATE sync_schedule SET revision=?, deadline=MIN(deadline, ?)
                WHERE rowid=(SELECT MIN(rowid) FROM sync_schedule WHERE identity != X'01')""", arrayOf(revision, deadline))
            earliest = minOf(checkNotNull(earliest), deadline)
        }
    }

    val complete get() = remaining <= 0 || initial.full

    fun reservation(): SyncDeadline? = when {
        complete -> SyncDeadline(earliest, true)
        bytesUpperBound < SIZE_LIMIT -> SyncDeadline(earliest, false)
        !replaced -> SyncDeadline(earliest, true)
        // 上限をまたぐ可能性があるときは、更新前の容量を差し引いた集計を読み直します。
        else -> null
    }

    fun candidate(key: String, candidate: SkkDictionaryCandidate) =
        record("candidate", key, candidate.text, candidate.okuriCondition, candidate.dateExpression.toString(),
            annotation = candidate.annotation)

    fun record(vararg fields: String?, annotation: String? = null) {
        if (complete) return
        val digest = MessageDigest.getInstance("SHA-256")
        var bytes = 32 + (annotation?.toByteArray()?.size ?: 0)
        for (field in fields) {
            val value = field.orEmpty().toByteArray()
            bytes += value.size
            digest.update(value.size.toString().toByteArray())
            digest.update(0)
            digest.update(value)
        }
        val id = digest.digest()
        val inserted = database.compileStatement("INSERT OR IGNORE INTO sync_schedule VALUES(?,?,?,?)").use {
            it.bindBlob(1, id)
            it.bindLong(2, revision)
            it.bindLong(3, deadline)
            it.bindLong(4, bytes.toLong())
            it.executeInsert() != -1L
        }
        earliest = earliest?.let { minOf(it, deadline) } ?: deadline
        bytesUpperBound += bytes
        if (inserted) {
            remaining--
        } else {
            replaced = true
            database.execSQL("""UPDATE sync_schedule SET revision=?, deadline=MIN(deadline, ?),
                estimated_bytes=? WHERE identity=?""", arrayOf(revision, deadline, bytes, id))
        }
    }
}

internal fun SQLiteDatabase.scheduleImmediate(revision: Long) {
    delete("sync_schedule", null, null)
    execSQL("INSERT INTO sync_schedule VALUES(X'00',?,0,0)", arrayOf(revision))
}
