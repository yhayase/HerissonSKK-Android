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
    private val maxTotal: Int = 32 * 1024 * 1024,
    private val checkAccount: () -> Unit = {},
) {
    private val group = PREFIX + DriveCrypto.encode(MessageDigest.getInstance("SHA-256").digest(key.encoded)) + "."
    private data class Listing(val selected: Set<DriveFile>, val count: Int)
    private data class Verified(val sizes: Map<DriveFile, Int>, val count: Int)
    private var verified: Verified? = null

    // 同時に初回作成された場合は、Drive が最初に作成したファイルの鍵を全端末で採用します。
    // 他の鍵のファイルは残し、採用したグループ内では全件の認証に成功するまで書き戻しません。
    private fun listing(): Listing {
        val files = transport.list()
        if (files.map { it.name }.distinct().size != files.size) throw DriveDataException()
        if (files.any { !NAME.matches(it.name) }) throw DriveDataException()
        val first = files.minWithOrNull(compareBy<DriveFile> { it.createdTime }.thenBy { it.id })
        if (first != null && !first.name.startsWith(group)) throw DriveKeyException()
        if (files.size > MAX_FILES) throw DriveDataException()
        return Listing(files.filterTo(mutableSetOf()) { it.name.startsWith(group) }, files.size)
    }

    fun readAll(): List<ByteArray> {
        verified = null
        checkAccount()
        val (files, count) = listing()
        var total = 0L
        val sizes = mutableMapOf<DriveFile, Int>()
        val result = files.sortedBy { it.name }.map { file ->
            checkAccount()
            val encrypted = transport.read(file)
            total += encrypted.size
            sizes[file] = encrypted.size
            if (total > maxTotal) throw DriveDataException()
            val bytes = DriveCrypto.unseal(key, file.name, encrypted)
            if (file.name != fileName(bytes)) throw DriveDataException()
            bytes
        }
        checkAccount()
        verified = Verified(sizes, count)
        return result
    }

    fun publish(deviceId: String, bytes: ByteArray) {
        preparePublish(deviceId, bytes).invoke()
    }

    // 保存前に暗号化後の実サイズと、他の鍵のファイルも含めた件数を確認します。
    internal fun preparePublish(deviceId: String, bytes: ByteArray): () -> Unit {
        val snapshot = verified ?: throw DriveDataException()
        verified = null
        val sizes = snapshot.sizes
        val name = fileName(bytes)
        if (name != "$group$deviceId" || !NAME.matches(name)) throw DriveDataException()
        val previous = sizes.keys.singleOrNull { it.name == name }
        if (previous == null && snapshot.count >= MAX_FILES) throw DriveDataException()
        val encrypted = DriveCrypto.seal(key, name, bytes)
        if (sizes.values.sum() - (previous?.let { sizes[it] } ?: 0) + encrypted.size > maxTotal) throw DriveDataException()
        verified = snapshot
        return {
            if (verified !== snapshot) throw DriveDataException()
            verified = null
            checkAccount()
            // 一覧の再確認後に別端末が同時作成する場合は、上限超過を防げません。
            val current = listing()
            if (previous == null && current.count >= MAX_FILES) throw DriveDataException()
            if (current.selected != sizes.keys) throw IOException()
            checkAccount()
            transport.write(name, previous, encrypted)
            if (previous == null) {
                checkAccount()
                if (listing().selected.none { it.name == name }) throw IOException()
            }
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
        private const val MAX_FILES = 100
        const val PREFIX = "herisson-sync-v1-"
        private val NAME = Regex("${PREFIX}[A-Za-z0-9_-]{43}[.][A-Za-z0-9_-]{1,128}")
    }
}
