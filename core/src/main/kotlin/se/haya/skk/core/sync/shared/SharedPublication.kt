package se.haya.skk.core.sync.shared

/** 復号、形式、認証対象の参照一覧を検証した管理情報です。 */
data class VerifiedManifest(val manifest: SharedManifest, val digest: String) {
    init { require(digest.isNotBlank()) }

    /** 新規参照の ID はこの親と提案のためだけに確保します。変更が不要なら公開しません。 */
    fun propose(
        actor: String, proposalId: String, nextId: String, time: SharedTime, change: SharedChange,
    ): SharedProposal? = with(manifest) {
        require(proposalId.isNotBlank() && proposalId != manifest.proposalId)
        val reserved = liveFiles() + retiring.keys + rootId + id + manifest.nextId
        require(nextId.isNotBlank() && nextId !in reserved)
        val changed = change(actor, change, time) ?: return null
        val newFile = when {
            changed.checkpoint != checkpoint -> changed.checkpoint.file
            changed.deltas.size > deltas.size -> changed.deltas.last().file
            else -> null
        }
        if (newFile != null) require(newFile.id !in reserved && newFile.id != nextId)
        val child = changed.copy(
            id = manifest.nextId, nextId = nextId, parentDigest = digest, proposalId = proposalId,
            generation = Math.addExact(generation, 1L),
            reservations = changed.reservations.filterValues { !time.elapsed(it.publishedBy, 7) },
        )
        SharedProposal(this@VerifiedManifest, child, newFile)
    }
}

/** 公開前に端末に永続化し、再試行でも ID・内容・暗号文を変えません。 */
class SharedProposal internal constructor(
    val parent: VerifiedManifest,
    val candidate: SharedManifest,
    val newFile: SharedFile?,
)

interface SharedStore {
    enum class Creation { CREATED, CONFLICT, UNKNOWN, UNUSABLE }

    sealed interface Read {
        data object Absent : Read
        data object Unknown : Read
        data object Invalid : Read
        data class Found(val value: VerifiedManifest) : Read
    }

    /** 必ず指定 ID を直接調べます。未知の形式や親の分岐、既知の最高世代より古い一覧は Invalid です。 */
    fun read(id: String): Read

    /**
     * 新規ファイルは親・提案・内容を照合し、統合や回収では必須区画を検証します。
     * 新規割当は未回収量の予算内に限ります。削除予定を消す場合は実ファイルの削除済みを確認します。確認不能時には作成を中止します。
     */
    fun verifyReferences(proposal: SharedProposal): Boolean

    /** 親が指定した ID への新規作成専用です。409 は CONFLICT、応答消失は UNKNOWN を返します。 */
    fun create(proposal: SharedProposal): Creation
}

sealed interface PublicationResult {
    /** 指定 ID から読み直した結果です。後続世代があれば最新位置は別途取得します。 */
    data class Confirmed(val value: VerifiedManifest) : PublicationResult
    data class Superseded(val winner: VerifiedManifest) : PublicationResult
    data object Pending : PublicationResult
    data object Stopped : PublicationResult
}

object SharedPublication {
    /** 既存の後継があれば再送しません。応答だけでは確定せず、失効時も別 ID に分岐しません。 */
    fun publish(store: SharedStore, proposal: SharedProposal): PublicationResult {
        val slot = proposal.parent.manifest.nextId
        val existing = store.read(slot)
        if (existing != SharedStore.Read.Absent) return reconcile(proposal, existing)
        if (!store.verifyReferences(proposal)) return PublicationResult.Stopped
        val created = store.create(proposal)
        val observed = store.read(slot)
        if (created == SharedStore.Creation.UNUSABLE && observed == SharedStore.Read.Absent) {
            return PublicationResult.Stopped
        }
        return reconcile(proposal, observed)
    }

    private fun reconcile(proposal: SharedProposal, observed: SharedStore.Read): PublicationResult {
        return when (observed) {
            SharedStore.Read.Absent, SharedStore.Read.Unknown -> PublicationResult.Pending
            SharedStore.Read.Invalid -> PublicationResult.Stopped
            is SharedStore.Read.Found -> {
                val winner = observed.value.manifest
                val expected = proposal.candidate
                when {
                    winner == expected -> PublicationResult.Confirmed(observed.value)
                    winner.id != expected.id || winner.group != expected.group || winner.rootId != expected.rootId ||
                        winner.generation != expected.generation || winner.parentDigest != expected.parentDigest ||
                        winner.proposalId == expected.proposalId -> PublicationResult.Stopped
                    else -> PublicationResult.Superseded(observed.value)
                }
            }
        }
    }
}
