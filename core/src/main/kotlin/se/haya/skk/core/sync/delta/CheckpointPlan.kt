package se.haya.skk.core.sync.delta

import java.util.Collections
import java.util.TreeSet

private const val DAY_MILLIS = 86_400_000L

/** 推奨表示専用です。連絡の途絶だけでは参加者を減らしません。 */
fun recommendRemoval(inactiveMillis: Long?) = inactiveMillis != null && inactiveMillis >= 90 * DAY_MILLIS

/** 全区画を検証済みの独立した辞書です。id は実ファイル ID、stateDigest は正規化した論理状態の要約です。 */
data class VerifiedCheckpoint(val id: String, val state: ReplicaState, val stateDigest: String) {
    init { require(id.isNotBlank() && stateDigest.isNotBlank()) }

    internal fun supersedes(other: VerifiedCheckpoint): Boolean {
        if (state == other.state) return stateDigest == other.stateDigest && id < other.id
        return state.applied.covers(other.state.applied) && state.clears.covers(other.state.clears) &&
            state.membership.merge(other.state.membership) == state.membership
    }
}

/**
 * 削除時には全ページの走査と検証を終え、競合や保留中の参照がないことも確認します。
 * 対象と無関係な一時的な保留ではファイルごとの猶予をリセットしません。
 * known は過去の走査を含む永続的な参加記録です。今回の一覧で上書きしません。
 */
class CheckpointPlan(
    known: Membership,
    checkpoints: Collection<VerifiedCheckpoint>,
    acknowledgements: Collection<Acknowledgement>,
) {
    private val verified = checkpoints.toSet()
    private val acks = acknowledgements.toSet()
    private val members = (verified.map { it.state.membership } + acks.map { it.state.membership })
        .fold(known, Membership::merge)
    private val blocked = verified.distinctBy { it.id }.size != verified.size ||
        verified.groupBy { it.state }.values.any { copies ->
            copies.any { it.stateDigest != copies.first().stateDigest }
        } || hasInconsistentPositions()

    /** 後の消去で上書きされた古い消去も、当時の受領通知同士の照合に使います。 */
    private fun hasInconsistentPositions(): Boolean {
        val states = verified.map { it.state } + acks.filter { it.actor in members.active }.map { it.state }
        val clears = mutableMapOf<String, TreeSet<Long>>()
        for (state in states) {
            if (!members.permits(state.applied)) return true
            for ((actor, sequence) in state.clears.entries) {
                clears.getOrPut(actor) { TreeSet() }.add(sequence)
            }
        }
        return states.any { state ->
            state.applied.entries.any { (actor, applied) ->
                val latest = clears[actor]?.floor(applied) ?: 0L
                state.clears[actor] < latest
            }
        }
    }

    val roots: Set<VerifiedCheckpoint> = Collections.unmodifiableSet(
        if (blocked) verified else verified.filterTo(mutableSetOf()) { candidate ->
            verified.none { it.supersedes(candidate) }
        },
    )

    private val common = roots.singleOrNull()?.state?.takeIf { state ->
        !blocked && members.active.isNotEmpty() && state.membership == members &&
            members.cuts.all { (actor, n) -> state.applied[actor] == n }
    }

    private fun everyoneCovers(position: VersionVector) = members.active.all { actor ->
        acks.any { ack -> ack.actor == actor && ack.state.applied.covers(position) }
    }

    fun coveredAndAcknowledged(dot: Dot) = common?.applied?.covers(dot) == true &&
        everyoneCovers(VersionVector(mapOf(dot.actor to dot.sequence)))

    /** eligibleMillis は回収条件を連続して満たした期間です。時刻の変更で進めません。 */
    fun canDeleteDelta(dot: Dot, eligibleMillis: Long) =
        eligibleMillis >= DAY_MILLIS && coveredAndAcknowledged(dot)

    /** 全端末が回収対象の位置まで受領していれば、保存する辞書が進んでも猶予を継続できます。 */
    fun checkpointCoveredAndAcknowledged(id: String) = common != null && verified.any { target ->
        target.id == id && target !in roots && everyoneCovers(target.state.applied)
    }

    fun canDeleteCheckpoint(id: String, eligibleMillis: Long) =
        eligibleMillis >= DAY_MILLIS && checkpointCoveredAndAcknowledged(id)
}
