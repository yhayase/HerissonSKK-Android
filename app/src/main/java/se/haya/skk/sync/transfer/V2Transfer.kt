package se.haya.skk.sync.transfer

import java.io.DataOutputStream
import java.io.IOException
import se.haya.skk.core.sync.delta.Acknowledgement
import se.haya.skk.core.sync.delta.DeltaHeader
import se.haya.skk.core.sync.delta.ReplicaState
import se.haya.skk.core.sync.delta.VerifiedCheckpoint
import se.haya.skk.core.sync.rows.DeltaDigest
import se.haya.skk.core.sync.rows.RowEpochs
import se.haya.skk.core.sync.rows.SyncRow
import se.haya.skk.sync.SyncConflictException
import se.haya.skk.sync.drive.DriveDataException
import se.haya.skk.sync.shared.V2Reader
import se.haya.skk.sync.shared.V2Writer
import se.haya.skk.sync.shared.checkedId
import se.haya.skk.sync.shared.sha256

/** 同意前は読み出し専用です。初回作成が中断した場合だけ、保存済みのグループに限って再開します。 */
internal class V2Transfer(
    private val reader: V2Reader,
    private val proofs: V2Proofs = V2Proofs(),
    private val beforeSend: ((V2Index) -> Unit)? = null,
) {
    fun guarded(check: (V2Index) -> Unit) = V2Transfer(reader, proofs, check)

    private val writer get() = reader as? V2Writer ?: throw IllegalStateException("読み出し専用です")

    fun scan(datasetId: String? = null, allowPartial: Boolean = false) = reader.discover(datasetId, allowPartial, proofs)

    fun download(root: RemoteRoot, stage: (List<SyncRow>) -> Unit = {}): VerifiedCheckpoint {
        reader.receive(root, DeltaDigest.checkpoint(root.state, root.epochs), stage)
        return VerifiedCheckpoint(root.id, root.state, root.digest)
    }

    fun download(delta: RemoteDelta, stage: (List<SyncRow>) -> Unit = {}) {
        reader.receive(delta, DeltaDigest.delta(delta.header, delta.epochs), stage)
    }

    private fun beforeUpload(datasetId: String, allowPartial: Boolean = false) =
        scan(datasetId, allowPartial).also { beforeSend?.invoke(it) }

    private fun publish(datasetId: String, role: String, payload: DataOutputStream.() -> Unit): String {
        val bytes = packet(datasetId, role, payload)
        return writer.store("$PREFIX$role-${bytes.size}-${bytes.sha256()}", bytes).id
    }

    fun member(datasetId: String, actor: String, name: String, timeMillis: Long): RemoteMember {
        require(name.isNotBlank() && name.length <= 512 && timeMillis >= 0)
        beforeUpload(datasetId, true).members.firstOrNull { it.actor == actor && it.name == name }?.let { return it }
        val id = publish(datasetId, "member") {
            writeUTF(checkedId(actor))
            writeUTF(name)
            writeLong(timeMillis)
        }
        return RemoteMember(id, actor, name, timeMillis)
    }

    fun cut(datasetId: String, actor: String, sequence: Long, rootId: String): RemoteCut {
        val index = beforeUpload(datasetId)
        val root = index.roots.singleOrNull { it.id == rootId } ?: throw DriveDataException()
        require(actor in root.state.membership.joined && root.state.applied[actor] == sequence)
        download(root)
        index.cuts.firstOrNull { it.actor == actor && it.sequence == sequence && it.rootId == rootId }?.let { return it }
        beforeSend?.invoke(scan(datasetId))
        val id = publish(datasetId, "cut") {
            writeUTF(checkedId(actor))
            writeLong(sequence)
            writeUTF(checkedId(rootId))
        }
        return RemoteCut(id, actor, sequence, rootId)
    }

    fun ack(datasetId: String, ack: Acknowledgement, timeMillis: Long, refreshBefore: Long = -1L): RemoteAck {
        require(timeMillis >= 0)
        val index = beforeUpload(datasetId)
        if (index.roots.isEmpty()) throw DriveDataException()
        index.acks.filter { it.ack == ack && it.timeMillis > refreshBefore }.maxByOrNull { it.timeMillis }?.let { return it }
        val id = publish(datasetId, "ack") {
            writeUTF(checkedId(ack.actor))
            state(ack.state)
            writeLong(timeMillis)
        }
        return RemoteAck(id, ack, timeMillis, datasetId)
    }

    fun publishRoot(datasetId: String, state: ReplicaState, epochs: RowEpochs, page: Page): RemoteRoot {
        require(state.membership.joined.isNotEmpty())
        val hash = DeltaDigest.checkpoint(state, epochs)
        val existing = beforeUpload(datasetId, true).roots.filter { it.state == state }
        if (existing.isNotEmpty()) {
            val digest = calculate(page, hash)
            if (existing.any { it.digest != digest || it.epochs != epochs }) throw SyncConflictException()
            return existing.first().also { download(it) }
        }
        val upload = Upload(writer, datasetId)
        val digest = calculate(page, hash, upload)
        val body = upload.finish()
        beforeSend?.invoke(scan(datasetId, allowPartial = true))
        val id = publish(datasetId, "root") {
            state(state)
            contents(epochs, digest, body)
        }
        return RemoteRoot(id, state, epochs, digest, body)
    }

    fun publishDelta(
        datasetId: String,
        header: DeltaHeader,
        epochs: RowEpochs,
        digest: String,
        timeMillis: Long = System.currentTimeMillis(),
        page: Page,
    ): RemoteDelta {
        require(timeMillis >= 0)
        val existing = beforeUpload(datasetId, true).deltas.firstOrNull { it.header.dot == header.dot }
        if (existing != null) {
            if (existing.digest != digest || existing.header != header || existing.epochs != epochs) {
                throw SyncConflictException()
            }
            return existing.also { download(it) }
        }
        val upload = Upload(writer, datasetId)
        if (calculate(page, DeltaDigest.delta(header, epochs), upload) != digest) throw DriveDataException()
        val body = upload.finish()
        beforeSend?.invoke(scan(datasetId, allowPartial = true))
        val id = publish(datasetId, "manifest") {
            writeUTF(checkedId(header.dot.actor))
            writeLong(header.dot.sequence)
            vector(header.context.entries)
            writeLong(timeMillis)
            contents(epochs, digest, body)
        }
        return RemoteDelta(id, header, timeMillis, epochs, digest, body)
    }

    /** 猶予期間と全端末の受領を呼び出し側で再確認し、対象自身と所有する区画だけを削除します。 */
    fun delete(target: RemoteBody, beforeDelete: (V2Index) -> Unit = {}) =
        deleteCovered(target, null, beforeDelete)

    /** 今回の回収で全区画を確認した辞書は、目録と物理的な参照先の一致を毎回調べます。 */
    fun collect(keep: RemoteRoot, targets: List<RemoteBody>, beforeDelete: (RemoteBody, V2Index) -> Unit) {
        download(keep)
        for (target in targets) deleteCovered(target, keep) { beforeDelete(target, it) }
    }

    private fun deleteCovered(target: RemoteBody, verified: RemoteRoot?, beforeDelete: (V2Index) -> Unit) {
        val index = scan(target.body.datasetId)
        val objects = index.roots + index.deltas
        if (target !in objects || index.cuts.any { it.rootId == target.id }) throw DriveDataException()
        when (target) {
            is RemoteRoot -> {
                if (index.roots.size < 2) throw DriveDataException()
                download(target)
            }
            is RemoteDelta -> download(target)
        }
        val shared = objects.any { it.id != target.id && it.body.owner == target.body.owner }
        val proof = if (shared) null else index.coverage(target, verified)?.also {
            if (verified == null) download(it)
        }
        val latest = reader.discover(target.body.datasetId, false, proofs, fresh = true)
        beforeDelete(latest)
        val current = latest.roots + latest.deltas
        if (target !in current || latest.cuts.any { it.rootId == target.id }) throw DriveDataException()
        val keepParts = current.any { it.id != target.id && it.body.owner == target.body.owner }
        if (!keepParts && (proof == null || latest.coverage(target, proof) == null)) {
            throw IOException("回収対象を含む独立した辞書を確認できません")
        }
        writer.delete(target.id)
        if (!keepParts) {
            for (part in target.body.parts) {
                writer.delete(part.file.id)
                for (copy in part.copies) writer.delete(copy.id)
            }
        }
    }

    fun delete(ack: RemoteAck, beforeDelete: (V2Index) -> Unit = {}) {
        val index = reader.discover(ack.datasetId, false, proofs, fresh = true)
        beforeDelete(index)
        if (ack !in index.acks) throw DriveDataException()
        writer.delete(ack.id)
    }
}
