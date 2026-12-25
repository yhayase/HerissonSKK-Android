package se.haya.skk.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowNetworkCapabilities
import se.haya.skk.SyncSettingsActivity
import se.haya.skk.sync.drive.DriveAccess

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncNetworkActivityTest {
    private val app = RuntimeEnvironment.getApplication()

    private fun mobile() {
        val manager = app.getSystemService(ConnectivityManager::class.java)!!
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        shadowOf(manager).setNetworkCapabilities(manager.activeNetwork!!, caps)
    }

    @Test fun confirmedWorkerRechecksScopeBeforeEachTransferChunk() {
        mobile()
        val prefs = app.getSharedPreferences("sync_scheduler_fresh", Context.MODE_PRIVATE)
        val access = app.getSharedPreferences("drive_access_fresh", Context.MODE_PRIVATE)
        fun verifyInvalidation(change: () -> Unit) {
            prefs.edit().putString("generation", "G").apply()
            access.edit().putString("account", "A").apply()
            val scope = checkNotNull(SyncScheduler.manualScope(app))
            val id = java.util.UUID.randomUUID()
            SyncScheduler.bindManual(app, id, scope)
            fun worker(attempt: Int) = SyncScheduler.workerNetwork(app, "G", id, attempt, android.os.CancellationSignal())
            val operation = worker(0)
            val network = operation.check()
            operation.checkTransfer(network)
            assertEquals(NetworkWait.MOBILE, worker(1).waiting())
            change()
            assertThrows(NetworkWaitException::class.java) { operation.checkTransfer(network) }
        }
        verifyInvalidation { prefs.edit().putString("generation", "H").apply() }
        verifyInvalidation { access.edit().putString("account", "B").apply() }
        verifyInvalidation { se.haya.skk.settings.SyncSettings.userMutation { Unit } }
        verifyInvalidation {
            SyncScheduler.setBlockMobile(app, false)
            SyncScheduler.setBlockMobile(app, true)
        }
    }

    @Test fun driveRateLimitsAreRetryableUnlessStorageQuotaIsExceeded() {
        fun classify(vararg reasons: String): SyncError {
            val errors = reasons.joinToString(",") { """{"reason":"$it"}""" }
            val body = """{"error":{"errors":[$errors]}}"""
            return syncError(se.haya.skk.sync.drive.driveForbidden(body.byteInputStream()) {})
        }
        for (reason in listOf("rateLimitExceeded", "userRateLimitExceeded")) {
            assertEquals(SyncError.NETWORK, classify(reason))
            assertEquals(SyncError.CAPACITY, classify(reason, "storageQuotaExceeded"))
            assertEquals(SyncError.CAPACITY, classify("storageQuotaExceeded", reason))
        }
    }

    @Test fun driveQuotaIsDistinctFromOtherForbiddenResponses() {
        fun classify(body: String) = syncError(se.haya.skk.sync.drive.driveForbidden(body.byteInputStream()) {})
        val quota = """{"error":{"errors":[{"reason":"storageQuotaExceeded"}]}}"""
        assertEquals(SyncError.CAPACITY, classify(quota))
        assertEquals(SyncError.AUTH, classify(quota.replace("storageQuotaExceeded", "forbidden")))
        assertEquals(SyncError.AUTH, classify("invalid"))
        assertEquals(SyncError.AUTH, classify(" ".repeat(20000) + quota))
        app.getSharedPreferences("sync_scheduler_fresh", Context.MODE_PRIVATE).edit()
            .putString("generation", "G").putString("error", SyncError.CAPACITY.name).apply()
        val controller = Robolectric.buildActivity(SyncSettingsActivity::class.java).setup()
        try {
            val labels = controller.get().window.decorView.labels()
            assertTrue(labels.any { it.text.contains("Google Drive の空き容量") })
            assertTrue(labels.any { it.text.contains("自動で再試行") })
            assertFalse(labels.any { it.text.contains("再認証") })
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun mobileHandoverStopsTransferEvenIfWifiReturns() {
        val manager = app.getSystemService(ConnectivityManager::class.java)!!
        val network = manager.activeNetwork!!
        val wifi = ShadowNetworkCapabilities.newInstance()
        shadowOf(wifi).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(manager).setNetworkCapabilities(network, wifi)
        val operation = SyncNetwork(app)
        val monitor = operation.monitor(operation.check())
        monitor.onCapabilitiesChanged(network, wifi)
        operation.check()
        val mixed = ShadowNetworkCapabilities.newInstance()
        shadowOf(mixed).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(mixed).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        monitor.onCapabilitiesChanged(network, mixed)
        monitor.onCapabilitiesChanged(network, wifi)
        assertThrows(android.os.OperationCanceledException::class.java) { operation.check() }
    }

    @Test fun setupIsBlockedBeforeAuthorizationAndPreferenceIsLocal() {
        mobile()
        assertThrows(NetworkWaitException::class.java) { DriveAccess(app).prepare("user@example.invalid") }
        val controller = Robolectric.buildActivity(SyncSettingsActivity::class.java).setup()
        try {
            val checkbox = controller.get().window.decorView.labels().filterIsInstance<CheckBox>()
                .single { it.text == "モバイルネットワークでは同期しない" }
            assertTrue(checkbox.isChecked)
            checkbox.performClick()
            assertFalse(SyncScheduler.blockMobile(app))
            assertEquals(null, SyncNetwork(app).waiting())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun manualSyncRequiresExplicitConfirmationOnMobile() {
        mobile()
        app.getSharedPreferences("sync_scheduler_fresh", Context.MODE_PRIVATE).edit().putString("generation", "G").apply()
        app.getSharedPreferences("drive_access_fresh", Context.MODE_PRIVATE).edit().putString("account", "A").apply()
        val controller = Robolectric.buildActivity(SyncSettingsActivity::class.java).setup()
        try {
            controller.get().window.decorView.labels().single { it.text == "今すぐ同期" }.performClick()
            val labels = ShadowDialog.getLatestDialog().window!!.decorView.labels()
            assertTrue(labels.any { it.text.contains("通信料") })
            assertTrue(labels.any { it.text == "今回だけ許可" })
            labels.single { it.text == "キャンセル" }.performClick()
            assertEquals(NetworkWait.MOBILE, SyncNetwork(app).waiting())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun View.labels(): List<TextView> = when (this) {
        is TextView -> listOf(this)
        is ViewGroup -> (0 until childCount).flatMap { getChildAt(it).labels() }
        else -> emptyList()
    }
}
