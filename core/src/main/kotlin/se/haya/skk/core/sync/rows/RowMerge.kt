package se.haya.skk.core.sync.rows

import se.haya.skk.core.sync.checkpoint.CheckpointRow
import se.haya.skk.core.sync.checkpoint.CheckpointRow.History
import se.haya.skk.core.sync.checkpoint.CheckpointRow.HistoryCutoff
import se.haya.skk.core.sync.checkpoint.CheckpointRow.Reset
import se.haya.skk.core.sync.checkpoint.CheckpointRow.Setting
import se.haya.skk.core.sync.checkpoint.CheckpointRow.Use
import se.haya.skk.core.sync.checkpoint.CheckpointRow.Word
import se.haya.skk.core.sync.checkpoint.digest
import se.haya.skk.core.sync.checkpoint.encode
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

    /** 全置換に左右されない履歴の下限です。順位の比較は SQLite の表示順と揃えます。 */
    fun cutoff(row: SyncRow): SyncRow {
        val value = (row.record as History).value
        val basic = value.previousWord == null && value.suffix == null && !value.opening
        return SyncRow(HistoryCutoff(value.lastUsedSequence, basic, row.key), row.stamp,
            row.epochs.copy(dictionary = RowStamp()))
    }

    fun discarded(history: SyncRow, boundary: SyncRow): Boolean =
        history.epochs.restore == boundary.epochs.restore && history.epochs.clears == boundary.epochs.clears &&
            compare(cutoff(history), boundary) <= 0

    /**
     * 下限を進めた時点の保存行と、受信した各行の統合前に使います。
     * 同じ語でも下限以下の端末の寄与は基準値・増分・カタカナ属性ごと除きます。
     */
    fun prune(history: SyncRow, cutoff: SyncRow): SyncRow? {
        val boundary = cutoff.record as HistoryCutoff
        val record = history.record as History
        if (history.epochs.restore != cutoff.epochs.restore || history.epochs.clears != cutoff.epochs.clears) return history
        if (discarded(history, cutoff)) return null
        if (history.parts.size == 1 && history.coveredKatakana == null) return history
        val rank = cutoff(history).record as HistoryCutoff
        fun retained(stamp: RowStamp, sequence: Long) = stamp > cutoff.stamp || stamp == cutoff.stamp &&
            compareRank(rank.copy(sequence = sequence), boundary) > 0
        val remaining = history.parts.filter { (id, part) -> retained(RowStamp(part.clock, id), part.sequence) }
        val evidence = history.coveredKatakana?.takeIf { retained(it.support, it.sequence) }
        if (remaining.size == history.parts.size && evidence == history.coveredKatakana) return history
        return history.copy(record = record.summarize(remaining, evidence), parts = remaining, coveredKatakana = evidence)
    }

    private fun History.summarize(parts: Map<String, HistoryPart>, evidence: CoveredKatakana?) = copy(value = value.copy(
        count = parts.values.total(), katakana = evidence != null || parts.values.any { it.katakana },
    ))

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
        katakanaLearned: Boolean = (record as? History)?.value?.katakana == true,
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
                val parts = old?.parts.orEmpty()
                val own = parts[stamp.actor]
                var base = own?.base ?: 0
                var increments = own?.increments ?: 0
                if (joining) {
                    // 参加時に共有済みの増分を引き、他端末の基準値を自端末の順位で保存し直しません。
                    base = maxOf(base, entry.count - parts.values.incrementTotal())
                } else {
                    val added = if (increment > 0) increment else (entry.count - count).coerceAtLeast(0)
                    if (added == 0 && prior?.deleted == record.deleted) return old
                    increments = (increments.toLong() + added).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                }
                if (base == 0 && increments == 0) {
                    if (!joining || !katakanaLearned || old == null) return old
                    // 共有増分で足りる場合は、最後に観測した増分と同じ境界で属性も取り除きます。
                    val source = parts.entries.filter { it.value.increments > 0 }
                        .maxBy { RowStamp(it.value.clock, it.key) }
                    val evidence = CoveredKatakana(stamp.actor, RowStamp(source.value.clock, source.key), source.value.sequence)
                    if (old.coveredKatakana != null && old.coveredKatakana >= evidence) return old
                    return old.copy(record = old.record.summarize(parts, evidence), coveredKatakana = evidence)
                }
                val part = HistoryPart(stamp.clock, entry.lastUsedSequence, base, increments,
                    katakanaLearned || own?.katakana == true)
                val updated = parts + (stamp.actor to part)
                val evidence = old?.coveredKatakana
                SyncRow(record.summarize(updated, evidence), stamp, epochs, reset, updated, evidence)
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
        val parts = left.parts.toMutableMap()
        for ((id, part) in incoming.parts) {
            val old = parts[id]
            if (old == null || part > old) parts[id] = part
        }
        val evidence = listOfNotNull(left.coveredKatakana, incoming.coveredKatakana).maxOrNull()
        return winner.copy(record = record.summarize(parts, evidence), parts = parts, coveredKatakana = evidence)
    }

    private fun current(row: SyncRow, epochs: RowEpochs, origin: SyncRow?): Boolean {
        if (row.record is Setting) return true
        if (row.epochs.restore != epochs.restore) return false
        return when (row.record) {
            is Word -> row.epochs.dictionary == epochs.dictionary
            is Reset -> true
            is HistoryCutoff -> row.epochs.clears == epochs.clears
            is Use, is History -> (row.record !is History || row.epochs.clears == epochs.clears) &&
                row.reset == (origin?.stamp ?: RowStamp()) &&
                !(origin?.epochs?.dictionary == epochs.dictionary && (origin.record as Reset).deleted)
            else -> false
        }
    }

    private fun compareRank(a: HistoryCutoff, b: HistoryCutoff) =
        compareValuesBy(a, b, HistoryCutoff::sequence, HistoryCutoff::basic, HistoryCutoff::historyKey)

    private fun compare(a: SyncRow, b: SyncRow): Int {
        val generation = when (a.record) {
            is Word -> compareValuesBy(a, b, { (it.record as Word).generation }, { (it.record as Word).deleted }, { it.reset })
            is Reset -> compareValuesBy(a, b, { it.epochs.dictionary }, { (it.record as Reset).generation },
                { (it.record as Reset).deleted })
            else -> 0
        }
        if (generation != 0) return generation
        if (a.stamp != b.stamp) return a.stamp.compareTo(b.stamp)
        if (a.record is HistoryCutoff) return compareRank(a.record, b.record as HistoryCutoff)
        // 同じ時刻での履歴統合で変化する件数とカタカナ属性は比較に使いません。
        if (a.record is History) return compareValuesBy(a, b,
            { (it.record as History).value.lastUsedSequence }, { (it.record as History).deleted }, { it.epochs.dictionary })
        return digest(RowCodec.encode(a)).compareTo(digest(RowCodec.encode(b)))
    }
}
