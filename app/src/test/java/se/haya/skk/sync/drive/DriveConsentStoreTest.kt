package se.haya.skk.sync.drive

import android.content.Context
import android.os.CancellationSignal
import androidx.work.ListenableWorker
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.haya.skk.sync.SyncScheduler

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DriveConsentStoreTest {
    private val app = RuntimeEnvironment.getApplication()

    @Test fun oldWorkerAndCredentialsRemainInertEvenAfterV2Consent() {
        val scheduler = app.getSharedPreferences("sync_scheduler", Context.MODE_PRIVATE)
        val credentials = app.getSharedPreferences("drive_access", Context.MODE_PRIVATE)
        scheduler.edit().putString("generation", "old").putString("binding", "oldBinding").commit()
        credentials.edit().putString("account", "A").putString("key", "sealed").commit()
        val fresh = app.getSharedPreferences("sync_scheduler_fresh", Context.MODE_PRIVATE)
        val sealed = app.getSharedPreferences("drive_access_fresh", Context.MODE_PRIVATE)
        fresh.edit().putString("generation", "old").putString("binding", "oldBinding").commit()
        sealed.edit().putString("account", "A").putString("key", "sealed").commit()
        val before = listOf(scheduler, credentials, fresh, sealed).map { it.all }
        val access = DriveAccess(app)
        assertNull(access.v2.current())
        assertNull(access.account())
        assertFalse(SyncScheduler.isEnabled(app))
        access.v2.enable("A", "dataset")
        assertEquals(ListenableWorker.Result.success(),
            SyncScheduler.run(app, "old", UUID.randomUUID(), 0, CancellationSignal(), false))
        assertEquals(before, listOf(scheduler, credentials, fresh, sealed).map { it.all })
    }

    @Test fun consentRequiresCurrentAccountDatasetAndGeneration() {
        val access = DriveAccess(app)
        val consent = access.v2.enable("A", "one")
        val reopened = DriveAccess(app)
        assertEquals(consent, reopened.v2.current())
        reopened.v2.checkCurrent(consent)
        for (stale in listOf(consent.copy(account = "B"), consent.copy(datasetId = "two"))) {
            assertThrows(DriveAuthException::class.java) { reopened.openV2(stale) }
        }
        access.v2.disable()
        assertNull(reopened.v2.current())
        reopened.v2.enable("A", "one")
        assertThrows(DriveAuthException::class.java) { access.openV2(consent) }
        app.getSharedPreferences("drive_consent_v2", Context.MODE_PRIVATE).edit().remove("dataset").commit()
        assertNull(access.v2.current())
    }
}
