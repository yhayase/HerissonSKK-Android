package se.haya.skk.sync.delta

import java.io.IOException
import se.haya.skk.core.sync.delta.*
import se.haya.skk.core.sync.rows.DeltaDigest
import se.haya.skk.sync.SyncConflictException
import se.haya.skk.sync.shared.sha256
import se.haya.skk.sync.transfer.*

internal fun retryDelta(): Nothing = throw IOException("共有辞書の一覧と適用位置を再確認します")

internal fun requireAgreement(condition: Boolean) {
    if (!condition) throw SyncConflictException()
}

internal data class DeltaMember(
    val actor: String, val name: String, val lastContact: Long?, val recommendRemoval: Boolean, val removed: Boolean,
)

internal fun V2Index.devices(now: Long, known: Membership = membership): List<DeltaMember> {
    val names = members.sortedBy { createdTimes[it.id] }.associateBy { it.actor }
    val contacts = mutableMapOf<String, Long>()
    val unknown = mutableSetOf<String>()
    // 送信端末の時計はずれるため、Drive が返した作成時刻だけを使います。
    fun contact(actor: String, id: String) {
        val time = createdTimes[id]
        if (time == null) unknown.add(actor) else contacts[actor] = maxOf(contacts[actor] ?: 0, time)
    }
    members.forEach { contact(it.actor, it.id) }
    deltas.forEach { contact(it.header.dot.actor, it.id) }
    acks.forEach { contact(it.ack.actor, it.id) }
    return known.joined.sorted().map { actor ->
        val last = contacts[actor]?.takeUnless { actor in unknown }
        val removed = actor in known.cuts
        DeltaMember(actor, names[actor]?.name ?: actor, last, !removed && recommendRemoval(last?.let { now - it }), removed)
    }
}

// 目録の論理照合値だけでなく、ヘッダーと区画の物理的な参照先も検査済みの組に固定します。
internal fun RemoteBody.identity(): String {
    val metadata = when (this) {
        is RemoteRoot -> DeltaDigest.checkpoint(state, epochs)
        is RemoteDelta -> DeltaDigest.delta(header, epochs)
    }
    return "$id:${body.datasetId}:${body.owner}:${body.indexDigest().toHexString()}:${metadata.finish()}:$digest"
        .toByteArray().sha256()
}

internal fun V2Index.confirmationDigest() = buildString {
    appendLine(datasetId.orEmpty())
    (roots + deltas).map { it.identity() }.sorted().forEach { appendLine(it) }
    members.sortedBy { it.id }.forEach { appendLine("${it.id}:${it.actor}:${it.name.toByteArray().sha256()}") }
    cuts.sortedBy { it.id }.forEach { appendLine("${it.id}:${it.actor}:${it.sequence}:${it.rootId}") }
}.toByteArray().sha256()

// 受領通知や差分に現れただけの ID を、新しい参加者として取り込みません。
internal fun V2Index.checkMembers(known: Membership?) {
    val joined = known?.joined.orEmpty() + members.map { it.actor } + roots.flatMap { it.state.membership.joined }
    if (!joined.containsAll(membership.joined)) retryDelta()
}

/** 本文を取得する前に、全端末の欠番と除外境界を照合します。 */
internal class DeltaInput(index: V2Index, local: ReplicaState?) {
    private val membership = local?.membership?.merge(index.membership) ?: index.membership
    private val start = local?.observeMembership(membership) ?: ReplicaState(membership)
    val roots: List<RemoteRoot>
    val suffix: List<RemoteDelta>
    val maintenanceBlocked: Boolean
    val result: ReplicaState

    init {
        index.checkMembers(local?.membership)
        requireAgreement(local == null || local.observeMembership(membership) != null)
        val available = index.roots.filter { it.state.observeMembership(membership) != null }
        if (available.isEmpty() && index.roots.isNotEmpty()) throw SyncConflictException()
        // 同じ変更を含む辞書は一度だけ読み、どちらも他方を含まない場合だけ両方を統合します。
        val maximal = available.sortedBy { it.id }.distinctBy { it.state.applied }.filter { candidate ->
            available.none { it.state.applied != candidate.state.applied && it.state.applied.covers(candidate.state.applied) }
        }
        var after = start
        for (root in available) after = after.mergeCheckpoint(root.state) ?: throw SyncConflictException()
        roots = maximal.filter { local == null || !start.applied.covers(it.state.applied) }
        val pending = index.deltas.distinctBy { it.header.dot }.sortedBy { it.header.dot.sequence }.toCollection(java.util.LinkedList())
        val needed = mutableListOf<RemoteDelta>()
        var blocked = available.size != index.roots.size
        while (pending.isNotEmpty()) {
            val size = pending.size
            val iterator = pending.iterator()
            while (iterator.hasNext()) {
                val delta = iterator.next()
                when (val receipt = after.decide(delta.header, delta.digest)) {
                    Receipt.Conflict -> throw SyncConflictException()
                    Receipt.Fenced -> {
                        // 発行元自身の境界を超えた差分は単独で退けられます。
                        // 他端末の有効な連番に除外分が混ざった場合は、統合と回収を保留します。
                        val dot = delta.header.dot
                        if (dot.sequence <= (membership.cuts[dot.actor] ?: Long.MAX_VALUE)) blocked = true
                    }
                    Receipt.Missing -> continue
                    Receipt.Duplicate -> Unit
                    is Receipt.Apply -> {
                        after = receipt.state
                        needed.add(delta)
                    }
                }
                iterator.remove()
            }
            if (pending.size == size) retryDelta()
        }
        for (record in index.acks) {
            val ack = record.ack
            if (ack.actor !in membership.active) continue
            if (ack.state.observeMembership(membership) == null) {
                blocked = true
                continue
            }
            if (!after.applied.covers(ack.state.applied)) retryDelta()
        }
        if (membership.cuts.any { (actor, n) -> after.applied[actor] < n }) retryDelta()
        result = after
        suffix = needed
        maintenanceBlocked = blocked
    }
}
