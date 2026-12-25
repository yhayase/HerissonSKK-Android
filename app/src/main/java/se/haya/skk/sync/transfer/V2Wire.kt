package se.haya.skk.sync.transfer

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.UTFDataFormatException
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import se.haya.skk.core.sync.delta.Membership
import se.haya.skk.core.sync.delta.ReplicaState
import se.haya.skk.core.sync.delta.VersionVector
import se.haya.skk.core.sync.rows.RowCodec
import se.haya.skk.core.sync.rows.RowEpochs
import se.haya.skk.sync.drive.DriveDataException
import se.haya.skk.sync.shared.V2File
import se.haya.skk.sync.shared.checkedId
import se.haya.skk.sync.shared.sha256

internal const val PREFIX = "herisson-shared-v2-"
internal const val PART_BYTES = 1024 * 1024
private const val MAX_METADATA = 4 * 1024 * 1024
private const val MAGIC = 0x534b5602
private val metadataName = Regex("${PREFIX}(root|manifest|member|cut|ack)-([1-9][0-9]{0,6})-([a-f0-9]{64})")
private val partName = Regex("${PREFIX}data-([a-f0-9]{64})-([a-f0-9]{32})-([0-9]{1,19})-([1-9][0-9]{0,6})-([a-f0-9]{64})")

// 通信中の IOException は再試行できます。取得済みのバイト列の切断や不正な値は形式異常です。
internal inline fun <T> decode(block: () -> T): T = try {
    block()
} catch (_: EOFException) {
    throw DriveDataException()
} catch (_: UTFDataFormatException) {
    throw DriveDataException()
} catch (_: CharacterCodingException) {
    throw DriveDataException()
} catch (_: IllegalArgumentException) {
    throw DriveDataException()
} catch (_: NoSuchElementException) {
    throw DriveDataException()
}

internal data class Metadata(val role: String, val length: Int, val digest: String)

internal fun metadata(file: V2File): Metadata = decode {
    val (_, role, length, digest) = requireNotNull(metadataName.matchEntire(file.name)).groupValues
    Metadata(role, length.toInt().also { require(it in 1..MAX_METADATA) }, digest)
}

internal fun part(file: V2File): Triple<String, String, Part> = decode {
    val (group, owner, index, length, digest) = requireNotNull(partName.matchEntire(file.name)).destructured
    val size = length.toInt().also { require(it in 1..PART_BYTES + 1024) }
    Triple(group, owner, Part(file, index.toLong(), size, digest))
}

/** 目録は順番・長さ・照合値を含む区画名に固定し、端末内の検証記録は実ファイル ID も区別します。 */
internal fun Body.indexDigest(physical: Boolean = true): ByteArray {
    val hash = MessageDigest.getInstance("SHA-256")
    for ((index, part) in parts.withIndex()) {
        require(part.index == index.toLong())
        if (physical) {
            for (file in listOf(part.file) + part.copies) {
                hash.update(file.id.toByteArray())
                hash.update(0)
            }
        }
        hash.update(part.file.name.toByteArray())
        hash.update(0)
    }
    return hash.digest()
}

internal fun packet(datasetId: String, role: String, payload: DataOutputStream.() -> Unit): ByteArray {
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).apply {
        writeInt(MAGIC)
        writeUTF(role)
        writeUTF(checkedId(datasetId))
        payload()
    }
    require(bytes.size() <= MAX_METADATA)
    return bytes.toByteArray()
}

internal fun DataInputStream.dataset(role: String): String {
    require(readInt() == MAGIC && readUTF() == role)
    return checkedId(readUTF())
}

internal fun DataOutputStream.vector(values: Map<String, Long>) {
    writeInt(values.size)
    for ((actor, n) in values.toSortedMap()) {
        writeUTF(checkedId(actor))
        writeLong(n)
    }
}

internal fun DataInputStream.vector(): Map<String, Long> {
    val result = mutableMapOf<String, Long>()
    repeat(readInt().also { require(it in 0..available() / 11) }) {
        require(result.put(checkedId(readUTF()), readLong()) == null)
    }
    return result
}

internal fun DataOutputStream.state(state: ReplicaState) {
    writeInt(state.membership.joined.size)
    for (actor in state.membership.joined.sorted()) writeUTF(checkedId(actor))
    vector(state.membership.cuts)
    vector(state.applied.entries)
    vector(state.clears.entries)
}

internal fun DataInputStream.state(): ReplicaState {
    val members = mutableSetOf<String>()
    repeat(readInt().also { require(it in 1..available() / 3) }) {
        require(members.add(checkedId(readUTF())))
    }
    return ReplicaState(Membership(members, vector()), VersionVector(vector()), VersionVector(vector()))
}

internal fun DataOutputStream.contents(epochs: RowEpochs, digest: String, body: Body) {
    val bytes = RowCodec.encodeEpochs(epochs)
    writeInt(bytes.size)
    write(bytes)
    write(digest.hexToByteArray().also { require(it.size == 32) })
    writeUTF(body.owner)
    writeLong(body.parts.size.toLong())
    write(body.indexDigest(physical = false))
}

internal fun DataInputStream.epochs(): RowEpochs =
    RowCodec.decodeEpochs(ByteArray(readInt().also { require(it in 1..available()) }).also { readFully(it) })

internal fun DataInputStream.digest() = ByteArray(32).also { readFully(it) }.toHexString()

internal fun DataInputStream.body(datasetId: String, parts: Map<String, List<Part>>): Body {
    val owner = readUTF()
    require(owner.matches(Regex("[a-f0-9]{32}")))
    val count = readLong()
    val expected = digest()
    val found = parts[owner].orEmpty()
    require(count >= 0 && found.all { it.index in 0 until count })
    val result = Body(datasetId, owner, found, found.size.toLong() == count)
    if (result.complete) require(result.indexDigest(physical = false).toHexString() == expected)
    return result
}
