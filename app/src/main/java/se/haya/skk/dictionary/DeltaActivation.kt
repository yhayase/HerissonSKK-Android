package se.haya.skk.dictionary

import android.database.sqlite.SQLiteDatabase
import se.haya.skk.core.sync.SyncLearningReset
import se.haya.skk.core.sync.checkpoint.CheckpointRow.*
import se.haya.skk.core.sync.delta.*
import se.haya.skk.core.sync.rows.*

internal fun SQLiteDatabase.knownDigest(bucket: String, dot: Dot): String? =
    rawQuery("SELECT digest FROM delta_receipts WHERE bucket=? AND actor=? AND seq=?",
        arrayOf(bucket, dot.actor, dot.sequence.toString())).use { if (it.moveToFirst()) it.getString(0) else null }

internal fun SQLiteDatabase.verifyDelta(token: String, header: DeltaHeader, epochs: RowEpochs, digest: String) {
    val hash = DeltaDigest.delta(header, epochs)
    forRows(token, action = hash::add)
    require(hash.finish() == digest) { "差分の照合値が一致しません" }
}

internal fun SQLiteDatabase.readDeltaSettings(bucket: String, allowed: Set<String>? = null): Map<String, String> = buildMap {
    forRows(bucket, "kind=$SETTING") { row ->
        val setting = row.record as Setting
        if (allowed == null || setting.key in allowed) setting.value?.let { put(setting.key, it) }
    }
}

/** 一括変更を先に処理し、個別の削除・再登録を受け取ってから各文脈の学習を照合します。 */
internal class DeltaActivation(private val db: SQLiteDatabase, private val bucket: String, private val before: DeltaPosition) {
    private var replaceWords = false
    private var replaceUsage = false
    private var words = false
    private var usage = false
    private var history = false
    private var clock = before.clock

    fun merge(source: String, state: ReplicaState, remote: RowEpochs): DeltaPosition = with(db) {
        require(source != bucket && state.clears.covers(remote.clears))
        // 辞書だけの置換は、同じ完全復元の世代内で比較します。
        val dictionary = when {
            before.epochs.restore > remote.restore -> before.epochs.dictionary
            before.epochs.restore < remote.restore -> remote.dictionary
            else -> maxOf(before.epochs.dictionary, remote.dictionary)
        }
        val epochs = RowEpochs(dictionary, maxOf(before.epochs.restore, remote.restore), state.clears)
        clock = maxOf(clock, epochs.restore.clock, epochs.dictionary.clock)
        words = epochs.dictionary != before.epochs.dictionary
        usage = epochs.restore != before.epochs.restore
        history = usage || epochs.clears != before.epochs.clears
        replaceWords = words || usage
        replaceUsage = usage
        if (usage) {
            words = true
            delete("delta_rows", "bucket=? AND kind!=$SETTING", arrayOf(bucket))
        } else {
            if (words) delete("delta_rows", "bucket=? AND kind=$WORD", arrayOf(bucket))
            if (history) delete("delta_rows", "bucket=? AND kind IN ($HISTORY,$CUTOFF)", arrayOf(bucket))
        }
        var cutoff = historyCutoff(bucket)
        fun accept(incoming: SyncRow) {
            require(incoming.stamp.actor in state.membership.joined && state.membership.joined.containsAll(incoming.historyActors))
            require(incoming.epochs.restore < remote.restore ||
                incoming.epochs.restore == remote.restore && incoming.epochs.dictionary <= remote.dictionary)
            require(remote.clears.covers(incoming.epochs.clears))
            clock = maxOf(clock, incoming.stamp.clock)
            val row = if (incoming.record is History && cutoff != null) {
                RowMerge.prune(incoming, checkNotNull(cutoff)) ?: return
            } else incoming
            val old = deltaRow(bucket, row.key)
            val marker = if (row.record is Use || row.record is History) resetFor(bucket, row.originKey) else null
            val merged = RowMerge.merge(old, row, epochs, marker)
            if (old == merged) return
            if (merged == null) delete("delta_rows", "bucket=? AND key=?", arrayOf(bucket, row.key))
            else putDeltaRow(bucket, merged)
            when (row.record) {
                is Reset -> {
                    if (bucket == LIVE && !replaceUsage) {
                        forRows(LIVE, "kind=$USAGE AND origin=?", "key", checkNotNull(row.originKey), byOrigin = true) {
                            forgetUsage((it.record as Use).value)
                        }
                    }
                    dropLearning(bucket, checkNotNull(row.originKey))
                    usage = true
                    history = true
                }
                is Word -> {
                    if (merged != null && merged.reset.clock > 0) {
                        require(resetFor(bucket, row.key)?.stamp == merged.reset)
                    }
                    if (bucket == LIVE && !replaceWords) execSQL("INSERT OR IGNORE INTO delta_affected VALUES(?)",
                        arrayOf((row.record as Word).value.entryKey))
                    words = true
                }
                is Use -> {
                    if (bucket == LIVE && !replaceUsage) forgetUsage((row.record as Use).value)
                    usage = true
                }
                is HistoryCutoff -> {
                    cutoff = checkNotNull(merged)
                    discardThrough(bucket, merged)
                    history = true
                }
                is History -> history = true
                else -> Unit
            }
        }
        forRows(source, "kind=$RESET", action = ::accept)
        forRows(source, "kind=$CUTOFF", action = ::accept)
        forRows(source, "kind NOT IN ($RESET,$CUTOFF)", action = ::accept)
        // 複数の差分をプレビューで統合したときに初めて生じた下限も、参加後に送信します。
        if (history && trimHistory(bucket) != null ||
            scalar("SELECT EXISTS(SELECT 1 FROM delta_cutoff_pending WHERE bucket=?)", source) != 0L) {
            execSQL("INSERT OR IGNORE INTO delta_cutoff_pending VALUES(?)", arrayOf(bucket))
        }
        DeltaPosition(state, epochs, clock)
    }

    fun project(after: DeltaPosition, joining: Boolean, takeShared: Boolean): SyncLearningReset? {
        if (!joining && !words && !usage && !history) return null
        if (joining || words) db.projectWords(joining || replaceWords)
        if (joining || usage) db.projectUsage(joining || replaceUsage)
        if (joining || history) db.projectHistory()
        val restore = takeShared || after.epochs.restore != before.epochs.restore
        return SyncLearningReset(
            dictionary = restore || after.epochs.dictionary != before.epochs.dictionary,
            usage = restore,
            history = restore || after.epochs.clears != before.epochs.clears,
        )
    }
}
