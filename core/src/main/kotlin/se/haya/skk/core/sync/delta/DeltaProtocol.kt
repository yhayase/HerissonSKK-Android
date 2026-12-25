package se.haya.skk.core.sync.delta

import java.util.Collections

/** actor は端末名でなく、インストールごとに発行する参加 ID です。 */
data class Dot(val actor: String, val sequence: Long) {
    init { require(actor.isNotBlank() && sequence > 0) }
}

/** 0 は未受領を表し、省略します。封印済みの差分を外部の変更から保護します。 */
class VersionVector(entries: Map<String, Long> = emptyMap()) {
    val entries: Map<String, Long> = Collections.unmodifiableMap(entries.toMap())

    init { require(this.entries.all { (actor, n) -> actor.isNotBlank() && n > 0 }) }

    operator fun get(actor: String) = entries[actor] ?: 0L
    fun covers(dot: Dot) = this[dot.actor] >= dot.sequence
    fun covers(other: VersionVector) = other.entries.all { (actor, n) -> this[actor] >= n }

    fun merge(other: VersionVector) = VersionVector(
        entries + other.entries.mapValues { (actor, n) -> maxOf(this[actor], n) },
    )

    fun advance(dot: Dot): VersionVector {
        require(this[dot.actor] == dot.sequence - 1)
        return VersionVector(entries + (dot.actor to dot.sequence))
    }

    override fun equals(other: Any?) = other is VersionVector && entries == other.entries
    override fun hashCode() = entries.hashCode()
}

/** 除外は取り消しません。同じ ID に複数の境界があれば、最も厳しい境界を守ります。 */
class Membership(joined: Set<String>, cuts: Map<String, Long> = emptyMap()) {
    val joined: Set<String> = Collections.unmodifiableSet(joined.toSet())
    val cuts: Map<String, Long> = Collections.unmodifiableMap(cuts.toMap())
    val active: Set<String> = Collections.unmodifiableSet(this.joined - this.cuts.keys)

    init {
        require(this.joined.none { it.isBlank() })
        require(this.cuts.all { (actor, n) -> actor in this.joined && n >= 0 })
    }

    fun merge(other: Membership) = Membership(
        joined + other.joined,
        cuts + other.cuts.mapValues { (actor, n) -> minOf(cuts[actor] ?: n, n) },
    )

    internal fun permits(vector: VersionVector) = cuts.all { (actor, n) -> vector[actor] <= n }

    override fun equals(other: Any?) = other is Membership && joined == other.joined && cuts == other.cuts
    override fun hashCode() = 31 * joined.hashCode() + cuts.hashCode()
}

/** context は作成直前の適用位置、clears はこの差分自体の予測消去も含む位置です。 */
data class DeltaHeader(val dot: Dot, val context: VersionVector, val clears: VersionVector) {
    init { require(context.advance(dot).covers(clears)) }
}

sealed interface Receipt {
    data class Apply(val state: ReplicaState, val keepLearning: Boolean) : Receipt
    data object Duplicate : Receipt
    data object Missing : Receipt
    data object Fenced : Receipt
    data object Conflict : Receipt
}

data class ReplicaState(
    val membership: Membership,
    val applied: VersionVector = VersionVector(),
    val clears: VersionVector = VersionVector(),
) {
    init {
        require(membership.joined.containsAll(applied.entries.keys))
        require(membership.permits(applied) && applied.covers(clears))
    }

    /** 同じトランザクション内で本文と連番を保存し、再送時は保存済みのバイト列を使います。 */
    fun next(actor: String, clear: Boolean = false): DeltaHeader {
        require(actor in membership.active)
        val dot = Dot(actor, Math.addExact(applied[actor], 1L))
        val epoch = if (clear) clears.merge(VersionVector(mapOf(actor to dot.sequence))) else clears
        return DeltaHeader(dot, applied, epoch)
    }

    fun keepLearning(epoch: VersionVector) = epoch == clears

    /** 既知の消去を含む位置まで受領済みなら、その消去も必ず記録済みです。 */
    private fun consistent(position: VersionVector, epoch: VersionVector) =
        clears.entries.all { (actor, n) -> position[actor] < n || epoch[actor] >= n }

    fun decide(header: DeltaHeader, digest: String, knownDigest: String? = null): Receipt {
        require(digest.isNotBlank())
        val (dot, context, epoch) = header
        if (!membership.permits(context) || dot.sequence > (membership.cuts[dot.actor] ?: Long.MAX_VALUE)) {
            return Receipt.Fenced
        }
        if (knownDigest != null && digest != knownDigest) return Receipt.Conflict
        if (applied.covers(dot)) return Receipt.Duplicate
        if (dot.actor !in membership.joined || !applied.covers(context)) return Receipt.Missing
        if (!consistent(context, epoch) || epoch.entries.any { (actor, n) ->
                n > clears[actor] && !(actor == dot.actor && n == dot.sequence)
            }) return Receipt.Conflict
        val after = copy(applied = applied.advance(dot), clears = clears.merge(epoch))
        return Receipt.Apply(after, after.keepLearning(epoch))
    }

    /** 新しい除外記録が適用済みの変更と衝突する場合、記録を別途保持して同期を止めます。 */
    fun observeMembership(observed: Membership): ReplicaState? {
        val members = membership.merge(observed)
        return if (members.permits(applied)) copy(membership = members) else null
    }

    /** 本文の統合前に検査します。null の場合は双方を保全し、位置だけを切り詰めません。 */
    fun mergeCheckpoint(other: ReplicaState): ReplicaState? {
        val members = membership.merge(other.membership)
        val coverage = applied.merge(other.applied)
        if (!members.permits(coverage) || !consistent(other.applied, other.clears) ||
            !other.consistent(applied, clears)) return null
        return ReplicaState(members, coverage, clears.merge(other.clears))
    }
}

/** 本文・適用位置・照合用ダイジェストを一緒に確定する SQLite トランザクションです。 */
interface DeltaTransaction<P> {
    val state: ReplicaState
    fun retainedDigest(dot: Dot): String?
    fun apply(header: DeltaHeader, digest: String, payload: P, result: Receipt.Apply)
}

interface DeltaStore<P> {
    val actor: String
    fun transaction(block: DeltaTransaction<P>.() -> Receipt): Receipt

    /** 設定の反映待ちや競合による停止中は null を返します。 */
    fun committedState(): ReplicaState?
}

fun <P> DeltaStore<P>.receive(header: DeltaHeader, digest: String, payload: P): Receipt = transaction {
    if (actor !in state.membership.active) return@transaction Receipt.Fenced
    val result = state.decide(header, digest, retainedDigest(header.dot))
    if (result is Receipt.Apply) apply(header, digest, payload, result)
    result
}

data class Acknowledgement(val actor: String, val state: ReplicaState) {
    init { require(actor in state.membership.active) }
}

fun DeltaStore<*>.acknowledgement(): Acknowledgement? =
    committedState()?.takeIf { actor in it.membership.active }?.let { Acknowledgement(actor, it) }
