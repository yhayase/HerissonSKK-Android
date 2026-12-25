package se.haya.skk.sync.delta

import android.content.Context
import se.haya.skk.core.sync.delta.*
import se.haya.skk.dictionary.DeltaJoin
import se.haya.skk.dictionary.DeltaPreview
import se.haya.skk.dictionary.SQLiteDeltaStore
import se.haya.skk.sync.SyncConflictException
import se.haya.skk.sync.SyncScheduler
import se.haya.skk.sync.transfer.*

internal data class DeltaSetup(
    val datasetId: String?, val local: DeltaPreview, val shared: DeltaPreview?,
    val remoteDigest: String, val members: List<DeltaMember>,
)

/** 一回の同期は辞書の同期ゲート内で行います。通信中に入力の保存を待たせません。 */
internal class DeltaCoordinator(
    private val context: Context,
    private val store: SQLiteDeltaStore,
    private val transfer: V2Transfer,
    private val settingsGeneration: () -> Long,
    private val readSettings: () -> Map<String, String>,
    private val applySettings: (Map<String, String>, Map<String, String>) -> Unit,
    private val checkBinding: () -> Unit,
    private val clock: DeltaClock = DeltaClock(),
) {
    private val actor get() = store.actor

    fun preview(expectedDatasetId: String? = null, allowPartial: Boolean = false): DeltaSetup {
        val index = transfer.scan(expectedDatasetId, allowPartial)
        if (!allowPartial && expectedDatasetId != null && index.datasetId == null) retryDelta()
        val shared = index.datasetId?.takeIf { index.roots.isNotEmpty() }?.let {
            val token = aggregate(index, null)
            store.stagedPreview(token, store.previewEpochs(token))
        }
        val local = store.localPreview(readSettings())
        if (shared != null) requireAgreement(shared.revision == local.revision)
        return DeltaSetup(index.datasetId, local, shared, index.confirmationDigest(), index.devices(clock.now()))
    }

    fun confirmationDigest(expectedDatasetId: String? = null, allowPartial: Boolean = false) =
        transfer.scan(expectedDatasetId, allowPartial).confirmationDigest()

    fun members(datasetId: String): List<DeltaMember> {
        val index = transfer.scan(datasetId)
        rememberParticipants(index)
        val listed = index.copy(acks = emptyList()).membership
        val known = store.displayMembership()?.merge(listed) ?: listed
        return index.devices(clock.now(), known)
    }

    fun validate(datasetId: String) {
        val index = transfer.scan(datasetId)
        requireAgreement(rememberParticipants(index))
        if (index.roots.isEmpty()) retryDelta()
        val input = DeltaInput(index, store.state())
        requireAgreement(actor in input.result.membership.active)
        input.roots.forEach { transfer.download(it) }
        input.suffix.forEach { transfer.download(it) }
    }

    private fun replay() {
        checkBinding()
        store.replaySettings(applySettings)
    }

    private fun consume(
        input: DeltaInput, maintenance: DeltaMaintenance?, preview: String? = null,
    ) {
        for (root in input.roots) {
            val token = store.beginStage()
            transfer.download(root) { store.stage(token, it) }
            maintenance?.remember(root)
            if (preview != null) {
                requireAgreement(store.mergeCheckpoint(preview, token, root.state, root.epochs))
            } else {
                checkBinding()
                requireAgreement(store.checkpoint(token, root.state, root.epochs, readSettings()))
                replay()
            }
        }
        for (delta in input.suffix) {
            val token = store.beginStage()
            transfer.download(delta) { store.stage(token, it) }
            val receipt = if (preview != null) {
                store.mergeDelta(preview, token, delta.header, delta.epochs, delta.digest)
            } else {
                checkBinding()
                store.receive(token, delta.header, delta.epochs, delta.digest, readSettings())
            }
            when (receipt) {
                is Receipt.Apply, Receipt.Duplicate -> if (preview == null) replay()
                Receipt.Missing -> retryDelta()
                else -> throw SyncConflictException()
            }
        }
    }

    private fun aggregate(index: V2Index, maintenance: DeltaMaintenance?): String {
        val input = DeltaInput(index, null)
        val token = store.beginPreview(index.membership)
        consume(input, maintenance, token)
        requireAgreement(store.previewState(token) == input.result)
        return token
    }

    private fun join(
        index: V2Index, maintenance: DeltaMaintenance, request: DeltaJoin,
        confirmedSettings: String?, confirmedRemote: String?,
    ) {
        // 保存済みの参加 ID を別の SQLite 辞書に再利用すると、同じ連番を再発行してしまいます。
        requireAgreement(actor !in index.membership.joined)
        val token = aggregate(index, maintenance)
        val generation = if (request.takeShared) settingsGeneration() else null
        val settings = readSettings()
        if (request.takeShared) {
            requireAgreement(index.roots.isNotEmpty() && confirmedRemote == index.confirmationDigest() &&
                confirmedSettings == SyncScheduler.settingsDigest(settings) && confirmedRemote == confirmationDigest())
        }
        checkBinding()
        requireAgreement(store.checkpoint(token, store.previewState(token), store.previewEpochs(token), settings,
            request.copy(settingsGeneration = generation)))
        replay()
    }

    // 未知の ID の照合で同期を保留する場合も、参加記録と既知の除外境界を先に保存します。
    // 受領通知だけに現れた ID は参加者に加えません。
    private fun rememberParticipants(index: V2Index): Boolean {
        val known = store.state()?.membership ?: return true
        val confirmed = known.joined + index.members.map { it.actor } + index.cuts.map { it.actor }
        val observed = known.merge(Membership(confirmed, index.membership.cuts.filterKeys { it in confirmed }))
        if (observed == known) return true
        return persistMembership(index, known, observed)
    }

    private fun persistMembership(index: V2Index, known: Membership, observed: Membership): Boolean {
        checkBinding()
        if (observed != known) {
            // 参加記録の確定直後に終了しても、参加前の猶予で回収しないようにします。
            DeltaMaintenance(context, checkNotNull(index.datasetId), actor, clock).observe(
                index, observed, activeAdded = !known.active.containsAll(observed.active),
            )
        }
        return store.observe(observed)
    }

    private fun observe(index: V2Index) {
        checkBinding()
        requireAgreement(rememberParticipants(index))
        val known = checkNotNull(store.state()).membership
        index.checkMembers(known)
        requireAgreement(persistMembership(index, known, known.merge(index.membership)))
    }

    private fun catchUp(index: V2Index, maintenance: DeltaMaintenance): Boolean {
        observe(index)
        replay()
        val state = checkNotNull(store.state())
        maintenance.observe(index, state.membership)
        val input = DeltaInput(index, state)
        requireAgreement(input.result.applied[actor] == state.applied[actor])
        for (delta in index.deltas) {
            if (state.applied.covers(delta.header.dot)) {
                store.knownDigest(delta.header.dot)?.let { requireAgreement(it == delta.digest) }
            }
        }
        // 送信応答だけ失った登録は公開済みです。全置換を取り込む前に再登録の対象から外します。
        while (true) {
            val frozen = store.frozen() ?: break
            val found = index.deltas.firstOrNull { it.header.dot == frozen.header.dot } ?: break
            requireAgreement(found.digest == frozen.digest && found.header == frozen.header && found.epochs == frozen.epochs)
            transfer.download(found)
            checkBinding()
            store.published(frozen.digest)
        }
        consume(input, maintenance)
        return input.maintenanceBlocked
    }

    private fun publisher(creating: Boolean, committed: ReplicaState? = null) = transfer.guarded { latest ->
        if (!creating && latest.roots.isEmpty()) retryDelta()
        val current = checkNotNull(store.state())
        observe(latest)
        val input = DeltaInput(latest, current)
        if (input.result != current || committed != null && store.committedState() != committed) retryDelta()
    }

    private fun publishChanges(datasetId: String, writer: V2Transfer): Map<String, String> {
        // 既存の再送待ちを空にした時だけ追加で一度封印します。通信中の連続入力は次回に回します。
        val retrying = store.frozen() != null
        var settings = readSettings()
        store.freeze(settings)
        drain(datasetId, writer)
        if (retrying) {
            settings = readSettings()
            store.freeze(settings)
            drain(datasetId, writer)
        }
        return settings
    }

    private fun drain(datasetId: String, writer: V2Transfer) {
        while (true) {
            val frozen = store.frozen() ?: break
            checkBinding()
            store.beginPublication(frozen.digest)
            writer.publishDelta(datasetId, frozen.header, frozen.epochs, frozen.digest, clock.now(), store::frozenPage)
            checkBinding()
            store.published(frozen.digest)
        }
    }

    fun sync(
        datasetId: String, name: String, join: DeltaJoin? = null, confirmedSettings: String? = null,
        confirmedRemote: String? = null, creating: Boolean = false,
    ): Map<String, String> {
        val maintenance = DeltaMaintenance(context, datasetId, actor, clock)
        try {
            checkBinding()
            val index = transfer.scan(datasetId, allowPartial = creating)
            if (!creating && index.roots.isEmpty()) retryDelta()
            val blocked = if (store.state() == null) {
                if (join == null) throw SyncConflictException()
                join(index, maintenance, join, confirmedSettings, confirmedRemote)
                DeltaInput(index, null).maintenanceBlocked
            } else catchUp(index, maintenance)
            val writer = publisher(creating && index.roots.isEmpty())
            if (index.members.none { it.actor == actor && it.name == name }) {
                writer.member(datasetId, actor, name, clock.now())
            }
            val settings = publishChanges(datasetId, writer)
            val state = store.committedState() ?: retryDelta()
            val committed = publisher(creating && index.roots.isEmpty(), state)
            var latest = transfer.scan(datasetId, allowPartial = creating)
            observe(latest)
            val current = DeltaInput(latest, state)
            if (current.result != state) retryDelta()
            if (!blocked && !current.maintenanceBlocked && latest.needsCheckpoint(state, clock.now())) {
                val root = committed.publishRoot(datasetId, state, store.epochs(), store::checkpointPage)
                maintenance.remember(root)
                latest = transfer.scan(datasetId)
                observe(latest)
            }
            if (latest.roots.isEmpty()) retryDelta()
            val now = clock.now()
            val cutoff = now - HEARTBEAT_INTERVAL
            if (!maintenance.acknowledged(state, cutoff)) {
                // 位置が同じでも、7日間連絡がなければ確定済みの位置で生存を知らせます。
                val contact = latest.acks.filter { it.ack.actor == actor && it.ack.state.applied == state.applied }
                    .maxByOrNull { it.timeMillis }
                val sent = contact?.takeIf { it.timeMillis > cutoff } ?: run {
                    committed.ack(datasetId, Acknowledgement(actor, state), now, cutoff).also {
                        latest = transfer.scan(datasetId)
                    }
                }
                maintenance.saveAck(state, sent.timeMillis)
            }
            observe(latest)
            val final = DeltaInput(latest, state)
            if (final.result != state) retryDelta()
            if (blocked || current.maintenanceBlocked || final.maintenanceBlocked) maintenance.resetGrace()
            else maintenance.collect(latest, state, transfer) {
                observe(it)
                maintenance.observe(it, checkNotNull(store.state()).membership)
                if (store.committedState() != state) retryDelta()
            }
            return settings
        } catch (error: SyncConflictException) {
            maintenance.resetGrace()
            throw error
        }
    }

    fun remove(datasetId: String, actor: String) {
        requireAgreement(actor != this.actor)
        val index = transfer.scan(datasetId)
        if (index.roots.isEmpty()) retryDelta()
        val maintenance = DeltaMaintenance(context, datasetId, this.actor, clock)
        catchUp(index, maintenance)
        requireAgreement(actor in checkNotNull(store.state()).membership.active)
        publishChanges(datasetId, publisher(false))
        val state = store.committedState() ?: retryDelta()
        requireAgreement(actor in state.membership.active)
        val writer = publisher(false, state)
        val root = writer.publishRoot(datasetId, state, store.epochs(), store::checkpointPage)
        writer.cut(datasetId, actor, state.applied[actor], root.id)
        checkBinding()
        requireAgreement(store.observe(Membership(setOf(actor), mapOf(actor to state.applied[actor]))))
    }
}
