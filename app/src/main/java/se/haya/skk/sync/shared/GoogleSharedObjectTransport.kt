package se.haya.skk.sync.shared

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import se.haya.skk.core.sync.shared.SharedStore.Creation
import se.haya.skk.sync.SyncNetwork
import se.haya.skk.sync.drive.DriveAuthException
import se.haya.skk.sync.drive.DriveDataException
import se.haya.skk.sync.drive.DriveSession
import se.haya.skk.sync.drive.driveForbidden
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.util.UUID

/** 共有形式の成立性試験用です。アプリからの公開はまだ有効にしません。 */
internal class GoogleSharedObjectTransport(
    private val token: String,
    private val checkAccount: () -> Unit,
    private val request: (String, (HttpURLConnection, () -> Unit) -> ByteArray) -> ByteArray,
) : SharedObjectTransport {
    constructor(token: String, network: SyncNetwork, checkAccount: () -> Unit) :
        this(token, checkAccount, network::request)

    override fun generateId(): String = json {
        val ids = JSONObject(get("$FILES/generateIds?count=1&space=appDataFolder").decodeToString())
            .getJSONArray("ids")
        if (ids.length() != 1) throw DriveDataException()
        id(ids.get(0))
    }

    override fun requireNoLegacyFiles() {
        if (search(DriveSession.PREFIX, prefix = true).any()) throw DriveDataException()
    }

    override fun list(name: String) = search(name, prefix = false).map { it.id }

    // 名前で絞り込むと旧形式や未知のファイルを見落とすため、全ページを検証してから返します。
    fun listV2Files(): List<V2File> = validateV2Files(listNames())

    fun listNames(): Sequence<V2File> = search(null, prefix = false)

    private fun search(name: String?, prefix: Boolean) = sequence {
        val operator = if (prefix) "contains" else "="
        val escaped = name?.replace("\\", "\\\\")?.replace("'", "\\'")
        val query = encode(if (name == null) "trashed = false" else "trashed = false and name $operator '$escaped'")
        val url = "$FILES?spaces=appDataFolder&q=$query&fields=nextPageToken,incompleteSearch,files(id,name)"
        var page = ""
        val seen = mutableSetOf<String>()
        do {
            if (!seen.add(page) || seen.size > 1000) throw DriveDataException()
            val result = json { JSONObject(get(url + page).decodeToString()) }
            if (result.has("incompleteSearch") && result.opt("incompleteSearch") != false) throw DriveDataException()
            val files = json { result.getJSONArray("files") }
            for (i in 0 until files.length()) {
                val item = json { files.getJSONObject(i) }
                val actual = item.opt("name") as? String ?: throw DriveDataException()
                val matches = name == null || if (prefix) actual.startsWith(name) else actual == name
                if (!matches) throw DriveDataException()
                yield(V2File(id(item.opt("id")), actual))
            }
            page = if (result.has("nextPageToken")) {
                val next = result.opt("nextPageToken") as? String ?: throw DriveDataException()
                if (next.isEmpty() || next.length > 8192) throw DriveDataException()
                "&pageToken=" + encode(next)
            } else ""
        } while (page.isNotEmpty())
    }

    override fun read(id: String, maxBytes: Int): ByteArray? {
        require(maxBytes >= 0)
        var missing = false
        val bytes = exchange("$FILES/${checkedId(id)}?alt=media") { connection, status, check ->
            if (status == 404) {
                missing = true
                byteArrayOf()
            } else response(connection, status, check, maxBytes)
        }
        return if (missing) null else bytes
    }

    override fun create(id: String, name: String, ciphertext: ByteArray): Creation {
        val metadata = JSONObject().put("id", checkedId(id)).put("name", name)
            .put("parents", JSONArray().put("appDataFolder"))
        val boundary = UUID.randomUUID().toString()
        val header = "--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$metadata\r\n" +
            "--$boundary\r\nContent-Type: application/octet-stream\r\n\r\n"
        val parts = listOf(header.toByteArray(), ciphertext, "\r\n--$boundary--\r\n".toByteArray())
        var outcome = Creation.UNKNOWN
        exchange("$UPLOAD?uploadType=multipart&fields=id", before = { connection, check ->
            connection.doOutput = true
            connection.requestMethod = "POST"
            connection.setRequestProperty("Content-Type", "multipart/related; boundary=$boundary")
            connection.setFixedLengthStreamingMode(parts.sumOf { it.size.toLong() })
            check()
            connection.outputStream.use { output ->
                for (part in parts) for (offset in part.indices step 65536) {
                    check()
                    output.write(part, offset, minOf(65536, part.size - offset))
                }
            }
        }) { connection, status, check ->
            outcome = when (status) {
                409 -> Creation.CONFLICT
                408, 429, in 500..599 -> Creation.UNKNOWN
                else -> {
                    val bytes = response(connection, status, check, 16384)
                    if (json { JSONObject(bytes.decodeToString()).opt("id") } != id) throw DriveDataException()
                    Creation.CREATED
                }
            }
            byteArrayOf()
        }
        return outcome
    }

    private fun get(url: String) = exchange(url) { connection, status, check ->
        response(connection, status, check, 1024 * 1024)
    }

    private fun exchange(
        url: String,
        before: (HttpURLConnection, () -> Unit) -> Unit = { _, _ -> },
        after: (HttpURLConnection, Int, () -> Unit) -> ByteArray,
    ): ByteArray {
        checkAccount()
        return request(url) { connection, active ->
            val check = { active(); checkAccount() }
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty("Authorization", "Bearer $token")
            before(connection, check)
            check()
            val status = connection.responseCode
            check()
            when (status) {
                401 -> throw DriveAuthException()
                403 -> throw driveForbidden(connection.errorStream, check)
            }
            after(connection, status, check)
        }.also { checkAccount() }
    }

    private fun response(connection: HttpURLConnection, status: Int, check: () -> Unit, limit: Int): ByteArray {
        when (status) {
            200, 201 -> Unit
            408, 429, in 500..599 -> throw IOException()
            else -> throw DriveDataException()
        }
        return connection.inputStream.use { input ->
            val buffer = ByteArray(8192)
            val output = ByteArrayOutputStream()
            while (true) {
                check()
                val count = input.read(buffer)
                if (count < 0) break
                if (count > limit - output.size()) throw DriveDataException()
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    }

    private fun id(value: Any?): String = try {
        checkedId(value as? String ?: throw DriveDataException())
    } catch (_: IllegalArgumentException) {
        throw DriveDataException()
    }

    private inline fun <T> json(parse: () -> T): T = try {
        parse()
    } catch (_: JSONException) {
        throw DriveDataException()
    }

    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")

    private companion object {
        const val FILES = "https://www.googleapis.com/drive/v3/files"
        const val UPLOAD = "https://www.googleapis.com/upload/drive/v3/files"
    }
}
