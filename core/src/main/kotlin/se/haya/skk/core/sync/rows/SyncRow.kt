package se.haya.skk.core.sync.rows

import java.util.Collections
import se.haya.skk.core.sync.checkpoint.CheckpointRow
import se.haya.skk.core.sync.delta.VersionVector

/** 受領した最大の論理時刻より大きな時刻を、端末内の変更に割り当てます。 */
data class RowStamp(val clock: Long = 0, val actor: String = "") : Comparable<RowStamp> {
    init {
        require(if (clock == 0L) actor.isEmpty() else clock > 0 && actor.isNotBlank())
    }

    override fun compareTo(other: RowStamp) = compareValuesBy(this, other, RowStamp::clock, RowStamp::actor)
}

/** 一括変更は確認済みの世代のみ採用します。空の辞書でも、行と別にこの値を保存します。 */
data class RowEpochs(
    val dictionary: RowStamp = RowStamp(),
    val restore: RowStamp = RowStamp(),
    val clears: VersionVector = VersionVector(),
)

/**
 * 端末ごとに最新の順位とそこまでの累計を一つだけ残します。
 * 上限による整理では個々の確定に分解せず、端末の寄与全体をその最終順位で判定します。
 */
internal data class HistoryPart(
    val clock: Long,
    val sequence: Long,
    val base: Int,
    val increments: Int,
    val katakana: Boolean,
) : Comparable<HistoryPart> {
    init {
        require(clock > 0 && sequence >= 0 && base >= 0 && increments >= 0)
        require(base > 0 || increments > 0)
    }

    // 整理後の再学習で累計が小さくなるため、件数より先に順位を比較します。
    override fun compareTo(other: HistoryPart) = compareValuesBy(this, other, HistoryPart::clock,
        HistoryPart::sequence, HistoryPart::increments, HistoryPart::base, HistoryPart::katakana)
}

/** 共有増分で件数を満たした参加時の属性です。参加端末の後続の通常学習では根拠の順位を進めません。 */
internal data class CoveredKatakana(
    val actor: String,
    val support: RowStamp,
    val sequence: Long,
) : Comparable<CoveredKatakana> {
    init {
        require(actor.isNotBlank() && actor != support.actor && support.clock > 0 && sequence >= 0)
    }

    override fun compareTo(other: CoveredKatakana) = compareValuesBy(this, other,
        CoveredKatakana::support, CoveredKatakana::sequence, CoveredKatakana::actor)
}

internal fun Collection<HistoryPart>.incrementTotal() =
    sumOf { it.increments.toLong() }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

internal fun Collection<HistoryPart>.total() =
    (incrementTotal().toLong() + maxOf { it.base }).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

/**
 * record は表示用の合計を持ちます。履歴の基準値と各端末の累計を別に残し、再送や上限到達後も統合できます。
 * reset は最後に観測した個別削除または再登録です。辞書だけの置換では使用・予測履歴に引き継ぎます。
 */
@ConsistentCopyVisibility
data class SyncRow internal constructor(
    val record: CheckpointRow,
    val stamp: RowStamp,
    val epochs: RowEpochs,
    val reset: RowStamp = RowStamp(),
    internal val parts: Map<String, HistoryPart> = emptyMap(),
    internal val coveredKatakana: CoveredKatakana? = null,
) {
    init {
        require(stamp.clock > 0 && reset <= stamp)
        when (record) {
            is CheckpointRow.Versioned -> throw IllegalArgumentException("同期行を入れ子にできません")
            is CheckpointRow.Word -> {
                require(record.generation >= 0)
                require((record.deleted || record.generation > 0) == (reset.clock != 0L))
                if (record.deleted) require(reset == stamp)
            }
            is CheckpointRow.HistoryCutoff -> require(reset.clock == 0L && epochs.dictionary.clock == 0L)
            is CheckpointRow.Setting, is CheckpointRow.Reset -> require(reset.clock == 0L)
            else -> Unit
        }
        if (record is CheckpointRow.History) {
            require(parts[stamp.actor]?.let {
                it.clock == stamp.clock && it.sequence == record.value.lastUsedSequence
            } == true)
            require(parts.all { (id, part) -> RowStamp(part.clock, id) in reset..stamp })
            if (coveredKatakana != null) {
                val rank = coveredKatakana.support
                val source = requireNotNull(parts[rank.actor])
                require(rank >= reset && (source.clock > rank.clock ||
                    source.clock == rank.clock && source.sequence >= coveredKatakana.sequence))
            }
            require(record.value.count == parts.values.total())
            require(record.value.katakana == (coveredKatakana != null || parts.values.any { it.katakana }))
        } else require(parts.isEmpty() && coveredKatakana == null)
    }

    // 件数を持つ端末が一つでも、属性だけが先に整理対象になる行は SQLite の索引に含めます。
    val historyActors: Set<String> get() = Collections.unmodifiableSet(
        if (coveredKatakana == null) parts.keys else parts.keys + coveredKatakana.actor,
    )
    val base: Int get() = parts.values.maxOfOrNull { it.base } ?: 0
    val increments: VersionVector get() = VersionVector(
        parts.filterValues { it.increments > 0 }.mapValues { it.value.increments.toLong() },
    )

    val key: String by lazy { RowMerge.key(record) }
    val originKey: String? by lazy { RowMerge.originKey(record) }
}
