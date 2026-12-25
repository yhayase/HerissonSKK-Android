package se.haya.skk.sync.drive

import android.content.Context
import java.io.IOException
import java.util.UUID

internal data class DriveConsent(val account: String, val datasetId: String, val generation: String)

/** 同じアカウントとデータセットに再参加しても、停止前の通信には許可を引き継ぎません。 */
internal class DriveConsentStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("drive_consent_v2", Context.MODE_PRIVATE)

    fun current(): DriveConsent? = synchronized(lock) {
        val record = prefs.all
        val account = record["account"] as? String ?: return null
        val dataset = record["dataset"] as? String ?: return null
        val generation = record["generation"] as? String ?: return null
        if (account.isBlank() || !ID.matches(dataset) || !ID.matches(generation)) return null
        DriveConsent(account, dataset, generation)
    }

    fun enable(account: String, datasetId: String): DriveConsent = synchronized(lock) {
        require(account.isNotBlank() && ID.matches(datasetId))
        val consent = DriveConsent(account, datasetId, UUID.randomUUID().toString())
        if (!prefs.edit().clear().putString("account", account).putString("dataset", datasetId)
                .putString("generation", consent.generation).commit()
        ) {
            // commit が失敗してもメモリ上には反映されるため、同意として扱わないよう消します。
            prefs.edit().clear().commit()
            throw IOException()
        }
        consent
    }

    fun checkCurrent(expected: DriveConsent) {
        if (current() != expected) throw DriveAuthException()
    }

    fun disable() = synchronized(lock) {
        if (!prefs.edit().clear().commit()) throw IOException()
    }

    private companion object {
        val lock = Any()
        val ID = Regex("[A-Za-z0-9_-]{1,512}")
    }
}
