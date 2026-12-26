package se.haya.skk.sync.transfer

import java.io.DataInputStream
import java.io.File
import java.io.IOException
import se.haya.skk.sync.shared.V2File
import se.haya.skk.sync.shared.sha256

/** 一覧そのものや辞書の本文は保持せず、版が確定した管理情報だけを再利用します。 */
internal class V2MetadataCache(private val binding: String, private val directory: File?) {
    private val memory = mutableMapOf<String, ByteArray>()
    private var keys = emptyMap<String, String>()
    private var previousDataset: String? = null

    // 参加前は端末に保存しません。共有先が未確定の最初の一覧でも同じ通信内では再利用します。
    fun prepare(dataset: String?, records: List<Pair<V2File, Metadata>>) {
        val group = dataset ?: previousDataset
        previousDataset = group
        var budget = 8 * 1024 * 1024
        val current = mutableMapOf<String, String>()
        for ((file, info) in records) {
            if (current.size >= 8192) break
            if ((file.version ?: 0) <= 0 || info.length > budget) continue
            budget -= info.length
            current[file.id] = key(group, file)
        }
        if (keys == current) return
        keys = current
        val retained = current.values.toSet()
        memory.keys.retainAll(retained)
        directory?.listFiles()?.forEach { if (it.name !in retained) it.delete() }
    }

    private fun key(group: String?, file: V2File) =
        "$binding:$group:${file.id}:${file.version}:${file.name}".toByteArray().sha256()

    fun read(file: V2File, info: Metadata): ByteArray? {
        val key = keys[file.id] ?: return null
        val bytes = memory[key] ?: try {
            val entry = directory?.resolve(key) ?: return null
            if (entry.length() != info.length.toLong()) return null
            DataInputStream(entry.inputStream()).use { input ->
                ByteArray(info.length).also { input.readFully(it) }
            }
        } catch (_: IOException) {
            return null
        }
        if (bytes.size != info.length || bytes.sha256() != info.digest) return null
        memory[key] = bytes
        return bytes
    }

    fun remember(dataset: String, file: V2File, bytes: ByteArray) {
        previousDataset = dataset
        if (file.id !in keys) return
        val key = key(dataset, file)
        memory[key] = bytes
        // 通信の中断やワーカーの停止後にも、検証できた分から再開します。
        if (directory != null) try {
            directory.mkdirs()
            directory.resolve(key).writeBytes(bytes)
        } catch (_: IOException) {
            // キャッシュの破損や空き容量不足は再取得で復旧できます。
        }
    }
}
