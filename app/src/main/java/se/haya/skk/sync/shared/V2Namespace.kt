package se.haya.skk.sync.shared

import se.haya.skk.sync.drive.DriveDataException

internal data class V2File(
    val id: String, val name: String, val version: Long? = null, val createdTime: Long? = null,
)

internal interface V2Reader {
    fun listNames(): Sequence<V2File>
    fun listV2Files(): List<V2File>
    fun read(id: String, maxBytes: Int): ByteArray?
}

internal interface V2Writer : V2Reader {
    fun create(name: String, bytes: ByteArray): String
    fun delete(id: String)
}

/** 同意前の確認画面には、書き込み可能な通信オブジェクト自体を渡しません。 */
internal fun GoogleSharedObjectTransport.readOnlyPreview(): V2Reader = object : V2Reader {
    override fun listNames() = this@readOnlyPreview.listNames()
    override fun listV2Files() = this@readOnlyPreview.listV2Files()
    override fun read(id: String, maxBytes: Int) = this@readOnlyPreview.read(id, maxBytes)
}

internal val V2_NAME = Regex("herisson-shared-v2-(root|manifest|data|ack|member|cut)-[A-Za-z0-9_-]{1,512}")

/** 空の領域だけを新規作成の対象とします。内容と参照先は読み込み時に別途検証します。 */
internal fun validateV2Files(files: Sequence<V2File>, allowPartial: Boolean = false): List<V2File> {
    val ids = mutableSetOf<String>()
    var roots = 0
    val result = mutableListOf<V2File>()
    for (file in files) {
        try {
            if (!ids.add(checkedId(file.id))) throw DriveDataException()
        } catch (_: IllegalArgumentException) {
            throw DriveDataException()
        }
        when (V2_NAME.matchEntire(file.name)?.groupValues?.get(1)) {
            null -> throw DriveDataException()
            "root", "cut" -> roots++
        }
        result.add(file)
    }
    // 全差分が回収済みなら統合済み辞書だけが残ります。
    if (!allowPartial && result.isNotEmpty() && roots == 0) throw DriveDataException()
    return result
}
