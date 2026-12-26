package se.haya.skk.sync.shared

import se.haya.skk.core.sync.shared.SharedFile
import se.haya.skk.core.sync.shared.SharedStore.Read
import se.haya.skk.core.sync.shared.SharedTime
import se.haya.skk.core.sync.shared.VerifiedManifest

/**
 * 実削除は行わず、確定済みの予定一件について区画、一覧の順に回収を試算します。
 * anchor は検証済みの保存位置です。予定の確定前まで遡れない場合や上限超過時は中止します。
 * 一覧から見つけた仮ファイルや管理情報を対象にしません。
 */
internal class SharedCleanup(private val store: EncryptedSharedStore) {
    private data class Reference(val file: SharedFile, val position: Long?)

    /** confirmed は同じ管理世代で削除成功を確認した先頭の区画だけです。404 は確認に使いません。 */
    fun plan(
        anchor: VerifiedManifest,
        head: VerifiedManifest,
        time: SharedTime,
        target: String,
        confirmed: List<String> = emptyList(),
    ): List<String> {
        val manifest = head.manifest
        require(target in manifest.deletable(time))
        require(manifest.retiring.size <= 64 && confirmed.size <= 65_536)
        val retired = mutableMapOf<String, Reference>()
        val management = mutableSetOf(manifest.id, manifest.nextId)
        var current = anchor
        require(manifest.generation - anchor.manifest.generation in 1..256)
        require(store.read(anchor.manifest.id) == Read.Found(anchor))
        while (current != head) {
            val before = current.manifest
            require(before.rootId == manifest.rootId)
            require(before.generation < manifest.generation)
            management.add(before.id)
            val next = (store.read(before.nextId) as? Read.Found)?.value ?: error("管理情報を確認できません")
            val after = next.manifest
            require(after.parentDigest == current.digest && after.generation == before.generation + 1)
            fun remember(file: SharedFile, position: Long?) {
                if (manifest.retiring[file.id] != after.id) return
                require(after.retiring[file.id] == after.id && file.id !in before.retiring)
                require(retired.put(file.id, Reference(file, position)) == null)
            }
            before.previous?.let { remember(it.file, it.position) }
            before.deltas.forEach { remember(it.file, null) }
            current = next
        }
        require(retired.keys == manifest.retiring.keys)

        val protected = mutableSetOf<String>()
        var remaining = 131_072
        fun index(ref: Reference) = store.readIndex(ref.file).also {
            require(it.metadata.position == ref.position)
            remaining -= it.chunks.size
            require(remaining >= 0)
        }
        fun protect(ref: Reference) {
            if (ref.position == null) {
                store.readDelta(ref.file)
            } else {
                val data = index(ref)
                store.reader.verifyChunks(data, null, fresh = false)
                protected.addAll(data.chunkIds)
            }
        }
        protect(Reference(manifest.checkpoint.file, manifest.checkpoint.position))
        manifest.previous?.let { protect(Reference(it.file, it.position)) }
        manifest.deltas.forEach { protect(Reference(it.file, null)) }
        // 他の予定は予約中・猶予中を含め、一覧が残る間はすべて保護します。
        retired.filterKeys { it != target }.values.forEach(::protect)
        val candidate = retired.getValue(target)
        val pending = mutableListOf<String>()
        if (candidate.position == null) {
            require(confirmed.isEmpty())
            store.readDelta(candidate.file)
        } else {
            val chunks = index(candidate).chunks.filter { it.id !in protected }
            require(chunks.take(confirmed.size).map { it.id } == confirmed)
            for (chunk in chunks.drop(confirmed.size)) {
                val bytes = store.reader.open(chunk.kind, chunk.id).use { it.readBytes() }
                require(bytes.size == chunk.bytes && bytes.sha256() == chunk.sha256)
                pending.add(chunk.id)
            }
        }
        pending.add(target)
        require(pending.none { it in management || it in protected })
        require(store.latest(head) == Read.Found(head))
        return pending
    }
}
