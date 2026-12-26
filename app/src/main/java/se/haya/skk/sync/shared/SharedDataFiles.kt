package se.haya.skk.sync.shared

import se.haya.skk.core.sync.checkpoint.CheckpointIndex
import se.haya.skk.core.sync.checkpoint.CheckpointStore
import se.haya.skk.core.sync.checkpoint.ChunkKind
import se.haya.skk.core.sync.shared.SharedFile
import se.haya.skk.core.sync.shared.SharedStore
import se.haya.skk.sync.drive.DriveCrypto
import se.haya.skk.sync.drive.DriveDataException
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.security.MessageDigest
import javax.crypto.SecretKey

private const val DATA_NAME = "herisson-shared-v1-data"
private const val MAX_INDEX = 8 * 1024 * 1024
private const val MAX_DELTA = 8 * 1024 * 1024
private const val MAX_HEADER = 2 + 64 + 2 + 512
internal const val GCM_OVERHEAD = 12 + 16
private val ID = Regex("[A-Za-z0-9_-]{1,512}")
private val DIGEST = Regex("[a-f0-9]{64}")

internal fun ByteArray.sha256() = MessageDigest.getInstance("SHA-256").digest(this).toHexString()
internal fun checkedId(id: String) = id.also { require(ID.matches(it)) }
internal fun label(group: String, kind: String, id: String) =
    "herisson-shared/v1/${checkedId(group)}/$kind/${checkedId(id)}"

/** 取得済みの平文を解析するときの EOF だけを形式異常にします。通信中の切断は再試行します。 */
internal inline fun <T> parseSharedBytes(parse: () -> T): T = try {
    parse()
} catch (_: IOException) {
    throw DriveDataException()
}

/** 新規参照はこの親と提案に限定します。再利用する区画は親の一覧と完全一致する必要があります。 */
internal data class Origin(val parentDigest: String?, val proposalId: String) {
    init {
        require(parentDigest == null || DIGEST.matches(parentDigest))
        checkedId(proposalId)
    }
}

/** 管理情報を確定する前に、データの新規作成と指定 ID からの読み戻しを済ませます。 */
internal class SharedDataFiles(
    private val transport: SharedObjectTransport,
    private val group: String,
    private val key: SecretKey,
    private val origin: Origin? = null,
) : CheckpointStore {
    override fun create(kind: ChunkKind, plaintext: ByteArray): String =
        write(kind.name, kind.maxBytes, plaintext).id

    override fun open(kind: ChunkKind, id: String) = read(kind.name, kind.maxBytes, id).inputStream()

    fun writeIndex(index: CheckpointIndex): SharedFile {
        val buffer = object : ByteArrayOutputStream() {
            override fun write(b: Int) {
                require(size() < MAX_INDEX)
                super.write(b)
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                require(len <= MAX_INDEX - size())
                super.write(b, off, len)
            }
        }
        index.writeTo(buffer)
        return write("index", MAX_INDEX, buffer.toByteArray())
    }

    fun readIndex(file: SharedFile, fresh: Boolean = false): CheckpointIndex {
        val bytes = read("index", MAX_INDEX, file.id, file, fresh)
        return parseSharedBytes { CheckpointIndex.readFrom(bytes.inputStream()) }
    }

    fun writeDelta(bytes: ByteArray) = write("delta", MAX_DELTA, bytes)

    fun readDelta(file: SharedFile, fresh: Boolean = false) = read("delta", MAX_DELTA, file.id, file, fresh)

    fun verifyChunks(index: CheckpointIndex, parent: CheckpointIndex?, fresh: Boolean) {
        // 親の検証が済んでいれば同一の区画を再取得しません。
        val chunks = if (parent == null) index.chunks else index.newChunksSince(parent)
        for (ref in chunks) {
            val bytes = read(ref.kind.name, ref.bytes, ref.id, fresh = fresh)
            require(bytes.size == ref.bytes && bytes.sha256() == ref.sha256)
        }
    }

    private fun write(kind: String, limit: Int, bytes: ByteArray): SharedFile {
        val origin = requireNotNull(origin)
        require(bytes.size in 1..limit)
        val id = checkedId(transport.generateId())
        val buffer = ByteArrayOutputStream()
        with(DataOutputStream(buffer)) {
            writeUTF(origin.parentDigest.orEmpty())
            writeUTF(origin.proposalId)
            write(bytes)
        }
        val ciphertext = DriveCrypto.seal(key, label(group, kind, id), buffer.toByteArray())
        val result = transport.createOnce(id, DATA_NAME, ciphertext)
        if (result == SharedStore.Creation.UNUSABLE) throw IOException("発行された ID を使用できません")
        // 競合・応答消失を含め、送信した暗号文と同一のものだけを新規参照として使います。
        val stored = transport.read(id, ciphertext.size) ?: throw IOException("送信したデータを確認できません")
        require(stored.contentEquals(ciphertext))
        return SharedFile(id, bytes.size.toLong(), ciphertext.sha256())
    }

    private fun read(kind: String, limit: Int, id: String, file: SharedFile? = null, fresh: Boolean = false): ByteArray {
        val aad = label(group, kind, id)
        require(file == null || file.bytes <= limit)
        val maxBytes = (file?.bytes?.toInt() ?: limit) + MAX_HEADER + GCM_OVERHEAD
        val ciphertext = transport.read(id, maxBytes) ?: throw IOException("必要な同期データがありません")
        require(ciphertext.size <= maxBytes && (file == null || ciphertext.sha256() == file.digest))
        val input = DataInputStream(DriveCrypto.unseal(key, aad, ciphertext).inputStream())
        val actual = parseSharedBytes { Origin(input.readUTF().ifEmpty { null }, input.readUTF()) }
        if (fresh) require(actual == origin)
        require(input.available() in 1..limit && (file == null || input.available().toLong() == file.bytes))
        return ByteArray(input.available()).also { input.readFully(it) }
    }
}
