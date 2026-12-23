package se.haya.skk.core.sync.checkpoint

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream

enum class ChunkKind(val maxBytes: Int) {
    BASE(1024 * 1024), OVERLAY(64 * 1024),
}

/**
 * 呼び出し側で同期グループと提案を固定します。作成時は新規 ID を発行して暗号化し、検証後に ID を返します。
 * 読み出し時はグループ・形式・種類・ID を認証します。ダイジェストを公開名には使いません。
 */
interface CheckpointStore {
    fun create(kind: ChunkKind, plaintext: ByteArray): String
    fun open(kind: ChunkKind, id: String): InputStream
}

data class CheckpointMetadata(
    val position: Long,
    val accepted: Map<String, Long>,
    val dictionaryGeneration: Long = 0,
    val usageGeneration: Long = 0,
    val historyGeneration: Long = 0,
) {
    init {
        require(position >= 0 && dictionaryGeneration >= 0 && usageGeneration >= 0 && historyGeneration >= 0)
        require(accepted.size <= MAX_REFERENCES && accepted.all { it.key.validId() && it.value >= 0 })
    }
}

data class ChunkRef(val id: String, val bytes: Int, val sha256: String, val kind: ChunkKind) {
    init {
        require(id.validId() && bytes in 1..kind.maxBytes && sha256.validDigest())
    }
}

data class CheckpointPartition(val start: String, val base: List<ChunkRef>, val overlay: List<ChunkRef>) {
    val baseBytes = base.sumOf { it.bytes.toLong() }
    val overlayBytes = overlay.sumOf { it.bytes.toLong() }

    init {
        require(start.isEmpty() || start.validDigest())
        require(baseBytes in 1..MAX_ROW_BYTES + 36L && overlayBytes * 4 < baseBytes)
        require(base.all { it.kind == ChunkKind.BASE } && overlay.all { it.kind == ChunkKind.OVERLAY })
    }
}

internal const val MAX_OVERLAY_BYTES = 16L * 1024 * 1024
private const val MAX_REFERENCES = 65_536
private const val MAGIC = 0x534b4349
private const val VERSION = 1
private fun String.validId() = isNotBlank() && length <= 512
private fun String.validDigest() = length == 64 && all { it in '0'..'9' || it in 'a'..'f' }

/** 平文のキーと本文のダイジェストを含むため、必ず全体を認証付きで暗号化して受け渡します。 */
data class CheckpointIndex(val metadata: CheckpointMetadata, val partitions: List<CheckpointPartition>) {
    val chunks = partitions.flatMap { it.base + it.overlay }
    val chunkIds = chunks.mapTo(mutableSetOf()) { it.id }

    init {
        require(chunks.size <= MAX_REFERENCES && chunks.size == chunkIds.size)
        require(partitions.isEmpty() || partitions.first().start.isEmpty())
        require(partitions.zipWithNext().all { (a, b) -> a.start < b.start })
        require(partitions.sumOf { it.overlayBytes } <= MAX_OVERLAY_BYTES)
    }

    fun newChunksSince(parent: CheckpointIndex): List<ChunkRef> {
        val old = parent.chunks.associateBy { it.id }
        return chunks.filter { ref ->
            val prior = old[ref.id]
            require(prior == null || prior == ref)
            prior == null
        }
    }

    fun writeTo(output: OutputStream) = with(DataOutputStream(output)) {
        writeInt(MAGIC)
        writeInt(VERSION)
        writeLong(metadata.position)
        writeLong(metadata.dictionaryGeneration)
        writeLong(metadata.usageGeneration)
        writeLong(metadata.historyGeneration)
        writeInt(metadata.accepted.size)
        for ((id, sequence) in metadata.accepted.toSortedMap()) {
            writeUTF(id)
            writeLong(sequence)
        }
        fun refs(list: List<ChunkRef>) {
            writeInt(list.size)
            for (ref in list) {
                writeUTF(ref.id)
                writeInt(ref.bytes)
                writeUTF(ref.sha256)
            }
        }
        writeInt(partitions.size)
        for (partition in partitions) {
            writeUTF(partition.start)
            refs(partition.base)
            refs(partition.overlay)
        }
    }

    companion object {
        fun readFrom(input: InputStream): CheckpointIndex = with(DataInputStream(input)) {
            require(readInt() == MAGIC && readInt() == VERSION)
            val position = readLong()
            val dictionary = readLong()
            val usage = readLong()
            val history = readLong()
            val accepted = mutableMapOf<String, Long>()
            repeat(readInt().also { require(it in 0..MAX_REFERENCES) }) {
                val id = readUTF()
                require(id.validId() && accepted.put(id, readLong()) == null)
            }
            val metadata = CheckpointMetadata(position, accepted, dictionary, usage, history)
            var remaining = MAX_REFERENCES
            fun refs(kind: ChunkKind): List<ChunkRef> {
                val count = readInt()
                require(count in 0..remaining)
                remaining -= count
                return List(count) { ChunkRef(readUTF(), readInt(), readUTF(), kind) }
            }
            val count = readInt()
            require(count in 0..remaining)
            val partitions = List(count) { CheckpointPartition(readUTF(), refs(ChunkKind.BASE), refs(ChunkKind.OVERLAY)) }
            require(read() == -1)
            CheckpointIndex(metadata, partitions)
        }
    }
}
