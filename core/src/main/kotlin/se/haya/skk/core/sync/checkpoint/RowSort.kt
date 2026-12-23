package se.haya.skk.core.sync.checkpoint

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream

/** 先読みするのはキーだけです。複数の長いレコードを同時に展開しません。 */
internal class RowCursor(
    source: InputStream,
    private val start: String = "",
    private val end: String? = null,
) : Closeable {
    private val input = DataInputStream(source)
    var key: String? = readKey()
        private set

    private fun readKey(): String? {
        val first = input.read()
        if (first == -1) return null
        val bytes = ByteArray(32)
        bytes[0] = first.toByte()
        input.readFully(bytes, 1, 31)
        val next = bytes.toHexString()
        require(next >= start && (end == null || next < end))
        return next
    }

    fun take(): EncodedRow {
        val current = checkNotNull(key)
        val size = input.readInt()
        require(size in 1..MAX_ROW_BYTES)
        val row = EncodedRow(current, ByteArray(size).also { input.readFully(it) })
        key = readKey()?.also { require(it > current) }
        return row
    }

    override fun close() = input.close()
}

/** 後ろの入力ほど新しい値です。古い値が隠れる場合も破損を見逃さないようにします。 */
internal fun mergeRows(
    inputs: List<RowCursor>,
    end: String? = null,
    consume: (EncodedRow) -> Unit,
) {
    while (true) {
        var smallest: String? = null
        for (input in inputs) {
            val key = input.key ?: continue
            if (smallest == null || key < smallest) smallest = key
        }
        val next = smallest ?: return
        if (end != null && next >= end) return
        val last = inputs.indexOfLast { it.key == next }
        for (i in 0 until last) if (inputs[i].key == next) inputs[i].take().decode()
        consume(inputs[last].take())
    }
}

internal fun File.cursor() = RowCursor(inputStream().buffered())
internal fun File.dataOutput() = DataOutputStream(outputStream().buffered())

/** 入力順の重複を集約しながら外部ソートします。端末の一時ディレクトリだけを使います。 */
internal fun sortedChanges(directory: File, changes: Sequence<CheckpointRow>): File {
    val batch = sortedMapOf<String, EncodedRow>()
    var bytes = 0
    var runs = mutableListOf<File>()
    fun spill() {
        val file = File.createTempFile("run", null, directory)
        file.dataOutput().use { output -> batch.values.forEach { it.writeTo(output) } }
        runs.add(file)
        batch.clear()
        bytes = 0
    }
    for (change in changes) {
        val row = change.encode()
        val prior = batch.put(row.key, row)
        bytes += row.size - (prior?.size ?: 0)
        if (bytes >= ChunkKind.BASE.maxBytes) spill()
    }
    if (batch.isNotEmpty() || runs.isEmpty()) spill()
    while (runs.size > 1) {
        runs = runs.chunked(16).mapTo(mutableListOf()) { files ->
            val merged = File.createTempFile("merge", null, directory)
            val cursors = mutableListOf<RowCursor>()
            try {
                files.forEach { cursors.add(it.cursor()) }
                merged.dataOutput().use { output -> mergeRows(cursors) { it.writeTo(output) } }
            } finally {
                cursors.forEach { it.close() }
            }
            files.forEach { check(it.delete()) }
            merged
        }
    }
    return runs.single()
}
