package se.haya.skk.sync.transfer

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.SequenceInputStream
import java.util.Enumeration
import se.haya.skk.core.sync.rows.DeltaDigest
import se.haya.skk.core.sync.rows.RowCodec
import se.haya.skk.core.sync.rows.SyncRow
import se.haya.skk.sync.drive.DriveDataException
import se.haya.skk.sync.shared.V2File
import se.haya.skk.sync.shared.V2Reader
import se.haya.skk.sync.shared.V2Writer
import se.haya.skk.sync.shared.checkedId
import se.haya.skk.sync.shared.sha256

internal typealias Page = (String?, Int) -> List<SyncRow>
private const val PAGE_SIZE = 128

internal fun V2Writer.store(name: String, bytes: ByteArray): V2File {
    val created = create(name, bytes)
    val id = decode { checkedId(created) }
    val stored = read(id, bytes.size) ?: throw IOException("送信したファイルを確認できません")
    if (!bytes.contentEquals(stored)) throw DriveDataException()
    return V2File(id, name)
}

/** 行の途中でも固定長で区切ります。確定済みの一覧と再送待ちの行だけが対象です。 */
internal class Upload(
    private val writer: V2Writer, private val datasetId: String, private val pending: PendingUpload, index: V2Index,
) : OutputStream() {
    private val owner = pending.owner
    private val existing = index.files.associateBy { it.name }
    private val buffer = ByteArrayOutputStream()
    private val parts = mutableListOf<Part>()

    override fun write(b: Int) {
        buffer.write(b)
        if (buffer.size() == PART_BYTES) flush()
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        var remaining = len
        while (remaining > 0) {
            val count = minOf(remaining, PART_BYTES - buffer.size())
            buffer.write(b, off + len - remaining, count)
            if (buffer.size() == PART_BYTES) flush()
            remaining -= count
        }
    }

    override fun flush() {
        if (buffer.size() == 0) return
        val index = parts.size.toLong()
        val bytes = packet(datasetId, "data") {
            writeUTF(owner)
            writeLong(index)
            buffer.writeTo(this)
        }
        val digest = bytes.sha256()
        val group = datasetId.toByteArray().sha256()
        val name = "${PREFIX}data-$group-$owner-$index-${bytes.size}-$digest"
        val previous = existing[name]
        pending.prepare(index, name, creating = previous == null)
        val file = previous?.also { writer.verified(it.id, bytes.size, digest) } ?: writer.store(name, bytes)
        parts.add(Part(file, index, bytes.size, digest))
        buffer.reset()
    }

    fun finish(): Body {
        flush()
        return Body(datasetId, owner, parts)
    }
}

internal fun calculate(page: Page, digest: DeltaDigest, upload: Upload? = null): String {
    var after: String? = null
    while (true) {
        val rows = page(after, PAGE_SIZE)
        if (rows.isEmpty()) break
        require(rows.size <= PAGE_SIZE)
        for (row in rows) {
            digest.add(row)
            if (upload != null) RowCodec.writeTo(upload, row)
            after = row.key
        }
    }
    return digest.finish()
}

internal fun V2Reader.receive(remote: RemoteBody, digest: DeltaDigest, stage: (List<SyncRow>) -> Unit) {
    val body = remote.body
    val parts = body.parts.iterator()
    var loaded = 0L
    val input = SequenceInputStream(object : Enumeration<InputStream> {
        override fun hasMoreElements() = parts.hasNext()
        override fun nextElement(): InputStream {
            val part = parts.next()
            val bytes = verified(part.file.id, part.length, part.digest)
            return decode {
                require(bytes.dataset("data") == body.datasetId && bytes.readUTF() == body.owner)
                require(bytes.readLong() == part.index && bytes.available() in 1..PART_BYTES)
                loaded += bytes.available()
                bytes
            }
        }
    })
    // 末尾まで検証が終わるまでは、呼び出し元は作業領域を本番に反映しません。
    var rows = mutableListOf<SyncRow>()
    var staged = 0L
    while (true) {
        val row = decode { RowCodec.readFrom(input) } ?: break
        decode { digest.add(row) }
        rows.add(row)
        val consumed = loaded - input.available()
        if (consumed - staged >= PART_BYTES || rows.size >= PAGE_SIZE) {
            stage(rows)
            rows = mutableListOf()
            staged = consumed
        }
    }
    if (digest.finish() != remote.digest) throw DriveDataException()
    if (rows.isNotEmpty()) stage(rows)
}
