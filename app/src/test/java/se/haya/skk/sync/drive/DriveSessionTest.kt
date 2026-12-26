package se.haya.skk.sync.drive

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import se.haya.skk.core.sync.SyncCodec
import se.haya.skk.core.sync.SyncData
import se.haya.skk.core.sync.SyncMerge
import java.io.IOException
import java.time.Instant
import java.util.UUID

class DriveSessionTest {
    private class MemoryDrive : DriveTransport {
        val files = mutableMapOf<DriveFile, ByteArray>()
        var writes = 0
        var beforeCreate: (() -> Unit)? = null
        override fun list() = files.keys.toSet()
        override fun read(file: DriveFile) = files.getValue(file)
        override fun write(name: String, previous: DriveFile?, encrypted: ByteArray) {
            if (previous != null) files.remove(previous)
            if (previous == null) beforeCreate?.invoke()
            writes++
            val created = previous?.createdTime ?: Instant.ofEpochSecond(writes.toLong())
            files[DriveFile(previous?.id ?: UUID.randomUUID().toString(), name, writes.toString(), created)] = encrypted
        }
    }

    private val drive = MemoryDrive()
    private val recovery = DriveCrypto.generate()
    private val key = DriveCrypto.recoveryKey(recovery, recovery)
    private val id = UUID.randomUUID().toString()
    private fun snapshot(device: String) = SyncCodec.encode(
        SyncMerge.merge(device, null, SyncData(settings = mapOf("key" to "機密の入力設定")), emptyList()),
    )
    private val bytes = snapshot(id)
    private val session = DriveSession(drive, key)

    @Test fun onlyMatchingConfirmedKeysCanReadAndPublish() {
        assertThrows(DriveKeyException::class.java) { DriveCrypto.recoveryKey(recovery, DriveCrypto.generate()) }
        assertThrows(DriveKeyException::class.java) { DriveCrypto.recoveryKey(null, "short") }
        assertTrue(session.readAll().isEmpty())
        session.publish(id, bytes)
        val first = drive.files.values.single()
        assertFalse(first.decodeToString().contains("機密の入力設定"))
        val other = DriveSession(drive, DriveCrypto.recoveryKey(null, DriveCrypto.generate()))
        assertThrows(DriveKeyException::class.java) { other.readAll() }
        assertThrows(DriveDataException::class.java) { other.publish(id, bytes) }
        val restored = DriveSession(drive, DriveCrypto.recoveryKey(null, recovery))
        assertArrayEquals(bytes, restored.readAll().single())
        restored.publish(id, bytes)
        assertFalse(first.contentEquals(drive.files.values.single()))
    }

    @Test fun tamperingOrRenamingInvalidatesTheEntireRead() {
        session.readAll()
        session.publish(id, bytes)
        val file = drive.files.keys.single()
        val encrypted = drive.files.remove(file)!!
        drive.files[file.copy(name = file.name + "2")] = encrypted
        assertThrows(DriveKeyException::class.java) { session.readAll() }
        drive.files.clear()
        drive.files[file] = encrypted.apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
        assertThrows(DriveKeyException::class.java) { session.readAll() }
        assertThrows(DriveDataException::class.java) { session.publish(id, bytes) }
        assertTrue(drive.writes == 1)
    }

    @Test fun simultaneousDifferentKeysElectFirstCreationAndAllowRejoining() {
        val peer = UUID.randomUUID().toString()
        val loser = DriveSession(drive, DriveCrypto.recoveryKey(null, DriveCrypto.generate()))
        loser.readAll()
        session.readAll()
        // 両方が空の一覧を確認した後、後発のリクエストが先に Drive に届きます。
        drive.beforeCreate = {
            drive.beforeCreate = null
            session.publish(id, bytes)
        }
        assertThrows(DriveKeyException::class.java) { loser.publish(peer, snapshot(peer)) }
        assertTrue(drive.files.size == 2)
        assertThrows(DriveKeyException::class.java) { loser.readAll() }
        assertThrows(DriveDataException::class.java) { loser.publish(peer, snapshot(peer)) }
        val rejoined = DriveSession(drive, DriveCrypto.recoveryKey(null, recovery))
        assertArrayEquals(bytes, rejoined.readAll().single())
        rejoined.publish(peer, snapshot(peer))
        assertTrue(drive.files.size == 3)
        assertTrue(session.readAll().size == 2)
        drive.files.values.first().apply { this[0] = (first().toInt() xor 1).toByte() }
        assertThrows(DriveKeyException::class.java) { session.readAll() }
    }

    @Test fun simultaneousCreatesCanExceedTotalAndFurtherReadsPreserveBothFiles() {
        val peer = UUID.randomUUID().toString()
        val limit = DriveCrypto.seal(key, "test", bytes).size
        val first = DriveSession(drive, key, maxTotal = limit)
        val second = DriveSession(drive, key, maxTotal = limit)
        first.readAll()
        second.readAll()
        val createFirst = first.preparePublish(id, bytes)
        val createSecond = second.preparePublish(peer, snapshot(peer))
        // 両端末が空の一覧を再確認してから、両方の作成が完了します。
        drive.beforeCreate = {
            drive.beforeCreate = null
            createSecond()
        }
        createFirst()
        val saved = drive.files.toMap()
        assertEquals(2, saved.size)
        assertTrue(saved.values.sumOf { it.size } > limit)
        for (reader in listOf(first, second)) {
            assertThrows(DriveDataException::class.java) { reader.readAll() }
            assertThrows(DriveDataException::class.java) { reader.publish(id, bytes) }
        }
        assertEquals(saved, drive.files)
        assertEquals(2, drive.writes)
    }

    @Test fun preparedWriteRequiresTheSameReadAndCanOnlyRunOnce() {
        session.readAll()
        val stale = session.preparePublish(id, bytes)
        session.readAll()
        assertThrows(DriveDataException::class.java) { stale() }
        val publish = session.preparePublish(id, bytes)
        publish()
        assertThrows(DriveDataException::class.java) { publish() }
        assertEquals(1, drive.writes)
    }

    @Test fun competingFirstUploadAndAccountChangesBlockStaleWrites() {
        val peer = UUID.randomUUID().toString()
        session.readAll()
        val other = DriveSession(drive, key)
        other.readAll()
        other.publish(peer, snapshot(peer))
        assertThrows(IOException::class.java) { session.publish(id, bytes) }
        session.readAll()
        session.publish(id, bytes)
        assertTrue(drive.files.size == 2)
        var connected = true
        val stale = DriveSession(drive, key) { if (!connected) throw DriveAuthException() }
        stale.readAll()
        connected = false
        assertThrows(DriveAuthException::class.java) { stale.publish(id, bytes) }
        assertTrue(drive.writes == 2)
    }
}
