package se.haya.skk.core.sync.rows

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import se.haya.skk.core.sync.checkpoint.EncodedRow
import se.haya.skk.core.sync.checkpoint.MAX_ROW_BYTES
import se.haya.skk.core.sync.checkpoint.encode
import se.haya.skk.core.sync.delta.VersionVector

/** 同期行を決まったバイト列で表します。長さ付きの連続した行は終端まで逐次読み書きできます。 */
object RowCodec {
    private const val VERSION = 1
    // 区画の行種別と元のキーを含めても上限を超えないようにします。
    private const val LIMIT = MAX_ROW_BYTES - 33
    private const val MAX_ACTORS = 65_536
    private const val MAX_ACTOR_BYTES = 2048

    fun encode(row: SyncRow): ByteArray {
        val encoded = row.record.encode()
        val buffer = ByteArrayOutputStream()
        with(DataOutputStream(buffer)) {
            writeByte(VERSION)
            stamp(row.stamp)
            epochs(row.epochs)
            stamp(row.reset)
            writeInt(row.base)
            vector(row.increments)
            require(encoded.data.size <= LIMIT - size() - 32)
            write(encoded.key.hexToByteArray())
            write(encoded.data)
        }
        return buffer.toByteArray()
    }

    fun decode(bytes: ByteArray): SyncRow = with(DataInputStream(bytes.inputStream())) {
        require(bytes.size in 1..LIMIT && readUnsignedByte() == VERSION)
        val stamp = stamp()
        val epochs = epochs()
        val reset = stamp()
        val base = readInt()
        val increments = vector()
        val key = ByteArray(32).also { readFully(it) }.toHexString()
        val record = EncodedRow(key, ByteArray(available()).also { readFully(it) }).decode(allowVersioned = false)
        SyncRow(record, stamp, epochs, reset, base, increments)
    }

    fun writeTo(output: OutputStream, row: SyncRow) {
        val bytes = encode(row)
        DataOutputStream(output).apply {
            writeInt(bytes.size)
            write(bytes)
        }
    }

    /** 行の途中での切断は終端として扱いません。 */
    fun readFrom(input: InputStream): SyncRow? {
        val first = input.read()
        if (first == -1) return null
        val stream = DataInputStream(input)
        val size = (first shl 24) or (stream.readUnsignedByte() shl 16) or stream.readUnsignedShort()
        require(size in 1..LIMIT)
        return decode(ByteArray(size).also { stream.readFully(it) })
    }

    fun encodeEpochs(epochs: RowEpochs): ByteArray {
        val buffer = ByteArrayOutputStream()
        with(DataOutputStream(buffer)) {
            writeByte(VERSION)
            epochs(epochs)
        }
        return buffer.toByteArray()
    }

    fun decodeEpochs(bytes: ByteArray): RowEpochs = with(DataInputStream(bytes.inputStream())) {
        require(bytes.size in 1..LIMIT && readUnsignedByte() == VERSION)
        epochs().also { require(available() == 0) }
    }

    private fun DataOutputStream.epochs(value: RowEpochs) {
        stamp(value.dictionary)
        stamp(value.restore)
        vector(value.clears)
    }

    private fun DataInputStream.epochs() = RowEpochs(stamp(), stamp(), vector())

    private fun DataOutputStream.stamp(value: RowStamp) {
        writeLong(value.clock)
        actor(value.actor)
    }

    private fun DataInputStream.stamp() = RowStamp(readLong(), actor())

    private fun DataOutputStream.vector(value: VersionVector) {
        require(value.entries.size <= MAX_ACTORS)
        writeInt(value.entries.size)
        for ((id, sequence) in value.entries.toSortedMap()) {
            actor(id)
            writeLong(sequence)
        }
        require(size() <= LIMIT)
    }

    private fun DataInputStream.vector(): VersionVector {
        val size = readInt()
        require(size in 0..minOf(MAX_ACTORS, available() / 13))
        val entries = mutableMapOf<String, Long>()
        var last = ""
        repeat(size) {
            val id = actor()
            require(id > last)
            entries[id] = readLong()
            last = id
        }
        return VersionVector(entries)
    }

    private fun DataOutputStream.actor(id: String) {
        require(id.length <= MAX_ACTOR_BYTES)
        val bytes = id.encodeToByteArray(throwOnInvalidSequence = true)
        require(bytes.size <= minOf(MAX_ACTOR_BYTES, LIMIT - size() - 4))
        writeInt(bytes.size)
        write(bytes)
    }

    private fun DataInputStream.actor(): String {
        val size = readInt()
        require(size in 0..minOf(MAX_ACTOR_BYTES, available()))
        return ByteArray(size).also { readFully(it) }.decodeToString(throwOnInvalidSequence = true)
    }
}
