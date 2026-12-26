package se.haya.skk.core.sync.shared

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/** 共有管理情報の平文形式です。認証付き暗号で保護した後にだけ送信します。 */
object SharedManifestCodec {
    const val MAX_BYTES = 1024 * 1024
    private const val MAGIC = 0x534b534d
    private const val VERSION = 1
    private const val MAX_ENTRIES = 4096
    private const val MAX_DELTAS = 64
    private const val MAX_DATA = 8L * 1024 * 1024
    private val idPattern = Regex("[A-Za-z0-9_-]{1,512}")
    private val digestPattern = Regex("[a-f0-9]{64}")

    fun encode(manifest: SharedManifest): ByteArray = with(manifest) {
        validate()
        val buffer = object : ByteArrayOutputStream() {
            override fun write(b: Int) {
                require(size() < MAX_BYTES)
                super.write(b)
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                require(len <= MAX_BYTES - size())
                super.write(b, off, len)
            }
        }
        with(DataOutputStream(buffer)) {
            writeInt(MAGIC)
            writeInt(VERSION)
            id(group)
            id(rootId)
            id(manifest.id)
            id(nextId)
            writeLong(generation)
            id(proposalId)
            writeUTF(parentDigest.orEmpty())
            writeLong(position)
            checkpoint(checkpoint)
            writeBoolean(previous != null)
            previous?.let { checkpoint(it) }
            entries(members) {
                require(it.name.isNotBlank() && it.name.length <= 512)
                writeUTF(it.name)
                id(it.contact)
                writeLong(it.applied)
                writeLong(it.accepted)
            }
            entries(removed) { writeLong(it) }
            writeInt(deltas.size)
            for (delta in deltas) {
                file(delta.file)
                writeLong(delta.position)
                id(delta.author)
                writeLong(delta.sequences.first)
                writeLong(delta.sequences.last)
                id(delta.publishedBy)
            }
            entries(retiring) { id(it) }
            entries(reservations) {
                id(it.publishedBy)
                writeInt(it.files.size)
                for (file in it.files.sorted()) id(file)
            }
        }
        buffer.toByteArray()
    }

    fun decode(bytes: ByteArray): SharedManifest = with(DataInputStream(bytes.inputStream())) {
        require(bytes.size <= MAX_BYTES && readInt() == MAGIC && readInt() == VERSION)
        val manifest = SharedManifest(
            readUTF(), readUTF(), readUTF(), readUTF(), readLong(), readUTF(), readUTF().ifEmpty { null },
            readLong(), checkpoint(), if (readUnsignedByte() == 1) checkpoint() else null,
            entries { Member(readUTF(), readUTF(), readLong(), readLong()) },
            entries { readLong() },
            List(readInt().also { require(it in 0..MAX_DELTAS) }) {
                Delta(file(), readLong(), readUTF(), readLong()..readLong(), readUTF())
            },
            entries { readUTF() },
            entries {
                val publication = readUTF()
                val files = List(readInt().also { require(it in 1..MAX_DELTAS + 2) }) { readUTF() }
                ReadReservation(files.toSet(), publication)
            },
        )
        // 再符号化で検証を共通化し、重複、非正規の順序、余分なデータも拒否します。
        require(available() == 0 && bytes.contentEquals(encode(manifest)))
        manifest
    }

    private fun SharedManifest.validate() {
        require(position in 0..generation && checkpoint.position in 0..position)
        require(previous == null || previous.position in 0 until checkpoint.position)
        require(members.isNotEmpty() && members.keys.none { it in removed })
        require(members.values.all { it.applied in 0..position && it.accepted >= 0 })
        require(removed.values.all { it >= 0 })
        if (generation == 0L) {
            val (owner, member) = members.entries.single()
            require(this == SharedManifest.initial(group, id, nextId, owner, member.name, checkpoint.file))
        } else require(parentDigest != null && digestPattern.matches(parentDigest))
        require(deltas.size <= MAX_DELTAS && deltas.all { it.file.bytes <= MAX_DATA })
        require(deltas.sumOf { it.file.bytes } <= MAX_DATA && deltas.zipWithNext().all { (a, b) -> a.position < b.position })
        val accepted = removed + members.mapValues { it.value.accepted }
        val last = mutableMapOf<String, Long>()
        for (delta in deltas) {
            require(delta.position in 1..position && !delta.sequences.isEmpty())
            require(delta.sequences.first > (last[delta.author] ?: 0) && delta.sequences.last <= (accepted[delta.author] ?: 0))
            last[delta.author] = delta.sequences.last
        }
        require(position - checkpoint.position == deltas.count { it.position > checkpoint.position }.toLong())
        val files = liveFiles()
        require(files.size == deltas.size + if (previous == null) 1 else 2)
        require((generation == 0L) == (rootId == id))
        require(id != nextId && rootId != nextId)
        val management = setOf(rootId, id, nextId)
        require(files.none { it in management })
        require(retiring.keys.none { it in files || it in management })
        require(reservations.values.all { reservation ->
            reservation.files.size in 1..MAX_DELTAS + 2 && reservation.files.all { it in files || it in retiring }
        })
    }

    private fun DataOutputStream.id(value: String) {
        require(idPattern.matches(value))
        writeUTF(value)
    }

    private fun DataOutputStream.file(value: SharedFile) {
        require(value.bytes <= MAX_DATA && digestPattern.matches(value.digest))
        id(value.id)
        writeLong(value.bytes)
        writeUTF(value.digest)
    }

    private fun DataOutputStream.checkpoint(value: Checkpoint) {
        file(value.file)
        writeLong(value.position)
        id(value.publishedBy)
    }

    private fun DataInputStream.file() = SharedFile(readUTF(), readLong(), readUTF())
    private fun DataInputStream.checkpoint() = Checkpoint(file(), readLong(), readUTF())

    private fun <T> DataOutputStream.entries(map: Map<String, T>, writeValue: (T) -> Unit) {
        require(map.size <= MAX_ENTRIES)
        writeInt(map.size)
        for ((key, value) in map.toSortedMap()) {
            id(key)
            writeValue(value)
        }
    }

    private fun <T : Any> DataInputStream.entries(readValue: () -> T): Map<String, T> {
        val map = mutableMapOf<String, T>()
        repeat(readInt().also { require(it in 0..MAX_ENTRIES) }) {
            require(map.put(readUTF(), readValue()) == null)
        }
        return map
    }
}
