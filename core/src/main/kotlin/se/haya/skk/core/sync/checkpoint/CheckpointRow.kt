package se.haya.skk.core.sync.checkpoint

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.dictionary.BackupRecord.Candidate
import se.haya.skk.core.dictionary.BackupRecord.Usage
import se.haya.skk.core.dictionary.SkkDictionaryCodec
import se.haya.skk.core.dictionary.SkkDictionarySection
import se.haya.skk.core.sync.rows.RowCodec
import se.haya.skk.core.sync.rows.SyncRow

/** 競合解決後の値です。削除の世代も、整理が確定するまで通常の値と同様に引き継ぎます。 */
sealed interface CheckpointRow {
    data class Word(val value: Candidate, val generation: Long = 0, val deleted: Boolean = false) : CheckpointRow
    data class Use(val value: Usage, val deleted: Boolean = false) : CheckpointRow
    data class History(val value: PredictionHistoryEntry, val deleted: Boolean = false) : CheckpointRow
    /** 上限で除外した最後の順位です。履歴本文を保存せず、同順位は文脈の種類とキーで決めます。 */
    data class HistoryCutoff(val sequence: Long, val basic: Boolean, val historyKey: String) : CheckpointRow
    data class Setting(val key: String, val value: String?) : CheckpointRow
    data class Reset(val wordKey: String, val generation: Long, val deleted: Boolean) : CheckpointRow
    data class Versioned(val row: SyncRow) : CheckpointRow
}

// 完全バックアップの最大行と、区画をまたぐ長いレコードを扱います。
internal const val MAX_ROW_BYTES = 8 * 1024 * 1024
internal fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

internal class EncodedRow(val key: String, val data: ByteArray) {
    val size get() = 32 + 4 + data.size

    fun writeTo(output: DataOutputStream) {
        output.write(key.hexToByteArray())
        output.writeInt(data.size)
        output.write(data)
    }

    // SyncMerge の候補・使用履歴・予測の同一性と同じ項目を先頭に並べます。
    fun decode(allowVersioned: Boolean = true): CheckpointRow = DataInputStream(data.inputStream()).run {
        fun checkKey() {
            require(key == digest(data.copyOf(data.size - available())))
        }
        val row = when (readUnsignedByte()) {
            1 -> {
                val reading = string()
                val text = string()
                val okuri = optional()
                val date = flag()
                checkKey()
                val candidate = Candidate(
                    "personal", reading, readInt(), text, optional(), okuri,
                    string().let { name -> SkkDictionarySection.entries.single { it.serializedName == name } },
                    readLong(), flag(), date,
                )
                CheckpointRow.Word(candidate, readLong(), flag())
            }
            2 -> {
                val reading = string()
                val template = string()
                val okuri = optional()
                val committed = string()
                val date = flag()
                checkKey()
                CheckpointRow.Use(Usage(reading, template, okuri, committed, readLong(), date), flag())
            }
            3 -> {
                val reading = string()
                val surface = string()
                val previous = optional()
                val suffix = optional()
                val opening = flag()
                checkKey()
                CheckpointRow.History(
                    PredictionHistoryEntry(reading, surface, previous, readInt(), readLong(), flag(), suffix, opening),
                    flag(),
                )
            }
            4 -> {
                val name = string()
                checkKey()
                CheckpointRow.Setting(name, optional())
            }
            5 -> {
                require(allowVersioned)
                val innerKey = ByteArray(32).also { readFully(it) }.toHexString()
                checkKey()
                val row = RowCodec.decode(ByteArray(available()).also { readFully(it) })
                require(row.key == innerKey)
                CheckpointRow.Versioned(row)
            }
            6 -> {
                val wordKey = ByteArray(32).also { readFully(it) }.toHexString()
                checkKey()
                CheckpointRow.Reset(wordKey, readLong(), flag())
            }
            7 -> {
                checkKey()
                CheckpointRow.HistoryCutoff(readLong(), flag(), ByteArray(32).also { readFully(it) }.toHexString())
            }
            else -> throw IllegalArgumentException("未知の同期レコードです")
        }
        require(available() == 0)
        row.validate()
        row
    }
}

internal fun CheckpointRow.encode(): EncodedRow {
    validate()
    val buffer = ByteArrayOutputStream()
    val output = DataOutputStream(buffer)
    val key: String
    with(output) {
        when (this@encode) {
            is CheckpointRow.Word -> with(value) {
                writeByte(1)
                string(entryKey)
                string(text)
                optional(okuriCondition)
                writeBoolean(dateExpression)
                key = digest(buffer.toByteArray())
                writeInt(ordinal)
                optional(annotation)
                string(section.serializedName)
                writeLong(entryOrder)
                writeBoolean(annotationIsPersonal)
                writeLong(generation)
                writeBoolean(deleted)
            }
            is CheckpointRow.Use -> with(value) {
                writeByte(2)
                string(readingKey)
                string(templateText)
                optional(okuriCondition)
                string(committedText)
                writeBoolean(dateExpression)
                key = digest(buffer.toByteArray())
                writeLong(lastUsedSequence)
                writeBoolean(deleted)
            }
            is CheckpointRow.History -> with(value) {
                writeByte(3)
                string(reading)
                string(surface)
                optional(previousWord)
                optional(suffix)
                writeBoolean(opening)
                key = digest(buffer.toByteArray())
                writeInt(count)
                writeLong(lastUsedSequence)
                writeBoolean(katakana)
                writeBoolean(deleted)
            }
            is CheckpointRow.Versioned -> {
                writeByte(5)
                write(row.key.hexToByteArray())
                key = digest(buffer.toByteArray())
                write(RowCodec.encode(row))
            }
            is CheckpointRow.Reset -> {
                writeByte(6)
                write(wordKey.hexToByteArray())
                key = digest(buffer.toByteArray())
                writeLong(generation)
                writeBoolean(deleted)
            }
            is CheckpointRow.HistoryCutoff -> {
                writeByte(7)
                key = digest(buffer.toByteArray())
                writeLong(sequence)
                writeBoolean(basic)
                write(historyKey.hexToByteArray())
            }
            is CheckpointRow.Setting -> {
                writeByte(4)
                string(this@encode.key)
                key = digest(buffer.toByteArray())
                optional(value)
            }
        }
    }
    require(buffer.size() <= MAX_ROW_BYTES)
    return EncodedRow(key, buffer.toByteArray())
}

private fun CheckpointRow.validate() = when (this) {
    is CheckpointRow.Word -> with(value) {
        require(sourceId == "personal")
        SkkDictionaryCodec.validateCandidateFields(entryKey, text, annotation, okuriCondition, annotationIsPersonal, dateExpression)
        require(ordinal >= 0 && entryOrder >= 0 && generation >= 0)
    }
    is CheckpointRow.Use -> with(value) {
        SkkDictionaryCodec.validateCandidateFields(readingKey, templateText, null, okuriCondition, dateExpression = dateExpression)
        // 確定済みの文字列は式として解釈せず、通常の候補本文と同じ制御文字・改行の規則を使います。
        SkkDictionaryCodec.validateCandidateFields(readingKey, committedText, null, null)
        require(lastUsedSequence > 0 || deleted && lastUsedSequence == 0L)
    }
    is CheckpointRow.History -> require(value.isValid())
    is CheckpointRow.HistoryCutoff -> {
        require(sequence >= 0 && historyKey.length == 64 && historyKey.all { it in '0'..'9' || it in 'a'..'f' })
    }
    is CheckpointRow.Setting -> require(key.isNotEmpty())
    is CheckpointRow.Versioned -> Unit
    is CheckpointRow.Reset -> {
        require(wordKey.length == 64 && wordKey.all { it in '0'..'9' || it in 'a'..'f' })
        require(generation >= 0 && (deleted || generation > 0))
    }
}

private fun DataOutputStream.string(value: String) {
    require(value.length <= MAX_ROW_BYTES - size())
    val bytes = value.encodeToByteArray(throwOnInvalidSequence = true)
    require(bytes.size <= MAX_ROW_BYTES - size() - 4)
    writeInt(bytes.size)
    write(bytes)
}

private fun DataOutputStream.optional(value: String?) {
    writeBoolean(value != null)
    if (value != null) string(value)
}

private fun DataInputStream.flag() = readUnsignedByte().also { require(it <= 1) } == 1
private fun DataInputStream.optional() = if (flag()) string() else null
private fun DataInputStream.string(): String {
    val length = readInt()
    require(length in 0..available())
    return ByteArray(length).also { readFully(it) }.decodeToString(throwOnInvalidSequence = true)
}
