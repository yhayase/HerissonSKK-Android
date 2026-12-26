package se.haya.skk.sync.shared

import se.haya.skk.core.sync.checkpoint.CheckpointIndex
import se.haya.skk.core.sync.shared.PublicationResult
import se.haya.skk.core.sync.shared.SharedFile
import se.haya.skk.core.sync.shared.SharedManifest
import se.haya.skk.core.sync.shared.SharedManifestCodec
import se.haya.skk.core.sync.shared.SharedProposal
import se.haya.skk.core.sync.shared.SharedPublication
import se.haya.skk.core.sync.shared.SharedStore
import se.haya.skk.core.sync.shared.SharedStore.Read
import se.haya.skk.core.sync.shared.VerifiedManifest
import se.haya.skk.sync.NetworkWaitException
import se.haya.skk.sync.drive.DriveCapacityException
import se.haya.skk.sync.drive.DriveCrypto
import se.haya.skk.sync.drive.DriveDataException
import se.haya.skk.sync.drive.DriveKeyException
import java.io.IOException
import javax.crypto.SecretKey

private const val ROOT_NAME = "herisson-shared-v1-root"
private const val MANIFEST_NAME = "herisson-shared-v1-manifest"
private const val MAX_MANIFESTS = 65_536

/** 実機で ID の排他性を確認するまでは、同期ワーカーからの公開を有効にしません。 */
internal class EncryptedSharedStore(
    private val transport: SharedObjectTransport,
    private val group: String,
    private val key: SecretKey,
) {
    val reader = SharedDataFiles(transport, group, key)

    fun files(parent: VerifiedManifest?, proposalId: String): SharedDataFiles {
        require(parent == null || parent.manifest.group == group)
        transport.requireNoLegacyFiles()
        require(rootId() == parent?.manifest?.rootId)
        return SharedDataFiles(transport, group, key, Origin(parent?.digest, proposalId))
    }

    fun readIndex(file: SharedFile) = reader.readIndex(file)
    fun readDelta(file: SharedFile) = reader.readDelta(file)

    /** この暗号文を提案とともに保存し、応答不明時にも同じ内容を再送します。 */
    fun prepare(manifest: SharedManifest): ByteArray {
        require(manifest.group == group)
        return DriveCrypto.seal(key, label(group, "manifest", manifest.id), SharedManifestCodec.encode(manifest))
    }

    private fun decode(id: String, bytes: ByteArray): VerifiedManifest {
        require(bytes.size <= SharedManifestCodec.MAX_BYTES + GCM_OVERHEAD)
        val plaintext = DriveCrypto.unseal(key, label(group, "manifest", id), bytes)
        val manifest = parseSharedBytes { SharedManifestCodec.decode(plaintext) }
        require(manifest.group == group && manifest.id == id)
        return VerifiedManifest(manifest, bytes.sha256())
    }

    fun read(id: String): Read = checkedRead {
        val bytes = transport.read(checkedId(id), SharedManifestCodec.MAX_BYTES + GCM_OVERHEAD)
        if (bytes == null) Read.Absent else Read.Found(decode(id, bytes))
    }

    /** 初回のみ全ページの管理情報を検証します。通常の確認では既知の次の ID だけを調べます。 */
    fun latest(known: VerifiedManifest? = null): Read = checkedRead {
        transport.requireNoLegacyFiles()
        val root = rootId()
        var head = known ?: when (val found = discover(root)) {
            is Read.Found -> found.value
            else -> return@checkedRead found
        }
        require(head.manifest.group == group && head.manifest.rootId == root)
        repeat(MAX_MANIFESTS) {
            when (val result = read(head.manifest.nextId)) {
                Read.Absent -> return@checkedRead Read.Found(head)
                is Read.Found -> {
                    require(result.value.manifest.rootId == root && result.value.manifest.parentDigest == head.digest &&
                        result.value.manifest.generation - 1 == head.manifest.generation)
                    head = result.value
                }
                else -> return@checkedRead result
            }
        }
        Read.Invalid
    }

    // 開設が競合した場合、既知の位置があっても別のグループへの書き込みを止めます。
    private fun rootId(): String? {
        val roots = transport.list(ROOT_NAME).take(2).toList()
        require(roots.size <= 1)
        return roots.singleOrNull()?.let(::checkedId)
    }

    private fun discover(root: String?): Read {
        data class Link(val id: String, val next: String, val parent: String?, val digest: String)
        val chain = mutableMapOf<Long, Link>()
        var head: VerifiedManifest? = null
        for (id in listOfNotNull(root).asSequence() + transport.list(MANIFEST_NAME)) {
            require(chain.size < MAX_MANIFESTS)
            val current = when (val result = read(id)) {
                is Read.Found -> result.value
                Read.Unknown -> return Read.Unknown
                else -> return Read.Invalid
            }
            val m = current.manifest
            require(m.rootId == root && (m.generation == 0L) == (id == root))
            require(chain.put(m.generation, Link(id, m.nextId, m.parentDigest, current.digest)) == null)
            if (head == null || head.manifest.generation < m.generation) head = current
        }
        if (head == null) return Read.Absent
        require(head.manifest.generation == chain.size - 1L)
        for (generation in 1L..head.manifest.generation) {
            val previous = requireNotNull(chain[generation - 1])
            val current = requireNotNull(chain[generation])
            require(previous.next == current.id && previous.digest == current.parent)
        }
        return Read.Found(head)
    }

    fun bootstrap(initial: SharedManifest, ciphertext: ByteArray): Read = checkedRead {
        require(initial.generation == 0L && decode(initial.id, ciphertext).manifest == initial)
        when (val existing = latest()) {
            Read.Absent -> Unit
            is Read.Found -> return@checkedRead if (existing.value.manifest == initial) existing else Read.Invalid
            else -> return@checkedRead existing
        }
        verifyCheckpoint(initial, null)
        transport.requireNoLegacyFiles()
        val created = transport.createOnce(initial.id, ROOT_NAME, ciphertext)
        when (val observed = read(initial.id)) {
            Read.Absent -> if (created == SharedStore.Creation.UNUSABLE) Read.Invalid else Read.Unknown
            is Read.Found -> {
                require(observed.value.manifest == initial)
                when (rootId()) {
                    null -> Read.Unknown
                    initial.id -> observed
                    else -> Read.Invalid
                }
            }
            else -> observed
        }
    }

    fun publish(proposal: SharedProposal, ciphertext: ByteArray): PublicationResult {
        require(decode(proposal.candidate.id, ciphertext).manifest == proposal.candidate)
        return SharedPublication.publish(object : SharedStore {
            override fun read(id: String) = checkedRead {
                // 既存の後継を採用するときも、保存した親と同じ開設 ID だけを認めます。
                require(rootId() == proposal.parent.manifest.rootId)
                this@EncryptedSharedStore.read(id)
            }

            override fun verifyReferences(proposal: SharedProposal) = checkedRead {
                val before = proposal.parent.manifest
                val after = proposal.candidate
                transport.requireNoLegacyFiles()
                require(this@EncryptedSharedStore.read(before.id) == Read.Found(proposal.parent))
                // 404 だけでは削除済みと証明できないため、実削除の確認手段ができるまで予定を残します。
                require(after.retiring.keys.containsAll(before.retiring.keys))
                if (before.checkpoint != after.checkpoint || before.retiring != after.retiring ||
                    before.removed != after.removed) {
                    val parentIndex = readIndex(before.checkpoint.file)
                    reader.verifyChunks(parentIndex, null, fresh = false)
                    before.deltas.filter { it.position > before.checkpoint.position }.forEach { readDelta(it.file) }
                    if (before.checkpoint != after.checkpoint) verifyCheckpoint(after, parentIndex)
                } else if (proposal.newFile != null) {
                    val files = SharedDataFiles(transport, group, key, Origin(after.parentDigest, after.proposalId))
                    files.readDelta(requireNotNull(proposal.newFile), fresh = true)
                }
                require(rootId() == before.rootId)
                Read.Found(proposal.parent)
            } is Read.Found

            override fun create(proposal: SharedProposal): SharedStore.Creation {
                transport.requireNoLegacyFiles()
                return transport.createOnce(proposal.candidate.id, MANIFEST_NAME, ciphertext)
            }
        }, proposal)
    }

    private fun verifyCheckpoint(manifest: SharedManifest, parent: CheckpointIndex?) {
        val files = SharedDataFiles(transport, group, key, Origin(manifest.parentDigest, manifest.proposalId))
        val index = files.readIndex(manifest.checkpoint.file, fresh = true)
        val accepted = manifest.removed + manifest.members.mapValues { it.value.accepted }
        require(index.metadata.position == manifest.checkpoint.position)
        require(index.metadata.accepted.filterValues { it != 0L } == accepted.filterValues { it != 0L })
        if (parent != null) {
            require(index.metadata.dictionaryGeneration >= parent.metadata.dictionaryGeneration &&
                index.metadata.usageGeneration >= parent.metadata.usageGeneration &&
                index.metadata.historyGeneration >= parent.metadata.historyGeneration)
        }
        files.verifyChunks(index, parent, fresh = true)
    }

    private inline fun checkedRead(block: () -> Read): Read = try {
        block()
    } catch (_: DriveDataException) {
        Read.Invalid
    } catch (_: DriveKeyException) {
        Read.Invalid
    } catch (_: IllegalArgumentException) {
        Read.Invalid
    } catch (error: IOException) {
        if (error is NetworkWaitException || error is DriveCapacityException) throw error
        Read.Unknown
    }
}
