package se.haya.skk.core.sync.rows

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.dictionary.BackupRecord.Candidate
import se.haya.skk.core.sync.checkpoint.CheckpointMetadata
import se.haya.skk.core.sync.checkpoint.CheckpointRow.History
import se.haya.skk.core.sync.checkpoint.CheckpointRow.Setting
import se.haya.skk.core.sync.checkpoint.CheckpointRow.Versioned
import se.haya.skk.core.sync.checkpoint.CheckpointRow.Word
import se.haya.skk.core.sync.checkpoint.EncodedRow
import se.haya.skk.core.sync.checkpoint.FileStore
import se.haya.skk.core.sync.checkpoint.SharedCheckpoint
import se.haya.skk.core.sync.checkpoint.encode
import se.haya.skk.core.sync.delta.VersionVector

class RowCodecTest {
    @get:Rule val temporary = TemporaryFolder()
    private val epochs = RowEpochs(RowStamp(2, "A"), RowStamp(1, "Z"), VersionVector(mapOf("B" to 3, "A" to 1)))
    private val word = Word(Candidate("personal", "かな", 0, "仮名", null, null))
    private val erased = RowMerge.local(word.copy(deleted = true), RowStamp(3, "B"), epochs)!!
    private val marker = RowMerge.reset(erased)!!
    private val entry = History(PredictionHistoryEntry("かな", "仮名", count = 4, previousWord = "前"))
    private val baseline = RowMerge.local(entry, RowStamp(4, "B"), epochs, joining = true)!!
    private val fromA = RowMerge.local(entry, RowStamp(5, "A"), epochs, baseline, increment = 2)!!
    private val fromB = RowMerge.local(entry, RowStamp(5, "B"), epochs, baseline, increment = 1)!!

    @Test fun canonicalMergeAndEpochBytesSurviveStreamingAndRejectPartialFrames() {
        val merged = RowMerge.merge(fromA, fromB, epochs)!!
        val reversed = RowMerge.merge(fromB, fromA, epochs)!!
        assertArrayEquals(RowCodec.encode(merged), RowCodec.encode(reversed))
        val metadata = RowCodec.encodeEpochs(epochs)
        assertArrayEquals(metadata, RowCodec.encodeEpochs(epochs.copy(clears = VersionVector(mapOf("A" to 1, "B" to 3)))))
        assertEquals(epochs, RowCodec.decodeEpochs(metadata))
        val rows = listOf(merged, erased, marker)
        val buffer = ByteArrayOutputStream()
        for (row in rows) RowCodec.writeTo(buffer, row)
        val input = buffer.toByteArray().inputStream()
        for (row in rows) assertEquals(row, RowCodec.readFrom(input))
        assertNull(RowCodec.readFrom(input))
        for (length in listOf(1, 2, 3, 4, RowCodec.encode(merged).size + 3)) {
            val partial = buffer.toByteArray().copyOf(length).inputStream()
            assertThrows(EOFException::class.java) { RowCodec.readFrom(partial) }
        }
        val huge = ByteBuffer.allocate(4).putInt(Int.MAX_VALUE).array()
        assertThrows(IllegalArgumentException::class.java) { RowCodec.readFrom(huge.inputStream()) }
    }

    @Test fun checkpointSeparatesLegacyRecordsAndResetsAndUpdatesVersionedRowsByIdentity() {
        val checkpoint = SharedCheckpoint(temporary.newFolder(), FileStore(temporary.newFolder()))
        val metadata = CheckpointMetadata(1, mapOf("B" to 1L))
        val rows = listOf(word, Versioned(erased), Versioned(marker), Versioned(fromA))
        val index = checkpoint.build(metadata, rows.asSequence())
        val merged = RowMerge.merge(fromA, fromB, epochs)!!
        val next = checkpoint.update(index, metadata, sequenceOf(Versioned(merged)))
        val read = buildList { checkpoint.read(next) { add(it) } }
        assertEquals(4, read.size)
        assertEquals(rows.toSet() - Versioned(fromA) + Versioned(merged), read.toSet())
        val restored = read.filterIsInstance<Versioned>().single { it.row.record is History }.row
        assertEquals(merged, RowMerge.merge(restored, fromA, epochs))
    }

    @Test fun invalidVersionKeyCounterVectorAndRecursiveWrapperAreRejected() {
        val bytes = RowCodec.encode(fromA)
        val raw = entry.encode()
        val withWrongKey = bytes.clone().apply { this[size - raw.data.size - 1]++ }
        val withWrongCount = bytes.clone().apply { this[size - 11]++ }
        for (bad in listOf(bytes.clone().apply { this[0]++ }, bytes + 0, withWrongKey, withWrongCount)) {
            assertThrows(IllegalArgumentException::class.java) { RowCodec.decode(bad) }
        }
        val metadata = RowCodec.encodeEpochs(epochs)
        val duplicate = metadata.clone().apply { this[size - 9] = 'A'.code.toByte() }
        assertThrows(IllegalArgumentException::class.java) { RowCodec.decodeEpochs(duplicate) }
        assertThrows(IllegalArgumentException::class.java) { RowCodec.decodeEpochs(metadata + 0) }

        val wrapped = Versioned(fromA).encode()
        val nested = bytes.copyOf(bytes.size - raw.data.size - 32) + wrapped.key.hexToByteArray() + wrapped.data
        assertThrows(IllegalArgumentException::class.java) { RowCodec.decode(nested) }
        val other = Versioned(marker).encode()
        val wrongRow = EncodedRow(wrapped.key, wrapped.data.copyOf(33) + other.data.copyOfRange(33, other.data.size))
        assertThrows(IllegalArgumentException::class.java) { wrongRow.decode() }
    }

    @Test fun largeRecordMaySpanMultipleChunks() {
        val record = Setting("追加設定", "あ".repeat(700_000))
        val large = RowMerge.local(record, RowStamp(10, "A"), epochs)!!
        val checkpoint = SharedCheckpoint(temporary.newFolder(), FileStore(temporary.newFolder()))
        val index = checkpoint.build(CheckpointMetadata(1, emptyMap()), sequenceOf(Versioned(large)))
        assertTrue(index.chunks.size > 1)
        assertEquals(listOf(Versioned(large)), buildList { checkpoint.read(index) { add(it) } })
    }
}
