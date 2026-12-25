package se.haya.skk.sync.delta

import java.io.IOException
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.haya.skk.dictionary.*
import se.haya.skk.sync.SyncConflictException
import se.haya.skk.sync.shared.V2Writer
import se.haya.skk.sync.shared.validateV2Files
import se.haya.skk.sync.transfer.V2Transfer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class DeltaLongRunTest {
    private val context = RuntimeEnvironment.getApplication()
    private val group = UUID.randomUUID().toString()
    private val drive = ScaleDrive { now }
    private val transfer = V2Transfer(drive)
    private val devices = mutableListOf<Device>()
    private var now = 86_400_000L
    private val clock = DeltaClock({ now }, { now }, { 1 })

    private inner class Device(val actor: String) {
        val name = "$group-$actor.db"
        val db = SQLiteDictionaryRepository(context, name, DictionaryWriteFailpoint {},
            DictionaryDatabaseConfigurator {}, syncEnabled = { true })
        val store = SQLiteDeltaStore(db, group, actor)
        val coordinator = DeltaCoordinator(context, store, transfer, { 0L }, { emptyMap() }, { _, _ -> }, {}, clock)
        init {
            devices.add(this)
            val preview = coordinator.preview()
            coordinator.sync(group, actor, DeltaJoin(false, preview.local.revision, preview.shared?.evidence),
                creating = preview.datasetId == null)
        }
        fun sync() = coordinator.sync(group, actor)
        fun learn() = db.recordPredictionHistory("かな", "仮名", null, false) { true }
        fun count() = db.allPredictionHistory(db.dictionaryRevision()).sumOf { it.count }
    }

    @After fun close() {
        for (device in devices) {
            device.db.close()
            context.deleteDatabase(device.name)
        }
    }

    @Test fun repeatedSyncAcrossMembershipChanges() {
        val interval = if (System.getenv("SKK_DELTA_SCALE") == "1") 1 else 20
        val a = Device("A")
        val b = Device("B")
        var expected = 0
        var peer: Device? = b
        for (hour in interval..10_000 step interval) {
            now += interval * 3_600_000L
            when (hour) {
                2_000 -> {
                    a.db.clearPredictionHistory()
                    b.db.clearPredictionHistory()
                    expected = 0
                }
                3_000 -> peer = null
                5_400 -> {
                    assertTrue(a.coordinator.members(group).single { it.actor == "B" }.recommendRemoval)
                    val stale = transfer.scan()
                    assertTrue(stale.cuts.isEmpty())
                    assertTrue(stale.deltas.size >= 39)
                    a.coordinator.remove(group, "B")
                    b.learn()
                    val cut = transfer.scan().cuts.single()
                    val delayed = V2Transfer(object : V2Writer by drive {
                        override fun listNames() = drive.listNames().filterNot { it.id == cut.id }
                        override fun listV2Files() = validateV2Files(listNames())
                    })
                    DeltaCoordinator(context, b.store, delayed, { 0L }, { emptyMap() }, { _, _ -> }, {}, clock)
                        .sync(group, "B")
                    assertTrue(transfer.scan().deltas.any { it.header.dot.actor == "B" && it.header.dot.sequence > cut.sequence })
                    assertThrows(SyncConflictException::class.java) { b.sync() }
                }
                6_000 -> {
                    val c = Device("C")
                    assertEquals(expected, c.count())
                    peer = c
                }
            }
            if (hour % 60 == 0) {
                a.learn()
                expected++
                if (hour % 900 == 0) {
                    drive.loseResponse = true
                    assertThrows(IOException::class.java) { a.sync() }
                    assertFalse(drive.loseResponse)
                }
            }
            a.sync()
            if (hour % 24 == 0 || hour == 2_000) {
                peer?.let {
                    it.sync()
                    assertEquals("時刻 $hour", expected, it.count())
                }
            }
            assertTrue("時刻 $hour ファイル数 ${drive.peakFiles}", drive.peakFiles < 150)
        }
        val c = checkNotNull(peer)
        c.sync()
        assertEquals(expected, c.count())
        assertEquals(expected, a.count())
        val index = transfer.scan()
        assertEquals(setOf("A", "C"), index.membership.active)
        assertTrue(index.roots.any { it.id == index.cuts.single().rootId })
        assertTrue(index.roots.size <= 4)
        assertTrue(index.deltas.size <= 5)
        assertTrue(index.deltas.any { it.header.dot.actor == "B" && it.header.dot.sequence > index.cuts.single().sequence })
        assertTrue(index.acks.size <= 3)
        for (device in devices) assertEquals(0L, device.db.readStats.fullSnapshotReads)
        println("v2 同期 ${10_000 / interval} 回 最大ファイル数=${drive.peakFiles} 作成=${drive.created} 送信=${drive.sent} 受信=${drive.received}")
    }
}
