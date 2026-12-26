package se.haya.skk.sync

import org.junit.Assert.*
import org.junit.Test
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.dictionary.BackupRecord.Candidate
import se.haya.skk.core.dictionary.BackupRecord.Usage
import se.haya.skk.core.sync.JoinEvidence
import se.haya.skk.core.sync.SyncChanges
import se.haya.skk.core.sync.SyncCodec
import se.haya.skk.core.sync.SyncData
import se.haya.skk.core.sync.SyncLearningReset
import se.haya.skk.dictionary.LocalSyncSnapshot
import se.haya.skk.dictionary.SyncChangeRevisions
import se.haya.skk.sync.drive.DriveCrypto
import se.haya.skk.sync.drive.DriveAuthException
import se.haya.skk.sync.drive.DriveDataException
import se.haya.skk.sync.drive.DriveFile
import se.haya.skk.sync.drive.DriveSession
import se.haya.skk.sync.drive.DriveTransport
import java.io.IOException

class SyncCoordinatorTest {
    private class MemoryDrive : DriveTransport {
        val files = mutableMapOf<DriveFile, ByteArray>()
        var writes = 0
        var failAfterWrite = false
        var failBeforeWrite = false
        override fun list() = files.keys.toSet()
        override fun read(file: DriveFile) = files.getValue(file)
        override fun write(name: String, previous: DriveFile?, encrypted: ByteArray) {
            if (failBeforeWrite) throw IOException()
            if (previous != null) files.remove(previous)
            files[DriveFile(name, name, (++writes).toString())] = encrypted
            if (failAfterWrite) throw IOException()
        }
    }

    private val drive = MemoryDrive()
    private val key = DriveCrypto.generate().let { DriveCrypto.recoveryKey(it, it) }
    private fun session() = DriveSession(drive, key)

    private class Device(
        val id: String,
        data: SyncData,
    ) {
        var snapshot = LocalSyncSnapshot(data.copy(settings = emptyMap()), SyncChanges(), 0, null, null)
        var settings = data.settings
        var settingsGeneration = 0L
        var settingsRace: (() -> Unit)? = null
        var race: (() -> Unit)? = null
        var learningReset = SyncLearningReset()
        var authorized = true
        fun edit(data: SyncData, changes: SyncChanges = SyncChanges()) {
            snapshot = LocalSyncSnapshot(data, changes, snapshot.revision + 1,
                snapshot.accountBinding, snapshot.baseline)
        }
        fun confirmedResume(session: DriveSession): Boolean =
            sync(session, confirmedRevision = snapshot.revision, confirmedRemote = remoteDigest(session.readAll()))

        fun sync(
            session: DriveSession,
            binding: String = "account",
            takeShared: Boolean = false,
            confirmedRevision: Long = snapshot.revision,
            confirmedRemote: String? = if (takeShared) remoteDigest(session.readAll()) else null,
            evidence: () -> JoinEvidence? = { null },
        ): Boolean = SyncCoordinator(
            snapshot = { snapshot },
            apply = { original, merged, bound, baseline, expectedGeneration, reset ->
                settingsRace?.invoke()
                settingsRace = null
                race?.invoke()
                race = null
                if (original.revision != snapshot.revision ||
                    (expectedGeneration != null && expectedGeneration != settingsGeneration)) false else {
                    learningReset = reset
                    snapshot = LocalSyncSnapshot(merged.copy(settings = emptyMap()),
                        SyncChanges(), snapshot.revision + 1, bound, baseline)
                    true
                }
            },
            settingsGeneration = { settingsGeneration },
            readSettings = { settings },
            applySettings = { original, merged ->
                settings = settings + merged.filter { (k, _) -> settings[k] == original[k] }
            },
            checkBinding = { if (!authorized) throw DriveAuthException() },
            validateSettings = { _, _ -> },
        ).sync(id, binding, takeShared, confirmedRevision, SyncScheduler.settingsDigest(settings), confirmedRemote, session, evidence)
    }

    private fun word(text: String) = Candidate("personal", text, 0, text, null, null)
    private fun history(count: Int) = PredictionHistoryEntry("よみ", "語", null, count, 1, false)

    private val candidate = word("語").copy(entryKey = "よみ")
    private val learned = SyncData(listOf(candidate), listOf(Usage("よみ", "語", null, "語", 1)), listOf(history(3)))

    private fun Device.reregister() {
        edit(SyncData(), SyncChanges(deleted = listOf(candidate)))
        assertTrue(sync(session()))
        edit(learned, SyncChanges(registered = listOf(candidate)))
        assertTrue(sync(session()))
        assertEquals(learned, snapshot.data)
    }

    private fun sharedDevice() = Device("a", learned).apply {
        assertTrue(sync(session()))
        reregister()
    }

    @Test fun initialDeletionRemovesConfirmedReregistrationAndLearning() {
        val a = sharedDevice()
        val b = Device("b", learned)
        val preview = remoteDigest(session().readAll())
        b.edit(SyncData(), SyncChanges(deleted = listOf(candidate)))
        assertTrue(b.sync(session(), confirmedRevision = 0, confirmedRemote = preview))
        assertEquals(SyncData(), b.snapshot.data)
        assertTrue(a.sync(session()))
        assertEquals(SyncData(), a.snapshot.data)
    }

    @Test fun initialReregistrationKeepsOnlyFreshLearningAndSharedOrder() {
        val a = sharedDevice()
        val other = candidate.copy(text = "読み", ordinal = 1)
        val ordered = listOf(candidate, other)
        a.edit(learned.copy(candidates = ordered))
        assertTrue(a.sync(session()))
        val b = Device("b", learned)
        val preview = remoteDigest(session().readAll())
        val fresh = SyncData(listOf(candidate), listOf(Usage("よみ", "語", null, "新", 1)), listOf(history(1)))
        b.edit(fresh, SyncChanges(deleted = listOf(candidate), registered = listOf(candidate)))
        assertTrue(b.sync(session(), confirmedRevision = 0, confirmedRemote = preview))
        val expected = fresh.copy(candidates = ordered)
        assertEquals(expected, b.snapshot.data)
        assertTrue(a.sync(session()))
        assertEquals(expected, a.snapshot.data)
    }

    // 確認時点の記録だけを保存し、ワーカーの再試行ごとに読み直します。
    private fun Device.pendingJoin(): () -> Boolean {
        val revision = snapshot.revision
        val preview = session().readAll()
        val saved = JoinEvidence.capture(preview.map(SyncCodec::decode)).encode()
        return { sync(session(), confirmedRevision = revision, confirmedRemote = remoteDigest(preview)) {
            JoinEvidence.decode(saved)
        } }
    }

    @Test fun clearDuringFirstJoinDiscardsLearningThroughRetryAndInvalidatesQueuedHistoryOnce() {
        val a = Device("a", SyncData())
        val b = Device("b", learned)
        assertTrue(a.sync(session()))
        val join = b.pendingJoin()
        a.edit(SyncData(), SyncChanges(clearHistory = true))
        assertTrue(a.sync(session()))
        b.race = { b.edit(learned.copy(history = listOf(history(4)))) }
        assertFalse(join())
        assertFalse(b.learningReset.history)

        drive.failBeforeWrite = true
        assertThrows(IOException::class.java) { join() }
        assertTrue(b.learningReset.history)
        assertEquals(learned.copy(history = emptyList()), b.snapshot.data)
        drive.failBeforeWrite = false
        assertTrue(join())
        assertFalse(b.learningReset.history)
        assertTrue(a.sync(session()))
        assertEquals(learned.copy(history = emptyList()), a.snapshot.data)

        b.edit(b.snapshot.data.copy(history = listOf(history(1))))
        assertTrue(b.sync(session()))
        assertTrue(a.sync(session()))
        assertEquals(listOf(history(1)), a.snapshot.data.history)
    }

    @Test fun replacementDuringFirstJoinKeepsBothHistoriesAndUnsentRegistration() = checkJoinReplacement(false)

    @Test fun restoreDuringFirstJoinReplacesBothHistoriesAndKeepsUnsentRegistration() = checkJoinReplacement(true)

    private fun checkJoinReplacement(restore: Boolean) {
        val a = Device("a", SyncData())
        val b = Device("b", learned)
        assertTrue(a.sync(session()))
        val join = b.pendingJoin()
        val explicit = word("登録")
        b.edit(learned.copy(candidates = listOf(candidate, word("通常学習"), explicit)),
            SyncChanges(registered = listOf(explicit)))
        val shared = SyncData(listOf(word("共有")),
            usage = if (restore) listOf(Usage("共有", "共有", null, "共有", 1)) else emptyList(),
            history = if (restore) listOf(history(1).copy(reading = "共有", surface = "共有")) else emptyList())
        a.edit(shared, SyncChanges(replaceDictionary = !restore, restore = restore))
        assertTrue(a.sync(session()))
        assertTrue(join())
        assertEquals(SyncLearningReset(dictionary = true, usage = restore, history = restore), b.learningReset)
        assertTrue(a.sync(session()))
        for (device in listOf(a, b)) {
            assertEquals(setOf("共有", "登録"), device.snapshot.data.candidates.map { it.text }.toSet())
            assertEquals(if (restore) shared.usage else learned.usage, device.snapshot.data.usage)
            assertEquals(if (restore) shared.history else learned.history, device.snapshot.data.history)
        }
    }

    @Test fun restoreAndClearAlreadySeenAtConfirmationAllowOrdinaryInitialMerge() {
        val a = Device("a", SyncData())
        assertTrue(a.sync(session()))
        a.edit(SyncData(), SyncChanges(restore = true))
        assertTrue(a.sync(session()))
        a.edit(SyncData(), SyncChanges(clearHistory = true))
        assertTrue(a.sync(session()))
        val b = Device("b", learned)
        val join = b.pendingJoin()
        assertTrue(join())
        assertEquals(SyncLearningReset(), b.learningReset)
        assertTrue(a.sync(session()))
        assertEquals(learned, b.snapshot.data)
        assertEquals(learned, a.snapshot.data)
    }

    @Test fun joinRetryKeepsDeletionAndHistoryClearAcrossUnrelatedSharedEdit() {
        val a = sharedDevice()
        val b = Device("b", learned)
        val join = b.pendingJoin()
        b.edit(SyncData(), SyncChanges(deleted = listOf(candidate), clearHistory = true))
        val other = word("別")
        a.edit(learned.copy(candidates = listOf(candidate, other),
            history = learned.history + history(1).copy(reading = "別", surface = "別", lastUsedSequence = 2)))
        assertTrue(a.sync(session()))
        b.race = { b.snapshot = b.snapshot.copy(revision = b.snapshot.revision + 1) }
        assertFalse(join())
        assertTrue(join())
        assertTrue(a.sync(session()))
        for (device in listOf(a, b)) {
            assertEquals(listOf("別"), device.snapshot.data.candidates.map { it.text })
            assertTrue(device.snapshot.data.history.isEmpty())
            assertTrue(device.snapshot.data.usage.isEmpty())
        }
    }

    @Test fun joinPreservesLaterReregistrationAndStillPropagatesHistoryClear() {
        val a = sharedDevice()
        val b = Device("b", learned)
        val join = b.pendingJoin()
        b.edit(SyncData(), SyncChanges(deleted = listOf(candidate), clearHistory = true))
        a.reregister()
        assertTrue(join())
        assertTrue(a.sync(session()))
        assertEquals(learned.copy(history = emptyList()), a.snapshot.data)
        assertEquals(a.snapshot.data, b.snapshot.data)
    }

    @Test fun brokenJoinEvidenceStopsBeforeApplyButIsNotNeededAfterLocalCommit() {
        sharedDevice()
        val b = Device("b", learned)
        b.edit(SyncData(), SyncChanges(deleted = listOf(candidate)))
        val before = b.snapshot
        val writes = drive.writes
        assertThrows(SyncConflictException::class.java) {
            b.sync(session(), confirmedRevision = 0) { throw SyncConflictException() }
        }
        assertEquals(before, b.snapshot)
        assertEquals(writes, drive.writes)
        val evidence = JoinEvidence.capture(session().readAll().map(SyncCodec::decode))
        drive.failBeforeWrite = true
        assertThrows(IOException::class.java) { b.sync(session(), confirmedRevision = 0) { evidence } }
        drive.failBeforeWrite = false
        assertTrue(b.sync(session()) { error("端末で確定した後は基準データを使います") })
        assertEquals(SyncData(), b.snapshot.data)
    }

    @Test fun legacyInitialDeletionRequiresConfirmationAfterRemoteReregistration() {
        checkChangedPreview { it.reregister() }
    }

    @Test fun legacyInitialDeletionRequiresConfirmationAfterUnrelatedRemoteEdit() {
        checkChangedPreview {
            it.edit(learned.copy(candidates = listOf(candidate, word("別"))))
            assertTrue(it.sync(session()))
        }
    }

    private fun checkChangedPreview(change: (Device) -> Unit) {
        val a = sharedDevice()
        val b = Device("b", learned)
        val preview = remoteDigest(session().readAll())
        b.edit(SyncData(), SyncChanges(deleted = listOf(candidate)))
        change(a)
        val pending = b.snapshot
        val writes = drive.writes
        assertThrows(SyncConflictException::class.java) {
            b.sync(session(), confirmedRevision = 0, confirmedRemote = preview)
        }
        assertEquals(pending, b.snapshot)
        assertEquals(writes, drive.writes)
        assertTrue(a.sync(session()))
        assertTrue(candidate in a.snapshot.data.candidates)
        assertEquals(learned.history, a.snapshot.data.history)
        assertEquals(learned.usage, a.snapshot.data.usage)
    }

    @Test fun onlySharedOverwriteAndIncomingEpochsCancelCorrespondingQueuedLearning() {
        val a = Device("a", SyncData())
        val b = Device("b", SyncData())
        a.sync(session())
        b.sync(session(), takeShared = true)
        assertEquals(SyncLearningReset(dictionary = true, usage = true, history = true), b.learningReset)
        for (change in listOf(SyncChanges(replaceDictionary = true), SyncChanges(clearHistory = true),
                SyncChanges(restore = true))) {
            a.edit(SyncData(), change)
            a.sync(session())
            assertEquals(SyncLearningReset(), a.learningReset)
            b.sync(session())
            assertEquals(SyncLearningReset(
                dictionary = change.replaceDictionary || change.restore,
                usage = change.restore,
                history = change.clearHistory || change.restore,
            ), b.learningReset)
            b.sync(session())
            assertEquals(SyncLearningReset(), b.learningReset)
        }
    }

    @Test fun incomingClearCancelsQueuedLearningEvenWithLocalClearPending() {
        val a = Device("a", SyncData())
        val b = Device("b", SyncData())
        a.sync(session())
        b.sync(session())
        val clear = SyncChanges(clearHistory = true)
        b.edit(SyncData(history = listOf(history(1))), clear)
        a.edit(SyncData(), clear)
        a.sync(session())
        b.sync(session())
        assertTrue(b.learningReset.history)
        assertTrue(b.snapshot.data.history.isEmpty())
        b.edit(SyncData(history = listOf(history(1))))
        b.sync(session())
        assertFalse(b.learningReset.history)
        assertEquals(listOf(history(1)), b.snapshot.data.history)
    }

    @Test fun knownTotalOverflowStopsBeforeLocalApply() {
        Device("a", SyncData(candidates = listOf(word("共有")))).sync(session())
        val limit = drive.files.values.single().size
        assertJoinRejectedBeforeApply(DriveSession(drive, key, maxTotal = limit))
    }

    @Test fun knownFileLimitIncludesOtherKeyGroupsBeforeLocalApply() {
        Device("a", SyncData()).sync(session())
        repeat(99) { index ->
            val name = DriveSession.PREFIX + "x".repeat(43) + ".$index"
            drive.files[DriveFile("z$index", name, "1")] = byteArrayOf()
        }
        assertJoinRejectedBeforeApply(session())
    }

    private fun assertJoinRejectedBeforeApply(session: DriveSession) {
        val joining = Device("b", SyncData(candidates = listOf(word("端末"))))
        val before = joining.snapshot
        joining.race = { fail("上限超過時に同期結果を保存しようとしました") }
        assertThrows(DriveDataException::class.java) { joining.sync(session) }
        assertSame(before, joining.snapshot)
        assertEquals(1, drive.writes)
    }

    @Test fun clearAfterPublishedRegistrationRespectsPeerReplacement() = clearBeforeReplacement(true)

    @Test fun clearAfterFailedUploadPreservesPendingRegistration() = clearBeforeReplacement(false)

    private fun clearBeforeReplacement(published: Boolean) {
        val a = Device("a", SyncData(history = listOf(history(1))))
        val b = Device("b", SyncData())
        a.sync(session())
        b.sync(session())
        val added = word("new")
        a.edit(a.snapshot.data.copy(candidates = listOf(added)), SyncChanges(registered = listOf(added)))
        drive.failBeforeWrite = !published
        if (published) a.sync(session()) else assertThrows(IOException::class.java) { a.sync(session()) }
        drive.failBeforeWrite = false
        repeat(2) {
            a.edit(a.snapshot.data.copy(history = emptyList()), SyncChanges(clearHistory = true))
            a.snapshot = a.snapshot.copy(baseline = PendingBaseline.decode(a.snapshot.baseline!!).withoutHistory())
        }
        b.edit(b.snapshot.data.copy(candidates = listOf(word("replacement"))), SyncChanges(replaceDictionary = true))
        b.sync(session())
        assertTrue(b.snapshot.data.history.isNotEmpty())
        a.sync(session())
        b.sync(session())
        assertTrue(b.snapshot.data.history.isEmpty())
        val expected = if (published) setOf("replacement") else setOf("replacement", "new")
        assertEquals(expected, b.snapshot.data.candidates.map { it.text }.toSet())
    }

    @Test fun twoDevicesConvergeAndRetriesDoNotDuplicateCounts() {
        val a = Device("a", SyncData(candidates = listOf(word("a")), history = listOf(history(1))))
        val b = Device("b", SyncData(candidates = listOf(word("b"))))
        assertTrue(a.sync(session()))
        assertTrue(b.sync(session()))
        assertTrue(a.sync(session()))
        a.edit(a.snapshot.data.copy(history = listOf(history(2))))
        drive.failAfterWrite = true
        assertThrows(IOException::class.java) { a.sync(session()) }
        drive.failAfterWrite = false
        assertTrue(a.sync(session()))
        assertTrue(b.sync(session()))
        assertEquals(2, b.snapshot.data.history.single().count)
        assertEquals(setOf("a", "b"), b.snapshot.data.candidates.map { it.text }.toSet())
        assertEquals(2, drive.files.size)
    }

    @Test fun casConflictDoesNotPublishOrLoseNewRegistration() {
        val a = Device("a", SyncData(candidates = listOf(word("a"))))
        val b = Device("b", SyncData(candidates = listOf(word("b"))))
        a.sync(session())
        b.race = { b.edit(SyncData(candidates = listOf(word("b"), word("c")))) }
        val priorWrites = drive.writes
        assertFalse(b.sync(session()))
        assertEquals(priorWrites, drive.writes)
        assertTrue(b.sync(session()))
        assertEquals(setOf("a", "b", "c"), b.snapshot.data.candidates.map { it.text }.toSet())
    }



    @Test fun sameBindingResumePropagatesOfflineReplacementAfterPeerAddition() {
        val a = Device("a", SyncData(candidates = listOf(word("original"))))
        val b = Device("b", SyncData())
        a.sync(session())
        b.sync(session())
        a.sync(session())
        a.authorized = false
        val writes = drive.writes
        a.edit(SyncData(candidates = listOf(word("replacement"))), SyncChanges(replaceDictionary = true))
        assertEquals(writes, drive.writes)
        b.edit(b.snapshot.data.copy(candidates = b.snapshot.data.candidates + word("peer")),
            SyncChanges(registered = listOf(word("peer"))))
        b.sync(session())
        assertEquals(setOf("original", "peer"), b.snapshot.data.candidates.map { it.text }.toSet())

        a.authorized = true
        assertTrue(a.confirmedResume(session()))
        assertTrue(b.sync(session()))
        assertEquals(listOf("replacement"), a.snapshot.data.candidates.map { it.text })
        assertEquals(listOf("replacement"), b.snapshot.data.candidates.map { it.text })
    }

    @Test fun sameBindingResumePropagatesOfflineClearAfterPeerLearning() {
        val a = Device("a", SyncData(candidates = listOf(word("original")), history = listOf(history(1))))
        val b = Device("b", SyncData())
        a.sync(session())
        b.sync(session())
        a.sync(session())
        a.authorized = false
        val writes = drive.writes
        a.edit(a.snapshot.data.copy(history = emptyList()), SyncChanges(clearHistory = true))
        assertEquals(writes, drive.writes)
        b.edit(b.snapshot.data.copy(candidates = b.snapshot.data.candidates + word("peer"),
            history = listOf(history(2))), SyncChanges(registered = listOf(word("peer"))))
        b.sync(session())
        assertEquals(2, b.snapshot.data.history.single().count)

        a.authorized = true
        assertTrue(a.confirmedResume(session()))
        assertTrue(b.sync(session()))
        assertTrue(a.snapshot.data.history.isEmpty())
        assertTrue(b.snapshot.data.history.isEmpty())
        assertEquals(setOf("original", "peer"), b.snapshot.data.candidates.map { it.text }.toSet())
    }

    @Test fun sameBindingResumePropagatesOfflineRestoreAfterPeerAddition() {
        val a = Device("a", SyncData(candidates = listOf(word("original")), history = listOf(history(2))))
        val b = Device("b", SyncData())
        a.sync(session())
        b.sync(session())
        a.sync(session())
        a.authorized = false
        val writes = drive.writes
        a.edit(SyncData(candidates = listOf(word("restored")), history = listOf(history(1))),
            SyncChanges(restore = true))
        assertEquals(writes, drive.writes)
        b.edit(b.snapshot.data.copy(candidates = b.snapshot.data.candidates + word("peer"),
            history = listOf(history(3))), SyncChanges(registered = listOf(word("peer"))))
        b.sync(session())
        assertEquals(3, b.snapshot.data.history.single().count)

        a.authorized = true
        assertTrue(a.confirmedResume(session()))
        assertTrue(b.sync(session()))
        assertEquals(listOf("restored"), a.snapshot.data.candidates.map { it.text })
        assertEquals(listOf("restored"), b.snapshot.data.candidates.map { it.text })
        assertEquals(1, a.snapshot.data.history.single().count)
        assertEquals(1, b.snapshot.data.history.single().count)
    }

    @Test fun locallyCommittedRestoreSurvivesFailedUploadAndConfirmedResume() {
        val a = Device("a", SyncData(candidates = listOf(word("original")), history = listOf(history(2))))
        val b = Device("b", SyncData())
        a.sync(session())
        b.sync(session())
        a.sync(session())
        a.edit(SyncData(candidates = listOf(word("restored")), history = listOf(history(1))),
            SyncChanges(restore = true))
        val before = a.snapshot
        val writes = drive.writes
        drive.failBeforeWrite = true
        assertThrows(IOException::class.java) { a.sync(session()) }
        drive.failBeforeWrite = false
        assertEquals(writes, drive.writes)
        assertEquals(SyncChanges(), a.snapshot.changes)
        assertEquals(before.accountBinding, a.snapshot.accountBinding)
        assertFalse(before.baseline!!.contentEquals(a.snapshot.baseline!!))
        assertEquals(listOf("restored"), a.snapshot.data.candidates.map { it.text })
        a.authorized = false
        b.edit(b.snapshot.data.copy(candidates = b.snapshot.data.candidates + word("peer"),
            history = listOf(history(3))), SyncChanges(registered = listOf(word("peer"))))
        b.sync(session())
        assertEquals(setOf("original", "peer"), b.snapshot.data.candidates.map { it.text }.toSet())
        assertEquals(3, b.snapshot.data.history.single().count)

        a.authorized = true
        assertTrue(a.confirmedResume(session()))
        assertTrue(b.sync(session()))
        assertEquals(listOf("restored"), a.snapshot.data.candidates.map { it.text })
        assertEquals(listOf("restored"), b.snapshot.data.candidates.map { it.text })
        assertEquals(1, a.snapshot.data.history.single().count)
        assertEquals(1, b.snapshot.data.history.single().count)
    }

    @Test fun firstMergePropagatesReplacementPerformedAfterConfirmation() {
        val a = Device("a", SyncData(candidates = listOf(word("shared"))))
        val b = Device("b", SyncData(candidates = listOf(word("local"))))
        a.sync(session())
        val confirmedRevision = b.snapshot.revision
        b.edit(SyncData(candidates = listOf(word("replacement"))), SyncChanges(replaceDictionary = true))
        assertTrue(b.sync(session(), confirmedRevision = confirmedRevision))
        assertTrue(a.sync(session()))
        assertEquals(listOf("replacement"), a.snapshot.data.candidates.map { it.text })
        assertEquals(listOf("replacement"), b.snapshot.data.candidates.map { it.text })
    }

    @Test fun firstMergePropagatesHistoryClearPerformedAfterConfirmation() {
        val a = Device("a", SyncData(candidates = listOf(word("shared")), history = listOf(history(2))))
        val b = Device("b", SyncData(history = listOf(history(1))))
        a.sync(session())
        val confirmedRevision = b.snapshot.revision
        b.edit(SyncData(), SyncChanges(clearHistory = true))
        assertTrue(b.sync(session(), confirmedRevision = confirmedRevision))
        assertTrue(a.sync(session()))
        assertTrue(a.snapshot.data.history.isEmpty())
        assertTrue(b.snapshot.data.history.isEmpty())
        assertEquals(listOf("shared"), b.snapshot.data.candidates.map { it.text })
    }

    @Test fun firstMergePropagatesRestorePerformedAfterConfirmation() {
        val a = Device("a", SyncData(candidates = listOf(word("shared")), history = listOf(history(2))))
        val b = Device("b", SyncData())
        a.sync(session())
        val confirmedRevision = b.snapshot.revision
        b.edit(SyncData(candidates = listOf(word("restored")), history = listOf(history(1))),
            SyncChanges(restore = true))
        assertTrue(b.sync(session(), confirmedRevision = confirmedRevision))
        assertTrue(a.sync(session()))
        assertEquals(listOf("restored"), a.snapshot.data.candidates.map { it.text })
        assertEquals(1, a.snapshot.data.history.single().count)
    }


    @Test fun firstMergeIgnoresPreConfirmationRestoreButRetainsSubsequentHistoryClear() {
        val a = Device("a", SyncData(candidates = listOf(word("shared")), history = listOf(history(2))))
        val b = Device("b", SyncData())
        a.sync(session())
        b.edit(SyncData(candidates = listOf(word("restored")), history = listOf(history(1))),
            SyncChanges(restore = true))
        val confirmedRevision = b.snapshot.revision
        b.edit(b.snapshot.data.copy(history = emptyList()), SyncChanges(restore = true, clearHistory = true))
        b.snapshot = b.snapshot.copy(changeRevisions = SyncChangeRevisions(
            restore = confirmedRevision, clearHistory = b.snapshot.revision))
        assertTrue(b.sync(session(), confirmedRevision = confirmedRevision))
        assertTrue(a.sync(session()))
        assertEquals(setOf("shared", "restored"), a.snapshot.data.candidates.map { it.text }.toSet())
        assertTrue(a.snapshot.data.history.isEmpty())
    }

    @Test fun takeSharedRequiresRevisionConfirmationAndRemote() {
        val a = Device("a", SyncData(candidates = listOf(word("shared"))))
        val b = Device("b", SyncData(candidates = listOf(word("local"))))
        a.sync(session())
        b.edit(SyncData(candidates = listOf(word("local"), word("new"))))
        val writes = drive.writes
        assertThrows(SyncConflictException::class.java) {
            b.sync(session(), takeShared = true, confirmedRevision = 0)
        }
        assertEquals(writes, drive.writes)
        assertEquals(2, b.snapshot.data.candidates.size)
        assertTrue(b.sync(session(), takeShared = true))
        assertEquals(listOf("shared"), b.snapshot.data.candidates.map { it.text })
    }



    @Test fun takeSharedCasConflictRequiresFreshConfirmation() {
        val a = Device("a", SyncData(candidates = listOf(word("shared"))))
        val b = Device("b", SyncData(candidates = listOf(word("local"))))
        a.sync(session())
        val confirmedRevision = b.snapshot.revision
        val confirmedRemote = remoteDigest(session().readAll())
        b.race = { b.edit(SyncData(candidates = listOf(word("local"), word("new")))) }
        val writes = drive.writes
        repeat(2) {
            assertThrows(SyncConflictException::class.java) {
                b.sync(session(), takeShared = true, confirmedRevision = confirmedRevision,
                    confirmedRemote = confirmedRemote)
            }
        }
        assertEquals(setOf("local", "new"), b.snapshot.data.candidates.map { it.text }.toSet())
        assertEquals(writes, drive.writes)
        assertTrue(b.sync(session(), takeShared = true))
        assertEquals(listOf("shared"), b.snapshot.data.candidates.map { it.text })
    }


    @Test fun takeSharedRejectsSettingsSaveAfterFinalReadBeforeDictionaryCommit() {
        val a = Device("a", SyncData(candidates = listOf(word("shared")), settings = mapOf("key" to "shared")))
        val b = Device("b", SyncData(candidates = listOf(word("local")), settings = mapOf("key" to "local")))
        a.sync(session())
        val original = b.snapshot
        val writes = drive.writes
        b.settingsRace = {
            b.settings = mapOf("key" to "concurrent")
            b.settingsGeneration++
        }
        assertThrows(SyncConflictException::class.java) { b.sync(session(), takeShared = true) }
        assertEquals(original, b.snapshot)
        assertEquals(mapOf("key" to "concurrent"), b.settings)
        assertEquals(writes, drive.writes)
        assertTrue(b.sync(session(), takeShared = true))
        assertEquals(listOf("shared"), b.snapshot.data.candidates.map { it.text })
        assertEquals(mapOf("key" to "shared"), b.settings)
    }

    @Test fun takeSharedRejectsChangedOrRemovedRemoteAfterPreview() {
        val a = Device("a", SyncData(candidates = listOf(word("shared"))))
        val b = Device("b", SyncData(candidates = listOf(word("local"))))
        a.sync(session())
        val confirmedRemote = remoteDigest(session().readAll())
        val original = b.snapshot
        a.edit(SyncData(candidates = listOf(word("updated"))), SyncChanges(replaceDictionary = true))
        a.sync(session())
        val writes = drive.writes
        assertThrows(SyncConflictException::class.java) {
            b.sync(session(), takeShared = true, confirmedRemote = confirmedRemote)
        }
        assertEquals(original, b.snapshot)
        assertEquals(writes, drive.writes)
        drive.files.clear()
        assertThrows(SyncConflictException::class.java) {
            b.sync(session(), takeShared = true, confirmedRemote = confirmedRemote)
        }
        assertEquals(original, b.snapshot)
        assertEquals(writes, drive.writes)
    }

    @Test fun unpublishedRegistrationSurvivesPeerReplacement() {
        val a = Device("a", SyncData(candidates = listOf(word("old"))))
        val b = Device("b", SyncData())
        a.sync(session())
        b.sync(session())
        val added = word("new")
        a.edit(a.snapshot.data.copy(candidates = a.snapshot.data.candidates + added),
            SyncChanges(registered = listOf(added)))
        drive.failBeforeWrite = true
        assertThrows(IOException::class.java) { a.sync(session()) }
        drive.failBeforeWrite = false
        b.edit(SyncData(candidates = listOf(word("replacement"))), SyncChanges(replaceDictionary = true))
        b.sync(session())
        a.sync(session())
        b.sync(session())
        assertEquals(setOf("replacement", "new"), b.snapshot.data.candidates.map { it.text }.toSet())
    }



    @Test fun deletedUnpublishedRegistrationDoesNotReturnAfterOrdinaryLearningAndPeerReplacement() {
        val a = Device("a", SyncData(candidates = listOf(word("old"))))
        val b = Device("b", SyncData())
        a.sync(session())
        b.sync(session())
        val added = word("new").copy(annotation = "登録時")
        a.edit(a.snapshot.data.copy(candidates = a.snapshot.data.candidates + added),
            SyncChanges(registered = listOf(added)))
        drive.failBeforeWrite = true
        assertThrows(IOException::class.java) { a.sync(session()) }
        drive.failBeforeWrite = false
        // 注釈や順位が変わっても同じ候補の削除として扱います。
        val deleted = added.copy(annotation = "削除時", ordinal = 4, entryOrder = 5)
        a.edit(a.snapshot.data.copy(candidates = listOf(word("old"))),
            SyncChanges(deleted = listOf(deleted)))
        a.edit(a.snapshot.data.copy(candidates = a.snapshot.data.candidates + word("new")),
            SyncChanges(deleted = listOf(deleted)))
        b.edit(SyncData(candidates = listOf(word("replacement"))), SyncChanges(replaceDictionary = true))
        b.sync(session())
        a.sync(session())
        b.sync(session())
        assertEquals(listOf("replacement"), a.snapshot.data.candidates.map { it.text })
        assertEquals(listOf("replacement"), b.snapshot.data.candidates.map { it.text })
    }

    @Test fun explicitReregistrationAfterDeletionOfUnpublishedRegistrationSurvivesPeerReplacement() {
        val a = Device("a", SyncData(candidates = listOf(word("old"))))
        val b = Device("b", SyncData())
        a.sync(session())
        b.sync(session())
        val added = word("new")
        a.edit(a.snapshot.data.copy(candidates = a.snapshot.data.candidates + added),
            SyncChanges(registered = listOf(added)))
        drive.failBeforeWrite = true
        assertThrows(IOException::class.java) { a.sync(session()) }
        drive.failBeforeWrite = false
        a.edit(a.snapshot.data.copy(candidates = listOf(word("old"))),
            SyncChanges(deleted = listOf(added)))
        val reregistered = added.copy(annotation = "再登録")
        a.edit(a.snapshot.data.copy(candidates = a.snapshot.data.candidates + reregistered),
            SyncChanges(deleted = listOf(added), registered = listOf(reregistered)))
        b.edit(SyncData(candidates = listOf(word("replacement"))), SyncChanges(replaceDictionary = true))
        b.sync(session())
        a.sync(session())
        b.sync(session())
        assertEquals(setOf("replacement", "new"), b.snapshot.data.candidates.map { it.text }.toSet())
        assertEquals("再登録", b.snapshot.data.candidates.single { it.text == "new" }.annotation)
    }

    @Test fun localReplacementCancelsEarlierUnpublishedRegistrationAcrossRetry() {
        localResetCancelsEarlierUnpublishedRegistration(SyncChanges(replaceDictionary = true))
    }

    @Test fun localRestoreCancelsEarlierUnpublishedRegistrationAcrossRetry() {
        localResetCancelsEarlierUnpublishedRegistration(SyncChanges(restore = true))
    }

    private fun localResetCancelsEarlierUnpublishedRegistration(reset: SyncChanges) {
        val a = Device("a", SyncData(candidates = listOf(word("old"))))
        val b = Device("b", SyncData())
        a.sync(session())
        b.sync(session())
        val added = word("new")
        a.edit(a.snapshot.data.copy(candidates = a.snapshot.data.candidates + added),
            SyncChanges(registered = listOf(added)))
        drive.failBeforeWrite = true
        assertThrows(IOException::class.java) { a.sync(session()) }
        // 全置換・復元後も同じ候補を含む状態を、送信に失敗した基準へ確定します。
        val fresh = word("explicit")
        a.edit(SyncData(candidates = listOf(added, fresh)), reset.copy(registered = listOf(fresh)))
        assertThrows(IOException::class.java) { a.sync(session()) }
        drive.failBeforeWrite = false
        // 端末 A の未送信の世代より後に端末 B の置換を発生させます。
        repeat(4) { index ->
            b.edit(SyncData(candidates = listOf(word("peer$index"))), SyncChanges(replaceDictionary = true))
            b.sync(session())
        }
        a.sync(session())
        b.sync(session())
        assertEquals(setOf("peer3", "explicit"), a.snapshot.data.candidates.map { it.text }.toSet())
        assertEquals(setOf("peer3", "explicit"), b.snapshot.data.candidates.map { it.text }.toSet())
    }

    @Test fun accountMismatchStopsLocalApplyAndRemotePublish() {
        val a = Device("a", SyncData(candidates = listOf(word("a"))))
        a.sync(session())
        a.edit(a.snapshot.data.copy(candidates = a.snapshot.data.candidates + word("private")))
        val original = a.snapshot
        a.authorized = false
        assertThrows(DriveAuthException::class.java) { a.sync(session()) }
        assertEquals(original, a.snapshot)
        assertEquals(1, drive.writes)
    }

    @Test fun explicitJoinToAnotherAccountIgnoresOldDestructiveMarkers() {
        val a = Device("a", SyncData(candidates = listOf(word("a"))))
        a.sync(session())
        a.edit(SyncData(candidates = listOf(word("local"))), SyncChanges(replaceDictionary = true))
        val old = drive.files.toMap()
        drive.files.clear()
        val b = Device("b", SyncData(candidates = listOf(word("shared"))))
        b.sync(session(), binding = "other")
        a.sync(session(), binding = "other")
        b.sync(session(), binding = "other")
        assertEquals(setOf("local", "shared"), b.snapshot.data.candidates.map { it.text }.toSet())
        assertEquals(1, old.size)
    }

    @Test fun corruptReplicaCannotApplyOrPublish() {
        val a = Device("a", SyncData(candidates = listOf(word("a"))))
        a.sync(session())
        drive.files.values.single().let { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        val b = Device("b", SyncData())
        val original = b.snapshot
        assertThrows(Exception::class.java) { b.sync(session()) }
        assertEquals(original, b.snapshot)
        assertEquals(1, drive.writes)
    }
}
