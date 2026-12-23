package se.haya.skk.core.sync.checkpoint

import java.io.File
import java.io.InputStream
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import se.haya.skk.core.dictionary.BackupRecord.Candidate
import se.haya.skk.core.dictionary.SkkDictionaryCodec
import se.haya.skk.core.sync.checkpoint.CheckpointRow.Word

/**
 * 実際の Drive と暗号化を含めず、区画本文の送受信と一時領域を計測します。
 * 一時ファイルを大量に書き込むため、次のコマンドで明示的に実行します。
 * ./gradlew :core:checkpointScale
 */
fun main() {
    val cases = listOf(
        CheckpointScale::personalDictionary64MiB,
        CheckpointScale::millionCandidates,
        CheckpointScale::scatteredUpdatesAcross256MiB,
    )
    for (run in cases) {
        val temporary = TemporaryFolder()
        temporary.create()
        try {
            run(CheckpointScale(temporary))
        } finally {
            temporary.delete()
        }
    }
}

private class CheckpointScale(private val temporary: TemporaryFolder) {
    private val work by lazy { temporary.newFolder() }
    private val remote by lazy { FileStore(temporary.newFolder()) }
    private val writer by lazy { SharedCheckpoint(work, remote) }
    private val metadata = CheckpointMetadata(1, mapOf("A" to 1))

    private fun measure(name: String, run: () -> Unit) {
        val directory = work
        val memory = ManagementFactory.getMemoryMXBean()
        val running = AtomicBoolean(true)
        var heap = 0L
        var disk = 0L
        val sampler = thread {
            while (running.get()) {
                heap = maxOf(heap, memory.heapMemoryUsage.used)
                disk = maxOf(disk, directory.walkTopDown().filter { it.isFile }.sumOf { it.length() })
                Thread.sleep(10)
            }
        }
        try {
            run()
        } finally {
            running.set(false)
            sampler.join()
            println("$name heapSampleMax=$heap scratchSampleMax=$disk heapLimit=${Runtime.getRuntime().maxMemory()}" +
                " put=${remote.created} sent=${remote.sentBytes} get=${remote.fetched} received=${remote.receivedBytes}")
        }
    }

    private fun candidate(i: Int, annotation: String? = null) =
        Word(Candidate("personal", "かな" + i.toString().padStart(7, '0'), 0, "仮名", annotation, null, entryOrder = i.toLong()))

    private fun verifyCount(index: CheckpointIndex, expected: Int) {
        var count = 0
        var total = 0L
        writer.read(index) {
            val value = (it as Word).value
            assertTrue(value.entryKey.endsWith(value.entryOrder.toString()))
            total += value.entryOrder
            count++
        }
        assertEquals(expected, count)
        assertEquals((expected - 1L) * expected / 2, total)
    }

    fun personalDictionary64MiB() = measure("SKK-64MiB") {
        val file = temporary.newFile()
        file.bufferedWriter().use { output ->
            repeat(65_536) { i ->
                val prefix = "かな" + i.toString().padStart(7, '0') + " /仮名;"
                output.write(prefix + "a".repeat(1024 - prefix.toByteArray().size - 2) + "/\n")
            }
        }
        assertEquals(SkkDictionaryCodec.MAX_FILE_BYTES.toLong(), file.length())
        // 独立した見出し語の行ごとに既存の SKK パーサーを通し、入力全体を配列にしません。
        val index = file.useLines { lines ->
            writer.build(metadata, lines.mapIndexed { i, line ->
                val entry = SkkDictionaryCodec.parseText(line).entries.single()
                val value = entry.candidates.single()
                Word(Candidate("personal", entry.key, 0, value.text, value.annotation, null, entryOrder = i.toLong()))
            })
        }
        verifyCount(index, 65_536)
    }

    fun millionCandidates() = measure("1M") {
        val index = writer.build(metadata, (0 until 1_000_000).asSequence().map { candidate(it) })
        verifyCount(index, 1_000_000)
    }

    fun scatteredUpdatesAcross256MiB() = measure("256MiB") {
        val padding = "a".repeat(1024 - candidate(0, "x").encode().size + 1)
        val count = 256 * 1024
        val parent = writer.build(metadata, (0 until count).asSequence().map { candidate(it, padding) })
        assertEquals(256, parent.partitions.size)
        assertEquals(256L * 1024 * 1024, remote.sentBytes)
        val cache = temporary.newFolder()
        val receiver = SharedCheckpoint(work, object : CheckpointStore {
            override fun create(kind: ChunkKind, plaintext: ByteArray): String = error("受信専用です")
            override fun open(kind: ChunkKind, id: String): InputStream {
                val file = File(cache, id)
                if (!file.exists()) remote.open(kind, id).use { input -> file.outputStream().use { input.copyTo(it) } }
                return file.inputStream()
            }
        })
        val changes = mutableListOf<Word>()
        for (i in parent.partitions.indices) {
            var remaining = if (i < 232) 4 else 3
            receiver.readPartition(parent, i) { row ->
                if (remaining-- > 0) {
                    changes.add(Word((row as Word).value.copy(annotation = "変更")))
                }
            }
        }
        assertEquals(1000, changes.size)
        val before = remote.sentBytes
        val reads = remote.fetched
        val child = writer.update(parent, CheckpointMetadata(2, mapOf("A" to 1001)), changes.asSequence())
        assertEquals(reads, remote.fetched)
        assertEquals(256, child.newChunksSince(parent).size)
        assertEquals(parent.partitions.map { it.base }, child.partitions.map { it.base })
        val uploaded = remote.sentBytes - before
        assertTrue(uploaded < 1024 * 1024)
        val received = remote.receivedBytes
        val pending = changes.toMutableSet()
        var rows = 0
        receiver.read(child) {
            if ((it as Word).value.annotation == "変更") assertTrue(pending.remove(it))
            rows++
        }
        assertEquals(count, rows)
        assertTrue(pending.isEmpty())
        assertEquals(uploaded, remote.receivedBytes - received)
        assertEquals(256, remote.fetched - reads)
        println("1000 edits put=256 sent=$uploaded get=${remote.fetched - reads} received=${remote.receivedBytes - received}")
    }
}
