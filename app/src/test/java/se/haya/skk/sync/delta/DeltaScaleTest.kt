package se.haya.skk.sync.delta

import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import se.haya.skk.core.dictionary.BackupRecord.Candidate
import se.haya.skk.core.sync.checkpoint.CheckpointRow.Word
import se.haya.skk.core.sync.delta.Membership
import se.haya.skk.core.sync.delta.ReplicaState
import se.haya.skk.core.sync.rows.*
import se.haya.skk.sync.shared.V2File
import se.haya.skk.sync.shared.V2Writer
import se.haya.skk.sync.shared.validateV2Files
import se.haya.skk.sync.transfer.*

/** 大容量の区画だけを一時ディレクトリに保存します。 */
internal class ScaleDrive(private val directory: File? = null, private val now: () -> Long = { 0L }) : V2Writer {
    private val times = mutableMapOf<String, Long>()
    private val names = linkedMapOf<String, String>()
    private val memory = mutableMapOf<String, ByteArray>()
    var created = 0
    var peakFiles = 0
    var sent = 0L
    var received = 0L
    var loseResponse = false

    override fun listNames() = names.asSequence().map { V2File(it.key, it.value, createdTime = times[it.key]) }
    override fun listV2Files() = validateV2Files(listNames())
    override fun read(id: String, maxBytes: Int): ByteArray? {
        val bytes = directory?.resolve(id)?.readBytes() ?: memory[id] ?: return null
        check(bytes.size <= maxBytes)
        received += bytes.size
        return bytes
    }
    override fun create(name: String, bytes: ByteArray): String {
        val id = "file_${++created}"
        names[id] = name
        times[id] = now()
        if (directory == null) memory[id] = bytes.copyOf() else directory.resolve(id).writeBytes(bytes)
        peakFiles = maxOf(peakFiles, names.size)
        sent += bytes.size
        if (loseResponse && name.startsWith("${PREFIX}manifest-")) {
            loseResponse = false
            throw IOException()
        }
        return id
    }
    override fun delete(id: String) {
        check(names.remove(id) != null)
        times.remove(id)
        if (directory == null) memory.remove(id) else check(directory.resolve(id).delete())
    }
}

class DeltaScaleTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun largeCheckpointRoundTrip() {
        val size = if (System.getenv("SKK_DELTA_SCALE") == "1") 65_536 else 512
        val drive = ScaleDrive(temporary.newFolder())
        val transfer = V2Transfer(drive)
        val state = ReplicaState(Membership(setOf("A")))
        val epochs = RowEpochs()
        val annotation = "x".repeat(4096)
        fun word(i: Int, note: String?) = Word(Candidate("personal", "かな$i", 0, "仮名", note, null, entryOrder = i.toLong()))
        // キー順だけを保持し、注釈を含む本文はページごとに生成します。
        val order = (0 until size).map { RowMerge.key(word(it, null)) to it }.sortedBy { it.first }
        var offset = 0
        transfer.publishRoot("g", state, epochs) { after, limit ->
            assertEquals(order.getOrNull(offset - 1)?.first, after)
            val end = minOf(offset + limit, order.size)
            order.subList(offset, end).map { (_, i) ->
                RowMerge.local(word(i, annotation), RowStamp(1, "A"), epochs)!!
            }.also { offset = end }
        }
        assertTrue(drive.sent > size.toLong() * annotation.length)
        val root = transfer.scan("g").roots.single()
        assertTrue(root.body.parts.size > 1)
        var count = 0
        transfer.download(root) { rows ->
            assertTrue(rows.size in 1..128)
            for (row in rows) {
                assertEquals(word(order[count++].second, annotation), row.record)
            }
        }
        assertEquals(order.size, count)
        println("v2 行数=$count 区画数=${root.body.parts.size} 送信=${drive.sent} 受信=${drive.received}")
    }
}
