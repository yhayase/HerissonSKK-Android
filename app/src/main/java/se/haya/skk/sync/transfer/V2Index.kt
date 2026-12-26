package se.haya.skk.sync.transfer

import se.haya.skk.core.sync.delta.Acknowledgement
import se.haya.skk.core.sync.delta.DeltaHeader
import se.haya.skk.core.sync.delta.Membership
import se.haya.skk.core.sync.delta.ReplicaState
import se.haya.skk.core.sync.rows.RowEpochs
import se.haya.skk.sync.shared.V2File

internal data class RemoteMember(val id: String, val actor: String, val name: String, val timeMillis: Long)
internal data class RemoteCut(val id: String, val actor: String, val sequence: Long) {
    val rootId get() = id
}
internal data class RemoteAck(val id: String, val ack: Acknowledgement, val timeMillis: Long, val datasetId: String)

internal data class Part(
    val file: V2File, val index: Long, val length: Int, val digest: String, val copies: List<V2File> = emptyList(),
)
internal data class Body(val datasetId: String, val owner: String, val parts: List<Part>, val complete: Boolean = true)

internal sealed interface RemoteBody {
    val id: String
    val epochs: RowEpochs
    val digest: String
    val body: Body
}

internal data class RemoteRoot(
    override val id: String,
    val state: ReplicaState,
    override val epochs: RowEpochs,
    override val digest: String,
    override val body: Body,
) : RemoteBody

internal data class RemoteDelta(
    override val id: String,
    val header: DeltaHeader,
    val timeMillis: Long,
    override val epochs: RowEpochs,
    override val digest: String,
    override val body: Body,
) : RemoteBody {
    val bytes: Long get() = body.parts.sumOf { it.length.toLong() }
}

/** 目録を検査した結果です。本文の検証と作業領域への展開は download で行います。 */
internal data class V2Index(
    val datasetId: String?,
    val members: List<RemoteMember>,
    val cuts: List<RemoteCut>,
    val acks: List<RemoteAck>,
    val roots: List<RemoteRoot>,
    val deltas: List<RemoteDelta>,
    val createdTimes: Map<String, Long> = emptyMap(),
    val files: List<V2File> = emptyList(),
    val referencedOwners: Set<String> = emptySet(),
) {
    val membership: Membership = run {
        var known = Membership(members.mapTo(mutableSetOf()) { it.actor })
        for (root in roots) known = known.merge(root.state.membership)
        for (ack in acks) known = known.merge(ack.ack.state.membership)
        for (cut in cuts) known = known.merge(Membership(setOf(cut.actor), mapOf(cut.actor to cut.sequence)))
        known
    }
}

/** 回収と欠落時の復旧では、対象と区画を共有しない辞書だけを根拠にします。 */
internal fun V2Index.coverage(target: RemoteBody, expected: RemoteRoot? = null): RemoteRoot? = roots.asSequence().filter { root ->
    if (expected != null && root != expected) return@filter false
    val state = root.state
    if (!root.body.complete || root.body.owner == target.body.owner ||
        state.observeMembership(membership) == null || root.epochs.restore < target.epochs.restore ||
        root.epochs.restore == target.epochs.restore && root.epochs.dictionary < target.epochs.dictionary
    ) return@filter false
    when (target) {
        is RemoteRoot -> state.mergeCheckpoint(target.state) == state &&
            (state != target.state || root.digest == target.digest)
        is RemoteDelta -> with(target.header) {
            state.applied.covers(dot) && state.applied.covers(context) && state.clears.covers(clears) &&
                state.clears.entries.all { (actor, n) -> context[actor] < n || clears[actor] >= n }
        }
    }
}.minByOrNull { it.id }
