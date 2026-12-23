package se.haya.skk.sync.drive

import se.haya.skk.core.sync.SyncCodec
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import javax.crypto.SecretKey

internal data class DriveFile(
    val id: String,
    val name: String,
    val version: String,
    val createdTime: Instant = Instant.EPOCH,
)

internal interface DriveTransport {
    fun list(): Set<DriveFile>
    fun read(file: DriveFile): ByteArray
    fun write(name: String, previous: DriveFile?, encrypted: ByteArray)
}

class DriveSession internal constructor(
    private val transport: DriveTransport,
    private val key: SecretKey,
    private val checkAccount: () -> Unit = {},
) {
    private val group = PREFIX + DriveCrypto.encode(MessageDigest.getInstance("SHA-256").digest(key.encoded)) + "."
    private var verified: Map<DriveFile, Int>? = null

    // 同時に初回作成された場合は、Drive が最初に作成したファイルの鍵を全端末で採用します。
    // 他の鍵のファイルは残し、採用したグループ内では全件の認証に成功するまで書き戻しません。
    private fun selectedFiles(creating: Boolean = false): Set<DriveFile> {
        val files = transport.list()
        if (files.map { it.name }.distinct().size != files.size) throw DriveDataException()
        if (files.any { !NAME.matches(it.name) }) throw DriveDataException()
        val first = files.minWithOrNull(compareBy<DriveFile> { it.createdTime }.thenBy { it.id })
        if (first != null && !first.name.startsWith(group)) throw DriveKeyException()
        if (creating && files.size >= 100) throw DriveDataException()
        return files.filterTo(mutableSetOf()) { it.name.startsWith(group) }
    }

    fun readAll(): List<ByteArray> {
        verified = null
        checkAccount()
        val files = selectedFiles()
        var total = 0L
        val sizes = mutableMapOf<DriveFile, Int>()
        val result = files.sortedBy { it.name }.map { file ->
            checkAccount()
            val encrypted = transport.read(file)
            total += encrypted.size
            sizes[file] = encrypted.size
            if (total > MAX_TOTAL) throw DriveDataException()
            val bytes = DriveCrypto.unseal(key, file.name, encrypted)
            if (file.name != fileName(bytes)) throw DriveDataException()
            bytes
        }
        checkAccount()
        verified = sizes
        return result
    }

    fun publish(deviceId: String, bytes: ByteArray) {
        val sizes = verified ?: throw DriveDataException()
        verified = null
        val name = fileName(bytes)
        if (name != "$group$deviceId" || !NAME.matches(name)) throw DriveDataException()
        val previous = sizes.keys.singleOrNull { it.name == name }
        val encrypted = DriveCrypto.seal(key, name, bytes)
        if (sizes.values.sum() - (previous?.let { sizes[it] } ?: 0) + encrypted.size > MAX_TOTAL) throw DriveDataException()
        checkAccount()
        // 読み込み中に別端末が更新した場合は、再度マージしてから送信します。
        if (selectedFiles(creating = previous == null) != sizes.keys) throw IOException()
        checkAccount()
        transport.write(name, previous, encrypted)
        if (previous == null) {
            checkAccount()
            if (selectedFiles().none { it.name == name }) throw IOException()
        }
    }

    private fun fileName(bytes: ByteArray): String = try {
        group + SyncCodec.decode(bytes).id
    } catch (_: IOException) {
        throw DriveDataException()
    } catch (_: NoSuchElementException) {
        throw DriveDataException()
    } catch (_: IllegalArgumentException) {
        throw DriveDataException()
    }

    internal companion object {
        private const val MAX_TOTAL = 32 * 1024 * 1024
        const val PREFIX = "herisson-sync-v1-"
        private val NAME = Regex("${PREFIX}[A-Za-z0-9_-]{43}[.][A-Za-z0-9_-]{1,128}")
    }
}
