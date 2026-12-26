package se.haya.skk.sync.shared

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.haya.skk.core.sync.shared.SharedStore.Creation
import se.haya.skk.sync.drive.DriveAuthException
import se.haya.skk.sync.drive.DriveCapacityException
import se.haya.skk.sync.drive.DriveDataException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GoogleSharedObjectTransportTest {
    private class Reply(val status: Int, val body: String) : HttpURLConnection(URL("https://example.invalid")) {
        val sent = ByteArrayOutputStream()
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode() = status
        val received = body.byteInputStream()
        override fun getInputStream() = received
        override fun getErrorStream() = body.byteInputStream()
        override fun getOutputStream() = sent
    }

    private val urls = mutableListOf<String>()
    private val replies = ArrayDeque<Reply>()
    private var active: () -> Unit = {}
    private var account: () -> Unit = {}
    private val transport = GoogleSharedObjectTransport("token", { account() }) { url, transfer ->
        urls.add(url)
        transfer(replies.removeFirst(), active)
    }

    private fun reply(status: Int, body: String = "") = Reply(status, body).also { replies.add(it) }

    @Test fun preallocatedIdIsUsedForCreateOnly() {
        reply(200, """{"ids":["id1"]}""")
        val id = transport.generateId()
        assertEquals("id1", id)
        assertTrue(urls.single().contains("/generateIds?count=1&space=appDataFolder"))
        val post = reply(200, """{"id":"id1"}""")
        assertEquals(Creation.CREATED, transport.create(id, "name", "cipher".toByteArray()))
        assertEquals("POST", post.requestMethod)
        assertFalse(post.instanceFollowRedirects)
        assertFalse(post.useCaches)
        assertEquals("Bearer token", post.getRequestProperty("Authorization"))
        assertNull(post.getRequestProperty("X-HTTP-Method-Override"))
        assertTrue(urls.last().contains("/upload/drive/v3/files?uploadType=multipart"))
        val body = post.sent.toString("UTF-8")
        assertTrue(body.contains(""""id":"id1""""))
        assertTrue(body.contains(""""parents":["appDataFolder"]"""))
        assertTrue(body.contains("\r\n\r\ncipher\r\n"))
        reply(409)
        assertEquals(Creation.CONFLICT, transport.create(id, "name", byteArrayOf(1)))
        reply(503)
        assertEquals(Creation.UNKNOWN, transport.create(id, "name", byteArrayOf(1)))
        reply(200, """{"id":"other"}""")
        assertThrows(DriveDataException::class.java) { transport.create(id, "name", byteArrayOf(1)) }
    }

    @Test fun v2UsesServerAssignedIdsAndOnlyDeletesByValidatedId() {
        val post = reply(200, """{"id":"new"}""")
        val name = "herisson-shared-v2-root-a"
        assertEquals("new", transport.create(name, byteArrayOf(1)))
        assertEquals("POST", post.requestMethod)
        assertFalse(post.sent.toString("UTF-8").contains(""""id":"""))
        assertTrue(post.sent.toString("UTF-8").contains(""""name":"$name""""))
        assertFalse(urls.single().contains("generateIds"))
        reply(503)
        assertThrows(IOException::class.java) { transport.create(name, byteArrayOf(1)) }
        reply(200, """{"id":"../path"}""")
        assertThrows(DriveDataException::class.java) { transport.create(name, byteArrayOf(1)) }
        assertThrows(IllegalArgumentException::class.java) { transport.create("other", byteArrayOf(1)) }
        assertThrows(IllegalArgumentException::class.java) { transport.delete("../old") }
        val deletion = reply(204)
        transport.delete("new")
        assertEquals("DELETE", deletion.requestMethod)
        assertTrue(urls.last().endsWith("/files/new"))
        reply(404)
        transport.delete("new")
        reply(500)
        assertThrows(IOException::class.java) { transport.delete("new") }
    }

    @Test fun paginationAndIncompleteDiscovery() {
        reply(200, """{"files":[],"nextPageToken":"a+b"}""")
        reply(200, """{"files":[{"name":"name","id":"one"},{"name":"name","id":"two"}]}""")
        assertEquals(listOf("one", "two"), transport.list("name").toList())
        assertTrue(urls.last().contains("pageToken=a%2Bb"))
        assertTrue(urls.last().contains("spaces=appDataFolder"))
        for (invalid in listOf(
            """{"files":[],"incompleteSearch":true}""",
            """{"files":[{"name":"other","id":"one"}]}""",
            """{"files":[{"name":"name","id":"../one"}]}""",
        )) {
            reply(200, invalid)
            assertThrows(DriveDataException::class.java) { transport.list("name").toList() }
        }
        repeat(2) { reply(200, """{"files":[],"nextPageToken":"same"}""") }
        assertThrows(DriveDataException::class.java) { transport.list("name").toList() }
        reply(200, """{"files":[],"nextPageToken":"more"}""")
        reply(200, """{"files":[{"name":"herisson-sync-v1-old","id":"old"}]}""")
        assertThrows(DriveDataException::class.java) { transport.requireNoLegacyFiles() }
    }

    @Test fun listingReportsDriveVersionAndCreationTimeWithoutGuessingMissingValues() {
        reply(200, """{"files":[
            {"id":"a","name":"x","version":"12345","createdTime":"2026-01-01T09:00:00.987+09:00"},
            {"id":"b","name":"y","version":"-1","createdTime":"unknown"},
            {"id":"c","name":"z"}]}""")
        assertEquals(listOf(V2File("a", "x", 12345L, 1767225600987L), V2File("b", "y"), V2File("c", "z")),
            transport.listNames().toList())
        assertTrue(urls.single().contains("files(id,name,version,createdTime)"))
    }

    @Test fun previewOnlyExposesGuardedReads() {
        val preview = transport.readOnlyPreview()
        assertFalse(SharedObjectTransport::class.java.isInstance(preview))
        assertFalse(GoogleSharedObjectTransport::class.java.isInstance(preview))
        reply(200, """{"files":[{"id":"one","name":"old"}]}""")
        assertEquals(listOf(V2File("one", "old")), preview.listNames().toList())
        reply(200, """{"files":[]}""")
        assertTrue(preview.listV2Files().isEmpty())
        reply(200, "ok")
        assertArrayEquals("ok".toByteArray(), preview.read("one", 2))
        account = { throw DriveAuthException() }
        assertThrows(DriveAuthException::class.java) { preview.listNames().toList() }
        assertThrows(DriveAuthException::class.java) { preview.listV2Files() }
        assertThrows(DriveAuthException::class.java) { preview.read("one", 2) }
        assertEquals(3, urls.size)
    }

    @Test fun v2DiscoveryChecksTheWholeNamespaceBeforeReturningFiles() {
        val root = """{"name":"herisson-shared-v2-root-a","id":"one"}"""
        val manifest = """{"name":"herisson-shared-v2-manifest-b","id":"two"}"""
        reply(200, """{"files":[]}""")
        assertTrue(transport.listV2Files().isEmpty())
        assertFalse(urls.single().contains("name+"))
        reply(200, """{"files":[$root],"nextPageToken":"next"}""")
        reply(200, """{"files":[$manifest]}""")
        assertEquals(listOf("one", "two"), transport.listV2Files().map { it.id })
        for (name in listOf("herisson-sync-v1-old", "herisson-shared-v1-root", "herisson-shared-v2-other-a",
            "herisson-shared-v2-data-", "unknown")) {
            reply(200, """{"files":[$root,$manifest],"nextPageToken":"next"}""")
            reply(200, """{"files":[{"name":"$name","id":"old"}]}""")
            assertThrows(DriveDataException::class.java) { transport.listV2Files() }
        }
        reply(200, """{"files":[$root]}""")
        assertEquals("one", transport.listV2Files().single().id)
        for (files in listOf(manifest, "$root,$manifest,$root")) {
            reply(200, """{"files":[$files]}""")
            assertThrows(DriveDataException::class.java) { transport.listV2Files() }
        }
        reply(200, """{"files":[$root,$manifest],"incompleteSearch":true}""")
        assertThrows(DriveDataException::class.java) { transport.listV2Files() }
    }

    @Test fun onlyDirectNotFoundIsAbsent() {
        reply(404)
        assertNull(transport.read("id", 1))
        assertTrue(urls.single().endsWith("/files/id?alt=media"))
        reply(200, "a")
        assertArrayEquals("a".toByteArray(), transport.read("id", 1))
        reply(200, "ab")
        assertThrows(DriveDataException::class.java) { transport.read("id", 1) }
        reply(500)
        assertThrows(IOException::class.java) { transport.read("id", 1) }
        reply(403)
        assertThrows(DriveAuthException::class.java) { transport.read("id", 1) }
        reply(403, """{"error":{"errors":[{"reason":"storageQuotaExceeded"}]}}""")
        assertThrows(DriveCapacityException::class.java) { transport.read("id", 1) }
    }

    @Test fun routeChangeStopsDownloadBeforeNextChunk() {
        val response = reply(200, "a".repeat(20000))
        active = { if (response.received.available() < 20000) throw IOException() }
        assertThrows(IOException::class.java) { transport.read("id", 20000) }
        assertEquals(20000 - 8192, response.received.available())
    }

    @Test fun routeAndAccountAreCheckedDuringUpload() {
        for (route in listOf(true, false)) {
            val post = reply(200)
            val stop = { if (post.sent.size() >= 65536) throw IOException() }
            if (route) active = stop else account = stop
            assertThrows(IOException::class.java) { transport.create("id", "name", ByteArray(160000)) }
            assertTrue(post.sent.size() in 65536..66560)
            active = {}
        }
    }
}
