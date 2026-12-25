package se.haya.skk.core.sync.rows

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
 * record は表示用の合計を持ちます。履歴の基準値と各端末の累計を別に残し、再送や上限到達後も統合できます。
 * reset は最後に観測した個別削除または再登録です。辞書だけの置換では使用・予測履歴に引き継ぎます。
 */
@ConsistentCopyVisibility
data class SyncRow internal constructor(
    val record: CheckpointRow,
    val stamp: RowStamp,
    val epochs: RowEpochs,
    val reset: RowStamp = RowStamp(),
    val base: Int = 0,
    val increments: VersionVector = VersionVector(),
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
            is CheckpointRow.Setting, is CheckpointRow.Reset -> require(reset.clock == 0L)
            else -> Unit
        }
        if (record is CheckpointRow.History) {
            require(base >= 0 && increments.entries.values.all { it <= Int.MAX_VALUE })
            require(record.value.count == total(base, increments))
        } else require(base == 0 && increments.entries.isEmpty())
    }

    val key: String by lazy { RowMerge.key(record) }
    val originKey: String? by lazy { RowMerge.originKey(record) }
}

internal fun total(base: Int, increments: VersionVector): Int =
    increments.entries.values.fold(base.toLong()) { sum, n -> (sum + n).coerceAtMost(Int.MAX_VALUE.toLong()) }.toInt()
