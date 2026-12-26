package se.haya.skk.sync

import android.content.Context
import java.io.File
import java.io.IOException
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.haya.skk.core.dictionary.BackupRecord.Candidate
import se.haya.skk.core.sync.SyncChanges
import se.haya.skk.core.sync.SyncData
import se.haya.skk.core.sync.SyncMerge

internal fun SyncScheduler.joinStore(context: Context) =
    JoinEvidenceStore(File(context.noBackupFilesDir, "sync-join-fresh"),
        context.getSharedPreferences("sync_scheduler_v2", Context.MODE_PRIVATE))

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class JoinEvidenceStoreTest {
    private val context = RuntimeEnvironment.getApplication()
    private val prefs = context.getSharedPreferences("sync_scheduler_v2", Context.MODE_PRIVATE)
    private val store get() = SyncScheduler.joinStore(context)
    private val candidate = Candidate("personal", "よみ", 0, "語", null, null)
    private val data = SyncData(listOf(candidate))
    private val original = SyncMerge.merge("a", null, data, emptyList())
    private val newer = listOf(SyncMerge.merge("a", original, data, emptyList(),
        SyncChanges(deleted = listOf(candidate), registered = listOf(candidate))))
    private val pending = SyncChanges(deleted = listOf(candidate), clearHistory = true)

    private fun preview(binding: String = "A", revision: Long = 7) =
        SyncConfirmation(revision, "settings", "latest", SyncSetup.Attempt(binding),
            join = store.preview(binding, revision, if (revision == 7L) listOf(original) else newer))

    private fun save(confirmation: SyncConfirmation, takeShared: Boolean = false): File {
        val token = UUID.randomUUID().toString()
        val edit = prefs.edit()
        store.stage(edit, token, confirmation, takeShared)
        assertTrue(edit.commit())
        store.removeUnused()
        return File(context.noBackupFilesDir, "sync-join-fresh/$token")
    }

    @Test fun sameBindingReconfirmationChecksCurrentPreviewAndKeepsOriginalRevisionAndGeneration() {
        val first = save(preview())
        val next = preview(revision = 9)
        assertTrue(next.join!!.resuming)
        assertFalse(next.join.missingEvidence)
        assertThrows(SyncConflictException::class.java) { next.commitIfCurrent(false, 9, "latest") {} }
        val accepted = next.copy(resumeConfirmed = true)
        assertThrows(SyncConflictException::class.java) { accepted.commitIfCurrent(false, 7, "latest") {} }
        assertThrows(SyncConflictException::class.java) { accepted.commitIfCurrent(false, 9, "old") {} }
        assertThrows(SyncConflictException::class.java) { accepted.commitIfCurrent(true, 9, "latest") {} }
        accepted.commitIfCurrent(false, 9, "latest") { save(accepted) }
        assertFalse(first.exists())
        assertEquals(7L, prefs.getLong("confirmedRevision", -1))
        assertEquals(pending.copy(deleted = emptyList()), store.read("A", 7).filter(newer, pending))
    }

    @Test fun cancelledOrInterruptedSetupCannotReplacePriorEvidenceAndOtherBindingsStartFresh() {
        val first = save(preview())
        val different = preview("B", 9)
        assertFalse(different.join!!.resuming)
        assertEquals(9L, different.join.revision)
        store.stage(prefs.edit(), UUID.randomUUID().toString(), different, false)
        assertTrue(first.exists())
        assertEquals(pending.copy(deleted = emptyList()), store.read("A", 7).filter(newer, pending))
        assertThrows(SyncConflictException::class.java) { store.read("B", 7) }
        assertThrows(SyncConflictException::class.java) { store.read("A", 9) }
        save(different)
        assertFalse(first.exists())
        assertEquals(pending, store.read("B", 9).filter(newer, pending))
    }

    @Test fun tokenCollisionCannotOverwriteOrRemoveTheConfirmedFile() {
        val first = save(preview())
        val originalPrefs = prefs.all
        val originalBytes = first.readBytes()
        val failure = assertThrows(JoinEvidenceWriteException::class.java) {
            store.stage(prefs.edit(), first.name, preview("B", 9), false)
        }
        assertEquals(SyncError.LOCAL, syncError(failure))
        assertEquals(originalPrefs, prefs.all)
        assertArrayEquals(originalBytes, first.readBytes())
        assertEquals(pending.copy(deleted = emptyList()), store.read("A", 7).filter(newer, pending))
    }

    @Test fun evidenceDirectoryFailureIsLocalAndPreservesEarlierSetup() {
        val first = save(preview())
        val originalPrefs = prefs.all
        val broken = JoinEvidenceStore(first, prefs)
        val failure = assertThrows(JoinEvidenceWriteException::class.java) {
            broken.stage(prefs.edit(), UUID.randomUUID().toString(), preview("B", 9), false)
        }
        assertTrue(failure.cause is IOException)
        assertEquals(SyncError.LOCAL, syncError(failure))
        assertEquals(SyncError.NETWORK, syncError(IOException()))
        assertEquals(originalPrefs, prefs.all)
        assertNotNull(store.read("A", 7))
    }

    @Test fun replacementUsesLatestRevisionAndDoesNotReusePendingMerge() {
        save(preview())
        val next = preview(revision = 9)
        next.commitIfCurrent(false, 9, "latest", takeShared = true) { save(next, takeShared = true) }
        assertEquals(9L, prefs.getLong("confirmedRevision", -1))
        assertFalse(prefs.contains(JoinEvidenceStore.TOKEN))
        assertFalse(preview(revision = 10).join!!.resuming)
    }

    @Test fun damagedOrMissingFileStopsWorkerAndRequiresExplicitRecoveryAsForLegacyConflicts() {
        val file = save(preview())
        val bytes = file.readBytes()
        bytes[bytes.lastIndex] = 1
        file.writeBytes(bytes)
        assertThrows(SyncConflictException::class.java) { store.read("A", 7) }
        assertTrue(preview(revision = 9).join!!.missingEvidence)
        assertTrue(file.delete())
        assertThrows(SyncConflictException::class.java) { store.read("A", 7) }
        assertTrue(prefs.edit().remove(JoinEvidenceStore.TOKEN).commit())
        assertTrue(SyncScheduler.hasPendingMerge(context))
        assertThrows(SyncConflictException::class.java) { store.read("A", 7) }
        val legacy = preview(revision = 9)
        assertTrue(legacy.join!!.missingEvidence)
        assertThrows(SyncConflictException::class.java) { legacy.commitIfCurrent(false, 9, "latest") {} }
        val accepted = legacy.copy(resumeConfirmed = true)
        accepted.commitIfCurrent(false, 9, "latest") { save(accepted) }
        assertEquals(7L, prefs.getLong("confirmedRevision", -1))
        assertEquals(pending, store.read("A", 7).filter(newer, pending))
    }
}
