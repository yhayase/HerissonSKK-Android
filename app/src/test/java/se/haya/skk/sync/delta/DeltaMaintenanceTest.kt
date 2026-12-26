package se.haya.skk.sync.delta

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.haya.skk.core.sync.checkpoint.CheckpointRow.Setting
import se.haya.skk.core.sync.delta.*
import se.haya.skk.core.sync.rows.*
import se.haya.skk.sync.shared.V2Writer
import se.haya.skk.sync.transfer.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class DeltaMaintenanceTest {
    @Test fun `参加後に毎日再起動しても古い辞書を順に検証し回収には別途24時間待つ`() {
        val context = RuntimeEnvironment.getApplication()
        val group = UUID.randomUUID().toString()
        val drive = ScaleDrive()
        val reads = mutableListOf<String>()
        val transfer = V2Transfer(object : V2Writer by drive {
            override fun read(id: String, maxBytes: Int): ByteArray? {
                reads.add(id)
                return drive.read(id, maxBytes)
            }
        })
        val day = 86_400_000L
        var boot = 1
        var elapsed = 0L
        val clock = DeltaClock({ boot * day }, { elapsed }, { boot })
        fun root(n: Long): RemoteRoot {
            val state = ReplicaState(Membership(setOf("A")), VersionVector(mapOf("A" to n)))
            val epochs = RowEpochs()
            val row = RowMerge.local(Setting("a", n.toString()), RowStamp(n, "A"), epochs)!!
            return transfer.publishRoot(group, state, epochs) { after, _ ->
                if (after == null) listOf(row) else emptyList()
            }
        }
        val old = mutableListOf(root(1), root(3))
        val latest = root(4)
        transfer.ack(group, Acknowledgement("A", old.first().state), 1)
        transfer.ack(group, Acknowledgement("A", latest.state), 2)
        fun collect(joining: Boolean = false): List<String> {
            val index = transfer.scan(group)
            val maintenance = DeltaMaintenance(context, group, "A", clock)
            reads.clear()
            if (joining) {
                for (root in DeltaInput(index, null).roots) {
                    transfer.download(root)
                    maintenance.remember(root)
                }
            }
            maintenance.collect(index, latest.state, transfer) {}
            val parts = index.roots.map { it.body.parts.single().file.id }
            return reads.filter { it in parts }
        }
        assertEquals(listOf(latest.body.parts.single().file.id), collect(joining = true))
        val checked = mutableSetOf<String>()
        repeat(3) { i ->
            boot++
            if (i == 1) old.add(root(2)) // 遅れて一覧に現れた辞書も検証します。
            assertTrue(checked.add(collect().single()))
        }
        assertEquals(old.map { it.body.parts.single().file.id }.toSet(), checked)
        assertEquals(1, transfer.scan(group).acks.size)
        elapsed = day / 2
        assertTrue(collect().isEmpty())
        boot++
        elapsed = 0
        assertTrue(collect().isEmpty())
        elapsed = day / 2 - 1
        assertTrue(collect().isEmpty())
        assertEquals(4, transfer.scan(group).roots.size)
        elapsed++
        collect()
        assertEquals(latest.id, transfer.scan(group).roots.single().id)
    }
}
