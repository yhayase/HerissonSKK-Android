package se.haya.skk.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import se.haya.skk.core.sync.JoinEvidence
import se.haya.skk.sync.drive.DriveAuthException

class SyncSetupTest {
    private val setup = SyncSetup()
    private var credentials: String? = null
    private var enabledBinding: String? = null
    private fun enabled() = enabledBinding != null

    private fun commit(attempt: SyncSetup.Attempt, binding: String) {
        setup.finish(attempt, binding, ::enabled) {
            credentials = binding
            enabledBinding = binding
        }
    }

    private fun delayedAttempt(): SyncSetup.Attempt {
        val first = checkNotNull(setup.begin("A", ::enabled))
        val second = checkNotNull(setup.begin("B", ::enabled))
        commit(second, "B")
        return first
    }

    @Test fun linkedResumeRequiresExplicitConsentForCurrentLocalAndRemoteState() {
        val attempt = checkNotNull(setup.begin("A", ::enabled))
        val digest = remoteDigest(listOf(byteArrayOf(1)))
        val preview = SyncConfirmation(7, "settings", digest, attempt)
        assertThrows(SyncConflictException::class.java) { preview.commitIfCurrent(true, 7, digest) {} }
        val accepted = preview.copy(resumeConfirmed = true)
        accepted.commitIfCurrent(true, 7, digest) {}
        assertThrows(SyncConflictException::class.java) { accepted.commitIfCurrent(true, 8, digest) {} }
        assertThrows(SyncConflictException::class.java) {
            accepted.commitIfCurrent(true, 7, remoteDigest(listOf(byteArrayOf(2)))) {}
        }
        assertThrows(SyncConflictException::class.java) { accepted.commitIfCurrent(false, 7, digest) {} }
    }

    @Test fun unlinkedSetupCommitsWithCurrentRevision() {
        val attempt = checkNotNull(setup.begin("A", ::enabled))
        val digest = remoteDigest(emptyList())
        val preview = SyncConfirmation(7, "settings", digest, attempt)
        preview.commitIfCurrent(false, 7, digest) { commit(attempt, "A") }
        assertEquals("A", credentials)
        assertEquals("A", enabledBinding)
    }

    @Test fun firstMergeRejectsRemoteChangesBeforeStoringCredentials() {
        val attempt = checkNotNull(setup.begin("A", ::enabled))
        val join = JoinPreview(7, JoinEvidence.capture(emptyList()), resuming = false, missingEvidence = false)
        val preview = SyncConfirmation(7, "settings", remoteDigest(emptyList()), attempt, join = join)
        assertThrows(SyncConflictException::class.java) {
            preview.commitIfCurrent(false, 7, remoteDigest(listOf(byteArrayOf(1)))) { commit(attempt, "A") }
        }
        assertNull(credentials)
        assertNull(enabledBinding)
    }

    @Test fun unlinkedSetupRejectsLocalChangesBeforeStoringCredentials() {
        val attempt = checkNotNull(setup.begin("A", ::enabled))
        val digest = remoteDigest(emptyList())
        val preview = SyncConfirmation(7, "settings", digest, attempt)
        assertThrows(SyncConflictException::class.java) {
            setup.finish(attempt, "A", ::enabled) {
                preview.commitIfCurrent(false, 8, digest) {
                    credentials = "A"
                    enabledBinding = "A"
                }
            }
        }
        assertNull(credentials)
        assertNull(enabledBinding)
    }

    @Test fun delayedSetupCannotReplaceEnabledAccount() {
        val first = delayedAttempt()
        assertThrows(DriveAuthException::class.java) { commit(first, "A") }
        assertEquals("B", credentials)
        assertEquals("B", enabledBinding)
        assertNull(setup.begin("A", ::enabled))
    }

    @Test fun delayedSetupCannotRestartAfterDisable() {
        val first = delayedAttempt()
        setup.disable {
            credentials = null
            enabledBinding = null
        }
        assertThrows(DriveAuthException::class.java) { commit(first, "A") }
        assertNull(credentials)
        assertNull(enabledBinding)
    }

    @Test fun newerPreviewOrDisableInvalidatesEvenSameAccountAndKey() {
        val first = checkNotNull(setup.begin("A", ::enabled))
        val second = checkNotNull(setup.begin("A", ::enabled))
        assertThrows(DriveAuthException::class.java) { commit(first, "A") }
        assertThrows(DriveAuthException::class.java) { commit(second, "B") }
        setup.disable {}
        assertThrows(DriveAuthException::class.java) { commit(second, "A") }
        assertNull(credentials)
        assertNull(enabledBinding)
    }
}
