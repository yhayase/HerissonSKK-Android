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
import se.haya.skk.core.dictionary.SkkDictionaryCandidate
import se.haya.skk.core.dictionary.SkkDictionaryCodec
import se.haya.skk.core.sync.delta.*
import se.haya.skk.core.sync.rows.*
import se.haya.skk.dictionary.*
import se.haya.skk.sync.SyncConflictException
import se.haya.skk.sync.SyncScheduler
import se.haya.skk.sync.shared.V2File
import se.haya.skk.sync.shared.V2Writer
import se.haya.skk.sync.shared.validateV2Files
import se.haya.skk.sync.transfer.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class DeltaCoordinatorTest {
    private val context = RuntimeEnvironment.getApplication()
    private val group = UUID.randomUUID().toString()
    private val databases = mutableListOf<Device>()
    private val day = 86_400_000L
    private var wall = 10 * day
    private var elapsed = 0L
    private var boot = 1
    private val clock = DeltaClock({ wall }, { elapsed }, { boot })
    private val drive = Drive()
    private val transfer = V2Transfer(drive)

    private inner class Drive : V2Writer {
        val times = mutableMapOf<String, Long>()
        var version: Long? = null
        val names = linkedMapOf<String, String>()
        val data = mutableMapOf<String, ByteArray>()
        val hidden = mutableSetOf<String>()
        val partsRead = mutableListOf<String>()
        var created = 0
        var beforeCreate: (String) -> Unit = {}
        var interrupt: (String) -> Unit = {}
        var onRead: (String) -> Unit = {}
        override fun listNames() = names.entries.reversed().asSequence().filterNot { it.key in hidden }
            .map { V2File(it.key, it.value, version, times[it.key]) }
        override fun listV2Files() = validateV2Files(listNames())
        override fun read(id: String, maxBytes: Int): ByteArray? {
            onRead(id)
            if (names.getValue(id).startsWith("${PREFIX}data-")) partsRead.add(id)
            return data[id]
        }
        override fun create(name: String, bytes: ByteArray): String {
            beforeCreate(name.removePrefix(PREFIX).substringBefore("-"))
            val id = "file_${++created}"
            names[id] = name
            times[id] = wall
            data[id] = bytes.copyOf()
            interrupt(name.removePrefix(PREFIX).substringBefore("-"))
            return id
        }
        override fun delete(id: String) {
            names.remove(id)
            times.remove(id)
            data.remove(id)
        }
    }

    private inner class Device(val actor: String) {
        val name = "$group-$actor.db"
        private fun open() = SQLiteDictionaryRepository(context, name,
            DictionaryWriteFailpoint {}, DictionaryDatabaseConfigurator {}, syncEnabled = { true })
        var db = open()
        val store get() = SQLiteDeltaStore(db, group, actor)
        var settings = emptyMap<String, String>()
        var failSettings = false
        val coordinator get() = DeltaCoordinator(context, store, transfer, { 0L }, { settings }, { _, merged ->
            if (failSettings) throw IOException()
            settings += merged
        }, {}, clock)
        init { databases.add(this) }

        fun restart() {
            db.close()
            db = open()
        }
        fun join(preview: DeltaSetup = coordinator.preview(), take: Boolean = false) {
            coordinator.sync(group, actor, DeltaJoin(take, preview.local.revision, preview.shared?.evidence),
                SyncScheduler.settingsDigest(preview.local.settings), preview.remoteDigest, preview.datasetId == null)
        }
        fun wave() = coordinator.sync(group, actor)
        fun register(word: String, key: String = "かな", registered: Boolean = true) {
            db.promotePersonalCandidate(key, SkkDictionaryCandidate(word), explicitlyRegistered = registered)
        }
        fun words(key: String = "かな") = db.lookup(key).personal!!.candidates(key).map { it.text }
        fun learn() = db.recordPredictionHistory("かな", "仮名", null, false) { true }
        fun count() = db.allPredictionHistory(db.dictionaryRevision()).sumOf { it.count }
    }

    @Test fun `重複区画の検証は同じ共有先と一覧でだけ再起動後も再利用する`() {
        val a = Device("A")
        a.register("仮名")
        a.join()
        val id = transfer.scan().roots.single().body.parts.single().file.id
        drive.create(drive.names.getValue(id), drive.data.getValue(id))
        drive.version = 1L
        val prefs = context.getSharedPreferences("proofs-$group", 0)
        fun scan(binding: String) = V2Transfer(drive, V2Proofs(binding, prefs)).scan(group)
        scan("first")
        drive.partsRead.clear()
        scan("first")
        assertTrue(drive.partsRead.isEmpty())
        scan("second")
        assertTrue(id in drive.partsRead)
        assertEquals(1, prefs.all.size)
    }

    @After fun close() {
        for (device in databases) {
            device.db.close()
            context.deleteDatabase(device.name)
        }
    }

    @Test fun `参加前は作業領域だけに統合し置換の再確認後は変更なしで本文を読まない`() {
        val a = Device("A")
        val b = Device("B")
        a.register("仮名")
        a.join()
        a.learn()
        a.wave()
        b.register("旧")
        val files = drive.created
        val preview = b.coordinator.preview()
        assertEquals(files, drive.created)
        assertEquals(1L, preview.shared!!.words)
        assertEquals(1L, preview.shared.history)
        assertEquals(listOf("旧"), b.words())
        assertNull(b.store.state())
        b.register("別")
        assertThrows(SyncConflictException::class.java) { b.join(preview, true) }
        assertNull(b.store.state())
        b.join(take = true)
        assertEquals(listOf("仮名"), b.words())
        assertEquals(1, b.count())
        a.wave()
        b.wave()
        val after = drive.created
        drive.partsRead.clear()
        repeat(3) { a.wave(); b.wave() }
        assertEquals(after, drive.created)
        assertTrue(drive.partsRead.isEmpty())
        assertEquals(0L, a.db.readStats.fullSnapshotReads)
        assertEquals(0L, b.db.readStats.fullSnapshotReads)
    }

    @Test fun `初回の中断と差分の応答消失を再起動後に再送し後続学習を一度だけ加える`() {
        val a = Device("A")
        a.learn()
        drive.interrupt = { if (it == "member") throw IOException() }
        assertThrows(IOException::class.java) { a.join() }
        assertNotNull(a.store.frozen())
        a.restart()
        drive.interrupt = {}
        a.coordinator.sync(group, "A", creating = true)
        val b = Device("B")
        b.join()
        a.learn()
        drive.interrupt = { if (it == "manifest") throw IOException() }
        assertThrows(IOException::class.java) { a.wave() }
        val frozen = a.store.frozen()!!
        assertNull(a.store.committedState())
        a.restart()
        a.learn()
        drive.interrupt = {}
        a.wave()
        b.wave()
        assertEquals(3, b.count())
        assertEquals(1, transfer.scan().deltas.count { it.header.dot == frozen.header.dot })
        assertEquals(3L, a.store.committedState()!!.applied["A"])
    }

    @Test fun `設定の保存が中断したら再起動して反映するまで受領を通知しない`() {
        val a = Device("A")
        val b = Device("B")
        a.settings = mapOf("key" to "元")
        b.settings = a.settings
        a.join()
        b.join()
        val previous = transfer.scan().acks.filter { it.ack.actor == "B" }
        a.settings = mapOf("key" to "新")
        a.wave()
        b.failSettings = true
        assertThrows(IOException::class.java) { b.wave() }
        assertNull(b.store.committedState())
        assertEquals(previous, transfer.scan().acks.filter { it.ack.actor == "B" })
        b.restart()
        b.failSettings = false
        b.wave()
        assertEquals(a.settings, b.settings)
        assertTrue(transfer.scan().acks.any { it.ack == Acknowledgement("B", b.store.committedState()!!) })
    }

    @Test fun `全置換を受け取ってから未送信の新規登録だけを残す`() {
        val a = Device("A")
        val b = Device("B")
        a.join()
        b.join()
        a.register("仮名")
        a.register("旧", "よみ", false)
        b.db.replacePersonal(SkkDictionaryCodec.parseText("べつ /別/"))
        b.wave()
        a.wave()
        b.wave()
        for (device in listOf(a,b)) {
            assertEquals(listOf("仮名"), device.words())
            assertTrue(device.words("よみ").isEmpty())
            assertEquals(listOf("別"), device.words("べつ"))
        }
    }

    @Test fun `除外の公開直前に同じ位置の辞書の複製を回収しても境界の辞書を復元できる`() {
        val a = Device("A")
        val b = Device("B")
        a.register("仮名")
        a.join()
        b.join()
        a.wave()
        val root = transfer.publishRoot(group, a.store.committedState()!!, a.store.epochs(), a.store::checkpointPage)
        val copy = drive.create(drive.names.getValue(root.id), drive.data.getValue(root.id))
        val collector = V2Transfer(drive)
        val target = collector.scan().roots.first { it.state == root.state }
        assertEquals(copy, target.id)
        drive.beforeCreate = { if (it == "cut") collector.delete(target) }
        a.coordinator.remove(group, "B")
        assertFalse(copy in drive.names)
        val index = transfer.scan()
        val cut = index.cuts.single()
        val protected = index.roots.single { it.id == cut.id }
        assertNotEquals(root.body.owner, protected.body.owner)
        assertEquals(root.digest, protected.digest)
        transfer.download(protected)
        assertEquals(setOf("A"), index.membership.active)
        val c = Device("C")
        c.join()
        assertEquals(listOf("仮名"), c.words())
    }

    @Test fun `除外を確認した端末は送信を止め境界の辞書は回収しない`() {
        val a = Device("A")
        val b = Device("B")
        a.join()
        b.join()
        wall += 90 * day
        assertTrue(a.coordinator.members(group).single { it.actor == "B" }.recommendRemoval)
        assertTrue(transfer.scan().cuts.isEmpty())
        a.coordinator.remove(group, "B")
        val cut = transfer.scan().cuts.single()
        b.register("遅延")
        assertThrows(SyncConflictException::class.java) { b.wave() }
        drive.hidden.add(cut.id)
        assertThrows(SyncConflictException::class.java) { b.wave() }
        drive.hidden.clear()
        assertNull(b.store.committedState())
        a.wave()
        elapsed += day
        a.wave()
        elapsed += day
        a.wave()
        assertTrue(transfer.scan().roots.any { it.id == cut.rootId })
        assertTrue(a.words().isEmpty())
    }

    @Test fun `欠番を補うまで自端末の差分は送らず未知の参加者を差分だけで追加しない`() {
        val a = Device("A")
        a.join()
        a.learn()
        val state = ReplicaState(Membership(setOf("C")))
        fun send(header: DeltaHeader) = transfer.publishDelta(group, header, RowEpochs(),
            DeltaDigest.delta(header, RowEpochs()).finish(), wall) { _, _ -> emptyList() }
        send(state.copy(applied = VersionVector(mapOf("C" to 1L))).next("C"))
        assertThrows(IOException::class.java) { a.wave() }
        send(state.next("C"))
        assertThrows(IOException::class.java) { a.wave() }
        assertFalse("C" in a.store.state()!!.membership.joined)
        assertTrue(transfer.scan().deltas.none { it.header.dot.actor == "A" })
        transfer.member(group, "C", "端末", wall)
        a.wave()
        assertEquals(2L, a.store.state()!!.applied["C"])
    }

    @Test fun `連続編集は32差分で統合し再起動をまたいで測定できた24時間だけを猶予に算入する`() {
        val a = Device("A")
        a.join()
        val initial = transfer.scan().roots.single()
        repeat(31) { a.learn(); a.wave() }
        assertEquals(1, transfer.scan().roots.size)
        a.learn()
        a.wave()
        val compacted = transfer.scan()
        assertEquals(2, compacted.roots.size)
        assertEquals(32, compacted.deltas.size)
        assertEquals(1, compacted.acks.size)
        elapsed += day / 2
        a.restart()
        a.wave()
        boot++
        elapsed = 10 * day
        wall += 100 * day
        a.wave()
        assertEquals(32, transfer.scan().deltas.size)
        elapsed += day / 2
        drive.partsRead.clear()
        a.wave()
        val retained = compacted.roots.single { it.id != initial.id }
        for (part in retained.body.parts) assertEquals(1, drive.partsRead.count { it == part.file.id })
        assertFalse(transfer.scan().roots.any { it.id == initial.id })
        assertEquals(29, transfer.scan().deltas.size)
        repeat(8) { a.wave() }
        assertTrue(transfer.scan().deltas.isEmpty())
        val b = Device("B")
        b.join()
        assertEquals(32, b.count())
    }

    @Test fun `並行する辞書は両方を統合し以後の参加者は統合済み辞書と不足差分だけを読む`() {
        val a = Device("A")
        a.register("甲")
        a.join()
        drive.hidden.addAll(drive.names.keys)
        val b = Device("B")
        b.register("乙")
        b.join()
        drive.hidden.clear()
        assertEquals(2, transfer.scan().roots.size)
        val c = Device("C")
        val preview = c.coordinator.preview()
        assertEquals(2L, preview.shared!!.words)
        c.join(preview)
        assertEquals(setOf("甲", "乙"), c.words().toSet())
        c.learn()
        c.wave()
        val index = transfer.scan()
        val combined = index.roots.single { it.state.applied.entries.size == 2 }
        val last = index.deltas.single { it.header.dot.actor == "C" }
        drive.partsRead.clear()
        val next = Device("D").coordinator.preview()
        assertEquals(2L, next.shared!!.words)
        assertEquals(1L, next.shared.history)
        assertEquals((combined.body.parts + last.body.parts).map { it.file.id }, drive.partsRead)
    }

    @Test fun `削除の直前に参加者が増えたら未受領の差分を残し猶予をやり直す`() {
        val a = Device("A")
        a.join()
        a.learn()
        a.wave()
        val delta = transfer.scan().deltas.single()
        wall += 7 * day
        a.wave()
        assertEquals(2, transfer.scan().roots.size)
        elapsed += day
        drive.onRead = { id ->
            if (id == delta.body.parts.single().file.id) {
                drive.onRead = {}
                transfer.member(group, "C", "端末", wall)
            }
        }
        assertThrows(IOException::class.java) { a.wave() }
        assertTrue("C" in a.store.state()!!.membership.active)
        assertTrue(delta.id in drive.names)
        transfer.ack(group, Acknowledgement("C", a.store.committedState()!!), wall)
        a.wave()
        assertTrue(delta.id in drive.names)
        elapsed += day
        a.wave()
        assertFalse(delta.id in drive.names)
    }

    @Test fun `既に受領した連番でも照合値が異なれば保全して止める`() {
        val a = Device("A")
        a.join()
        val b = Device("B")
        b.join()
        a.learn()
        a.wave()
        b.wave()
        val first = transfer.scan().deltas.single()
        drive.hidden.add(first.id)
        val digest = DeltaDigest.delta(first.header, first.epochs).finish()
        val other = transfer.publishDelta(group, first.header, first.epochs, digest, wall) { _, _ -> emptyList() }
        assertThrows(SyncConflictException::class.java) { b.wave() }
        assertEquals(1, b.count())
        assertTrue(first.id in drive.names && other.id in drive.names)
    }

    @Test fun `端末一覧で自分の除外を確認した後に古い一覧で送信しない`() {
        val a = Device("A")
        val b = Device("B")
        a.join()
        b.join()
        a.coordinator.remove(group, "B")
        val cut = transfer.scan().cuts.single()
        assertTrue(b.coordinator.members(group).single { it.actor == "B" }.removed)
        b.restart()
        drive.hidden.add(cut.id)
        assertTrue(b.coordinator.members(group).single { it.actor == "B" }.removed)
        assertTrue("B" in b.store.state()!!.membership.active)
        assertNull(b.store.committedState())
        b.learn()
        val before = drive.created
        assertThrows(SyncConflictException::class.java) { b.wave() }
        assertEquals(before, drive.created)
        assertNull(b.store.committedState())
    }

    @Test fun `未知の参加者の受領通知を保留しても同時に確認した他端末の除外を忘れない`() {
        val a = Device("A")
        val b = Device("B")
        val c = Device("C")
        a.join()
        b.join()
        c.join()
        a.coordinator.remove(group, "B")
        val cut = transfer.scan().cuts.single()
        val unknown = transfer.ack(group, Acknowledgement("X", ReplicaState(Membership(setOf("X")))), wall)
        assertThrows(IOException::class.java) { c.wave() }
        assertFalse("X" in c.store.state()!!.membership.joined)
        drive.hidden.addAll(listOf(cut.id, unknown.id))
        b.register("除外後")
        b.wave()
        c.restart()
        c.wave()
        assertEquals(0L, c.store.state()!!.membership.cuts["B"])
        assertTrue(c.words().isEmpty())
        assertTrue(c.coordinator.members(group).single { it.actor == "B" }.removed)

        // 除外後の差分を残したまま、参加中の端末の差分だけで統合の条件を判定します。
        drive.hidden.remove(cut.id)
        val rejected = transfer.scan().deltas.single()
        assertEquals(Dot("B", 1), rejected.header.dot)
        c.wave()
        val previous = transfer.scan().roots
        wall += 7 * day
        repeat(31) { c.learn(); c.wave() }
        assertEquals(previous, transfer.scan().roots)
        c.learn()
        c.wave()
        val compacted = transfer.scan()
        val clean = (compacted.roots - previous.toSet()).single()
        assertEquals(c.store.committedState(), clean.state)
        assertEquals(0L, clean.state.applied["B"])
        assertEquals(32L, clean.state.applied["C"])
        assertEquals(32, compacted.deltas.count { it.header.dot.actor == "C" })
        elapsed += day
        c.wave()
        assertEquals(33, transfer.scan().deltas.size)
        a.wave()
        assertTrue(a.words().isEmpty())
        assertEquals(32, a.count())
        c.wave()
        elapsed += day - 1
        c.restart()
        c.wave()
        assertEquals(33, transfer.scan().deltas.size)
        elapsed++
        repeat(10) { c.wave() }
        val retained = transfer.scan()
        assertEquals(listOf(rejected), retained.deltas)
        transfer.download(rejected)
        assertEquals(setOf(cut.rootId, clean.id), retained.roots.map { it.id }.toSet())
        val d = Device("D")
        d.join()
        assertTrue(d.words().isEmpty())
        assertEquals(32, d.count())
    }

    @Test fun `除外後の変更に参加中の端末が依存していれば統合と回収を止める`() {
        val a = Device("A")
        val b = Device("B")
        val c = Device("C")
        a.join()
        b.join()
        c.join()
        a.coordinator.remove(group, "B")
        val cut = transfer.scan().cuts.single()
        drive.hidden.add(cut.id)
        b.register("除外後")
        b.wave()
        c.wave()
        assertEquals(listOf("除外後"), c.words())
        c.learn()
        c.wave()
        drive.hidden.clear()
        val before = transfer.scan()
        val dependent = before.deltas.single { it.header.dot.actor == "C" }
        assertEquals(1L, dependent.header.context["B"])
        // 差分と受領通知の片方しか見えなくても、依存関係を無視しません。
        drive.hidden.add(dependent.id)
        a.wave()
        assertEquals(before.roots, transfer.scan().roots)
        drive.hidden.clear()
        drive.hidden.addAll(before.acks.filter { it.ack.actor == "C" }.map { it.id })
        a.wave()
        wall += 7 * day
        elapsed += day
        a.wave()
        assertEquals(before.roots, transfer.scan().roots)
        assertEquals(before.deltas, transfer.scan().deltas)
        assertTrue(a.words().isEmpty())
        assertEquals(0, a.count())
    }

    @Test fun `変更のない端末は7日ごとに一度だけ連絡し最新の通知を残す`() {
        val a = Device("A")
        a.register("仮名")
        a.join()
        val files = drive.created
        val position = a.store.committedState()
        drive.partsRead.clear()
        repeat(14) { week ->
            wall += 7 * day - 1L
            a.wave()
            assertEquals(files + week, drive.created)
            wall++
            a.wave()
            a.restart()
            a.wave()
            assertEquals(files + week + 1, drive.created)
            assertEquals(wall, transfer.scan().acks.single().timeMillis)
            assertEquals(position, a.store.committedState())
        }
        assertTrue(drive.partsRead.isEmpty())
        assertFalse(a.coordinator.members(group).single().recommendRemoval)
    }

    @Test fun `未統合の差分が4MiBに達したら32件未満でも統合する`() {
        val a = Device("A")
        a.join()
        a.settings = mapOf("key" to "x".repeat(3 * 1024 * 1024))
        a.wave()
        assertEquals(1, transfer.scan().roots.size)
        a.settings += "other" to "x".repeat(1024 * 1024)
        a.wave()
        val index = transfer.scan()
        assertEquals(2, index.deltas.size)
        assertTrue(index.deltas.sumOf { it.bytes } >= 4L * 1024 * 1024)
        assertEquals(2, index.roots.size)
        assertTrue(index.roots.any { it.state == a.store.committedState() })
    }

    @Test fun `端末一覧で判明した新規参加者の未受領は古い一覧に戻っても回収の猶予を取り消す`() {
        val a = Device("A")
        a.join()
        a.learn()
        a.wave()
        val delta = transfer.scan().deltas.single()
        wall += 7 * day
        a.wave()
        elapsed += day
        val member = transfer.member(group, "B", "端末", wall)
        val unknown = transfer.ack(group, Acknowledgement("X", ReplicaState(Membership(setOf("X")))), wall)
        assertEquals(setOf("A", "B"), a.coordinator.members(group).map { it.actor }.toSet())
        drive.hidden.addAll(listOf(member.id, unknown.id))
        a.restart()
        assertEquals(setOf("A", "B"), a.store.state()!!.membership.active)
        transfer.ack(group, Acknowledgement("B", a.store.committedState()!!), wall)
        a.wave()
        assertTrue(delta.id in drive.names)
        elapsed += day
        a.wave()
        assertFalse(delta.id in drive.names)
    }

    @Test fun `受領通知だけの参加者がいても検証時と同期時に確認した参加記録を残す`() {
        val a = Device("A")
        a.join()
        val unknown = transfer.ack(group, Acknowledgement("X", ReplicaState(Membership(setOf("X")))), wall)
        val b = transfer.member(group, "B", "端末B", wall)
        assertThrows(IOException::class.java) { a.coordinator.validate(group) }
        drive.hidden.add(b.id)
        val c = transfer.member(group, "C", "端末C", wall)
        assertThrows(IOException::class.java) { a.wave() }
        drive.hidden.addAll(listOf(unknown.id, c.id))
        a.restart()
        a.wave()
        assertEquals(setOf("A", "B", "C"), a.store.committedState()!!.membership.active)
    }

    @Test fun `除外境界を超過した辞書は適用位置を戻さず停止後の一覧に除外を表示する`() {
        val a = Device("A")
        val b = Device("B")
        a.join()
        b.join()
        a.wave()
        val root = transfer.publishRoot(group, a.store.committedState()!!, a.store.epochs(), a.store::checkpointPage)
        val rows = mutableListOf<SyncRow>()
        transfer.download(root) { rows.addAll(it) }
        b.register("登録")
        b.wave()
        a.wave()
        val before = a.store.state()!!
        assertEquals(1L, before.applied["B"])
        val cut = transfer.cut(group, "B", root.state, root.epochs) { after, limit ->
            rows.dropWhile { it.key <= after.orEmpty() }.take(limit)
        }
        assertTrue(a.coordinator.members(group).single { it.actor == "B" }.removed)
        drive.hidden.add(cut.id)
        a.restart()
        assertTrue(a.coordinator.members(group).single { it.actor == "B" }.removed)
        assertEquals(before, a.store.state())
        assertEquals(listOf("登録"), a.words())
        assertNull(a.store.committedState())
    }

    @Test fun `参加を確認した一覧に見えなかった差分は再出現と受領確認から24時間残す`() {
        val a = Device("A")
        a.join()
        a.learn()
        a.wave()
        val delta = transfer.scan().deltas.single()
        wall += 7 * day
        a.wave()
        elapsed += day
        drive.hidden.add(delta.id)
        transfer.member(group, "B", "端末", wall)
        assertTrue(a.coordinator.members(group).any { it.actor == "B" })
        a.restart()
        drive.hidden.clear()
        transfer.ack(group, Acknowledgement("B", a.store.committedState()!!), wall)
        a.wave()
        assertTrue(delta.id in drive.names)
        elapsed += day - 1
        a.wave()
        assertTrue(delta.id in drive.names)
        elapsed++
        a.wave()
        assertFalse(delta.id in drive.names)
    }
}
