package se.haya.skk.sync.transfer

import android.content.SharedPreferences
import java.io.DataInputStream
import java.io.IOException
import java.util.Base64
import java.util.UUID
import se.haya.skk.core.sync.delta.DeltaHeader
import se.haya.skk.core.sync.delta.Dot
import se.haya.skk.core.sync.delta.VersionVector
import se.haya.skk.sync.drive.DriveDataException
import se.haya.skk.sync.shared.V2File
import se.haya.skk.sync.shared.checkedId
import se.haya.skk.sync.shared.sha256

/** 同期ゲート内で使います。本文は保存せず、変更を Drive に送る前に端末の記録を確定します。 */
internal class V2Journal(private val binding: String, private val prefs: SharedPreferences?) {
    private val memory = mutableMapOf<String, String>()

    private fun prefix(dataset: String) = "transfer:$binding:$dataset:"

    private fun save(key: String, value: String?) {
        if (prefs == null) {
            if (value == null) memory.remove(key) else memory[key] = value
        } else if (!prefs.edit().putString(key, value).commit()) {
            throw IOException("同期ファイルの処理記録を保存できません")
        }
    }

    private fun entries(dataset: String) = (prefs?.all ?: memory).filterKeys { it.startsWith(prefix(dataset)) }

    fun upload(dataset: String, intent: String, time: Long): PendingUpload {
        val key = prefix(dataset) + "upload:$intent"
        val saved = prefs?.getString(key, null) ?: memory[key]
        return PendingUpload(saved, time) { save(key, it) }
    }

    /** 目録の作成要求を送った後は、一覧に現れなくても未公開とは判断できません。 */
    fun pending(dataset: String, index: V2Index): List<PendingRemoval> {
        val pending = mutableListOf<PendingRemoval>()
        for ((key, value) in entries(dataset)) {
            val lines = (value as String).lines()
            val fields = lines.first().split(':')
            val owner = fields.first()
            if (key.startsWith(prefix(dataset) + "upload:")) {
                if (owner in index.referencedOwners) {
                    save(key, null)
                } else if (fields[2].isEmpty()) {
                    val attempts = attempts(lines)
                    val files = index.files.filter { it.name in attempts }
                    if (files.isNotEmpty()) pending.add(PendingRemoval(owner, files, removed = { file ->
                        // 同名の作成要求が複数成功しても、今回削除を確認できた物理ファイルだけを数えます。
                        val left = attempts.getOrDefault(file.name, 0L) - 1
                        if (left > 0) attempts[file.name] = left else attempts.remove(file.name)
                        save(key, if (attempts.isEmpty()) null else uploadRecord(lines.first(), attempts))
                    }))
                }
            } else {
                val files = lines.drop(1).map { V2File(it.substringBefore(':'), it.substringAfter(':')) }
                val target = recoveryTarget(dataset, fields[1], fields[2])
                if (target.body.owner != owner) throw DriveDataException()
                if (owner !in index.referencedOwners && index.coverage(target) != null) {
                    pending.add(PendingRemoval(owner, files, target, fields[3].toInt()) { save(key, null) })
                }
            }
        }
        return pending
    }

    fun removing(target: RemoteBody, length: Int): () -> Unit {
        val key = prefix(target.body.datasetId) + "delete:" + target.id
        val files = target.body.parts.flatMap { listOf(it.file) + it.copies }
        val header = "${target.body.owner}:${target.id}:${target.recoveryRecord()}:$length"
        save(key, (listOf(header) + files.map { "${it.id}:${it.name}" }).joinToString("\n"))
        return { save(key, null) }
    }
}

internal class PendingRemoval(
    val owner: String, val files: List<V2File>, val target: RemoteBody? = null,
    val metadataLength: Int = 0, val removed: (V2File) -> Unit = {}, val done: () -> Unit = {},
)

private fun attempts(lines: List<String>) = lines.drop(1).associateTo(mutableMapOf()) {
    it.substringBefore(':') to it.substringAfter(':').toLong()
}

private fun uploadRecord(header: String, attempts: Map<String, Long>) = buildString {
    append(header)
    for ((name, count) in attempts) append("\n$name:$count")
}

// 回収中に別の端末が統合済み辞書を更新しても、削除済みの目録が示す位置から包含関係を再検査します。
private fun RemoteBody.recoveryRecord(): String {
    val target = this
    val bytes = packet(body.datasetId, "recovery") {
        writeBoolean(target is RemoteRoot)
        when (target) {
            is RemoteRoot -> state(target.state)
            is RemoteDelta -> {
                writeUTF(target.header.dot.actor)
                writeLong(target.header.dot.sequence)
                vector(target.header.context.entries)
            }
        }
        contents(target.epochs, target.digest, target.body.copy(parts = emptyList()))
    }
    return Base64.getEncoder().encodeToString(bytes)
}

private fun recoveryTarget(dataset: String, id: String, record: String): RemoteBody = decode {
    with(DataInputStream(Base64.getDecoder().decode(record).inputStream())) {
        require(dataset("recovery") == dataset)
        if (readBoolean()) RemoteRoot(id, state(), epochs(), digest(), body(dataset, emptyMap()))
        else {
            val dot = Dot(checkedId(readUTF()), readLong())
            val context = VersionVector(vector())
            val epochs = epochs()
            RemoteDelta(id, DeltaHeader(dot, context, epochs.clears), 0, epochs, digest(), body(dataset, emptyMap()))
        }
    }
}

internal class PendingUpload(saved: String?, time: Long, private val save: (String?) -> Unit) {
    private val lines = saved?.lines().orEmpty()
    private val fields = lines.firstOrNull()?.split(':')
    val owner = fields?.get(0) ?: UUID.randomUUID().toString().replace("-", "")
    val timeMillis = fields?.get(1)?.toLong() ?: time
    private val manifest = fields?.get(2).orEmpty()
    // 一覧の遅延で一部の区画だけが回収済みでも、区画番号と名前の対応を維持します。
    private val attempts = attempts(lines)
    private val names = attempts.keys.associateBy { part(V2File("", it)).third.index }.toMutableMap()

    private fun record(hash: String) = save(uploadRecord("$owner:$timeMillis:$hash", attempts))

    fun prepare(index: Long, name: String, creating: Boolean) {
        val previous = names[index]
        if (previous != null && previous != name || previous == null && (!creating || manifest.isNotEmpty())) {
            throw DriveDataException()
        }
        if (creating) {
            names[index] = name
            attempts[name] = attempts.getOrDefault(name, 0L) + 1
            record(manifest)
        }
    }

    fun publishing(bytes: ByteArray, count: Int) {
        val hash = bytes.sha256()
        if (count != names.size || manifest.isNotEmpty() && hash != manifest) throw DriveDataException()
        record(hash)
    }

    fun done() = save(null)
}
