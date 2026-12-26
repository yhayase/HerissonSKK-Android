package se.haya.skk.core.sync.rows

import java.io.DataOutputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import se.haya.skk.core.sync.delta.DeltaHeader
import se.haya.skk.core.sync.delta.ReplicaState

/** 区画の分割位置や Drive のファイル ID に依存しない、論理的な本文の照合値です。 */
class DeltaDigest private constructor() {
    private val hash = MessageDigest.getInstance("SHA-256")
    private val output = DataOutputStream(DigestOutputStream(object : OutputStream() {
        override fun write(b: Int) = Unit
        override fun write(b: ByteArray, off: Int, len: Int) = Unit
    }, hash))
    private var last = ""
    private var finished = false

    private fun bytes(value: ByteArray) {
        output.writeInt(value.size)
        output.write(value)
    }

    private fun actor(value: String) = bytes(value.encodeToByteArray(throwOnInvalidSequence = true))

    private fun vector(entries: Map<String, Long>) {
        output.writeInt(entries.size)
        for ((id, n) in entries.toSortedMap()) {
            actor(id)
            output.writeLong(n)
        }
    }

    fun add(row: SyncRow) {
        check(!finished)
        require(row.key > last)
        last = row.key
        RowCodec.writeTo(output, row)
    }

    fun finish(): String {
        check(!finished)
        finished = true
        return hash.digest().toHexString()
    }

    companion object {
        fun delta(header: DeltaHeader, epochs: RowEpochs) = DeltaDigest().apply {
            require(header.clears == epochs.clears)
            output.writeInt(1)
            actor(header.dot.actor)
            output.writeLong(header.dot.sequence)
            vector(header.context.entries)
            vector(header.clears.entries)
            bytes(RowCodec.encodeEpochs(epochs))
        }

        fun checkpoint(state: ReplicaState, epochs: RowEpochs) = DeltaDigest().apply {
            require(state.clears == epochs.clears)
            output.writeInt(2)
            output.writeInt(state.membership.joined.size)
            state.membership.joined.sorted().forEach(::actor)
            vector(state.membership.cuts)
            vector(state.applied.entries)
            vector(state.clears.entries)
            bytes(RowCodec.encodeEpochs(epochs))
        }
    }
}
