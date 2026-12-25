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
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

class DriveAccess internal constructor(context: Context, private val network: SyncNetwork = SyncNetwork(context)) {
    private val app = context.applicationContext
    // 更新前のアカウントと鍵を読み出したり、切断操作で削除したりしません。
    private val prefs = app.getSharedPreferences("drive_access_fresh", Context.MODE_PRIVATE)

    fun chooseAccount(): Intent = AccountManager.newChooseAccountIntent(
        null, null, arrayOf(GOOGLE), null, null, null, null,
    )

    fun accountFrom(data: Intent?): String? = data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)
        ?.takeIf { it.isNotBlank() && data.getStringExtra(AccountManager.KEY_ACCOUNT_TYPE) == GOOGLE }

    fun account(): String? = prefs.getString("account", null)

    fun disconnect() = synchronized(lock) {
        if (!prefs.edit().clear().commit()) throw IOException()
    }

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

    internal fun openV2(consent: DriveConsent) = transportV2(consent.account) { v2.checkCurrent(consent) }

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

    private fun transport(account: String): DriveTransport = GoogleDriveTransport(token(account), network)

    fun prepare(account: String): String? =
        if (transport(account).list().isEmpty()) DriveCrypto.generate() else null

    fun preview(account: String, generated: String?, entered: String): List<ByteArray> {
        val key = DriveCrypto.recoveryKey(generated, entered)
        return DriveSession(transport(account), key).readAll().also {
            if (it.isEmpty() != (generated != null)) throw DriveDataException()
        }
    }

    internal fun storeCredentials(account: String, generated: String?, entered: String) {
        val key = DriveCrypto.recoveryKey(generated, entered)
        synchronized(lock) {
            val sealed = DriveCrypto.seal(localKey(), account, key.encoded)
            if (!prefs.edit().putString("account", account)
                    .putString("key", DriveCrypto.encode(sealed)).commit()
            ) throw IOException()
        }
    }

    fun binding(): String? {
        val account = account() ?: return null
        val sealed = prefs.getString("key", null) ?: throw DriveKeyException()
        val bytes = DriveCrypto.unseal(localKey(), account, DriveCrypto.decode(sealed))
        return binding(account, bytes)
    }

    fun previewBinding(account: String, generated: String?, entered: String): String =
        binding(account, DriveCrypto.recoveryKey(generated, entered).encoded)

    private fun binding(account: String, bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(bytes)
        digest.update(account.toByteArray())
        return DriveCrypto.encode(digest.digest())
    }

    fun open(): DriveSession {
        val account = account() ?: throw DriveAuthException()
        val sealed = prefs.getString("key", null) ?: throw DriveKeyException()
        val bytes = DriveCrypto.unseal(localKey(), account, DriveCrypto.decode(sealed))
        return DriveSession(transport(account), SecretKeySpec(bytes, "AES")) {
            if (account != account() || sealed != prefs.getString("key", null)) throw DriveAuthException()
        }
    }

    private fun localKey(): SecretKey = synchronized(lock) {
        try {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            store.getKey(ALIAS, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
                init(
                    KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build(),
                )
                generateKey()
            }
        } catch (_: GeneralSecurityException) {
            throw DriveKeyException()
        }
    }

    private companion object {
        val lock = Any()
        const val ALIAS = "skk-drive-v1"
        const val GOOGLE = "com.google"
        const val SCOPE = "https://www.googleapis.com/auth/drive.appdata"
    }
}
