package se.haya.skk.sync.transfer

import java.io.InterruptedIOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import se.haya.skk.core.sync.checkpoint.CheckpointRow.Setting
import se.haya.skk.core.sync.delta.Acknowledgement
import se.haya.skk.core.sync.delta.Membership
import se.haya.skk.core.sync.delta.ReplicaState
import se.haya.skk.core.sync.delta.VersionVector
import se.haya.skk.core.sync.rows.DeltaDigest
import se.haya.skk.core.sync.rows.RowEpochs
import se.haya.skk.core.sync.rows.RowMerge
import se.haya.skk.core.sync.rows.RowStamp
import se.haya.skk.sync.drive.DriveDataException
import se.haya.skk.sync.shared.V2File
import se.haya.skk.sync.shared.V2Writer
import se.haya.skk.sync.shared.validateV2Files

class V2MetadataCacheTest {
    @get:Rule val temporary = TemporaryFolder()
    private val directory by lazy { temporary.newFolder() }
    private val state = ReplicaState(Membership(setOf("A", "B")))
    private val epochs = RowEpochs()
    private val drive = Drive()

    private class Drive : V2Writer {
        val files = linkedMapOf<String, V2File>()
        val bytes = mutableMapOf<String, ByteArray>()
        val reads = mutableListOf<String>()
        var pages = 0
        var elapsed = 0L
        var deadline = Long.MAX_VALUE
        private var sequence = 0
        private fun request() {
            elapsed += 50
            if (elapsed > deadline) throw InterruptedIOException()
        }
        override fun listNames() = files.values.asSequence().onEachIndexed { index, _ ->
            if (index % 100 == 0) {
                pages++
                request()
            }
        }
        override fun listV2Files() = validateV2Files(listNames())
        override fun read(id: String, maxBytes: Int): ByteArray? {
            reads.add(id)
            request()
            return bytes[id]?.copyOf()
        }
        override fun create(name: String, bytes: ByteArray): String {
            request()
            val id = "file_${++sequence}"
            files[id] = V2File(id, name, 1)
            this.bytes[id] = bytes
            return id
        }
        override fun delete(id: String) {
            request()
            files.remove(id)
            bytes.remove(id)
        }
    }

    private fun worker(binding: String = "account") =
        V2Transfer(drive, V2Proofs(binding, metadataDirectory = directory))

    private fun seed(count: Int) {
        // 準備中は既存の目録を毎回列挙せず、公開するファイルだけを実際の転送処理で生成します。
        val sender = V2Transfer(object : V2Writer by drive {
            override fun listNames() = emptySequence<V2File>()
        })
        sender.publishRoot("g", state, epochs) { _, _ -> emptyList() }
        for (n in 1..count) {
            val before = if (n == 1) state else state.copy(applied = VersionVector(mapOf("A" to n - 1L)))
            val header = before.next("A")
            val row = RowMerge.local(Setting("key", "$n"), RowStamp(n.toLong(), "A"), epochs)!!
            val digest = DeltaDigest.delta(header, epochs).apply { add(row) }.finish()
            sender.publishDelta("g", header, epochs, digest, n * 3_600_000L) { after, _ ->
                if (after == null) listOf(row) else emptyList()
            }
        }
        drive.reads.clear()
        drive.elapsed = 0
    }

    @Test fun `一時間ごとの九十日分は中断後に残りだけを取得し送信と次回の同期で読み直さない`() {
        val count = 90 * 24
        seed(count)
        drive.deadline = 65_000
        assertThrows(InterruptedIOException::class.java) { worker().scan("g") }
        assertEquals(44, drive.pages)
        assertEquals(1257, drive.reads.size)
        val interrupted = drive.reads.last()
        drive.elapsed = 0
        val retry = worker().guarded {}
        assertEquals(count, retry.scan("g").deltas.size)
        assertEquals(count + 2, drive.reads.size)
        assertEquals(listOf(interrupted), drive.reads.groupingBy { it }.eachCount().filterValues { it > 1 }.keys.toList())
        drive.reads.clear()
        val header = state.next("B")
        val sent = retry.publishDelta("g", header, epochs, DeltaDigest.delta(header, epochs).finish()) { _, _ -> emptyList() }
        val ack = retry.ack("g", Acknowledgement("B", state), 1L)
        assertEquals(count + 1, retry.scan("g").deltas.size)
        assertEquals(listOf(sent.id, sent.id, ack.id, ack.id), drive.reads)
        assertTrue(drive.elapsed <= drive.deadline)

        drive.elapsed = 0
        drive.reads.clear()
        val idle = worker()
        repeat(2) { assertEquals(count + 1, idle.scan("g").deltas.size) }
        assertTrue(drive.reads.isEmpty())
        assertEquals(2 * 44 * 50L, drive.elapsed)
    }

    @Test fun `版と共有先と物理ファイルを区別しキャッシュが破損したときは再取得する`() {
        seed(0)
        worker().scan("g")
        val entry = directory.listFiles()!!.single()
        entry.writeBytes(entry.readBytes().also { it[0]++ })
        val root = drive.files.values.single()
        worker().scan("g")
        worker("other").scan("g")
        assertEquals(3, drive.reads.size)
        val other = worker("other")
        drive.files[root.id] = root.copy(version = 2)
        other.scan("g")
        drive.files[root.id] = root.copy(version = null)
        repeat(2) { other.scan("g") }
        assertEquals(6, drive.reads.size)
        drive.files[root.id] = root
        other.scan("g")
        drive.create(root.name, drive.bytes.getValue(root.id))
        drive.delete(root.id)
        assertNotEquals(root.id, other.scan("g").roots.single().id)
        assertEquals(8, drive.reads.size)
        assertEquals(1, directory.listFiles()!!.size)
        assertThrows(DriveDataException::class.java) { other.scan("foreign") }
        assertEquals(9, drive.reads.size)
    }

    @Test fun `再起動後に全件をキャッシュから読んでも共有先を省略した確認で再取得しない`() {
        seed(2)
        val expected = worker().scan("g")
        drive.reads.clear()
        val restarted = worker()
        assertEquals(expected, restarted.scan("g"))
        assertEquals(expected, restarted.scan())
        assertTrue(drive.reads.isEmpty())
        assertEquals(3, drive.pages)
    }

    @Test fun `再取得がなくても一覧の検査中に停止できる`() {
        seed(256)
        worker().scan("g")
        drive.reads.clear()
        var checks = 0
        val proofs = V2Proofs("account", metadataDirectory = directory) {
            if (++checks == 2) throw InterruptedIOException()
        }
        assertThrows(InterruptedIOException::class.java) { V2Transfer(drive, proofs).scan("g") }
        assertTrue(drive.reads.isEmpty())
        assertEquals(256, worker().scan("g").deltas.size)
        assertTrue(drive.reads.isEmpty())
    }

    @Test fun `削除の直前に版が変わった受領記録を再検査し不正なら削除しない`() {
        seed(0)
        val transfer = worker()
        val ack = transfer.ack("g", Acknowledgement("A", state), 1)
        transfer.scan("g")
        drive.reads.clear()
        drive.files[ack.id] = drive.files.getValue(ack.id).copy(version = 2)
        drive.bytes.getValue(ack.id)[0]++
        assertThrows(DriveDataException::class.java) { transfer.delete(ack) }
        assertEquals(listOf(ack.id), drive.reads)
        assertTrue(ack.id in drive.files)
    }

    @Test fun `参加前は同じ通信内の一覧を照合し一覧から消えた目録を再利用しない`() {
        seed(2)
        val preview = V2Transfer(drive)
        val index = preview.scan()
        assertEquals(index, preview.scan("g"))
        assertEquals(3, drive.reads.size)
        drive.delete(index.deltas.first().id)
        assertEquals(index.deltas.last(), preview.scan().deltas.single())
        assertEquals(3, drive.reads.size)
        assertEquals(3, drive.pages)
    }
}
