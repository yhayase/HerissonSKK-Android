package se.haya.skk.sync.delta

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import java.io.IOException
import se.haya.skk.core.sync.delta.*
import se.haya.skk.sync.shared.sha256
import se.haya.skk.sync.transfer.*

private const val DAY = 86_400_000L
internal const val HEARTBEAT_INTERVAL = 7 * DAY
private const val MAX_BODIES = 4
private const val MAX_ACKS = 4

internal class DeltaClock(
    val now: () -> Long = System::currentTimeMillis,
    val elapsed: () -> Long = SystemClock::elapsedRealtime,
    val boot: (Context) -> Int = { Settings.Global.getInt(it.contentResolver, Settings.Global.BOOT_COUNT, -1) },
)

internal fun V2Index.needsCheckpoint(state: ReplicaState, now: Long): Boolean {
    if (roots.isEmpty()) return true
    val common = roots.firstOrNull { root -> roots.all { root.state.applied.covers(it.state.applied) } }
        ?: return true
    // 除外後の差分は保全しますが、件数・容量・経過日数の判定には含めません。
    val accepted = deltas.distinctBy { it.header.dot }.filter { state.applied.covers(it.header.dot) }
    val suffix = accepted.filterNot { common.state.applied.covers(it.header.dot) }
    return suffix.size >= 32 || suffix.sumOf { it.bytes } >= 4L * 1024 * 1024 ||
        suffix.any { now - it.timeMillis >= 7 * DAY } ||
        roots.none { it.state.membership == state.membership && it.state.applied.covers(common.state.applied) } &&
        (state.membership.cuts.isNotEmpty() || accepted.any { now - it.timeMillis >= 7 * DAY })
}

/** 端末の連番と別に、送信を確認した受領位置、検証した不変の目録、ファイル別の猶予を保存します。 */
internal class DeltaMaintenance(
    private val context: Context, dataset: String, actor: String, private val clock: DeltaClock,
) {
    private val key = "$dataset:$actor".toByteArray().sha256()
    private val prefs = context.getSharedPreferences("delta-$key", Context.MODE_PRIVATE)
    private val verified = prefs.getStringSet("verified", null).orEmpty().toMutableSet()

    private fun SharedPreferences.Editor.save() {
        if (!commit()) throw IOException("同期の回収記録を保存できません")
    }

    fun remember(root: RemoteRoot) {
        verified.add(root.identity())
    }

    private fun checked(root: RemoteRoot) = root.identity() in verified

    private fun position(state: ReplicaState) =
        state.applied.entries.toSortedMap().entries.joinToString(",") { "${it.key}:${it.value}" }

    fun acknowledged(state: ReplicaState, cutoff: Long) = prefs.getString("ack", null) == position(state) &&
        prefs.getLong("ackTime", -1L) > cutoff

    fun saveAck(state: ReplicaState, time: Long) =
        prefs.edit().putString("ack", position(state)).putLong("ackTime", time).save()

    // 端末が再起動しても前回までに測れた時間は維持します。起動番号が不明なら経過を加算しません。
    private fun measure(eligible: Set<String>): Map<String, Long> {
        val boot = clock.boot(context)
        val now = clock.elapsed()
        val previous = prefs.getLong("elapsed", now)
        val step = if (boot >= 0 && boot == prefs.getInt("boot", -1) && now >= previous) now - previous else 0L
        val edit = prefs.edit().putInt("boot", boot).putLong("elapsed", now)
        for (key in prefs.all.keys) if (key.startsWith("gc:") && key !in eligible) edit.remove(key)
        val times = eligible.associateWith { key ->
            val time = if (prefs.contains(key)) prefs.getLong(key, 0) + step.coerceAtMost(DAY) else 0L
            time.coerceAtMost(DAY).also { edit.putLong(key, it) }
        }
        edit.save()
        return times
    }

    fun resetGrace() {
        measure(emptySet())
    }

    // 欠番で同期を保留する場合も、新しい参加者の未受領が判明した分だけ猶予を取り消します。
    fun observe(index: V2Index, known: Membership, activeAdded: Boolean = false) {
        val edit = prefs.edit()
        val protected = prefs.getStringSet("protected", null).orEmpty()
        val cuts = index.cuts.map { it.rootId }
        if (!protected.containsAll(cuts)) edit.putStringSet("protected", protected + cuts)
        val acks = index.acks.groupBy { it.ack.actor }
        // 新しい参加者が増えた時、一覧にないファイルはその端末の受領を照合できません。
        val hidden = if (activeAdded) prefs.all.keys.filterTo(mutableSetOf()) { it.startsWith("gc:") } else null
        for (target in index.roots + index.deltas) {
            val key = "gc:${target.identity()}"
            hidden?.remove(key)
            if (!prefs.contains(key)) continue
            if (known.active.any { actor ->
                    acks[actor].orEmpty().none { ack ->
                        val applied = ack.ack.state.applied
                        when (target) {
                            is RemoteDelta -> applied.covers(target.header.dot)
                            is RemoteRoot -> applied.covers(target.state.applied)
                        }
                    }
                }) edit.remove(key)
        }
        hidden?.forEach { edit.remove(it) }
        edit.save()
    }

    fun collect(
        index: V2Index, state: ReplicaState, transfer: V2Transfer, checkCommitted: (V2Index) -> Unit,
    ) {
        val ids = index.roots.mapTo(mutableSetOf()) { it.identity() }
        verified.retainAll(ids)
        // 新規参加時は最新の辞書と不足差分だけを取得します。古い辞書の全件照合は回収の時に行います。
        val pending = ids - verified
        val later = prefs.getStringSet("pending", null).orEmpty()
        val elapsed = clock.elapsed()
        val boot = clock.boot(context)
        val same = later == pending && boot >= 0 && boot == prefs.getInt("pendingBoot", -1)
        if (pending.isNotEmpty() && same && elapsed - prefs.getLong("pendingStart", elapsed) >= DAY) {
            for (root in index.roots.filterNot(::checked)) {
                transfer.download(root)
                remember(root)
            }
        }
        val save = prefs.edit().putStringSet("verified", verified.toSet()).putStringSet("pending", ids - verified)
        if (!same) save.putLong("pendingStart", elapsed).putInt("pendingBoot", boot)
        save.save()
        if (ids != verified) return
        val plan = CheckpointPlan(state.membership, index.roots.map { VerifiedCheckpoint(it.id, it.state, it.digest) },
            index.acks.map { it.ack })
        if (plan.blocked || state.membership.cuts.any { (actor, n) ->
                index.cuts.none { it.actor == actor && it.sequence == n }
            }) {
            resetGrace()
            return
        }

        val protected = prefs.getStringSet("protected", null).orEmpty() + index.cuts.map { it.rootId }
        val eligible = (index.roots + index.deltas).filter { body ->
            when (body) {
                is RemoteRoot -> body.id !in protected && plan.checkpointCoveredAndAcknowledged(body.id)
                is RemoteDelta -> plan.coveredAndAcknowledged(body.header.dot)
            }
        }.associateBy { "gc:${it.identity()}" }
        val times = measure(eligible.keys)
        val due = eligible.filter { (key, target) ->
            when (target) {
                is RemoteRoot -> plan.canDeleteCheckpoint(target.id, times.getValue(key))
                is RemoteDelta -> plan.canDeleteDelta(target.header.dot, times.getValue(key))
            }
        }.values.take(MAX_BODIES)
        var expected = index
        fun recheck(current: V2Index) {
            checkCommitted(current)
            if (!expected.sameFiles(current)) retryDelta()
        }
        transfer.resumeCleanup(index, ::recheck)
        if (due.isNotEmpty()) {
            // 保存する辞書の全区画を再検査します。削除する対象の検査は delete が行います。
            val keep = index.roots.single { it.id == plan.roots.single().id }
            transfer.collect(keep, due) { target, current ->
                recheck(current)
                expected = expected.copy(roots = expected.roots.filterNot { it.id == target.id },
                    deltas = expected.deltas.filterNot { it.id == target.id })
            }
        }
        for (old in index.obsoleteAcks().take(MAX_ACKS)) {
            transfer.delete(old, ::recheck)
            expected = expected.copy(acks = expected.acks - old)
        }
    }
}

private fun V2Index.sameFiles(other: V2Index) =
    datasetId == other.datasetId && members.toSet() == other.members.toSet() && cuts.toSet() == other.cuts.toSet() &&
    acks.toSet() == other.acks.toSet() && roots.toSet() == other.roots.toSet() && deltas.toSet() == other.deltas.toSet()

private fun V2Index.obsoleteAcks() = acks.groupBy { it.ack.actor }.values.flatMap { records ->
    records.filter { old ->
        records.any { newer ->
            val a = old.ack.state
            val b = newer.ack.state
            b.applied.covers(a.applied) && b.clears.covers(a.clears) && b.membership.merge(a.membership) == b.membership &&
                (a != b || newer.timeMillis > old.timeMillis || newer.timeMillis == old.timeMillis && newer.id < old.id)
        }
    }
}
