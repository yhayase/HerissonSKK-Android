package se.haya.skk.core.sync.rows

import se.haya.skk.core.sync.checkpoint.CheckpointRow
import se.haya.skk.core.sync.checkpoint.CheckpointRow.History
import se.haya.skk.core.sync.checkpoint.CheckpointRow.Reset
import se.haya.skk.core.sync.checkpoint.CheckpointRow.Setting
import se.haya.skk.core.sync.checkpoint.CheckpointRow.Use
import se.haya.skk.core.sync.checkpoint.CheckpointRow.Word
import se.haya.skk.core.sync.checkpoint.digest
import se.haya.skk.core.sync.checkpoint.encode
import se.haya.skk.core.sync.delta.VersionVector
import se.haya.skk.core.sync.origin

/** 一括変更の判定後に、同じキーの行と、必要ならその語の消去記録だけを照合します。 */
object RowMerge {
    fun key(record: CheckpointRow): String = record.encode().key

    fun originKey(record: CheckpointRow): String? = when (record) {
        is Use -> key(Word(record.value.origin()))
        is History -> key(Word(record.value.origin()))
        is Reset -> record.wordKey
        else -> null
    }

    /** 同じ読みの候補を表示する際に使います。異なる端末で同順位に加わった語も並びが一定です。 */
    val wordOrder = compareBy<SyncRow> { (it.record as Word).value.ordinal }
        .thenByDescending { it.stamp }.thenBy { it.key }

    /** 語と別に保存し、辞書の全置換でも残します。完全復元では両方とも無効にします。 */
    fun reset(word: SyncRow): SyncRow? {
        val record = word.record as Word
        if (word.reset.clock == 0L) return null
        return SyncRow(Reset(word.key, record.generation, record.deleted), word.reset, word.epochs)
    }

    /**
     * 初回統合の新規候補は、呼び出し側で読みごとに共有側の末尾に続く順位を付けます。
     * 共有側で端末を置換するときは端末の行を渡しません。increment は未反映の新規学習回数です。
     * 初回統合では、共有側の個別削除や再登録を端末の既存の学習が観測したとはみなしません。
     * 保留した入力の再適用では、入力時の observed と observedReset を渡します。
     */
    fun local(
        record: CheckpointRow,
        stamp: RowStamp,
        epochs: RowEpochs,
        previous: SyncRow? = null,
        origin: SyncRow? = null,
        registered: Boolean = false,
        joining: Boolean = false,
        increment: Int = 0,
        observed: RowEpochs = epochs,
        observedReset: RowStamp = if (joining && (record is Use || record is History)) RowStamp()
            else origin?.stamp ?: RowStamp(),
    ): SyncRow? {
        require(increment >= 0 && (increment == 0 || record is History && !joining && !record.deleted))
        require(!registered || record is Word && !record.deleted)
        require(previous == null || previous.key == key(record))
        val marker = origin?.record as Reset?
        if (marker != null) {
            require(marker.wordKey == if (record is Word) key(record) else originKey(record))
            require(origin.epochs.restore == epochs.restore)
        }
        val old = previous?.takeIf { current(it, epochs, origin) }
        val reset = origin?.stamp ?: RowStamp()
        if (record !is Setting && (observed.restore != epochs.restore || reset != observedReset)) return old
        if (record is Word) {
            val replaced = observed.dictionary != epochs.dictionary
            if (replaced && !registered) return old
            val prior = old?.record as Word?
            if ((joining || replaced) && prior?.deleted == false && !record.deleted) return old
            if (prior?.deleted == true && !registered) return old
            val revive = prior?.deleted == true && registered
            val generation = prior?.generation ?: 0L
            val next = record.copy(generation = if (revive) Math.addExact(generation, 1L) else generation)
            val boundary = if (record.deleted || revive) stamp else old?.reset ?: RowStamp()
            return SyncRow(next, stamp, epochs, boundary)
        }
        if (joining && old != null && record !is History) return old
        if (marker?.deleted == true && origin.epochs.dictionary == epochs.dictionary) return old
        return when (record) {
            is History -> {
                if (observed.clears != epochs.clears) return old
                val prior = old?.record as History?
                val entry = record.value
                val count = prior?.value?.count ?: 0
                var base = old?.base ?: 0
                var increments = old?.increments ?: VersionVector()
                if (joining) {
                    base += (entry.count - count).coerceAtLeast(0)
                } else {
                    val added = if (increment > 0) increment else (entry.count - count).coerceAtLeast(0)
                    if (added == 0 && prior?.deleted == record.deleted) return old
                    if (added > 0) {
                        val n = (increments[stamp.actor] + added).coerceAtMost(Int.MAX_VALUE.toLong())
                        increments = VersionVector(increments.entries + (stamp.actor to n))
                    }
                }
                val value = entry.copy(count = total(base, increments), katakana = entry.katakana || prior?.value?.katakana == true)
                SyncRow(record.copy(value = value), stamp, epochs, reset, base, increments)
            }
            is Use -> SyncRow(record, stamp, epochs, reset)
            is Setting -> SyncRow(record, stamp, epochs)
            else -> throw IllegalArgumentException("端末の入力ではない同期行です")
        }
    }

    /**
     * 先に全消去と復元を反映し、次に Reset を統合して originKey の索引で古い学習を除きます。
     * その後でこの関数に使用・予測履歴と最新の Reset を渡します。null の結果は行を残しません。
     */
    fun merge(previous: SyncRow?, incoming: SyncRow, epochs: RowEpochs, origin: SyncRow? = null): SyncRow? {
        require(previous == null || previous.key == incoming.key)
        if (origin != null) {
            require((origin.record as Reset).wordKey == incoming.originKey)
            require(origin.epochs.restore == epochs.restore)
        }
        val left = previous?.takeIf { current(it, epochs, origin) }
        if (!current(incoming, epochs, origin)) return left
        if (left == null || left == incoming) return incoming
        val winner = if (compare(left, incoming) > 0) left else incoming
        val record = winner.record as? History ?: return winner
        val base = maxOf(left.base, incoming.base)
        val increments = left.increments.merge(incoming.increments)
        val katakana = (left.record as History).value.katakana || (incoming.record as History).value.katakana
        val entry = record.value.copy(count = total(base, increments), katakana = katakana)
        return winner.copy(record = record.copy(value = entry), base = base, increments = increments)
    }

    private fun current(row: SyncRow, epochs: RowEpochs, origin: SyncRow?): Boolean {
        if (row.record is Setting) return true
        if (row.epochs.restore != epochs.restore) return false
        return when (row.record) {
            is Word -> row.epochs.dictionary == epochs.dictionary
            is Reset -> true
            is Use, is History -> (row.record !is History || row.epochs.clears == epochs.clears) &&
                row.reset == (origin?.stamp ?: RowStamp()) &&
                !(origin?.epochs?.dictionary == epochs.dictionary && (origin.record as Reset).deleted)
            else -> false
        }
    }

    private fun compare(a: SyncRow, b: SyncRow): Int {
        val generation = when (a.record) {
            is Word -> compareValuesBy(a, b, { (it.record as Word).generation }, { (it.record as Word).deleted }, { it.reset })
            is Reset -> compareValuesBy(a, b, { it.epochs.dictionary }, { (it.record as Reset).generation },
                { (it.record as Reset).deleted })
            else -> 0
        }
        if (generation != 0) return generation
        if (a.stamp != b.stamp) return a.stamp.compareTo(b.stamp)
        // 同じ時刻での履歴統合で変化する件数とカタカナ属性は比較に使いません。
        if (a.record is History) return compareValuesBy(a, b,
            { (it.record as History).deleted }, { (it.record as History).value.lastUsedSequence }, { it.epochs.dictionary })
        return digest(RowCodec.encode(a)).compareTo(digest(RowCodec.encode(b)))
    }
}
