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
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID

/** 新形式は Drive で採番します。事前採番を使う旧試験の経路と区別します。 */
internal class GoogleSharedObjectTransport(
    private val token: String,
    private val checkAccount: () -> Unit,
    private val request: (String, (HttpURLConnection, () -> Unit) -> ByteArray) -> ByteArray,
) : SharedObjectTransport, V2Writer {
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
    override fun listV2Files(): List<V2File> = validateV2Files(listNames())

    override fun listNames(): Sequence<V2File> = search(null, prefix = false)

    private fun search(name: String?, prefix: Boolean) = sequence {
        val operator = if (prefix) "contains" else "="
        val escaped = name?.replace("\\", "\\\\")?.replace("'", "\\'")
        val query = encode(if (name == null) "trashed = false" else "trashed = false and name $operator '$escaped'")
        val url = "$FILES?spaces=appDataFolder&q=$query&fields=nextPageToken,incompleteSearch,files(id,name,version,createdTime)"
        var page = ""
        val seen = mutableSetOf<String>()
        do {
            if (!seen.add(page)) throw DriveDataException()
            val result = json { JSONObject(get(url + page).decodeToString()) }
            if (result.has("incompleteSearch") && result.opt("incompleteSearch") != false) throw DriveDataException()
            val files = json { result.getJSONArray("files") }
            for (i in 0 until files.length()) {
                val item = json { files.getJSONObject(i) }
                val actual = item.opt("name") as? String ?: throw DriveDataException()
                val matches = name == null || if (prefix) actual.startsWith(name) else actual == name
                if (!matches) throw DriveDataException()
                // バージョンや作成時刻が不明なら、検証結果の再利用や端末の除外推奨に使いません。
                val version = (item.opt("version") as? String)?.toLongOrNull()?.takeIf { it > 0 }
                val time = (item.opt("createdTime") as? String)?.let { created ->
                    try {
                        Instant.parse(created).toEpochMilli().takeIf { it >= 0 }
                    } catch (_: DateTimeParseException) {
                        null
                    } catch (_: ArithmeticException) {
                        null
                    }
                }
                yield(V2File(id(item.opt("id")), actual, version, time))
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
        var outcome = Creation.UNKNOWN
        upload(JSONObject().put("id", checkedId(id)), name, ciphertext) { connection, status, check ->
            outcome = when (status) {
                409 -> Creation.CONFLICT
                408, 429, in 500..599 -> Creation.UNKNOWN
                else -> {
                    if (createdId(connection, status, check) != id) throw DriveDataException()
                    Creation.CREATED
                }
            }
        }
        return outcome
    }

    override fun create(name: String, bytes: ByteArray): String {
        require(V2_NAME.matches(name))
        var created: String? = null
        upload(JSONObject(), name, bytes) { connection, status, check ->
            created = createdId(connection, status, check)
        }
        return created ?: throw DriveDataException()
    }

    override fun delete(id: String) {
        exchange("$FILES/${checkedId(id)}", before = { connection, _ ->
            connection.requestMethod = "DELETE"
        }) { _, status, _ ->
            when (status) {
                204, 404 -> byteArrayOf()
                408, 429, in 500..599 -> throw IOException()
                else -> throw DriveDataException()
            }
        }
    }

    private fun createdId(connection: HttpURLConnection, status: Int, check: () -> Unit): String {
        val bytes = response(connection, status, check, 16384)
        return id(json { JSONObject(bytes.decodeToString()).opt("id") })
    }

    private fun upload(
        metadata: JSONObject,
        name: String,
        bytes: ByteArray,
        after: (HttpURLConnection, Int, () -> Unit) -> Unit,
    ) {
        metadata.put("name", name).put("parents", JSONArray().put("appDataFolder"))
        val boundary = UUID.randomUUID().toString()
        val header = "--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$metadata\r\n" +
            "--$boundary\r\nContent-Type: application/octet-stream\r\n\r\n"
        val parts = listOf(header.toByteArray(), bytes, "\r\n--$boundary--\r\n".toByteArray())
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
            after(connection, status, check)
            byteArrayOf()
        }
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
