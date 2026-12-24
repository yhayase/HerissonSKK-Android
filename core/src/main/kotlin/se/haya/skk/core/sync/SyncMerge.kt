package se.haya.skk.core.sync

import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.dictionary.BackupRecord.Candidate
import se.haya.skk.core.dictionary.BackupRecord.Usage

data class SyncData(
    val candidates: List<Candidate> = emptyList(),
    val usage: List<Usage> = emptyList(),
    val history: List<PredictionHistoryEntry> = emptyList(),
    val settings: Map<String, String> = emptyMap(),
)

/** 同期で採用した世代より前の入力から破棄する学習です。明示登録は含みません。 */
data class SyncLearningReset(
    val dictionary: Boolean = false,
    val usage: Boolean = false,
    val history: Boolean = false,
)

data class SyncChanges(
    val registered: List<Candidate> = emptyList(),
    val replaceDictionary: Boolean = false,
    val clearHistory: Boolean = false,
    val restore: Boolean = false,
    val deleted: List<Candidate> = emptyList(),
    val deletedAfterReplace: List<Candidate> = emptyList(),
    val insertedHistory: Set<PredictionHistoryEntry> = emptySet(),
)

internal data class Stamp(val clock: Long = 0, val device: String = "") : Comparable<Stamp> {
    override fun compareTo(other: Stamp) = compareValuesBy(this, other, Stamp::clock, Stamp::device)
}

internal data class Reset(
    val epoch: Stamp, val generation: Long, val deleted: Boolean, val stamp: Stamp,
) : Comparable<Reset> {
    fun isPendingDeletion(now: Stamp) = deleted && stamp == now

    override fun compareTo(other: Reset) =
        compareValuesBy(this, other, Reset::epoch, Reset::generation, Reset::deleted, Reset::stamp)
}

internal data class Word(val value: Candidate, val stamp: Stamp, val generation: Long, val deleted: Boolean)
internal data class Setting(val value: String?, val stamp: Stamp)
internal data class Use(val value: Usage, val stamp: Stamp)
internal data class Count(
    val value: PredictionHistoryEntry,
    val stamp: Stamp,
    val increments: Map<String, Int> = emptyMap(),
) {
    fun total() = increments.values.fold(value.count.toLong()) { sum, n -> sum + n }
        .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

internal fun Candidate.key() = Candidate("personal", entryKey, 0, text, null, okuriCondition, dateExpression = dateExpression)
internal fun Usage.origin() = Candidate("personal", readingKey, 0, templateText, null, okuriCondition, dateExpression = dateExpression)
internal fun PredictionHistoryEntry.origin() = Candidate("personal", reading, 0, surface, null, null)
internal fun Usage.key() = copy(lastUsedSequence = 0)
internal fun PredictionHistoryEntry.key() = copy(count = 1, lastUsedSequence = 0, katakana = false)

class SyncReplica internal constructor(
    val id: String,
    internal val clock: Long,
    internal val dictionaryEpoch: Stamp,
    internal val usageEpoch: Stamp,
    internal val historyEpoch: Stamp,
    internal val resets: Map<Candidate, Reset>,
    internal val words: List<Word>,
    internal val uses: List<Use>,
    internal val counts: List<Count>,
    internal val preferences: Map<String, Setting>,
) {
    /** 履歴消去の送信待ちでも、同期世代とほかの変更は保持します。 */
    fun withoutHistory() = SyncReplica(
        id, clock, dictionaryEpoch, usageEpoch, historyEpoch, resets, words, uses, emptyList(), preferences,
    )

    val data: SyncData by lazy {
        val candidates = words.filterNot { it.deleted }.groupBy { it.value.entryKey }.values
            .sortedWith(compareBy({ group -> group.maxOf { it.value.entryOrder } }, { it.first().value.entryKey }))
            .flatMapIndexed { order, group ->
                val section = group.maxBy { it.stamp }.value.section
                group.sortedWith(compareBy<Word> { it.value.ordinal }.thenByDescending { it.stamp })
                    .mapIndexed { index, word ->
                        word.value.copy(entryOrder = order.toLong(), ordinal = index, section = section)
                    }
            }
        // 同じ確定で記録した単語と各文脈は、同期後も同じ順位に保ちます。
        var rank = 0L
        val history = counts.mapIndexed { index, count ->
            val previous = counts.getOrNull(index - 1)
            if (previous == null || previous.stamp != count.stamp ||
                previous.value.lastUsedSequence != count.value.lastUsedSequence) {
                rank++
            }
            count.value.copy(count = count.total(), lastUsedSequence = rank)
        }
        SyncData(
            candidates,
            uses.mapIndexed { i, use -> use.value.copy(lastUsedSequence = i + 1L) },
            history,
            preferences.mapNotNull { (key, setting) -> setting.value?.let { key to it } }.toMap(),
        )
    }
}

object SyncMerge {
    fun hasReregisteredDeletionTarget(remote: List<SyncReplica>, deleted: List<Candidate>): Boolean {
        val epoch = remote.maxOfOrNull { it.dictionaryEpoch } ?: return false
        val words = sharedWords(remote, epoch)
        return deleted.any { candidate ->
            val word = words[candidate.key()]
            word != null && !word.deleted && word.generation > 0
        }
    }

    internal fun sharedWords(peers: List<SyncReplica>, dictionary: Stamp): MutableMap<Candidate, Word> {
        val words = mutableMapOf<Candidate, Word>()
        for (peer in peers) {
            if (peer.dictionaryEpoch == dictionary) for (word in peer.words) {
                val key = word.value.key()
                val old = words[key]
                // 同じ共有時刻を引き継いだ同時再登録でも、読み込み順によらず同じ注記を選びます。
                if (old == null || compareValuesBy(word, old, Word::generation, Word::deleted, Word::stamp,
                        { it.value.annotation }, { it.value.annotationIsPersonal }) > 0) {
                    words[key] = word
                }
            }
        }
        return words
    }

    fun hasNewDictionaryEpoch(previous: SyncReplica, remote: List<SyncReplica>): Boolean =
        remote.any { it.dictionaryEpoch > previous.dictionaryEpoch }

    // 自端末の消去を送信する場合も、他端末の消去を受け取るまでの学習は残しません。
    // 完全復元は使用履歴と予測履歴を同じ世代に置き換えるため、予測だけの消去と区別します。
    fun discardsLocalHistory(
        previous: SyncReplica?, remote: List<SyncReplica>, changes: SyncChanges, joinEvidence: JoinEvidence? = null,
    ): Boolean {
        val observed = previous?.historyEpoch ?: joinEvidence?.historyEpoch ?: return false
        return !changes.restore && remote.any {
            it.historyEpoch > observed && (!changes.clearHistory || it.historyEpoch > it.usageEpoch)
        }
    }

    // 統合に使った端末の状態と、確定待ちの間に受け付けた入力に同じ判定を使います。
    fun learningReset(
        previous: SyncReplica?, remote: List<SyncReplica>, changes: SyncChanges,
        takeShared: Boolean = false, joinEvidence: JoinEvidence? = null,
    ): SyncLearningReset {
        if (takeShared) return SyncLearningReset(dictionary = true, usage = true, history = true)
        if (changes.restore) return SyncLearningReset()
        val dictionary = previous?.dictionaryEpoch ?: joinEvidence?.dictionaryEpoch
        val usage = previous?.usageEpoch ?: joinEvidence?.usageEpoch
        return SyncLearningReset(
            dictionary = !changes.replaceDictionary && dictionary != null && remote.any { it.dictionaryEpoch > dictionary },
            usage = usage != null && remote.any { it.usageEpoch > usage },
            history = discardsLocalHistory(previous, remote, changes, joinEvidence),
        )
    }

    fun merge(
        id: String,
        previous: SyncReplica?,
        local: SyncData,
        remote: List<SyncReplica>,
        changes: SyncChanges = SyncChanges(),
        takeShared: Boolean = false,
        confirmedJoin: Boolean = false,
        joinEvidence: JoinEvidence? = null,
    ): SyncReplica {
        require(id.isNotBlank() && (previous == null || previous.id == id))
        require(!takeShared || remote.isNotEmpty())
        val peers = if (takeShared || previous == null) remote else remote + previous
        val now = Stamp(Math.addExact(peers.maxOfOrNull { it.clock } ?: 0L, 1L), id)
        fun epoch(reset: Boolean, select: (SyncReplica) -> Stamp) =
            if (reset && !takeShared) now else peers.maxOfOrNull(select) ?: Stamp()
        val dictionary = epoch(changes.replaceDictionary || changes.restore) { it.dictionaryEpoch }
        val usage = epoch(changes.restore) { it.usageEpoch }
        val history = epoch(changes.clearHistory || changes.restore) { it.historyEpoch }
        // 候補の再登録や辞書の置換後も、削除前の展開結果と全予測文脈を除外します。
        val resets = mutableMapOf<Candidate, Reset>()
        for (peer in peers) if (peer.usageEpoch == usage) {
            for ((key, stamp) in peer.resets) {
                if (key !in resets || stamp > resets.getValue(key)) resets[key] = stamp
            }
        }
        val words = sharedWords(peers, dictionary)
        val uses = mutableMapOf<Usage, Use>()
        val counts = mutableMapOf<PredictionHistoryEntry, Count>()
        val uploadedHistory = hashSetOf<PredictionHistoryEntry>()
        val settings = sortedMapOf<String, Setting>()
        // 初回統合でも、参加を確認した後の全置換・復元・履歴消去を既存端末と同じように扱います。
        val learningReset = learningReset(previous, remote, changes, takeShared, joinEvidence)
        if (!takeShared) updateWords(words, previous, local, changes, dictionary, now, resets, confirmedJoin,
            learningReset.dictionary)
        for (peer in peers) {
            if (peer.usageEpoch == usage) for (use in peer.uses) {
                val origin = use.value.origin()
                if (peer.resets[origin]?.stamp != resets[origin]?.stamp) continue
                val key = use.value.key()
                if (use.stamp > (uses[key]?.stamp ?: Stamp())) uses[key] = use
            }
            if (peer.historyEpoch == history) for (count in peer.counts) {
                val origin = count.value.origin()
                if (peer.resets[origin]?.stamp != resets[origin]?.stamp) continue
                val key = count.value.key()
                if (previous != null && count.stamp.device == id && count.stamp.clock > previous.clock) {
                    uploadedHistory.add(key)
                }
                counts[key] = combine(count, counts[key])
            }
            for ((key, setting) in peer.preferences) {
                if (setting.stamp > (settings[key]?.stamp ?: Stamp())) settings[key] = setting
            }
        }
        if (!takeShared) {
            val old = previous?.data
            if (!learningReset.usage) {
                val before = old?.usage.orEmpty().associateBy { it.key() }
                for (use in local.usage) {
                    val origin = use.origin()
                    if (resets[origin]?.isPendingDeletion(now) == true) continue
                    if (resets[origin]?.stamp != now && resets[origin]?.stamp != previous?.resets?.get(origin)?.stamp) continue
                    val key = use.key()
                    if (usage == now || resets[origin]?.stamp == now || (previous == null && key !in uses) || (previous != null && before[key] != use)) {
                        uses[key] = Use(use, now)
                    }
                }
            }
            if (!learningReset.history) {
                updateCounts(counts, previous, local, now, history == now, resets, changes.insertedHistory, uploadedHistory)
            }
            val prior = old?.settings.orEmpty()
            for (key in local.settings.keys) {
                if (previous == null && key in settings) continue
                if (prior[key] != local.settings[key]) settings[key] = Setting(local.settings[key], now)
            }
        }
        // 内容が変わらない同期では時計も進めず、同じファイルの再送を避けられるようにします。
        val changed = resets.values.any { it.stamp == now } || dictionary == now || usage == now || history == now ||
            words.values.any { it.stamp == now } || uses.values.any { it.stamp == now } ||
            counts.values.any { it.stamp == now } || settings.values.any { it.stamp == now }
        val clock = if (changed) now.clock else maxOf(1L, now.clock - 1)
        return SyncReplica(
            id, clock, dictionary, usage, history, resets,
            words.values.sortedWith(compareBy({ it.value.entryKey }, { it.value.text }, { it.value.okuriCondition }, { it.value.dateExpression })),
            uses.values.sortedWith(compareBy({ it.stamp }, { it.value.lastUsedSequence }, { it.value.readingKey },
                { it.value.templateText }, { it.value.okuriCondition }, { it.value.committedText }, { it.value.dateExpression }))
                .takeLast(100_000),
            // 上限で同順位の履歴を切り詰めるときは、端末側と同様に単語の基本集計を優先します。
            counts.values.sortedWith(compareBy({ it.stamp }, { it.value.lastUsedSequence },
                { it.value.previousWord == null && it.value.suffix == null && !it.value.opening },
                { it.value.reading }, { it.value.surface }, { it.value.previousWord }, { it.value.suffix }, { it.value.opening }))
                .takeLast(PredictionHistoryEntry.MAX_ENTRIES),
            settings,
        )
    }

    private fun updateWords(
        words: MutableMap<Candidate, Word>, previous: SyncReplica?, local: SyncData,
        changes: SyncChanges, epoch: Stamp, now: Stamp, resets: MutableMap<Candidate, Reset>,
        confirmedJoin: Boolean, stale: Boolean,
    ) {
        val reset = epoch == now
        val before = if (reset) emptyMap() else previous?.data?.candidates.orEmpty().associateBy { it.key() }
        val generations = previous?.words.orEmpty().associate { it.value.key() to it.generation }
        // 初回統合では、確認した世代に対する削除だけが呼び出し側で選別されています。
        fun deletionGeneration(key: Candidate) =
            if (previous == null && confirmedJoin) words[key]?.generation ?: 0L else generations[key] ?: 0L
        // 古い世代の削除で、再登録後の学習まで消さないようにします。
        if (!stale) for (candidate in changes.deleted) {
            val key = candidate.key()
            val generation = words[key]?.generation ?: 0L
            if (reset || generation == deletionGeneration(key)) {
                resets[key] = Reset(epoch, generation, true, now)
            }
        }
        val registered = changes.registered.mapTo(hashSetOf()) { it.key() }
        val joining = previous == null && !reset
        val ordered = if (joining) local.candidates.sortedWith(compareBy(Candidate::entryOrder, Candidate::ordinal))
            else local.candidates
        val current = ordered.associateBy { it.key() }
        val shared = if (joining) words.values.filterNot { it.deleted }.groupBy { it.value.entryKey } else emptyMap()
        val nextOrdinal = shared.mapValues { (_, group) -> group.maxOf { it.value.ordinal } }.toMutableMap()
        val orders = shared.mapValues { (_, group) -> group.maxOf { it.value.entryOrder } }.toMutableMap()
        var lastOrder = orders.values.maxOrNull() ?: -1L
        if (!stale) {
            // 置換前の削除は履歴だけに適用し、置換後の削除は通常学習より優先します。
            val pending = if (reset) changes.deletedAfterReplace else changes.deleted
            val deleted = pending.map { it.key() }.filter { it !in registered || it !in current }
            for (key in (before.keys - current.keys) + deleted) {
                val old = words[key]
                if ((old?.generation ?: 0) <= deletionGeneration(key)) {
                    words[key] = Word(key, now, old?.generation ?: 0, true)
                }
            }
        }
        for ((key, candidate) in current) {
            val old = words[key]
            val explicit = key in registered
            if (stale && !explicit || old?.deleted == true && !explicit) continue
            if (!explicit && (old?.generation ?: 0) > (generations[key] ?: 0)) continue
            if (before[key] == candidate && !explicit) continue
            val sharedWord = old?.takeIf { joining && !it.deleted }
            val value = if (sharedWord != null) {
                // 確認後に削除して再登録した語は、共有側の位置を保って学習世代を進めます。
                if (!explicit || resets[key]?.stamp != now) continue
                candidate.copy(ordinal = sharedWord.value.ordinal, entryOrder = sharedWord.value.entryOrder,
                    section = sharedWord.value.section)
            } else if (joining) {
                val reading = candidate.entryKey
                val ordinal = Math.addExact(nextOrdinal[reading] ?: -1, 1)
                nextOrdinal[reading] = ordinal
                val order = orders.getOrPut(reading) {
                    lastOrder = Math.addExact(lastOrder, 1L)
                    lastOrder
                }
                candidate.copy(ordinal = ordinal, entryOrder = order,
                    section = shared[reading]?.first()?.value?.section ?: candidate.section)
            } else candidate
            // 削除を観測してからの明示登録だけが次の世代に進みます。
            val prior = old?.generation ?: 0L
            val generation = if (explicit && (old?.deleted == true || resets[key]?.stamp == now)) {
                val next = Math.addExact(prior, 1L)
                resets[key]?.let { resets[key] = Reset(epoch, next, false, it.stamp) }
                next
            } else prior
            // 別端末で同じ順位に登録された候補の順序は、共有側の時刻で決まります。
            words[key] = Word(value, sharedWord?.stamp ?: now, generation, false)
        }
    }

    private fun updateCounts(
        counts: MutableMap<PredictionHistoryEntry, Count>, previous: SyncReplica?, local: SyncData,
        now: Stamp, reset: Boolean, resets: Map<Candidate, Reset>,
        insertedHistory: Set<PredictionHistoryEntry>, uploadedHistory: Set<PredictionHistoryEntry>,
    ) {
        val baseline = previous?.counts.orEmpty().associateBy { it.value.key() }
        for (entry in local.history) {
            require(entry.isValid())
            val origin = entry.origin()
            if (resets[origin]?.isPendingDeletion(now) == true) continue
            if (!reset && resets[origin]?.stamp != now && resets[origin]?.stamp != previous?.resets?.get(origin)?.stamp) continue
            val key = entry.key()
            val old = baseline[key]
            if (reset || resets[origin]?.stamp == now || previous == null) {
                // 参加時の比較対象は既存の増分を含めた合計です。
                val shared = counts[key]
                val increase = (entry.count - (shared?.total() ?: 0)).coerceAtLeast(0)
                val base = (shared?.value?.count ?: 0) + increase
                counts[key] = combine(Count(entry.copy(count = base), now), shared)
                continue
            }
            // 送信後に端末側の保存が競合しても、前回確定済みの値から同じ増分を再構成します。
            // 上限で削除されてから再学習した行では、現在の回数すべてが増分です。
            val delta = if (entry in insertedHistory) entry.count else entry.count - (old?.total() ?: 0)
            if (delta <= 0) continue
            // 前回の同期で上限から外れた行は、他端末に残る自端末分から加算を再開します。
            // 前回より新しい自端末の送信結果には、再試行中の増分が既に含まれます。
            val prior = if (old == null && key !in uploadedHistory) counts[key] else old
            val own = ((prior?.increments?.get(now.device) ?: 0).toLong() + delta)
                .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            counts[key] = combine(Count(entry.copy(count = 0), now, mapOf(now.device to own)), counts[key])
        }
    }

    private fun combine(a: Count, b: Count?): Count {
        if (b == null) return a
        val last = if (a.stamp > b.stamp) a else b
        val totals = (a.increments.keys + b.increments.keys).associateWith {
            maxOf(a.increments[it] ?: 0, b.increments[it] ?: 0)
        }
        return Count(last.value.copy(count = maxOf(a.value.count, b.value.count),
            katakana = a.value.katakana || b.value.katakana), last.stamp, totals)
    }
}
