package se.haya.skk.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.*
import android.os.CancellationSignal
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

enum class NetworkWait { OFFLINE, MOBILE, UNKNOWN }

internal class NetworkWaitException(val reason: NetworkWait) : IOException()

// VPN の下位回線も含め、許可した種類だけが報告された場合に限ります。
internal fun restrictedRoute(transports: Set<Int>): NetworkWait? = when {
    TRANSPORT_CELLULAR in transports -> NetworkWait.MOBILE
    transports.none { it == TRANSPORT_WIFI || it == TRANSPORT_ETHERNET } -> NetworkWait.UNKNOWN
    transports.any { it != TRANSPORT_WIFI && it != TRANSPORT_ETHERNET && it != TRANSPORT_VPN } -> NetworkWait.UNKNOWN
    else -> null
}

internal data class ManualScope(val generation: String, val account: String, val settings: Long, val policy: String?)

/** 許可は永続化せず、対象のワーカーが開始する時点で消費します。 */
internal class ManualPermission {
    private var pending: Pair<UUID, ManualScope>? = null

    @Synchronized fun replace(id: UUID, scope: ManualScope?) {
        pending = scope?.let { id to it }
    }

    @Synchronized fun consume(id: UUID, attempt: Int): ManualScope? {
        val (target, scope) = pending ?: return null
        if (target != id) return null
        pending = null
        return scope.takeIf { attempt == 0 }
    }
}

internal class SyncNetwork(
    context: Context,
    private val cancellation: CancellationSignal = CancellationSignal(),
    private val allowOnce: () -> Boolean = { false },
) {
    private val app = context.applicationContext
    private val manager = app.getSystemService(ConnectivityManager::class.java)

    private fun reason(network: Network?, reported: NetworkCapabilities? = null): NetworkWait? {
        if (network == null) return NetworkWait.OFFLINE
        if (!SyncScheduler.blockMobile(app) || allowOnce()) return null
        val caps = reported ?: manager?.getNetworkCapabilities(network) ?: return NetworkWait.UNKNOWN
        // Android のトランスポートはビットマスクです。未知の種類も許可しません。
        return restrictedRoute((0..63).filterTo(mutableSetOf(), caps::hasTransport))
    }

    fun waiting(): NetworkWait? = try {
        reason(manager?.activeNetwork)
    } catch (_: SecurityException) {
        NetworkWait.UNKNOWN
    }

    fun check(): Network {
        cancellation.throwIfCanceled()
        val network = manager?.activeNetwork ?: throw NetworkWaitException(NetworkWait.OFFLINE)
        reason(network)?.let { throw NetworkWaitException(it) }
        return network
    }

    internal fun monitor(network: Network): ConnectivityManager.NetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(current: Network) {
            if (current != network) cancellation.cancel()
        }

        override fun onLost(lost: Network) {
            if (lost == network) cancellation.cancel()
        }

        override fun onCapabilitiesChanged(current: Network, caps: NetworkCapabilities) {
            if (current == network && reason(current, caps) != null) cancellation.cancel()
        }
    }

    internal fun checkTransfer(network: Network) {
        if (check() != network) throw IOException()
    }

    fun request(url: String, transfer: (HttpURLConnection, () -> Unit) -> ByteArray): ByteArray {
        val network = check()
        val connection = network.openConnection(URL(url)) as HttpURLConnection
        val callback = monitor(network)
        val connectivity = manager ?: throw NetworkWaitException(NetworkWait.UNKNOWN)
        connectivity.registerDefaultNetworkCallback(callback)
        try {
            cancellation.setOnCancelListener { connection.disconnect() }
            checkTransfer(network)
            val result = transfer(connection) { checkTransfer(network) }
            checkTransfer(network)
            return result
        } catch (error: Exception) {
            waiting()?.let { throw NetworkWaitException(it) }
            if (cancellation.isCanceled) throw IOException(error)
            throw error
        } finally {
            cancellation.setOnCancelListener(null)
            connectivity.unregisterNetworkCallback(callback)
            connection.disconnect()
        }
    }
}
