package se.haya.skk.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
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
