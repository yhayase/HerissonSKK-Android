package se.haya.skk.sync

import android.content.SharedPreferences
import se.haya.skk.core.sync.JoinEvidence
import se.haya.skk.core.sync.SyncReplica
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID

internal class JoinEvidenceWriteException(cause: IOException) : Exception(cause)

internal class JoinPreview(
    val revision: Long,
    val evidence: JoinEvidence,
    val resuming: Boolean,
    val missingEvidence: Boolean,
)

/** 初回統合が端末に確定するまで、最初の確認時点を停止・再起動後も保持します。 */
internal class JoinEvidenceStore(private val directory: File, private val prefs: SharedPreferences) {
    fun preview(binding: String, revision: Long, remote: List<SyncReplica>): JoinPreview {
        val resuming = pendingBinding(prefs) == binding
        val original = if (resuming) prefs.getLong("confirmedRevision", -1) else revision
        if (original !in 0..revision) throw SyncConflictException()
        // 旧版や記録の破損時は、今回の共有内容を基準に統合する影響を改めて確認します。
        val previous = if (resuming) try {
            read(binding, original)
        } catch (_: SyncConflictException) {
            null
        } else null
        return JoinPreview(original, previous ?: JoinEvidence.capture(remote), resuming, resuming && previous == null)
    }

    fun read(binding: String, revision: Long): JoinEvidence {
        val token = prefs.getString(TOKEN, null) ?: throw SyncConflictException()
        try {
            require(prefs.getString("binding", null) == binding && prefs.getLong("confirmedRevision", -1) == revision)
            file(token).inputStream().use { stream ->
                val input = DataInputStream(stream)
                val expected = ByteArray(32).also(input::readFully)
                val size = input.readInt()
                require(size in 1..JoinEvidence.MAX_BYTES)
                val bytes = ByteArray(size).also(input::readFully)
                require(input.read() == -1 && expected.contentEquals(digest(token, binding, revision, bytes)))
                return JoinEvidence.decode(bytes)
            }
        } catch (_: Exception) {
            throw SyncConflictException()
        }
    }

    // 設定の保存に失敗しても前回のファイルを参照できるよう、有効化ごとに別名で保存します。
    fun stage(edit: SharedPreferences.Editor, token: String, confirmation: SyncConfirmation, takeShared: Boolean) {
        val binding = confirmation.attempt.binding
        val preview = confirmation.join.takeUnless { takeShared }
        edit.putString("binding", binding)
            .putBoolean("publishing", true)
            .putBoolean("takeShared", takeShared)
            .putLong("confirmedRevision", preview?.revision ?: confirmation.revision)
        if (preview == null) {
            edit.remove(TOKEN)
            return
        }
        val bytes = preview.evidence.encode()
        val target = file(token)
        var created = false
        try {
            if (!directory.mkdirs() && !directory.isDirectory) throw IOException("確認記録の保存先を作成できません")
            created = target.createNewFile()
            if (!created) throw IOException("同じ名前の確認記録がすでに存在します")
            // 書き込み・同期・クローズがすべて成功したファイルだけを設定から参照します。
            FileOutputStream(target).use { output ->
                output.write(digest(token, binding, preview.revision, bytes))
                output.write(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
                output.write(bytes)
                output.fd.sync()
            }
        } catch (error: Exception) {
            if (created) target.delete()
            if (error is IOException) throw JoinEvidenceWriteException(error)
            throw error
        }
        edit.putString(TOKEN, token)
    }

    fun discard(token: String) {
        if (prefs.getString(TOKEN, null) != token) file(token).delete()
    }

    fun removeUnused() {
        val current = prefs.getString(TOKEN, null)
        directory.listFiles()?.forEach { if (it.name != current) it.delete() }
    }

    private fun file(token: String): File {
        require(UUID.fromString(token).toString() == token)
        return File(directory, token)
    }

    private fun digest(token: String, binding: String, revision: Long, bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").apply {
            update(token.toByteArray())
            update(binding.toByteArray())
            update(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(revision).array())
        }.digest(bytes)

    companion object {
        const val TOKEN = "joinEvidence"

        // 旧版で確認済みの統合には、候補の世代を保存したファイルがありません。
        fun pendingBinding(prefs: SharedPreferences): String? =
            prefs.getString("binding", null)?.takeIf {
                it.isNotBlank() && prefs.getBoolean("publishing", false) && !prefs.getBoolean("takeShared", false)
            }
    }
}
