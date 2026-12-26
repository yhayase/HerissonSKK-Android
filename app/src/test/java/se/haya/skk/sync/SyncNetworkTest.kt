package se.haya.skk.sync

import android.net.NetworkCapabilities.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.UUID

class SyncNetworkTest {
    @Test fun onlyKnownWifiAndEthernetRoutesAreAllowed() {
        for (transport in listOf(TRANSPORT_WIFI, TRANSPORT_ETHERNET)) {
            assertNull(restrictedRoute(setOf(transport)))
            assertNull(restrictedRoute(setOf(TRANSPORT_VPN, transport)))
            assertEquals(NetworkWait.MOBILE, restrictedRoute(setOf(TRANSPORT_VPN, transport, TRANSPORT_CELLULAR)))
            assertEquals(NetworkWait.UNKNOWN, restrictedRoute(setOf(transport, TRANSPORT_BLUETOOTH)))
        }
        assertEquals(NetworkWait.UNKNOWN, restrictedRoute(emptySet()))
        assertEquals(NetworkWait.UNKNOWN, restrictedRoute(setOf(TRANSPORT_VPN)))
        assertEquals(NetworkWait.MOBILE, restrictedRoute(setOf(TRANSPORT_CELLULAR)))
    }

    @Test fun onlyRequestedFirstAttemptCanConsumePermission() {
        val permission = ManualPermission()
        val scope = ManualScope("generation", "account", 1, null)
        val id = UUID.randomUUID()
        permission.replace(id, scope)
        assertNull(ManualPermission().consume(id, 0))
        assertNull(permission.consume(UUID.randomUUID(), 0))
        assertEquals(scope, permission.consume(id, 0))
        assertNull(permission.consume(id, 0))
        permission.replace(id, scope)
        assertNull(permission.consume(id, 1))
        assertNull(permission.consume(id, 0))
        permission.replace(id, scope)
        permission.replace(UUID.randomUUID(), null)
        assertNull(permission.consume(id, 0))
    }
}
