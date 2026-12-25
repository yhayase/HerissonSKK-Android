package se.haya.skk.sync.transfer

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import se.haya.skk.core.sync.delta.Acknowledgement
import se.haya.skk.core.sync.delta.DeltaHeader
import se.haya.skk.core.sync.delta.Dot
import se.haya.skk.core.sync.delta.ReplicaState
import se.haya.skk.core.sync.delta.VersionVector
import se.haya.skk.core.sync.rows.DeltaDigest
import se.haya.skk.sync.SyncConflictException
import se.haya.skk.sync.drive.DriveDataException
import se.haya.skk.sync.shared.V2Reader
import se.haya.skk.sync.shared.checkedId
import se.haya.skk.sync.shared.sha256
import se.haya.skk.sync.shared.validateV2Files

internal fun V2Reader.verified(id: String, length: Int, digest: String) =
    DataInputStream(verifiedBytes(id, length, digest).inputStream())

private fun V2Reader.verifiedBytes(id: String, length: Int, digest: String): ByteArray {
    val bytes = try {
        read(id, length) ?: throw IOException("同期ファイルが見つかりません")
    } catch (error: EOFException) {
        // 行の途中で次の区画を取得する場合も、通信の切断と行自体の破損を区別します。
        throw IOException("同期ファイルの受信が中断しました", error)
    }
    if (bytes.size != length || bytes.sha256() != digest) throw DriveDataException()
    return bytes
}

internal fun V2Reader.discover(
    datasetId: String?, allowPartial: Boolean, proofs: V2Proofs, fresh: Boolean = false,
): V2Index {
    if (allowPartial) requireNotNull(datasetId)
    val files = if (allowPartial) validateV2Files(listNames(), true) else listV2Files()
    var group = datasetId?.let(::checkedId)
    val members = mutableListOf<RemoteMember>()
    val cuts = mutableListOf<RemoteCut>()
    val acks = mutableListOf<RemoteAck>()
    val roots = mutableListOf<RemoteRoot>()
    val deltas = mutableListOf<RemoteDelta>()
    val owners = mutableMapOf<String, String>()
    val positions = mutableMapOf<ReplicaState, RemoteRoot>()
    val changes = mutableMapOf<Dot, RemoteDelta>()
    val (data, records) = files.partition { it.name.startsWith("${PREFIX}data-") }
    // 目録が未作成の区画は、公開途中かもしれないので回収しません。
    val byOwner = mutableMapOf<String, MutableList<Part>>()
    var partGroup: String? = null
    for (file in data) {
        val (hash, owner, part) = part(file)
        if (partGroup != null && hash != partGroup) throw DriveDataException()
        partGroup = hash
        byOwner.getOrPut(owner) { mutableListOf() }.add(part)
    }
    val duplicates = mutableListOf<Part>()
    val parts = byOwner.mapValues { (_, items) ->
        items.groupBy { it.index }.toSortedMap().values.map { copies ->
            if (copies.size == 1) return@map copies.single()
            val sorted = copies.sortedBy { it.file.id }
            val first = sorted.first()
            if (sorted.any { it.file.name != first.file.name }) throw DriveDataException()
            duplicates.addAll(sorted)
            first.copy(copies = sorted.drop(1).map { it.file })
        }
    }
    val descriptors = records.map { it to metadata(it) }
    proofs.metadata.prepare(group, descriptors)
    for ((position, item) in descriptors.withIndex()) {
        // 再取得のない場合も一定件数ごとにワーカーの停止を検知します。
        if (position % 128 == 0) proofs.checkActive()
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
        val (file, descriptor) = item
        val (role, length, checksum) = descriptor
        val cached = proofs.metadata.read(file, descriptor)
        val bytes = cached ?: verifiedBytes(file.id, length, checksum)
        val input = DataInputStream(bytes.inputStream())
        decode {
            with(input) {
                val dataset = dataset(role)
                require(group == null || dataset == group)
                group = dataset
                fun actor() = checkedId(readUTF())
                fun time() = readLong().also { require(it >= 0) }
                fun contents(): Body = body(dataset, parts).also {
                    // 同じ目録の物理的な複製は、すべて回収するまで区画を保持します。
                    val previous = owners.put(it.owner, checksum)
                    require(previous == null || previous == checksum)
                }
                when (role) {
                    "member" -> members.add(RemoteMember(file.id, actor(),
                        readUTF().also { require(it.isNotBlank() && it.length <= 512) }, time()))
                    "cut" -> cuts.add(RemoteCut(file.id, actor(), readLong().also { require(it >= 0) }, checkedId(readUTF())))
                    "ack" -> acks.add(RemoteAck(file.id, Acknowledgement(actor(), state()), time(), dataset))
                    "root" -> {
                        val state = state()
                        val epochs = epochs()
                        require(state.clears == epochs.clears)
                        val root = RemoteRoot(file.id, state, epochs, digest(), contents())
                        val previous = positions.put(state, root)
                        if (previous != null && (previous.digest != root.digest || previous.epochs != epochs)) {
                            throw SyncConflictException()
                        }
                        roots.add(root)
                    }
                    "manifest" -> {
                        val dot = Dot(actor(), readLong())
                        val context = VersionVector(vector())
                        val time = time()
                        val epochs = epochs()
                        val header = DeltaHeader(dot, context, epochs.clears)
                        val delta = RemoteDelta(file.id, header, time, epochs, digest(), contents())
                        val previous = changes.put(dot, delta)
                        if (previous != null && (previous.digest != delta.digest || previous.header != header ||
                                previous.epochs != epochs)) throw SyncConflictException()
                        deltas.add(delta)
                    }
                    else -> throw DriveDataException()
                }
                require(available() == 0)
                if (cached == null) proofs.metadata.remember(dataset, file, bytes)
            }
        }
    }
    if (partGroup != null && partGroup != group?.toByteArray()?.sha256()) throw DriveDataException()
    for (cut in cuts) {
        val root = roots.singleOrNull { it.id == cut.rootId } ?: throw IOException("除外時の辞書が見つかりません")
        if (cut.actor !in root.state.membership.joined || root.state.applied[cut.actor] != cut.sequence) {
            throw DriveDataException()
        }
    }
    val createdTimes = records.mapNotNull { file -> file.createdTime?.let { file.id to it } }.toMap()
    val index = V2Index(group?.takeIf { files.isNotEmpty() }, members, cuts, acks, roots, deltas, createdTimes,
        files = files, referencedOwners = owners.keys)
    // 回収後に同じ目録の複製が見えることがあります。独立した辞書の本文を検証できる場合だけ外します。
    val covering = mutableMapOf<String, RemoteRoot>()
    for (missing in (roots + deltas).filterNot { it.body.complete }) {
        val proof = index.coverage(missing)
        if (proof == null || cuts.any { it.rootId == missing.id }) throw IOException("同期ファイルの区画が見つかりません")
        covering[proof.id] = proof
    }
    if (duplicates.isEmpty() && covering.isEmpty()) {
        proofs.clear()
        return index
    }
    proofs.verify(index.datasetId, files, covering.values, fresh) {
        for (part in duplicates) verified(part.file.id, part.length, part.digest)
        for (proof in covering.values) receive(proof, DeltaDigest.checkpoint(proof.state, proof.epochs)) {}
    }
    if (covering.isEmpty()) return index
    return index.copy(roots = roots.filter { it.body.complete }, deltas = deltas.filter { it.body.complete })
}
