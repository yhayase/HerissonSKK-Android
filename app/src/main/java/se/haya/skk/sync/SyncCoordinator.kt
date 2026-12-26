package se.haya.skk.sync

import se.haya.skk.core.dictionary.BackupRecord.Candidate
import se.haya.skk.core.sync.JoinEvidence
import se.haya.skk.core.sync.SyncChanges
import se.haya.skk.core.sync.SyncCodec
import se.haya.skk.core.sync.SyncData
import se.haya.skk.core.sync.SyncLearningReset
import se.haya.skk.core.sync.SyncMerge
import se.haya.skk.core.sync.SyncReplica
import se.haya.skk.dictionary.LocalSyncSnapshot
import se.haya.skk.sync.drive.DriveAuthException
import se.haya.skk.sync.drive.DriveDataException
import se.haya.skk.sync.drive.DriveKeyException
import se.haya.skk.sync.drive.DriveSession
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ExecutionException

internal class SyncConflictException : Exception()

/** DriveSession がファイル名順で返した復号済み内容を、境界が明確な形で照合します。 */
internal fun remoteDigest(replicas: List<ByteArray>): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (replica in replicas) {
        digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(replica.size).array())
        digest.update(replica)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal fun syncError(error: Exception): SyncError = when (error) {
    is se.haya.skk.sync.drive.DriveCapacityException -> SyncError.CAPACITY
    is DriveAuthException -> SyncError.AUTH
    is DriveKeyException -> SyncError.KEY
    is DriveDataException, is IllegalArgumentException, is ArithmeticException,
    is NoSuchElementException -> SyncError.DATA
    is SyncConflictException -> SyncError.CONFLICT
    is ExecutionException -> (error.cause as? Exception)?.let(::syncError) ?: SyncError.LOCAL
    is IOException -> SyncError.NETWORK
    else -> SyncError.LOCAL
}

internal class SyncCoordinator(
    private val snapshot: () -> LocalSyncSnapshot,
    private val apply: (LocalSyncSnapshot, SyncData, String, ByteArray, Long?, SyncLearningReset) -> Boolean,
    private val settingsGeneration: () -> Long,
    private val readSettings: () -> Map<String, String>,
    private val applySettings: (Map<String, String>, Map<String, String>) -> Unit,
    private val checkBinding: () -> Unit,
    private val validateSettings: (Map<String, String>, Map<String, String>) -> Unit,
) {
    fun sync(
        device: String,
        binding: String,
        takeShared: Boolean,
        confirmedRevision: Long,
        confirmedSettings: String?,
        confirmedRemote: String?,
        session: DriveSession,
        joinEvidence: () -> JoinEvidence? = { null },
    ): Boolean {
        val remoteBytes = session.readAll()
        val remote = remoteBytes.map(SyncCodec::decode)
        val ownBytes = remoteBytes.zip(remote).singleOrNull { it.second.id == device }?.first
        val original = snapshot()
        val prior = if (original.accountBinding == binding) {
            PendingBaseline.decode(checkNotNull(original.baseline)).also {
                if (it.replica.id != device) throw DriveDataException()
            }
        } else null
        val joining = prior == null
        val replacing = joining && takeShared
        if (joining && confirmedRevision !in 0..original.revision) throw SyncConflictException()
        val unpublished = prior != null && !prior.matches(ownBytes)
        checkBinding()
        if (unpublished) applySettings(prior.originalSettings, prior.replica.data.settings)
        val settings = readSettings()
        if (replacing && (original.revision != confirmedRevision ||
                SyncScheduler.settingsDigest(settings) != confirmedSettings ||
                remoteBytes.isEmpty() || remoteDigest(remoteBytes) != confirmedRemote)) throw SyncConflictException()

        // 確定後の削除・全置換・復元で、送信待ちだった明示登録を取り消します。
        // 削除後の新たな明示登録は今回の変更に含まれるため、そのまま保持します。
        val pending = if (unpublished && !original.changes.replaceDictionary && !original.changes.restore) {
            val deleted = original.changes.deleted.mapTo(hashSetOf()) { it.identity() }
            prior.registered.filterNot { it.identity() in deleted }
        } else emptyList()
        val reapply = prior != null && SyncMerge.hasNewDictionaryEpoch(prior.replica, remote)
        val evidence = if (joining && !replacing) joinEvidence() else null
        val changes = when {
            replacing -> SyncChanges()
            // 初回統合を確認した後の削除・置換・履歴消去も共有側へ反映します。
            joining -> original.changesSince(confirmedRevision).let { evidence?.filter(remote, it) ?: it }
            else -> original.changes.copy(
                registered = (if (reapply) pending else emptyList()) + original.changes.registered,
            )
        }
        val joiningWithDeletion = joining && !changes.replaceDictionary && !changes.restore && changes.deleted.isNotEmpty()
        val confirmedJoin = evidence != null ||
            joiningWithDeletion && confirmedRemote != null && remoteDigest(remoteBytes) == confirmedRemote
        // 旧版での確認時に候補の世代を保存していなければ、共有内容の変更時に再確認を求めます。
        if (joiningWithDeletion && !confirmedJoin && SyncMerge.hasReregisteredDeletionTarget(remote, changes.deleted)) {
            throw SyncConflictException()
        }
        val replica = SyncMerge.merge(device, prior?.replica, original.data.copy(settings = settings),
            remote, changes, replacing, confirmedJoin = confirmedJoin, joinEvidence = evidence)
        validateSettings(settings, replica.data.settings)
        val encoded = SyncCodec.encode(replica)
        val publish = if (ownBytes?.contentEquals(encoded) == true) null else session.preparePublish(device, encoded)
        val baseline = PendingBaseline(replica, encoded, pending + changes.registered, settings).encode()
        checkBinding()
        // 再確認の読み取り中や SQLite の確定直前に設定が保存された場合も競合として扱います。
        val expectedGeneration = if (replacing) settingsGeneration() else null
        if (replacing && readSettings() != settings) throw SyncConflictException()
        // 先に同期結果を SQLite へ確定します。通信中に入力があった場合は再計算し、
        // 送信直後の終了でも同じ増分や削除世代を再生成しないようにします。
        val learningReset = SyncMerge.learningReset(prior?.replica, remote, changes, replacing, evidence)
        if (!apply(original, replica.data, binding, baseline, expectedGeneration, learningReset)) {
            if (replacing) throw SyncConflictException()
            return false
        }
        applySettings(settings, replica.data.settings)
        checkBinding()
        publish?.invoke()
        return true
    }
}

/**
 * 送信が失敗しても確定済みの変更を再送できます。端末ファイルの内容と照合し、
 * 未送信の明示登録だけは辞書の世代が変わった際にも保持します。
 */
internal class PendingBaseline(
    val replica: SyncReplica,
    private val bytes: ByteArray,
    val registered: List<Candidate>,
    val originalSettings: Map<String, String>,
    private val originalDigest: ByteArray? = null,
) {
    fun matches(remote: ByteArray?): Boolean = remote != null &&
        if (originalDigest == null) bytes.contentEquals(remote) else originalDigest.contentEquals(digest(remote))

    // 消去を繰り返しても、送信の成否は消去前に送信を試みた内容で判定します。
    fun withoutHistory(): ByteArray {
        val cleared = replica.withoutHistory()
        return PendingBaseline(cleared, SyncCodec.encode(cleared), registered, originalSettings,
            originalDigest ?: digest(bytes)).encode()
    }

    fun encode(): ByteArray {
        val indices = replica.data.candidates.mapIndexed { index, candidate -> candidate.identity() to index }.toMap()
        return ByteArrayOutputStream().also { buffer ->
            DataOutputStream(buffer).use { out ->
                if (originalDigest != null) {
                    out.writeInt(CLEARED)
                    out.write(originalDigest)
                }
                out.writeInt(bytes.size)
                out.write(bytes)
                val records = registered.mapNotNull { indices[it.identity()] }.distinct()
                out.writeInt(records.size)
                records.forEach(out::writeInt)
                out.writeInt(originalSettings.size)
                originalSettings.toSortedMap().forEach { (key, value) ->
                    out.text(key)
                    out.text(value)
                }
            }
        }.toByteArray()
    }

    companion object {
        // 通常形式は正のバイト数で始まるため、履歴消去済みのローカル形式だけを識別できます。
        private const val CLEARED = -1
        private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

        private fun DataOutputStream.text(value: String) {
            val bytes = value.toByteArray()
            require(bytes.size <= SyncCodec.MAX_BYTES)
            writeInt(bytes.size)
            write(bytes)
        }

        private fun DataInputStream.text(): String {
            val size = readInt()
            require(size in 0..minOf(available(), SyncCodec.MAX_BYTES))
            return ByteArray(size).also(::readFully).decodeToString(throwOnInvalidSequence = true)
        }

        fun decode(baseline: ByteArray): PendingBaseline = try {
            DataInputStream(baseline.inputStream()).use { input ->
                val header = input.readInt()
                val digest = if (header == CLEARED) ByteArray(32).also(input::readFully) else null
                val size = if (digest == null) header else input.readInt()
                require(size in 1..minOf(input.available(), SyncCodec.MAX_BYTES))
                val bytes = ByteArray(size).also(input::readFully)
                val replica = SyncCodec.decode(bytes)
                val count = input.readInt()
                require(count in 0..replica.data.candidates.size)
                val candidates = List(count) { replica.data.candidates[input.readInt()] }
                val settingsCount = input.readInt()
                require(settingsCount in 0..4096)
                val settings = List(settingsCount) { input.text() to input.text() }.toMap()
                require(input.available() == 0)
                PendingBaseline(replica, bytes, candidates, settings, digest)
            }
        } catch (_: Exception) {
            throw DriveDataException()
        }
    }
}

private fun Candidate.identity() = Candidate("personal", entryKey, 0, text, null, okuriCondition,
    dateExpression = dateExpression)
