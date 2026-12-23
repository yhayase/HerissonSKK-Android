package se.haya.skk.sync

import android.accounts.Account
import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import se.haya.skk.sync.drive.DriveAccess
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class DrivePublicationProbe {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private val files = "https://www.googleapis.com/drive/v3/files"
    private lateinit var token: String
    private lateinit var prefix: String

    @Test
    fun publication() {
        assumeTrue(args.getString("driveProbe") == "disposable-account")
        val run = requireNotNull(args.getString("runId"))
        require(run.matches(Regex("[a-f0-9]{32}")))
        prefix = "publication-probe-$run-"
        val phase = args.getString("phase")
        val client = args.getString("client")
        require(client == "A" || client == "B")
        require(phase in setOf("prepare", "cross", "race", "retry", "aged", "delete", "reuse", "lost", "cut", "recover"))
        val app = instrumentation.targetContext
        val account = checkNotNull(DriveAccess(app).account()) { "テスト用アカウントを接続してください" }
        val scope = "https://www.googleapis.com/auth/drive.appdata"
        val request = AuthorizationRequest.builder()
            .setAccount(Account(account, "com.google"))
            .setRequestedScopes(listOf(Scope(scope)))
            .setOptOutIncludingGrantedScopes(true)
            .build()
        val auth = try {
            Tasks.await(Identity.getAuthorizationClient(app).authorize(request), 30, TimeUnit.SECONDS)
        } catch (_: Exception) {
            error("認可に失敗しました")
        }
        check(!auth.hasResolution() && scope in auth.grantedScopes)
        token = checkNotNull(auth.accessToken)
        try {
            probe(phase!!, client)
        } catch (_: Exception) {
            error("試験を中止しました。直前の操作と HTTP 状態を確認してください")
        }
    }

    private fun probe(phase: String, client: String) {
        if (phase == "prepare") {
            require(client == "A" && list("index").isEmpty())
            val generated = JSONObject(http("$files/generateIds?count=6&space=appDataFolder").second)
                .getJSONArray("ids")
            val ids = List(6) { validId(generated.getString(it)) }
            check(ids.toSet().size == 6)
            check(create("index", ids.first(), ids.drop(1).joinToString(",")) == 200)
            visible("index", ids.first())
            return
        }
        val index = visible("index")
        val ids = read(index).split(",").map(::validId)
        check(ids.size == 5 && (ids + index).toSet().size == 6)
        val (cross, race, aged, lost, cut) = ids
        when (phase) {
            "lost", "cut" -> {
                require(client == "A")
                val id = if (phase == "lost") lost else cut
                http("$files/$id", expected = setOf(404))
                create(phase, id, payload(phase), discardReply = true)
            }
            "recover" -> {
                require(client == "B")
                recover("lost", lost)
                recover("cut", cut)
            }
            "cross", "aged" -> {
                require(client == "B")
                val id = if (phase == "cross") cross else aged
                check(create(phase, id, prefix + phase) == 200)
                check(read(id) == prefix + phase)
                visible(phase, id)
            }
            "race", "retry" -> {
                if (phase == "race") {
                    val start = requireNotNull(args.getString("startMs")).toLong()
                    val delay = start - System.currentTimeMillis()
                    require(delay in 1..120_000)
                    Thread.sleep(delay)
                }
                val status = create("race", race, prefix + client)
                check(status == 409 || (phase == "race" && status == 200))
                val winner = read(race)
                check(winner == prefix + "A" || winner == prefix + "B")
                if (status == 200) check(winner == prefix + client)
                report("確定端末 ${winner.last()}")
                visible("race", race)
                check(read(race) == winner)
            }
            "delete" -> {
                require(client == "A")
                visible("cross", cross)
                check(read(cross) == prefix + "cross")
                http("$files/$cross", "DELETE", expected = setOf(204))
                absent(cross)
            }
            "reuse" -> {
                require(client == "B")
                absent(cross)
                check(create("cross", cross, prefix + "late") == 409)
                absent(cross)
            }
        }
    }

    private fun payload(kind: String) = prefix + kind + "x".repeat(65536)

    private fun recover(kind: String, id: String) {
        report("$kind 復旧開始")
        val expected = payload(kind)
        val (status, content) = http("$files/$id?alt=media", expected = setOf(200, 404))
        if (status == 404) {
            create(kind, id, expected)
        } else {
            check(content == expected)
        }
        check(read(id) == expected)
        visible(kind, id)
        check(read(id) == expected)
    }

    private fun absent(id: String) {
        http("$files/$id", expected = setOf(404))
        check(list("cross").isEmpty())
    }

    private fun read(id: String) = http("$files/$id?alt=media").second

    private fun validId(id: String) = id.also { require(it.matches(Regex("[A-Za-z0-9_-]+"))) }

    private fun visible(kind: String, expected: String? = null): String {
        val start = SystemClock.elapsedRealtime()
        repeat(30) {
            val found = list(kind)
            if (found.isNotEmpty()) {
                val id = found.single()
                check(expected == null || id == expected)
                report("$kind 一覧確認 ${SystemClock.elapsedRealtime() - start} ms")
                return id
            }
            Thread.sleep(1000)
        }
        error("一覧に未反映です")
    }

    private fun list(kind: String): List<String> {
        val query = URLEncoder.encode("trashed = false and name = '$prefix$kind'", "UTF-8")
        val url = "$files?spaces=appDataFolder&q=$query&fields=nextPageToken,incompleteSearch,files(id,name)"
        val result = mutableListOf<String>()
        var page = ""
        repeat(10) {
            val json = JSONObject(http(url + page).second)
            check(!json.optBoolean("incompleteSearch"))
            val items = json.getJSONArray("files")
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                check(item.getString("name") == prefix + kind)
                result.add(validId(item.getString("id")))
            }
            val next = json.optString("nextPageToken")
            if (next.isEmpty()) return result
            page = "&pageToken=" + URLEncoder.encode(next, "UTF-8")
        }
        error("一覧が上限を超えました")
    }

    private fun create(kind: String, id: String, content: String, discardReply: Boolean = false): Int {
        val boundary = UUID.randomUUID().toString()
        val metadata = JSONObject().put("id", id).put("name", prefix + kind)
            .put("parents", JSONArray().put("appDataFolder"))
        val body = "--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$metadata\r\n" +
            "--$boundary\r\nContent-Type: application/octet-stream\r\n\r\n$content\r\n--$boundary--\r\n"
        report("$kind 作成開始 ${System.currentTimeMillis()}")
        val (status, response) = http(
            "https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id",
            "POST", body.toByteArray(), boundary, setOf(200, 409),
            discardReply = discardReply, interruptBody = discardReply && kind == "cut",
        )
        if (status == 200) check(JSONObject(response).getString("id") == id)
        return status
    }

    private fun http(
        url: String,
        method: String = "GET",
        body: ByteArray? = null,
        boundary: String = "",
        expected: Set<Int> = setOf(200),
        discardReply: Boolean = false,
        interruptBody: Boolean = false,
    ): Pair<Int, String> {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.requestMethod = method
            connection.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "multipart/related; boundary=$boundary")
                connection.setFixedLengthStreamingMode(body.size)
                if (interruptBody) {
                    val output = connection.outputStream
                    output.write(body, 0, body.size / 2)
                    output.flush()
                    try {
                        output.close()
                    } catch (_: java.io.IOException) {
                        // 固定長に満たないまま閉じるため、ここでの例外だけを許容します。
                    }
                    report("途中で送信を中断しました")
                    return 0 to ""
                }
                connection.outputStream.use { it.write(body) }
                if (discardReply) {
                    report("送信後の応答を読み取らずに切断します")
                    return 0 to ""
                }
            }
            val code = connection.responseCode
            report("$method HTTP $code ${System.currentTimeMillis()}")
            check(code in expected)
            return code to if (code == 200) {
                connection.inputStream.bufferedReader().use { it.readText() }
            } else ""
        } finally {
            connection.disconnect()
        }
    }

    private fun report(message: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\n$message\n") })
    }
}
