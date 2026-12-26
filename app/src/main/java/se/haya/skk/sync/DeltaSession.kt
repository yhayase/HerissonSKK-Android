package se.haya.skk.sync

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import java.util.UUID
import se.haya.skk.dictionary.DeltaJoin
import se.haya.skk.dictionary.DictionaryManager
import se.haya.skk.settings.SyncSettings
import se.haya.skk.sync.delta.DeltaCoordinator
import se.haya.skk.sync.delta.DeltaMember
import se.haya.skk.sync.delta.DeltaSetup
import se.haya.skk.sync.delta.confirmationDigest
import se.haya.skk.sync.drive.DriveAccess
import se.haya.skk.sync.drive.DriveAuthException
import se.haya.skk.sync.drive.DriveConsent
import se.haya.skk.sync.transfer.V2Proofs
import se.haya.skk.sync.transfer.V2Transfer
import se.haya.skk.sync.shared.V2Reader

internal class SyncPreview(
    val account: String, val setup: DeltaSetup, val linked: Boolean, val actor: String,
    val replaceRequired: Boolean, val datasetId: String, val attempt: SyncSetup.Attempt,
    val partial: Boolean, val pendingMerge: Boolean = false,
)

internal enum class Participation { PENDING, ACTIVE, BLOCKED }

internal class SyncMembers(
    val actor: String, val members: List<DeltaMember>, val generation: String, val participation: Participation,
)

internal fun bindingFor(account: String, dataset: String) =
    SyncScheduler.settingsDigest(mapOf("account" to account, "dataset" to dataset))

internal const val BOOTSTRAP = "bootstrap."
internal fun bootstrapKey(account: String) = BOOTSTRAP + SyncScheduler.settingsDigest(mapOf("account" to account))

internal fun randomId() = UUID.randomUUID().toString()

/** 同意、予約、辞書の参加者を同じ世代に固定します。通信中には設定の排他を保持しません。 */
internal class DeltaSession(
    private val context: Context, manager: DictionaryManager, private val prefs: SharedPreferences,
    private val lock: SyncSetup, network: SyncNetwork, generation: String,
) {
    private val access = DriveAccess(context, network)
    private val consent: DriveConsent = access.v2.current()?.takeIf { it.generation == generation }
        ?: throw DriveAuthException()
    val dataset get() = consent.datasetId
    val actor = prefs.getString("actor", null) ?: throw DriveAuthException()
    private val binding = bindingFor(consent.account, dataset)

    fun checkCurrent() {
        access.v2.checkCurrent(consent)
        if (prefs.getString("generation", null) != consent.generation ||
            prefs.getString("binding", null) != binding || prefs.getString("actor", null) != actor
        ) throw DriveAuthException()
    }

    private val store = manager.deltaStore(binding, actor, guard = { expected, commit ->
        synchronized(lock) {
            checkCurrent()
            if (expected == null) commit() else SyncSettings.withGeneration(expected, commit)
        }
    }, validateSettings = { original, merged -> SyncSettings.validate(context, original, merged) })

    fun participation(): Participation = synchronized(lock) {
        checkCurrent()
        val live = store.activeIdentity()
        if (live == null || live.actor != actor) return Participation.PENDING
        if (live.blocked || store.state()?.membership?.active?.contains(actor) != true) Participation.BLOCKED
        else if (prefs.getString("completedBinding", null) == binding &&
            prefs.getString("completedActor", null) == actor) Participation.ACTIVE
        else Participation.PENDING
    }

    // 辞書を取り込んでも、参加の送信が終わるまでは他の端末を除外できません。
    fun recordSuccess(edit: SharedPreferences.Editor) {
        checkCurrent()
        edit.putString("completedBinding", binding).putString("completedActor", actor)
    }

    private fun applySettings(original: Map<String, String>, merged: Map<String, String>) = synchronized(lock) {
        checkCurrent()
        SyncSettings.apply(context, original, merged)
    }

    val coordinator by lazy {
        store.resume()
        val proofs = V2Proofs(binding, context.getSharedPreferences("delta_verification", Context.MODE_PRIVATE),
            context.cacheDir.resolve("delta_metadata")) { network.check() }
        DeltaCoordinator(context, store, V2Transfer(access.openV2(consent, ::checkCurrent), proofs),
            SyncSettings::generation, { SyncSettings.read(context) }, ::applySettings, ::checkCurrent)
    }

    fun sync(): Map<String, String> {
        checkCurrent()
        store.replaySettings(::applySettings)
        val join = if (prefs.contains("confirmedRevision")) DeltaJoin(
            prefs.getBoolean("takeShared", false), prefs.getLong("confirmedRevision", -1),
            prefs.getString("evidence", null), switchBinding = true,
        ) else null
        return coordinator.sync(dataset, Build.MODEL.take(512).ifBlank { "Android" }, join,
            prefs.getString("confirmedSettings", null), prefs.getString("confirmedRemote", null),
            prefs.getBoolean("creating", false))
    }
}

/** 参加前の処理には書き込み不能な通信だけを渡します。 */
internal class DeltaOnboarding(
    private val context: Context, private val manager: DictionaryManager, private val prefs: SharedPreferences,
    private val lock: SyncSetup, private val attempt: SyncSetup.Attempt,
    open: (() -> Unit) -> V2Reader = { DriveAccess(context).previewV2(attempt.binding, it) },
) {
    private val account = attempt.binding

    private fun checkCurrent() {
        lock.checkCurrent(attempt)
        if (SyncScheduler.isEnabled(context)) throw DriveAuthException()
    }

    private val transfer = V2Transfer(open(::checkCurrent))

    private fun coordinator(dataset: String, actor: String) = DeltaCoordinator(
        context, manager.deltaStore(bindingFor(account, dataset), actor), transfer, SyncSettings::generation,
        { SyncSettings.read(context) }, { _, _ -> error("確認中は設定を書き込めません") }, ::checkCurrent,
    )

    fun preview(): SyncPreview {
        // 途中で別の設定を確認しても、実際に辞書が切り替わるまでは元の作成を再開できます。
        val pending = prefs.getString(bootstrapKey(account), null)
        val original = pending?.substringBefore(':')
        val device = pending?.substringAfter(':')
        val partial = original != null && device != null &&
            manager.deltaStore(bindingFor(account, original), device).activeIdentity()?.actor == device
        val saved = if (partial) original else prefs.getString("dataset", null)?.takeIf {
            prefs.getBoolean("creating", false) && prefs.getString("binding", null) == bindingFor(account, it)
        }
        val index = transfer.scan(saved.takeIf { partial }, partial)
        val dataset = index.datasetId ?: saved ?: randomId()
        val binding = bindingFor(account, dataset)
        val same = prefs.getString("binding", null) == binding
        val proposed = prefs.getString("actor", null)?.takeIf { same } ?: randomId()
        val live = manager.deltaStore(binding, proposed).activeIdentity()
        val old = live?.actor ?: proposed
        // 連番を失った ID や除外を確認済みの ID は、一覧が一時的に欠けても再利用しません。
        val removed = live?.blocked == true || old in index.membership.cuts ||
            live == null && old in index.membership.joined
        val actor = if (removed) randomId() else old
        val linked = !removed && live != null
        val setup = coordinator(dataset, actor).preview(index.datasetId ?: saved.takeIf { partial }, partial)
        if (setup.datasetId != index.datasetId || setup.remoteDigest != index.confirmationDigest()) {
            throw SyncConflictException()
        }
        checkCurrent()
        return SyncPreview(account, setup, linked, actor, removed, dataset, attempt, partial,
            same && !linked && !removed && SyncScheduler.hasPendingMerge(context))
    }

    fun verify(preview: SyncPreview, takeShared: Boolean) {
        if (preview.account != account || preview.attempt !== attempt ||
            takeShared && (preview.linked || preview.setup.shared == null) ||
            !takeShared && preview.replaceRequired
        ) throw SyncConflictException()
        val digest = coordinator(preview.datasetId, preview.actor)
            .confirmationDigest(preview.datasetId.takeIf { preview.partial }, preview.partial)
        if (digest != preview.setup.remoteDigest) throw SyncConflictException()
    }
}
