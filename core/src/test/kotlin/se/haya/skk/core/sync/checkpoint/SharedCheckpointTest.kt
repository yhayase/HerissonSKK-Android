package se.haya.skk.core.sync.checkpoint

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.dictionary.BackupRecord.Candidate
import se.haya.skk.core.dictionary.BackupRecord.Usage
import se.haya.skk.core.sync.checkpoint.CheckpointRow.History
import se.haya.skk.core.sync.checkpoint.CheckpointRow.Setting
import se.haya.skk.core.sync.checkpoint.CheckpointRow.Use
import se.haya.skk.core.sync.checkpoint.CheckpointRow.Word

internal open class FileStore(val directory: File) : CheckpointStore {
    var created = 0
    var fetched = 0
    var sentBytes = 0L
    var receivedBytes = 0L
    var failWrite = false

    override fun create(kind: ChunkKind, plaintext: ByteArray): String {
        if (failWrite) throw IOException("空き容量不足")
        require(plaintext.size in 1..kind.maxBytes)
        val id = "$kind-${++created}"
        File(directory, id).writeBytes(plaintext)
        sentBytes += plaintext.size
        return id
    }

    override fun open(kind: ChunkKind, id: String): InputStream {
        require(id.startsWith("$kind-"))
        fetched++
        val file = File(directory, id)
        receivedBytes += file.length()
        return file.inputStream()
    }
}

class SharedCheckpointTest {
    @get:Rule val temporary = TemporaryFolder()
    private val work by lazy { temporary.newFolder() }
    private val scratch get() = File(work, "skk-checkpoint-work")
    private val store by lazy { FileStore(temporary.newFolder()) }
    private val checkpoint by lazy { SharedCheckpoint(work, store) }
    private val metadata = CheckpointMetadata(10, mapOf("A" to 4, "B" to 7), 1, 2, 3)
    private val word = Word(Candidate("personal", "かな", 3, "仮名", "注釈", null, entryOrder = 5, annotationIsPersonal = true))
    private val filler = Setting("大", "a".repeat(4096))
    private fun read(index: CheckpointIndex) = buildList { checkpoint.read(index) { add(it) } }

    @Test fun orderedValuesAndTombstonesRoundTripAndReuseOnlyCurrentParent() {
        val use = Use(Usage("かな", "仮名", null, "仮名", 7))
        val history = History(PredictionHistoryEntry("かな", "仮名", count = 12, lastUsedSequence = 5, suffix = "次"))
        val rows = listOf(word, word.copy(value = word.value.copy(okuriCondition = "な")), use, history,
            history.copy(value = history.value.copy(suffix = null, opening = true)), Setting("将来", null))
        val original = checkpoint.build(metadata, rows.asSequence())
        val buffer = ByteArrayOutputStream()
        original.writeTo(buffer)
        val restored = CheckpointIndex.readFrom(buffer.toByteArray().inputStream())
        assertEquals(original, restored)
        assertEquals(rows.toSet(), read(restored).toSet())
        val repeated = checkpoint.build(metadata, rows.reversed().asSequence(), restored)
        assertEquals(original, repeated)
        assertEquals(1, store.created)
        val newest = listOf(word.copy(generation = 2, deleted = true), use.copy(deleted = true),
            history.copy(value = history.value.copy(count = 15)))
        val updated = checkpoint.update(restored, metadata, newest.asSequence())
        assertEquals(rows.toSet() - setOf(word, use, history) + newest, read(updated).toSet())
        assertTrue(updated.chunkIds.intersect(original.chunkIds).isEmpty())
        assertTrue(checkpoint.build(metadata, rows.asSequence(), updated).chunkIds.intersect(original.chunkIds).isEmpty())
    }

    @Test fun usageAllowsLineBreaksAndOnlyTombstonesCanHaveZeroSequence() {
        val usage = Usage("かな", "仮名", null, "仮名\r\n🐾", 1)
        val live = Use(usage)
        val deleted = Use(usage.copy(lastUsedSequence = 0), deleted = true)
        val index = checkpoint.build(metadata, sequenceOf(live))
        assertEquals(listOf(live), read(index))
        assertEquals(listOf(deleted), read(checkpoint.update(index, metadata, sequenceOf(deleted))))
        val invalid = listOf(
            deleted.copy(deleted = false),
            Use(usage.copy(lastUsedSequence = -1), deleted = true),
            Use(usage.copy(committedText = "")),
            Use(usage.copy(committedText = "語\u0000")),
            Use(usage.copy(committedText = "語\t")),
            Use(usage.copy(committedText = "語\u007f"), deleted = true),
            Use(usage.copy(committedText = "語\ud800")),
        )
        for (row in invalid) {
            assertThrows(IllegalArgumentException::class.java) { checkpoint.build(metadata, sequenceOf(row)) }
        }
        val malformed = deleted.encode()
        malformed.data[malformed.data.lastIndex] = 0
        assertThrows(IllegalArgumentException::class.java) { malformed.decode() }
    }

    @Test fun sparseUpdatesReadNoBasesAndKeepOneLatestValue() {
        val original = checkpoint.build(metadata, sequenceOf(filler, word))
        val first = checkpoint.update(original, metadata, sequenceOf(word.copy(deleted = true)))
        assertEquals(0, store.fetched)
        assertEquals(1, first.newChunksSince(original).size)
        val edited = word.copy(value = word.value.copy(ordinal = 7), generation = 1)
        val second = checkpoint.update(first, metadata, sequenceOf(word, edited))
        assertEquals(1, store.fetched)
        assertEquals(original.partitions.single().base, second.partitions.single().base)
        assertEquals(1, second.partitions.single().overlay.size)
        val retry = checkpoint.update(second, metadata, sequenceOf(edited))
        assertEquals(second, retry)
        assertEquals(3, store.created)
        val reads = store.fetched
        assertEquals(second, checkpoint.update(second, metadata, emptySequence()))
        assertEquals(reads, store.fetched)
        assertEquals(setOf(filler, edited), read(second).toSet())
    }

    @Test fun compactionThresholdsIncludeOneQuarterAndExcludeExactly16MiB() {
        assertEquals(setOf(1), compactionTargets(listOf(400, 400), listOf(99, 100)))
        val bases = List(128) { 1024L * 1024 }
        val overlays = MutableList(128) { 128L * 1024 }
        assertTrue(compactionTargets(bases, overlays).isEmpty())
        overlays[19]++
        assertEquals(setOf(19), compactionTargets(bases, overlays))
    }

    @Test fun compactionRebuildsAndSplitsOnlyAffectedRange() {
        val large = Setting("一", "a".repeat(900_000))
        val other = Setting("二", "b".repeat(900_000))
        val original = checkpoint.build(metadata, sequenceOf(large, other))
        val added = Setting("三", "c".repeat(300_000))
        val updated = checkpoint.update(original, metadata, sequenceOf(added))
        assertEquals(3, updated.partitions.size)
        assertEquals(1, store.fetched)
        assertTrue(updated.partitions.all { it.overlay.isEmpty() })
        assertEquals(setOf(large, other, added), read(updated).toSet())
    }

    @Test fun longRecordIsValidatedBeforeDeliveryAndTruncatedOrExtendedChunksFail() {
        val long = word.copy(value = word.value.copy(annotation = "語".repeat(800_000)))
        val index = checkpoint.build(metadata, sequenceOf(long))
        assertEquals(3, index.chunks.size)
        assertEquals(listOf(long), read(index))
        val last = File(store.directory, index.chunks.last().id)
        val bytes = last.readBytes()
        for (corrupt in listOf(bytes.copyOf(bytes.size - 1), bytes + 0, bytes.clone().also { it[0]++ })) {
            last.writeBytes(corrupt)
            var delivered = false
            assertThrows(Exception::class.java) { checkpoint.read(index) { delivered = true } }
            assertFalse(delivered)
        }
    }

    @Test fun rejectsMalformedMetadataAndRowsEvenWithUpdatedDigest() {
        val index = checkpoint.build(metadata, sequenceOf(word))
        val buffer = ByteArrayOutputStream()
        index.writeTo(buffer)
        val encoded = buffer.toByteArray()
        assertThrows(IllegalArgumentException::class.java) { CheckpointIndex.readFrom((encoded + 0).inputStream()) }
        encoded[7]++
        assertThrows(IllegalArgumentException::class.java) { CheckpointIndex.readFrom(encoded.inputStream()) }
        val ref = index.chunks.single()
        val file = File(store.directory, ref.id)
        val bytes = file.readBytes().also { it[0]++ }
        file.writeBytes(bytes)
        val wrongKey = index.partitions.single().copy(base = listOf(ref.copy(sha256 = digest(bytes))))
        assertThrows(IllegalArgumentException::class.java) { read(index.copy(partitions = listOf(wrongKey))) }
    }

    @Test fun failureLeavesParentReadableAndCleansPrivateScratchFiles() {
        val parent = checkpoint.build(metadata, sequenceOf(filler, word))
        store.failWrite = true
        assertThrows(IOException::class.java) { checkpoint.update(parent, metadata, sequenceOf(Setting("色", "白"))) }
        assertEquals(listOf("lock"), scratch.list()!!.toList())
        assertEquals(setOf(filler, word), read(parent).toSet())
    }

    @Test fun startupReclaimsAbandonedFilesWithoutFollowingLinksOrTouchingOtherData() {
        val prior = File(work, "checkpoint-unrelated").apply { mkdir() }
        val keep = File(prior, "run1.tmp").apply { writeText("保存") }
        val abandoned = File(scratch, "sort").apply { mkdirs() }
        val sibling = File(scratch, "other").apply { writeText("別用途") }
        File(abandoned, "run1.tmp").writeText("平文")
        File(abandoned, "overlay-0").writeText("平文")
        Files.createSymbolicLink(File(abandoned, "merge2.tmp").toPath(), prior.toPath())
        SharedCheckpoint(work, store)
        assertFalse(abandoned.exists())
        assertEquals("保存", keep.readText())
        assertEquals("別用途", sibling.readText())
    }

    @Test fun anotherInstanceCannotReclaimAnActiveSortAndCanRetryAfterRelease() {
        val long = Setting("長", "x".repeat(1_048_576))
        lateinit var competing: SharedCheckpoint
        val index = checkpoint.build(metadata, sequence {
            yield(long)
            val run = File(scratch, "sort").listFiles()!!.single()
            assertTrue(run.length() > 0)
            competing = SharedCheckpoint(File(work, "."), store)
            assertThrows(IOException::class.java) { competing.build(metadata, sequenceOf(word)) }
            assertTrue(run.exists())
            yield(word)
        })
        assertEquals(setOf(long, word), read(index).toSet())
        assertEquals(listOf(word), read(competing.build(metadata, sequenceOf(word))))
    }

    @Test fun duplicateKeysAcrossSortRunsKeepInputOrder() {
        val final = word.copy(generation = 2)
        val updates = sequence {
            yield(word)
            repeat(17) {
                yield(Setting("長", "a".repeat(1_048_576)))
                yield(word.copy(generation = it.toLong()))
            }
            yield(final)
        }
        val index = checkpoint.build(metadata, updates)
        val result = read(index)
        assertEquals(2, result.size)
        assertEquals(final, result.filterIsInstance<Word>().single())
    }
}
