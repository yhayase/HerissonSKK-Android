package se.haya.skk.core.sync

import java.nio.ByteBuffer
import java.security.MessageDigest
import se.haya.skk.core.dictionary.BackupRecord.Candidate

/** 初回統合の確認時に観測した辞書世代と候補の再登録世代です。端末内だけで使います。 */
class JoinEvidence private constructor(
    private val epoch: Stamp,
    private val generations: Map<ByteBuffer, Long>,
) {
    init {
        require(epoch.clock in 0 until Long.MAX_VALUE)
        if (epoch.clock == 0L) require(epoch.device.isEmpty())
        else require(epoch.device.isNotBlank() && epoch.device.length <= 128)
    }

    /** 確認後に世代が変わった候補は、単語の削除とそれに伴う学習の消去を両方とも見送ります。 */
    fun filter(remote: List<SyncReplica>, changes: SyncChanges): SyncChanges {
        // 端末での全置換・復元では新しい辞書世代を作るため、置換前後の削除順をそのまま使います。
        if (changes.replaceDictionary || changes.restore || changes.deleted.isEmpty()) return changes
        if (epoch != dictionaryEpoch(remote)) return changes.copy(deleted = emptyList())
        val words = SyncMerge.sharedWords(remote, epoch)
        val digest = MessageDigest.getInstance("SHA-256")
        return changes.copy(deleted = changes.deleted.filter { candidate ->
            val confirmed = generations[digest.identity(candidate)] ?: 0L
            confirmed == (words[candidate.key()]?.generation ?: 0L)
        })
    }

    fun encode(): ByteArray {
        val device = epoch.device.encodeToByteArray(throwOnInvalidSequence = true)
        return ByteBuffer.allocate(HEADER_BYTES + device.size + generations.size * RECORD_BYTES).apply {
            putInt(VERSION)
            putLong(epoch.clock)
            putInt(device.size)
            put(device)
            putInt(generations.size)
            for ((key, generation) in generations) {
                put(key.array())
                putLong(generation)
            }
        }.array()
    }

    companion object {
        private const val VERSION = 1
        private const val HEADER_BYTES = 20
        private const val DIGEST_BYTES = 32
        private const val RECORD_BYTES = DIGEST_BYTES + Long.SIZE_BYTES
        private const val MAX_WORDS = 100_000
        private const val MAX_DEVICE_BYTES = 128 * 4
        const val MAX_BYTES = HEADER_BYTES + MAX_DEVICE_BYTES + MAX_WORDS * RECORD_BYTES

        fun capture(remote: List<SyncReplica>): JoinEvidence {
            val epoch = dictionaryEpoch(remote)
            val generations = sortedMapOf<ByteBuffer, Long>()
            val digest = MessageDigest.getInstance("SHA-256")
            // 未登録の候補も世代 0 として扱い、削除済みを含めた正の世代だけを保存します。
            for ((candidate, word) in SyncMerge.sharedWords(remote, epoch)) {
                if (word.generation == 0L) continue
                require(generations.size < MAX_WORDS && word.generation in 1 until Long.MAX_VALUE)
                require(generations.put(digest.identity(candidate), word.generation) == null)
            }
            return JoinEvidence(epoch, generations)
        }

        fun decode(bytes: ByteArray): JoinEvidence = with(ByteBuffer.wrap(bytes)) {
            require(bytes.size in HEADER_BYTES..MAX_BYTES && int == VERSION)
            val clock = long
            val length = int.also { require(it in 0..minOf(MAX_DEVICE_BYTES, remaining() - Int.SIZE_BYTES)) }
            val device = ByteArray(length).also { get(it) }.decodeToString(throwOnInvalidSequence = true)
            val count = int
            require(count in 0..MAX_WORDS && remaining() == count * RECORD_BYTES)
            val generations = sortedMapOf<ByteBuffer, Long>()
            repeat(count) {
                val key = ByteBuffer.wrap(ByteArray(DIGEST_BYTES).also { get(it) })
                require(generations.isEmpty() || key > generations.lastKey())
                generations[key] = long.also { require(it in 1 until Long.MAX_VALUE) }
            }
            JoinEvidence(Stamp(clock, device), generations)
        }

        private fun dictionaryEpoch(remote: List<SyncReplica>) = remote.maxOfOrNull { it.dictionaryEpoch } ?: Stamp()

        // Candidate.key() の各項目に境界を付け、読み・本文・送り仮名を平文で保存しません。
        private fun MessageDigest.identity(candidate: Candidate): ByteBuffer {
            val length = ByteBuffer.allocate(Int.SIZE_BYTES)
            fun field(value: String?) {
                val bytes = value?.encodeToByteArray(throwOnInvalidSequence = true)
                update(length.putInt(0, bytes?.size ?: -1).array())
                if (bytes != null) update(bytes)
            }
            field(candidate.entryKey)
            field(candidate.text)
            field(candidate.okuriCondition)
            update(if (candidate.dateExpression) 1.toByte() else 0.toByte())
            return ByteBuffer.wrap(digest())
        }
    }
}
