package se.haya.skk.sync.drive

import org.json.JSONException
import org.json.JSONObject
import se.haya.skk.core.sync.SyncCodec
import java.io.ByteArrayOutputStream
import java.io.IOException
import se.haya.skk.sync.SyncNetwork
import java.net.URLEncoder
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID

internal class DriveCapacityException : IOException()

internal fun driveForbidden(input: java.io.InputStream?, checkActive: () -> Unit): Exception {
    if (input == null) return DriveAuthException()
    val buffer = ByteArray(16 * 1024)
    var size = 0
    input.use {
        while (size < buffer.size) {
            checkActive()
            val count = it.read(buffer, size, buffer.size - size)
            if (count <= 0) break
            size += count
        }
    }
    if (size == buffer.size) return DriveAuthException()
    val errors = try {
        JSONObject(buffer.decodeToString(0, size)).getJSONObject("error").getJSONArray("errors")
    } catch (_: JSONException) {
        return DriveAuthException()
    }
    var rateLimited = false
    for (index in 0 until errors.length()) {
        when (errors.optJSONObject(index)?.optString("reason")) {
            "storageQuotaExceeded" -> return DriveCapacityException()
            "rateLimitExceeded", "userRateLimitExceeded" -> rateLimited = true
        }
    }
    return if (rateLimited) IOException() else DriveAuthException()
}

internal class GoogleDriveTransport(private val token: String, private val network: SyncNetwork) : DriveTransport {
    override fun list(): Set<DriveFile> = try {
        val files = mutableSetOf<DriveFile>()
        val query = encode("trashed = false and name contains '${DriveSession.PREFIX}'")
        val url = "$FILES?spaces=appDataFolder&q=$query&fields=nextPageToken,incompleteSearch,files(id,name,version,createdTime)"
        var page = ""
        var pages = 0
        do {
            if (++pages > 100) throw DriveDataException()
            val json = JSONObject(request(url + page).decodeToString())
            if (json.optBoolean("incompleteSearch")) throw DriveDataException()
            val items = json.getJSONArray("files")
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                val id = item.getString("id")
                val name = item.getString("name")
                if (!id.matches(Regex("[A-Za-z0-9_-]+")) || !name.startsWith(DriveSession.PREFIX)) {
                    throw DriveDataException()
                }
                val created = Instant.parse(item.getString("createdTime"))
                if (!files.add(DriveFile(id, name, item.getString("version"), created)) || files.size > 100) {
                    throw DriveDataException()
                }
            }
            page = json.optString("nextPageToken").takeIf { it.isNotEmpty() }
                ?.let { "&pageToken=" + encode(it) }.orEmpty()
        } while (page.isNotEmpty())
        files
    } catch (_: DateTimeParseException) {
        throw DriveDataException()
    } catch (_: JSONException) {
        throw DriveDataException()
    }

    override fun read(file: DriveFile): ByteArray =
        request("$FILES/${file.id}?alt=media", limit = SyncCodec.MAX_BYTES + 28)

    override fun write(name: String, previous: DriveFile?, encrypted: ByteArray) {
        if (previous != null) {
            request("$UPLOAD/${previous.id}?uploadType=media", encrypted, patch = true)
            return
        }
        val boundary = UUID.randomUUID().toString()
        val metadata = JSONObject().put("name", name).put("parents", org.json.JSONArray().put("appDataFolder"))
        val header = "--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$metadata\r\n" +
            "--$boundary\r\nContent-Type: application/octet-stream\r\n\r\n"
        val body = header.toByteArray() + encrypted + "\r\n--$boundary--\r\n".toByteArray()
        request("$UPLOAD?uploadType=multipart", body, "multipart/related; boundary=$boundary")
    }

    private fun request(
        url: String,
        body: ByteArray? = null,
        type: String = "application/octet-stream",
        patch: Boolean = false,
        limit: Int = 1024 * 1024,
    ): ByteArray = network.request(url) { connection, checkActive ->
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.setRequestProperty("Authorization", "Bearer $token")
        if (body != null) {
            connection.doOutput = true
            connection.requestMethod = "POST"
            if (patch) connection.setRequestProperty("X-HTTP-Method-Override", "PATCH")
            connection.setRequestProperty("Content-Type", type)
            connection.setFixedLengthStreamingMode(body.size)
            checkActive()
            connection.outputStream.use { output ->
                for (offset in body.indices step 65536) {
                    checkActive()
                    output.write(body, offset, minOf(65536, body.size - offset))
                }
            }
        }
        checkActive()
        val status = connection.responseCode
        checkActive()
        when (status) {
            in 200..299 -> Unit
            401 -> throw DriveAuthException()
            403 -> throw driveForbidden(connection.errorStream, checkActive)
            408, 429, in 500..599 -> throw IOException()
            else -> throw DriveDataException()
        }
        connection.inputStream.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                checkActive()
                val count = input.read(buffer)
                if (count < 0) break
                if (output.size() + count > limit) throw DriveDataException()
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    }

    private fun encode(text: String) = URLEncoder.encode(text, "UTF-8")

    private companion object {
        const val FILES = "https://www.googleapis.com/drive/v3/files"
        const val UPLOAD = "https://www.googleapis.com/upload/drive/v3/files"
    }
}
