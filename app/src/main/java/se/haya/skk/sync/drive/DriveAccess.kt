package se.haya.skk.sync.drive

import android.accounts.Account
import se.haya.skk.sync.SyncNetwork
import se.haya.skk.sync.shared.GoogleSharedObjectTransport
import se.haya.skk.sync.shared.V2Reader
import se.haya.skk.sync.shared.readOnlyPreview
import android.accounts.AccountManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class DriveAccess internal constructor(context: Context, private val network: SyncNetwork = SyncNetwork(context)) {
    private val app = context.applicationContext
    fun chooseAccount(): Intent = AccountManager.newChooseAccountIntent(
        null, null, arrayOf(GOOGLE), null, null, null, null,
    )

    fun accountFrom(data: Intent?): String? = data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)
        ?.takeIf { it.isNotBlank() && data.getStringExtra(AccountManager.KEY_ACCOUNT_TYPE) == GOOGLE }

    fun account(): String? = v2.current()?.account

    // 同意画面の起動は設定画面だけで行います。バックグラウンドでは再同意が必要なら停止します。
    fun authorize(account: String): PendingIntent? = authorization(account).pendingIntent

    private fun authorization(account: String): AuthorizationResult {
        network.check()
        val request = AuthorizationRequest.builder()
            .setAccount(Account(account, GOOGLE))
            .setRequestedScopes(listOf(Scope(SCOPE)))
            .setOptOutIncludingGrantedScopes(true)
            .build()
        return try {
            Tasks.await(Identity.getAuthorizationClient(app).authorize(request), 30, TimeUnit.SECONDS).also { network.check() }
        } catch (e: ExecutionException) {
            if ((e.cause as? ApiException)?.statusCode == CommonStatusCodes.NETWORK_ERROR) throw IOException()
            throw DriveAuthException()
        } catch (_: TimeoutException) {
            throw IOException()
        }
    }

    internal val v2 = DriveConsentStore(app)

    internal fun openV2(consent: DriveConsent, check: () -> Unit = {}) = transportV2(consent.account) {
        v2.checkCurrent(consent)
        check()
    }

    internal fun previewV2(account: String, checkCurrent: () -> Unit): V2Reader =
        transportV2(account, checkCurrent).readOnlyPreview()

    private fun transportV2(account: String, checkCurrent: () -> Unit): GoogleSharedObjectTransport {
        checkCurrent()
        val token = token(account)
        checkCurrent()
        return GoogleSharedObjectTransport(token, network, checkCurrent)
    }

    private fun token(account: String): String {
        val auth = authorization(account)
        if (auth.hasResolution() || SCOPE !in auth.grantedScopes) throw DriveAuthException()
        return auth.accessToken ?: throw DriveAuthException()
    }

    private companion object {
        const val GOOGLE = "com.google"
        const val SCOPE = "https://www.googleapis.com/auth/drive.appdata"
    }
}
