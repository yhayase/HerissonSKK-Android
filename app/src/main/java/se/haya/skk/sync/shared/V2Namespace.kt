package se.haya.skk.sync.shared

import se.haya.skk.sync.drive.DriveDataException

internal data class V2File(val id: String, val name: String)

internal interface V2Reader {
    fun listNames(): Sequence<V2File>
    fun listV2Files(): List<V2File>
    fun read(id: String, maxBytes: Int): ByteArray?
}

/** 同意前の確認画面には、書き込み可能な通信オブジェクト自体を渡しません。 */
internal fun GoogleSharedObjectTransport.readOnlyPreview(): V2Reader = object : V2Reader {
    override fun listNames() = this@readOnlyPreview.listNames()
    override fun listV2Files() = this@readOnlyPreview.listV2Files()
    override fun read(id: String, maxBytes: Int) = this@readOnlyPreview.read(id, maxBytes)
}

private val V2_NAME = Regex("herisson-shared-v2-(root|manifest|data|ack|member|cut)-[A-Za-z0-9_-]{1,512}")

/** 空の領域だけを新規作成の対象とします。内容と参照先は読み込み時に別途検証します。 */
internal fun validateV2Files(files: Sequence<V2File>): List<V2File> {
    val ids = mutableSetOf<String>()
    var roots = 0
    var manifests = 0
    val result = mutableListOf<V2File>()
    for (file in files) {
        if (!ids.add(file.id)) throw DriveDataException()
        when (V2_NAME.matchEntire(file.name)?.groupValues?.get(1)) {
            null -> throw DriveDataException()
            "root" -> roots++
            "manifest" -> manifests++
        }
        result.add(file)
    }
    if (result.isNotEmpty() && (roots == 0 || manifests == 0)) throw DriveDataException()
    return result
}
