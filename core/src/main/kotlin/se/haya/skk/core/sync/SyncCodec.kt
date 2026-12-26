package se.haya.skk.core.sync

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.dictionary.BackupRecord.Candidate
import se.haya.skk.core.dictionary.BackupRecord.Usage
import se.haya.skk.core.dictionary.SkkDictionarySection

/** 暗号化前の端末別スナップショットです。未知の版は書き戻さずに拒否します。 */
object SyncCodec {
    const val MAX_BYTES = 16 * 1024 * 1024
    private const val MAGIC = 0x534B4B53
    private const val VERSION = 1
    private const val MAX_STRING = 1024 * 1024
    private const val MAX_WORDS = 100_000
    private const val MAX_SETTINGS = 4096
    private const val MAX_DEVICES = 256

    fun encode(replica: SyncReplica): ByteArray = with(replica) {
        val buffer = object : ByteArrayOutputStream() {
            override fun write(b: Int) {
                require(size() < MAX_BYTES)
                super.write(b)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                require(len <= MAX_BYTES - size())
                super.write(b, off, len)
            }
        }
        DataOutputStream(buffer).apply {
            writeInt(MAGIC)
            writeInt(VERSION)
            string(device(id))
            writeLong(clock)
            stamp(dictionaryEpoch)
            stamp(usageEpoch)
            stamp(historyEpoch)
            writeInt(sizeOf(resets.size, MAX_WORDS))
            for ((key, changed) in resets.toSortedMap(compareBy(Candidate::entryKey, Candidate::text,
                Candidate::okuriCondition, Candidate::dateExpression))) {
                string(key.entryKey)
                string(key.text)
                optional(key.okuriCondition)
                writeBoolean(key.dateExpression)
                stamp(changed.epoch)
                writeLong(changed.generation)
                writeBoolean(changed.deleted)
                stamp(changed.stamp)
            }
            writeInt(sizeOf(words.size, MAX_WORDS))
            for (word in words) {
                stamp(word.stamp)
                writeLong(word.generation)
                writeBoolean(word.deleted)
                with(word.value) {
                    require(sourceId == "personal" && ordinal >= 0 && entryOrder >= 0)
                    string(entryKey)
                    writeInt(ordinal)
                    string(text)
                    optional(annotation)
                    optional(okuriCondition)
                    string(section.serializedName)
                    writeLong(entryOrder)
                    writeBoolean(annotationIsPersonal)
                    writeBoolean(dateExpression)
                }
            }
            writeInt(sizeOf(uses.size, MAX_WORDS))
            for (use in uses) {
                stamp(use.stamp)
                with(use.value) {
                    string(readingKey)
                    string(templateText)
                    optional(okuriCondition)
                    string(committedText)
                    writeLong(lastUsedSequence)
                    writeBoolean(dateExpression)
                }
            }
            writeInt(sizeOf(counts.size, PredictionHistoryEntry.MAX_ENTRIES))
            for (count in counts) {
                stamp(count.stamp)
                with(count.value) {
                    string(reading)
                    string(surface)
                    optional(previousWord)
                    writeInt(this.count)
                    writeLong(lastUsedSequence)
                    writeBoolean(katakana)
                    optional(suffix)
                    writeBoolean(opening)
                }
                writeInt(sizeOf(count.increments.size, MAX_DEVICES))
                for ((owner, delta) in count.increments.toSortedMap()) {
                    string(device(owner))
                    writeInt(delta)
                }
            }
            writeInt(sizeOf(preferences.size, MAX_SETTINGS))
            for ((key, setting) in preferences.toSortedMap()) {
                string(key)
                optional(setting.value)
                stamp(setting.stamp)
            }
        }
        buffer.toByteArray()
    }

    fun decode(bytes: ByteArray): SyncReplica {
        require(bytes.size <= MAX_BYTES)
        return DataInputStream(bytes.inputStream()).run {
            require(readInt() == MAGIC && readInt() == VERSION)
            val id = device(string())
            val clock = readLong().also { require(it in 1 until Long.MAX_VALUE) }
            fun stamp(epoch: Boolean = false): Stamp {
                val time = readLong()
                val owner = string()
                if (epoch && time == 0L) require(owner.isEmpty()) else {
                    require(time in 1..clock)
                    device(owner)
                }
                return Stamp(time, owner)
            }
            val dictionary = stamp(true)
            val usage = stamp(true)
            val history = stamp(true)
            val resets = mutableMapOf<Candidate, Reset>()
            repeat(sizeOf(readInt(), MAX_WORDS)) {
                val key = Candidate("personal", string(), 0, string(), null, optional(), dateExpression = flag())
                require(key.entryKey.isNotEmpty() && key.text.isNotEmpty() && key.okuriCondition != "")
                val reset = Reset(stamp(true), readLong(), flag(), stamp())
                require(reset.generation in 0..clock && resets.put(key, reset) == null)
            }
            val words = List(sizeOf(readInt(), MAX_WORDS)) {
                val changed = stamp()
                val generation = readLong()
                val deleted = flag()
                val candidate = Candidate(
                    "personal", string(), readInt(), string(), optional(), optional(),
                    string().let { name -> SkkDictionarySection.entries.single { it.serializedName == name } },
                    readLong(), flag(), flag(),
                )
                require(generation in 0..clock && candidate.ordinal >= 0 && candidate.entryOrder >= 0)
                require(candidate.entryKey.isNotEmpty() && candidate.text.isNotEmpty() && candidate.okuriCondition != "")
                Word(candidate, changed, generation, deleted)
            }
            require(words.mapTo(hashSetOf()) { it.value.key() }.size == words.size)
            val uses = List(sizeOf(readInt(), MAX_WORDS)) {
                val changed = stamp()
                val value = Usage(string(), string(), optional(), string(), readLong(), flag())
                require(value.readingKey.isNotEmpty() && value.templateText.isNotEmpty() && value.committedText.isNotEmpty())
                require(value.okuriCondition != "" && value.lastUsedSequence >= 0)
                Use(value, changed)
            }
            require(uses.mapTo(hashSetOf()) { it.value.key() }.size == uses.size)
            val counts = List(sizeOf(readInt(), PredictionHistoryEntry.MAX_ENTRIES)) {
                val changed = stamp()
                val value = PredictionHistoryEntry(string(), string(), optional(), readInt(), readLong(), flag(), optional(), flag())
                val increments = mutableMapOf<String, Int>()
                repeat(sizeOf(readInt(), MAX_DEVICES)) {
                    val owner = device(string())
                    val n = readInt()
                    require(n > 0 && increments.put(owner, n) == null)
                }
                val count = Count(value, changed, increments)
                require(value.count >= 0 && value.copy(count = count.total()).isValid())
                count
            }
            require(counts.mapTo(hashSetOf()) { it.value.key() }.size == counts.size)
            val settings = mutableMapOf<String, Setting>()
            repeat(sizeOf(readInt(), MAX_SETTINGS)) {
                val key = string()
                require(key.isNotEmpty() && settings.put(key, Setting(optional(), stamp())) == null)
            }
            require(available() == 0)
            SyncReplica(id, clock, dictionary, usage, history, resets, words, uses, counts, settings)
        }
    }

    private fun device(value: String) = value.also { require(it.isNotBlank() && it.length <= 128) }
    private fun sizeOf(value: Int, max: Int) = value.also { require(it in 0..max) }

    private fun DataOutputStream.stamp(value: Stamp) {
        writeLong(value.clock)
        string(value.device)
    }

    private fun DataOutputStream.optional(value: String?) {
        writeBoolean(value != null)
        if (value != null) string(value)
    }

    private fun DataOutputStream.string(value: String) {
        require(value.length <= MAX_STRING)
        val bytes = value.encodeToByteArray(throwOnInvalidSequence = true)
        writeInt(sizeOf(bytes.size, MAX_STRING))
        write(bytes)
    }

    private fun DataInputStream.flag() = sizeOf(readUnsignedByte(), 1) == 1
    private fun DataInputStream.optional() = if (flag()) string() else null
    private fun DataInputStream.string(): String {
        val n = sizeOf(readInt(), minOf(available(), MAX_STRING))
        return ByteArray(n).also { readFully(it) }.decodeToString(throwOnInvalidSequence = true)
    }
}
