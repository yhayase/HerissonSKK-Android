package se.haya.skk.core.sync.checkpoint

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE

/**
 * 共有する確定値をキーのハッシュ順に区画化します。作業領域にはアプリ専用の非バックアップ領域を指定します。
 * 読み出し先は一時表とし、全区画の成功後にのみ本番へ反映します。中断時は確定済みの区画から再開できます。
 */
class SharedCheckpoint(workDirectory: File, private val store: CheckpointStore) {
    private val scratch = CheckpointScratch(workDirectory)

    /** 初回と全置換に使います。親がある場合は、親に残っている同一内容の区画だけを再利用します。 */
    fun build(metadata: CheckpointMetadata, rows: Sequence<CheckpointRow>, parent: CheckpointIndex? = null) =
        sorted(rows) { _, cursor ->
            val writer = Writer(parent)
            writer.base("", listOf(cursor))
            CheckpointIndex(metadata, writer.result)
        }

    /** 同じキーの変更は入力順に適用し、最後の値だけを残します。 */
    fun update(parent: CheckpointIndex, metadata: CheckpointMetadata, changes: Sequence<CheckpointRow>): CheckpointIndex {
        if (parent.partitions.isEmpty()) return build(metadata, changes)
        return sorted(changes) { directory, cursor ->
            val staged = mutableMapOf<Int, File>()
            val partitions = parent.partitions
            for ((i, partition) in partitions.withIndex()) {
                val key = cursor.key ?: break
                val end = partitions.getOrNull(i + 1)?.start
                if (end != null && key >= end) continue
                val file = File(directory, "overlay-$i")
                parent.cursor(i, ChunkKind.OVERLAY).use { old ->
                    file.dataOutput().use { output ->
                        mergeRows(listOf(old, cursor), end) { row ->
                            row.decode()
                            row.writeTo(output)
                        }
                    }
                }
                staged[i] = file
            }
            val sizes = partitions.mapIndexed { i, p -> staged[i]?.length() ?: p.overlayBytes }
            val rebuild = compactionTargets(partitions.map { it.baseBytes }, sizes)
            val writer = Writer(parent)
            for ((i, partition) in partitions.withIndex()) {
                val file = staged[i]
                if (i in rebuild) {
                    parent.cursor(i, ChunkKind.BASE).use { base ->
                        (file?.cursor() ?: parent.cursor(i, ChunkKind.OVERLAY)).use { overlay ->
                            writer.base(partition.start, listOf(base, overlay))
                        }
                    }
                } else if (file != null) {
                    writer.overlay(partition, file)
                } else {
                    writer.result.add(partition)
                }
            }
            CheckpointIndex(metadata, writer.result)
        }
    }

    fun read(index: CheckpointIndex, consume: (CheckpointRow) -> Unit) {
        index.partitions.indices.forEach { readPartition(index, it, consume) }
    }

    fun readPartition(index: CheckpointIndex, i: Int, consume: (CheckpointRow) -> Unit) {
        index.cursor(i, ChunkKind.BASE).use { base ->
            index.cursor(i, ChunkKind.OVERLAY).use { overlay ->
                mergeRows(listOf(base, overlay)) { consume(it.decode()) }
            }
        }
    }

    private fun sorted(
        changes: Sequence<CheckpointRow>,
        action: (File, RowCursor) -> CheckpointIndex,
    ): CheckpointIndex = scratch.useDirectory { directory ->
        sortedChanges(directory, changes).cursor().use { action(directory, it) }
    }

    private fun CheckpointIndex.cursor(i: Int, kind: ChunkKind): RowCursor {
        val partition = partitions[i]
        val refs = if (kind == ChunkKind.BASE) partition.base else partition.overlay
        val source = object : InputStream() {
            var next = 0
            var current = ByteArrayInputStream(byteArrayOf())
            fun ready(): Boolean {
                if (current.available() > 0) return true
                if (next == refs.size) return false
                val ref = refs[next++]
                val bytes = ByteArray(ref.bytes)
                DataInputStream(store.open(kind, ref.id)).use {
                    it.readFully(bytes)
                    require(it.read() == -1)
                }
                require(digest(bytes) == ref.sha256)
                current = ByteArrayInputStream(bytes)
                return true
            }
            override fun read() = if (ready()) current.read() else -1
            override fun read(b: ByteArray, off: Int, len: Int) = if (ready()) current.read(b, off, len) else -1
        }
        return RowCursor(source, partition.start, partitions.getOrNull(i + 1)?.start)
    }

    private inner class Writer(private val parent: CheckpointIndex?) {
        val result = mutableListOf<CheckpointPartition>()
        private val previous = parent?.partitions?.associateBy { it.start }.orEmpty()

        private fun save(kind: ChunkKind, bytes: ByteArray, prior: ChunkRef?): ChunkRef {
            val hash = digest(bytes)
            if (prior != null && prior.bytes == bytes.size && prior.sha256 == hash) return prior
            val id = store.create(kind, bytes)
            require(parent == null || id !in parent.chunkIds)
            return ChunkRef(id, bytes.size, hash, kind)
        }

        fun overlay(partition: CheckpointPartition, file: File) {
            val refs = mutableListOf<ChunkRef>()
            DataInputStream(file.inputStream()).use { input ->
                var remaining = file.length()
                while (remaining > 0) {
                    val bytes = ByteArray(minOf(remaining, ChunkKind.OVERLAY.maxBytes.toLong()).toInt())
                    input.readFully(bytes)
                    refs.add(save(ChunkKind.OVERLAY, bytes, partition.overlay.getOrNull(refs.size)))
                    remaining -= bytes.size
                }
            }
            result.add(partition.copy(overlay = refs))
        }

        fun base(start: String, inputs: List<RowCursor>) {
            val limit = ChunkKind.BASE.maxBytes
            val buffer = ByteArrayOutputStream()
            val output = DataOutputStream(buffer)
            var lower = start
            fun flush() {
                if (buffer.size() == 0) return
                val data = buffer.toByteArray()
                val refs = (data.indices step limit).map { offset ->
                    val bytes = if (data.size <= limit) data else data.copyOfRange(offset, minOf(offset + limit, data.size))
                    save(ChunkKind.BASE, bytes, previous[lower]?.base?.getOrNull(offset / limit))
                }
                result.add(CheckpointPartition(lower, refs, emptyList()))
                buffer.reset()
            }
            mergeRows(inputs) { row ->
                row.decode()
                if (buffer.size() > 0 && buffer.size() + row.size > limit) {
                    flush()
                    lower = row.key
                }
                row.writeTo(output)
            }
            flush()
        }
    }
}

/** 更新表が全体の予算を超えたときも、変更の比率が大きい区画から先に統合します。 */
internal fun compactionTargets(base: List<Long>, overlay: List<Long>): Set<Int> {
    var remaining = overlay.sum()
    val targets = mutableSetOf<Int>()
    val byRatio = base.indices.sortedByDescending { overlay[it].toDouble() / base[it] }
    for (i in byRatio) {
        if (overlay[i] * 4 < base[i] && remaining <= MAX_OVERLAY_BYTES) break
        targets.add(i)
        remaining -= overlay[i]
    }
    return targets
}

/**
 * プロセス終了で残った平文の一時ファイルを、次の起動時と書き込み前に回収します。
 * 排他用ファイルは削除しません。別プロセスが同じパスで異なるファイルをロックするのを防ぎます。
 */
private class CheckpointScratch(parent: File) {
    private val root = Files.createDirectories(parent.toPath().resolve("skk-checkpoint-work")).also {
        require(Files.isDirectory(it, NOFOLLOW_LINKS))
    }.toRealPath()
    private val directory = root.resolve("sort")

    init {
        exclusive { clean() }
    }

    fun <T : Any> useDirectory(action: (File) -> T): T = exclusive {
        clean()
        Files.createDirectory(directory)
        try {
            action(directory.toFile())
        } finally {
            clean()
        }
    } ?: throw IOException("同期の作業領域をほかの処理が使用中です")

    private fun clean() {
        if (Files.notExists(directory, NOFOLLOW_LINKS)) return
        require(Files.isDirectory(directory, NOFOLLOW_LINKS))
        // ソートが作るのは直下のファイルだけです。リンク先やほかのディレクトリは走査しません。
        Files.newDirectoryStream(directory).use { files -> files.forEach { Files.delete(it) } }
        Files.delete(directory)
    }

    private fun <T : Any> exclusive(action: () -> T): T? {
        if (!synchronized(active) { active.add(root) }) return null
        try {
            FileChannel.open(root.resolve("lock"), CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
                val lock = channel.tryLock() ?: return null
                return lock.use { action() }
            }
        } finally {
            synchronized(active) { active.remove(root) }
        }
    }

    companion object {
        // 同一 JVM 内ではロック中のファイルを別のチャネルで開閉しません。
        private val active = mutableSetOf<Path>()
    }
}
