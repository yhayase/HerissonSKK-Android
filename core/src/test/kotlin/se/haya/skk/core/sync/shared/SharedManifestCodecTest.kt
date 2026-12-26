package se.haya.skk.core.sync.shared

import java.io.EOFException
import org.junit.Assert.*
import org.junit.Test

class SharedManifestCodecTest {
    private val digest = "f".repeat(64)
    private fun file(id: String) = SharedFile(id, 100, digest)
    private val initial = SharedManifest.initial("group", "m0", "m1", "A", "スマートフォン", file("first"))
    private val time = SharedTime(0) { 0L }

    private fun SharedManifest.next(actor: String, change: SharedChange) = requireNotNull(
        VerifiedManifest(this, digest).propose(actor, "p$generation", "m${generation + 2}", time, change),
    ).candidate

    @Test fun allReferencesAndPositionsSurviveCanonicalRoundTrip() {
        val joined = initial.next("B", SharedChange.Join("タブレット", 0))
        val published = joined.next("B", SharedChange.Publish(file("delta"), 0, 1L..2L))
        val reserved = published.next("A", SharedChange.Reserve(setOf("first", "delta")))
        val removed = reserved.next("A", SharedChange.Remove("B", file("index")))
        val retiring = removed.next("A", SharedChange.Applied(1)).next("A", SharedChange.Retire)
        for (manifest in listOf(initial, joined, published, reserved, removed, retiring)) {
            assertEquals(initial.id, manifest.rootId)
            val bytes = SharedManifestCodec.encode(manifest)
            assertEquals(manifest, SharedManifestCodec.decode(bytes))
            val reversed = manifest.copy(members = manifest.members.toList().reversed().toMap())
            assertArrayEquals(bytes, SharedManifestCodec.encode(reversed))
        }
    }

    @Test fun rejectsUnknownTruncatedOversizedAndInconsistentInput() {
        val bytes = SharedManifestCodec.encode(initial)
        assertThrows(EOFException::class.java) { SharedManifestCodec.decode(bytes.copyOf(bytes.size - 1)) }
        for (invalid in listOf(bytes + 0, bytes.clone().apply { this[7]++ }, ByteArray(SharedManifestCodec.MAX_BYTES + 1))) {
            assertThrows(IllegalArgumentException::class.java) { SharedManifestCodec.decode(invalid) }
        }
        val published = initial.next("A", SharedChange.Publish(file("delta"), 0, 1L..3L))
        for (invalid in listOf(
            initial.copy(rootId = "other"), published.copy(rootId = "m1"), published.copy(nextId = "m0"),
            published.copy(position = 2), published.copy(parentDigest = null),
            published.copy(deltas = emptyList()), published.copy(removed = mapOf("A" to 1L)),
            published.copy(retiring = mapOf("first" to "m1")), published.copy(nextId = "delta"),
            published.copy(members = mapOf("A" to Member("A", "m1", 2, 3))),
            published.copy(deltas = listOf(published.deltas.single().copy(sequences = 1L..4L))),
            published.copy(reservations = mapOf("C" to ReadReservation(setOf("lost"), "m1"))),
        )) {
            assertThrows(IllegalArgumentException::class.java) { SharedManifestCodec.encode(invalid) }
        }
    }
}
