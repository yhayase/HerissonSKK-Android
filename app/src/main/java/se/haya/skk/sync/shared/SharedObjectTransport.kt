package se.haya.skk.sync.shared

import se.haya.skk.core.sync.shared.SharedStore
import se.haya.skk.sync.NetworkWaitException
import se.haya.skk.sync.drive.DriveCapacityException
import java.io.IOException

/** 共有オブジェクトは事前発行した ID で新規作成します。既存の内容は上書きしません。 */
internal interface SharedObjectTransport {
    fun requireNoLegacyFiles()
    fun generateId(): String
    fun create(id: String, name: String, ciphertext: ByteArray): SharedStore.Creation

    /** 指定 ID が存在しない場合だけ null を返します。通信失敗は IOException です。 */
    fun read(id: String, maxBytes: Int): ByteArray?

    /** 完全一致する名前の全ページの ID を返します。不完全な結果は例外にします。 */
    fun list(name: String): Sequence<String>
}

/** 送信中の切断は指定 ID の再読で照合します。回線制限と容量不足は呼び出し元に伝えます。 */
internal fun SharedObjectTransport.createOnce(id: String, name: String, ciphertext: ByteArray): SharedStore.Creation =
    try {
        create(id, name, ciphertext)
    } catch (error: IOException) {
        if (error is NetworkWaitException || error is DriveCapacityException) throw error
        SharedStore.Creation.UNKNOWN
    }
