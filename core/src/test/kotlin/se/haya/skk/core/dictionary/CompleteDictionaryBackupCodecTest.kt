package se.haya.skk.core.dictionary

import se.haya.skk.core.PredictionHistoryEntry
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CompleteDictionaryBackupCodecTest {
    private val codec = CompleteDictionaryBackupCodec()

    @Test fun `版8は拡張予測専用の指定を必須にし個人辞書と旧版への指定を拒否する`() {
        val personal = BackupRecord.Source("personal", "個人", BackupSourceKind.PERSONAL, 0, true, 0)
        val system = BackupRecord.Source("system", "追加", BackupSourceKind.SYSTEM, 1, false, 0, predictionOnly = true)
        fun write(version: Int, personalSource: BackupRecord.Source, systemSource: BackupRecord.Source): String {
            val output = ByteArrayOutputStream()
            codec.write(sequenceOf(
                BackupRecord.Header(COMPLETE_DICTIONARY_BACKUP_FORMAT, version, "test"),
                personalSource, systemSource, BackupRecord.SourceVersion("personal", 0),
                BackupRecord.SourceVersion("system", 1), BackupRecord.End(2, 0, 0, 2),
            ), output)
            return output.toString(Charsets.UTF_8.name())
        }

        val current = write(8, personal, system)
        val decoded = mutableListOf<BackupRecord>()
        codec.validate(current.byteInputStream(), decoded::add)
        assertEquals(listOf(personal, system), decoded.filterIsInstance<BackupRecord.Source>())
        val legacy = mutableListOf<BackupRecord>()
        codec.validate(write(7, personal, system.copy(predictionOnly = false)).byteInputStream(), legacy::add)
        assertTrue(legacy.filterIsInstance<BackupRecord.Source>().none { it.predictionOnly })
        for (invalid in listOf(
            current.replace(",\"predictionOnly\":true", ""),
            current.replace("\"predictionOnly\":true", "\"predictionOnly\":1"),
            current.replace("\"predictionOnly\":false", "\"predictionOnly\":true"),
        )) assertThrows(CompleteDictionaryBackupException::class.java) { codec.validate(invalid.byteInputStream()) {} }
        assertThrows(CompleteDictionaryBackupException::class.java) { write(7, personal, system) }
        assertThrows(CompleteDictionaryBackupException::class.java) { write(8, personal.copy(predictionOnly = true), system) }
    }

    @Test fun `予測履歴の偽のカタカナ指定と不正な集計と旧版への混入を拒否する`() {
        val valid = PredictionHistoryEntry("かな", "カナ", lastUsedSequence = 1, katakana = true)
        fun write(entry: PredictionHistoryEntry, version: Int = 6) {
            codec.write(sequenceOf(
                BackupRecord.Header(COMPLETE_DICTIONARY_BACKUP_FORMAT, version, "test"),
                BackupRecord.Source("personal", "個人", BackupSourceKind.PERSONAL, 0, true, 0),
                BackupRecord.SourceVersion("personal", 0),
                BackupRecord.History(entry),
                BackupRecord.End(1, 0, 0, 1, historyCount = 1),
            ), ByteArrayOutputStream())
        }
        write(valid)
        for (entry in listOf(
            valid.copy(count = 0), valid.copy(lastUsedSequence = 0), valid.copy(surface = "仮名"),
            valid.copy(previousWord = "前"), valid.copy(reading = "か".repeat(129)),
            valid.copy(katakana = false, surface = "複数 の 語"),
        )) assertThrows(CompleteDictionaryBackupException::class.java) { write(entry) }
        assertThrows(CompleteDictionaryBackupException::class.java) { write(valid, 5) }
    }

    @Test fun `版7の予測履歴は不正な末尾と集計種別の重複と同一行の重複を拒否する`() {
        val records = listOf(
            BackupRecord.Header(COMPLETE_DICTIONARY_BACKUP_FORMAT, 7, "test"),
            BackupRecord.Source("personal", "個人", BackupSourceKind.PERSONAL, 0, true, 0),
            BackupRecord.SourceVersion("personal", 0),
            BackupRecord.History(PredictionHistoryEntry("かな", "カナ", suffix = "甲😀乙", lastUsedSequence = 1)),
            BackupRecord.End(1, 0, 0, 1, historyCount = 1),
        )
        val output = ByteArrayOutputStream()
        codec.write(records.asSequence(), output)
        val valid = output.toString(Charsets.UTF_8.name())
        for (invalid in listOf(
            valid.replace("甲😀乙", ""),
            valid.replace("甲😀乙", "甲😀乙丙"),
            valid.replace("甲😀乙", "か\u3099"),
            valid.replace("甲😀乙", "甲 乙"),
            valid.replace("\"opening\":false", "\"opening\":true"),
            valid.replace("\"previousWord\":null", "\"previousWord\":\"前\""),
            valid.replace("\"katakana\":false", "\"katakana\":true"),
        )) {
            assertEquals(CompleteDictionaryBackupError.INVALID_VALUE,
                assertThrows(CompleteDictionaryBackupException::class.java) {
                    codec.validate(invalid.byteInputStream()) {}
                }.error)
        }
        val historyLine = valid.lineSequence().first { "\"type\":\"history\"" in it }
        val duplicate = valid.replace(historyLine, "$historyLine\n$historyLine")
        assertEquals(CompleteDictionaryBackupError.DUPLICATE_IDENTITY,
            assertThrows(CompleteDictionaryBackupException::class.java) { codec.validate(duplicate.byteInputStream()) {} }.error)
        assertEquals(CompleteDictionaryBackupError.INVALID_VALUE,
            assertThrows(CompleteDictionaryBackupException::class.java) {
                codec.write((listOf(BackupRecord.Header(COMPLETE_DICTIONARY_BACKUP_FORMAT, 6, "test")) + records.drop(1))
                    .asSequence(), ByteArrayOutputStream())
            }.error)
    }

    @Test
    fun `全レコードを特殊文字と null を保って往復する`() {
        val records = listOf(
            BackupRecord.Header(COMPLETE_DICTIONARY_BACKUP_FORMAT, 1, "1.0 😀"),
            BackupRecord.Source("personal", "個人辞書", BackupSourceKind.PERSONAL, 3, true, 0),
            BackupRecord.Source("system-a", "システム\"辞書", BackupSourceKind.SYSTEM, 8, false, 0),
            BackupRecord.Candidate("personal", "おおk", 0, "大/多", "注釈😀", "く"),
            BackupRecord.Candidate("personal", "おおk", 1, "多い", null, null),
            BackupRecord.Candidate("system-a", "かな", 0, "仮名", null, null),
            BackupRecord.Suppression("deleted", "おおk", "以前の候補", "く"),
            BackupRecord.SourceVersion("deleted", 12),
            BackupRecord.SourceVersion("personal", 3),
            BackupRecord.SourceVersion("system-a", 9),
            BackupRecord.End(2, 3, 1, 3),
        )
        val output = ByteArrayOutputStream()

        val written = codec.write(records.asSequence(), output)
        val consumed = mutableListOf<BackupRecord>()
        val validated = codec.validate(ByteArrayInputStream(output.toByteArray()), consumed::add)

        assertEquals(records, consumed)
        assertEquals(written, validated)
        assertEquals(BackupSummary("1.0 😀", 2, 3, 1, 3), validated)
        assertTrue(output.toString(StandardCharsets.UTF_8.name()).endsWith("\n"))
        assertFalse(output.toByteArray().take(3) == listOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()))
    }

    @Test
    fun `不透明な送り条件を候補と抑止記録で往復する`() {
        val records = listOf(
            BackupRecord.Header(COMPLETE_DICTIONARY_BACKUP_FORMAT, 1, "fixture"),
            BackupRecord.Source("personal", "独立試験辞書", BackupSourceKind.PERSONAL, 0, true, 0),
            BackupRecord.Candidate("personal", "zz-fixture-ddskk-backup", 0, "独立試験保存候補", "独立試験保存注釈", "にn-"),
            BackupRecord.Suppression("personal", "zz-fixture-ddskk-backup-3", "独立試験抑止候補", "n-"),
            BackupRecord.SourceVersion("personal", 0),
            BackupRecord.End(1, 1, 1, 1),
        )
        val output = ByteArrayOutputStream()
        codec.write(records.asSequence(), output)
        val consumed = mutableListOf<BackupRecord>()
        codec.validate(ByteArrayInputStream(output.toByteArray()), consumed::add)
        assertEquals(records, consumed)
    }

    @Test
    fun `送り条件の構文文字は完全バックアップでも拒否する`() {
        for (condition in listOf("に/", "に[", "に]", "に\"")) {
            val records = listOf(
                BackupRecord.Header(COMPLETE_DICTIONARY_BACKUP_FORMAT, 1, "fixture"),
                BackupRecord.Source("personal", "独立試験辞書", BackupSourceKind.PERSONAL, 0, true, 0),
                BackupRecord.Candidate("personal", "zz-fixture-ddskk-backup-invalid", 0, "独立試験不正保存候補", null, condition),
            )
            val error = assertThrows(CompleteDictionaryBackupException::class.java) {
                codec.write(records.asSequence(), ByteArrayOutputStream())
            }
            assertEquals(CompleteDictionaryBackupError.INVALID_VALUE, error.error)
        }
    }

    @Test
    fun `source だけの空辞書を受理する`() {
        val records = listOf(
            BackupRecord.Header(COMPLETE_DICTIONARY_BACKUP_FORMAT, 1, "test"),
            BackupRecord.Source("personal", "個人", BackupSourceKind.PERSONAL, 0, true, 0),
            BackupRecord.SourceVersion("personal", 0),
            BackupRecord.End(1, 0, 0, 1),
        )

        val summary = codec.write(records.asSequence(), ByteArrayOutputStream())

        assertEquals(0, summary.candidateCount)
    }

    @Test
    fun `大文字を含む HTTPS スキームの取得元を含むバックアップを受理する`() {
        val records = listOf(
            BackupRecord.Header(COMPLETE_DICTIONARY_BACKUP_FORMAT, COMPLETE_DICTIONARY_BACKUP_VERSION, "test"),
            BackupRecord.Source("personal", "個人", BackupSourceKind.PERSONAL, 0, true, 0),
            BackupRecord.Source("network", "ネットワーク", BackupSourceKind.SYSTEM, 1, true, 0,
                "HTTPS://example.com/SKK-JISYO.gz"),
            BackupRecord.SourceVersion("network", 1),
            BackupRecord.SourceVersion("personal", 0),
            BackupRecord.End(2, 0, 0, 2),
        )
        val output = ByteArrayOutputStream()

        codec.write(records.asSequence(), output)
        val consumed = mutableListOf<BackupRecord>()
        codec.validate(ByteArrayInputStream(output.toByteArray()), consumed::add)

        assertEquals(records, consumed)
    }

    @Test
    fun `content URI の取得元を含むバックアップを保持する`() {
        val origin = "content://com.example.documents/document/SKK-JISYO.user"
        val records = listOf(
            BackupRecord.Header(COMPLETE_DICTIONARY_BACKUP_FORMAT, COMPLETE_DICTIONARY_BACKUP_VERSION, "test"),
            BackupRecord.Source("personal", "個人", BackupSourceKind.PERSONAL, 0, true, 0),
            BackupRecord.Source("file", "SKK-JISYO.user", BackupSourceKind.SYSTEM, 1, true, 0, origin),
            BackupRecord.SourceVersion("file", 1),
            BackupRecord.SourceVersion("personal", 0),
            BackupRecord.End(2, 0, 0, 2),
        )
        val output = ByteArrayOutputStream()

        codec.write(records.asSequence(), output)
        val consumed = mutableListOf<BackupRecord>()
        codec.validate(ByteArrayInputStream(output.toByteArray()), consumed::add)

        assertEquals(records, consumed)
    }

    @Test
    fun `未知フィールド 重複フィールド 型違い 未知版を分類して拒否する`() {
        val invalid = listOf(
            "{\"type\":\"header\",\"format\":\"$COMPLETE_DICTIONARY_BACKUP_FORMAT\",\"version\":1,\"producerVersion\":\"x\",\"extra\":0}\n" to CompleteDictionaryBackupError.UNKNOWN_FIELD,
            "{\"type\":\"header\",\"type\":\"header\",\"format\":\"$COMPLETE_DICTIONARY_BACKUP_FORMAT\",\"version\":1,\"producerVersion\":\"x\"}\n" to CompleteDictionaryBackupError.DUPLICATE_FIELD,
            "{\"type\":\"header\",\"format\":\"$COMPLETE_DICTIONARY_BACKUP_FORMAT\",\"version\":1.0,\"producerVersion\":\"x\"}\n" to CompleteDictionaryBackupError.INVALID_JSON,
            "{\"type\":\"header\",\"format\":\"$COMPLETE_DICTIONARY_BACKUP_FORMAT\",\"version\":${COMPLETE_DICTIONARY_BACKUP_VERSION + 1},\"producerVersion\":\"x\"}\n" to CompleteDictionaryBackupError.UNSUPPORTED_VERSION,
        )

        invalid.forEach { (text, expected) ->
            val exception = assertThrows(CompleteDictionaryBackupException::class.java) {
                codec.validate(ByteArrayInputStream(text.toByteArray()), {})
            }
            assertEquals(expected, exception.error)
            assertEquals(1, exception.recordNumber)
        }
    }

    @Test
    fun `JSON の数値と Unicode escape は ASCII 字句だけを受理する`() {
        val invalid = listOf(
            "{\"type\":\"header\",\"format\":\"$COMPLETE_DICTIONARY_BACKUP_FORMAT\",\"version\":1١,\"producerVersion\":\"x\"}\n",
            "{\"type\":\"header\",\"format\":\"$COMPLETE_DICTIONARY_BACKUP_FORMAT\",\"version\":1,\"producerVersion\":\"\\u00６1\"}\n",
        )

        invalid.forEach { text ->
            val exception = assertThrows(CompleteDictionaryBackupException::class.java) {
                codec.validate(ByteArrayInputStream(text.toByteArray(StandardCharsets.UTF_8)), {})
            }
            assertEquals(CompleteDictionaryBackupError.INVALID_JSON, exception.error)
        }
    }

    @Test
    fun `単一オブジェクトのフィールド数とフィールド名を小さく制限する`() {
        val tooManyFields = buildString {
            append("{\"type\":\"header\"")
            repeat(8) { append(",\"x").append(it).append("\":null") }
            append("}\n")
        }
        val longFieldName = "{\"type\":\"header\",\"thisFieldNameIsTooLong\":null}\n"

        listOf(tooManyFields, longFieldName).forEach { text ->
            val exception = assertThrows(CompleteDictionaryBackupException::class.java) {
                codec.validate(ByteArrayInputStream(text.toByteArray(StandardCharsets.UTF_8)), {})
            }
            assertEquals(CompleteDictionaryBackupError.UNKNOWN_FIELD, exception.error)
        }
    }

    @Test
    fun `不正 UTF-8 BOM CRLF 最終 LF 欠落を拒否する`() {
        val validHeader = "{\"type\":\"header\",\"format\":\"$COMPLETE_DICTIONARY_BACKUP_FORMAT\",\"version\":1,\"producerVersion\":\"x\"}"
        val invalid = listOf(
            byteArrayOf(0xff.toByte(), '\n'.code.toByte()) to CompleteDictionaryBackupError.INVALID_UTF8,
            byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) + "$validHeader\n".toByteArray() to CompleteDictionaryBackupError.INVALID_JSON,
            "$validHeader\r\n".toByteArray() to CompleteDictionaryBackupError.INVALID_JSON,
            validHeader.toByteArray() to CompleteDictionaryBackupError.INCOMPLETE,
        )

        invalid.forEach { (bytes, expected) ->
            val exception = assertThrows(CompleteDictionaryBackupException::class.java) {
                codec.validate(ByteArrayInputStream(bytes), {})
            }
            assertEquals(expected, exception.error)
        }
    }

    @Test
    fun `候補順と終端件数と台帳網羅を検証する`() {
        fun assertFailure(records: List<BackupRecord>, expected: CompleteDictionaryBackupError) {
            val exception = assertThrows(CompleteDictionaryBackupException::class.java) {
                codec.write(records.asSequence(), ByteArrayOutputStream())
            }
            assertEquals(expected, exception.error)
        }
        val prefix = listOf(
            BackupRecord.Header(COMPLETE_DICTIONARY_BACKUP_FORMAT, 1, "test"),
            BackupRecord.Source("personal", "個人", BackupSourceKind.PERSONAL, 2, true, 0),
        )
        assertFailure(
            prefix + BackupRecord.Candidate("personal", "かな", 1, "仮名", null, null),
            CompleteDictionaryBackupError.INVALID_RECORD_ORDER,
        )
        assertFailure(
            prefix + BackupRecord.SourceVersion("personal", 1),
            CompleteDictionaryBackupError.INVALID_VALUE,
        )
        assertFailure(
            prefix + BackupRecord.End(1, 0, 0, 0),
            CompleteDictionaryBackupError.INVALID_VALUE,
        )
        assertFailure(
            prefix + BackupRecord.SourceVersion("personal", 2) + BackupRecord.End(1, 1, 0, 1),
            CompleteDictionaryBackupError.COUNT_MISMATCH,
        )
    }

    @Test
    fun `候補同一性の重複は staging consumer が全件検証する`() {
        val records = listOf(
            BackupRecord.Header(COMPLETE_DICTIONARY_BACKUP_FORMAT, 1, "test"),
            BackupRecord.Source("personal", "個人", BackupSourceKind.PERSONAL, 0, true, 0),
            BackupRecord.Candidate("personal", "かな", 0, "仮名", null, null),
            BackupRecord.Candidate("personal", "かな", 1, "仮名", "別注釈", null),
            BackupRecord.SourceVersion("personal", 0),
            BackupRecord.End(1, 2, 0, 1),
        )
        val output = ByteArrayOutputStream()
        codec.write(records.asSequence(), output)
        val identities = mutableSetOf<List<String?>>()

        assertThrows(IllegalStateException::class.java) {
            codec.validate(ByteArrayInputStream(output.toByteArray())) { record ->
                if (record is BackupRecord.Candidate) {
                    check(identities.add(listOf(record.sourceId, record.entryKey, record.text, record.okuriCondition)))
                }
            }
        }
    }

    @Test
    fun `設定した各容量境界の一致を受理し直後を拒否する`() {
        val boundaryCodec = CompleteDictionaryBackupCodec(
            CompleteDictionaryBackupLimits(
                maxFileBytes = 10_000,
                maxLineBytes = 1_000,
                maxStringChars = 64,
                maxIdentifierChars = 8,
                maxSourceCount = 1,
                maxCandidateCount = 1,
                maxSuppressionCount = 0,
                maxSourceVersionCount = 1,
            ),
        )
        val atBoundary = listOf(
            BackupRecord.Header(COMPLETE_DICTIONARY_BACKUP_FORMAT, 1, "12345678"),
            BackupRecord.Source("personal", "12345678", BackupSourceKind.PERSONAL, 0, true, 0),
            BackupRecord.Candidate("personal", "かな", 0, "x".repeat(64), null, null),
            BackupRecord.SourceVersion("personal", 0),
            BackupRecord.End(1, 1, 0, 1),
        )
        boundaryCodec.write(atBoundary.asSequence(), ByteArrayOutputStream())

        val over = atBoundary.toMutableList().apply {
            this[2] = BackupRecord.Candidate("personal", "かな", 0, "x".repeat(65), null, null)
        }
        val exception = assertThrows(CompleteDictionaryBackupException::class.java) {
            boundaryCodec.write(over.asSequence(), ByteArrayOutputStream())
        }
        assertEquals(CompleteDictionaryBackupError.LIMIT_EXCEEDED, exception.error)
    }
    @Test fun `v3は使用履歴を往復しv2は履歴なしとして読む`() {
        val records = listOf(
            BackupRecord.Header(COMPLETE_DICTIONARY_BACKUP_FORMAT, 3, "test"),
            BackupRecord.Source("personal", "個人", BackupSourceKind.PERSONAL, 0, true, 0),
            BackupRecord.SourceVersion("personal", 0),
            BackupRecord.Usage("だい#", "第#0", null, "第12", 7),
            BackupRecord.End(1, 0, 0, 1, 1),
        )
        val output = ByteArrayOutputStream()
        val summary = codec.write(records.asSequence(), output)
        val decoded = mutableListOf<BackupRecord>()
        assertEquals(summary, codec.validate(ByteArrayInputStream(output.toByteArray()), decoded::add))
        assertEquals(records, decoded)

        val old = listOf(
            BackupRecord.Header(COMPLETE_DICTIONARY_BACKUP_FORMAT, 2, "test"),
            BackupRecord.Source("personal", "個人", BackupSourceKind.PERSONAL, 0, true, 0),
            BackupRecord.SourceVersion("personal", 0),
            BackupRecord.End(1, 0, 0, 1),
        )
        val oldOutput = ByteArrayOutputStream()
        codec.write(old.asSequence(), oldOutput)
        assertEquals(0, codec.validate(ByteArrayInputStream(oldOutput.toByteArray())) { }.usageCount)
    }
}
