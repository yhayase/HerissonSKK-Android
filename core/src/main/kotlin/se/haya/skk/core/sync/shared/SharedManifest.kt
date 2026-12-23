package se.haya.skk.core.sync.shared

private const val DAY = 86_400_000L
private const val MIB = 1_048_576L

/** 認証済みの管理ファイルに対応するサーバー時刻を使います。提案作成時刻から猶予を数えません。 */
class SharedTime(val nowMillis: Long, private val publishedAt: (String) -> Long?) {
    init { require(nowMillis >= 0) }

    internal fun elapsed(id: String, days: Int): Boolean {
        val created = publishedAt(id) ?: return false
        return created in 0..nowMillis && nowMillis - created >= days * DAY
    }
}

/** 辞書の場合は区画一覧への参照です。ダイジェストは認証済みの値を渡します。 */
data class SharedFile(val id: String, val bytes: Long, val digest: String) {
    init { require(id.isNotBlank() && bytes > 0 && digest.isNotBlank()) }
}

data class Checkpoint(val file: SharedFile, val position: Long, val publishedBy: String)
data class Delta(
    val file: SharedFile,
    val position: Long,
    val author: String,
    val sequences: LongRange,
    val publishedBy: String,
)

data class Member(val name: String, val contact: String, val applied: Long = 0, val accepted: Long = 0) {
    fun inactive(time: SharedTime) = time.elapsed(contact, 90)
}

data class ReadReservation(val files: Set<String>, val publishedBy: String)
data class DownloadPlan(val checkpoint: Checkpoint?, val deltas: List<Delta>)

/** 検証済みの親から一操作分だけ遷移します。管理情報そのものは回収対象にしません。 */
@ConsistentCopyVisibility
data class SharedManifest internal constructor(
    val group: String,
    val rootId: String,
    val id: String,
    val nextId: String,
    val generation: Long,
    val proposalId: String,
    val parentDigest: String?,
    val position: Long,
    val checkpoint: Checkpoint,
    val previous: Checkpoint?,
    val members: Map<String, Member>,
    val removed: Map<String, Long> = emptyMap(),
    val deltas: List<Delta> = emptyList(),
    val retiring: Map<String, String> = emptyMap(),
    val reservations: Map<String, ReadReservation> = emptyMap(),
) {
    companion object {
        fun initial(group: String, id: String, nextId: String, owner: String, name: String, file: SharedFile): SharedManifest {
            require(listOf(group, id, nextId, owner, name).none(String::isBlank))
            require(setOf(id, nextId, file.id).size == 3)
            return SharedManifest(group, id, id, nextId, 0, id, null, 0, Checkpoint(file, 0, id), null,
                mapOf(owner to Member(name, id)))
        }
    }

    /** 既に統合した未受領の差分も上限に含めます。超過分は直接統合し、失敗時は送信を保留します。 */
    fun needsDirectCheckpoint(bytes: Long): Boolean {
        require(bytes > 0)
        return deltas.size >= 64 || bytes > 8 * MIB - deltas.sumOf { it.file.bytes }
    }

    private fun acknowledged(time: SharedTime): Long =
        members.values.filterNot { it.inactive(time) }.minOfOrNull { it.applied } ?: 0

    fun needsCompaction(time: SharedTime): Boolean {
        val pending = deltas.filter { it.position > checkpoint.position }
        if (pending.isEmpty()) return false
        return pending.size >= 32 || pending.sumOf { it.file.bytes } >= 4 * MIB ||
            time.elapsed(pending.first().publishedBy, 7) ||
            pending.first().position <= acknowledged(time) && time.elapsed(checkpoint.publishedBy, 1)
    }

    /**
     * 参加・長期不在・欠番時は最新の統合位置から読みます。取得失敗時は管理情報を再読してから
     * missing を渡します。現行の必須ファイルが欠けていれば適用を中断します。
     */
    fun downloads(device: String, applied: Long, time: SharedTime, missing: Set<String> = emptySet()): DownloadPlan {
        require(applied in 0..position)
        fun continuous(from: Long, files: List<Delta>) =
            position - from == files.size.toLong() && files.withIndex().all { (i, delta) -> delta.position == from + i + 1 }
        val required = deltas.filter { it.position > checkpoint.position }
        check(checkpoint.file.id !in missing && required.none { it.file.id in missing })
        check(continuous(checkpoint.position, required))
        val member = members[device]
        val tail = deltas.filter { it.position > applied }
        if (member != null && !member.inactive(time) && continuous(applied, tail) &&
            tail.none { it.file.id in missing }) {
            return DownloadPlan(null, tail)
        }
        return DownloadPlan(checkpoint, required)
    }

    /** 予約は回収確定より前に登録した分だけが有効です。削除成功・削除済みの確認まで予定を残します。 */
    fun deletable(time: SharedTime): Set<String> {
        val protected = reservations.values.filterNot { time.elapsed(it.publishedBy, 7) }.flatMap { it.files }.toSet()
        return retiring.filter { (file, publication) ->
            file !in protected && time.elapsed(publication, 1)
        }.keys
    }

    internal fun liveFiles() = buildSet {
        add(checkpoint.file.id)
        previous?.let { add(it.file.id) }
        deltas.forEach { add(it.file.id) }
    }

    internal fun change(actor: String, action: SharedChange, time: SharedTime): SharedManifest? {
        require(actor.isNotBlank())
        // 参加・復帰前にも取得中のファイルを保護します。予約だけでは連絡・受領を記録しません。
        if (action is SharedChange.Reserve) {
            require(actor !in removed && action.files.isNotEmpty() && liveFiles().containsAll(action.files))
            val reservation = ReadReservation(action.files.toSet(), nextId)
            return copy(reservations = reservations + (actor to reservation))
        }
        val member = members[actor]
        fun update(value: Member) = copy(members = members + (actor to value.copy(contact = nextId)))
        if (action is SharedChange.Join) {
            require(member == null && actor !in removed && action.name.isNotBlank())
            require(action.applied in checkpoint.position..position)
            return update(Member(action.name, nextId, action.applied))
        }
        requireNotNull(member)
        if (action is SharedChange.Applied) {
            require(action.position in member.applied..position)
            if (member.inactive(time)) require(action.position >= checkpoint.position)
            if (action.position == member.applied && !time.elapsed(member.contact, 7)) return null
            return update(member.copy(applied = action.position))
        }
        require(!member.inactive(time))
        val contacted = update(member)
        return when (action) {
            is SharedChange.Publish -> {
                require(action.observedPosition == position && !action.sequences.isEmpty())
                require(action.sequences.first == Math.addExact(member.accepted, 1L))
                val next = Math.addExact(position, 1L)
                val accepted = update(member.copy(accepted = action.sequences.last)).copy(position = next)
                if (action.direct) accepted.integrate(action.file) else {
                    require(!needsDirectCheckpoint(action.file.bytes))
                    val delta = Delta(action.file, next, actor, action.sequences, nextId)
                    accepted.copy(deltas = deltas + delta)
                }
            }
            is SharedChange.Compact -> {
                if (checkpoint.position == position) return null
                contacted.integrate(action.file)
            }
            is SharedChange.Remove -> {
                require(action.device != actor)
                val target = members.getValue(action.device)
                val integrated = if (checkpoint.position == position) {
                    require(action.checkpoint == null)
                    contacted
                } else contacted.integrate(requireNotNull(action.checkpoint))
                // 旧 ID と受付位置は保持し、再参加時にも同じ操作を二度加算しません。
                integrated.copy(members = contacted.members - action.device,
                    removed = removed + (action.device to target.accepted))
            }
            SharedChange.Retire -> {
                val through = minOf(checkpoint.position, acknowledged(time))
                val (obsolete, keep) = deltas.partition { it.position <= through }
                if (obsolete.isEmpty()) return null
                contacted.copy(deltas = keep, retiring = retiring + obsolete.associate { it.file.id to nextId })
            }
            is SharedChange.Deleted -> {
                require(action.ids.isNotEmpty() && deletable(time).containsAll(action.ids))
                contacted.copy(retiring = retiring - action.ids)
            }
            is SharedChange.Applied, is SharedChange.Join, is SharedChange.Reserve -> error("処理済みの操作です")
        }
    }

    private fun integrate(file: SharedFile) = copy(
        checkpoint = Checkpoint(file, position, nextId),
        previous = checkpoint,
        retiring = previous?.let { retiring + (it.file.id to nextId) } ?: retiring,
    )
}

sealed interface SharedChange {
    /** 設定反映と端末内の確定まで完了した位置を渡します。同じ位置なら週に一度の生存通知だけです。 */
    data class Applied(val position: Long) : SharedChange
    data class Join(val name: String, val applied: Long) : SharedChange
    data class Publish(
        val file: SharedFile, val observedPosition: Long, val sequences: LongRange, val direct: Boolean = false,
    ) : SharedChange
    data class Compact(val file: SharedFile) : SharedChange
    data class Remove(val device: String, val checkpoint: SharedFile? = null) : SharedChange
    data class Reserve(val files: Set<String>) : SharedChange
    data object Retire : SharedChange
    data class Deleted(val ids: Set<String>) : SharedChange
}
