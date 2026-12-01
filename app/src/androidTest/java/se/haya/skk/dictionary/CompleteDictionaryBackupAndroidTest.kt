package se.haya.skk.dictionary

import android.content.Context
import java.io.ByteArrayOutputStream
import java.util.UUID
import se.haya.skk.core.DictionaryQuery
import se.haya.skk.core.dictionary.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry

@RunWith(AndroidJUnit4::class)
class CompleteDictionaryBackupAndroidTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val names = mutableListOf<String>()
    private fun name() = "dictionary-it-${UUID.randomUUID()}.db".also(names::add)
    private fun document(value: String) = SkkDictionaryCodec.parseText(value)
    private fun export(repository: SQLiteDictionaryRepository, fallback: List<SkkDictionarySource> = emptyList()): ByteArray =
        ByteArrayOutputStream().also { repository.writeCompleteBackup(it, fallback, "試験") }.toByteArray()
    private fun records(bytes: ByteArray): List<BackupRecord> = buildList {
        CompleteDictionaryBackupCodec().validate(bytes.inputStream()) { add(it) }
    }
    @After fun cleanup() { names.forEach(context::deleteDatabase) }

    @Test fun `全件復元は無効辞書と台帳を保持し世代を進め組み込み補完を止める`() {
        val bytes = SQLiteDictionaryRepository(context, name()).use { source ->
            source.replacePersonal(document("かな /個人;注釈/"))
            source.importSystem("disabled", "無効辞書", document("かな /無効/"))
            source.setSourceEnabled("disabled", false)
            source.importSystem("deleted", "削除辞書", document("かな /削除/"))
            source.removeSystem("deleted", 1)
            export(source, listOf(SkkDictionarySource("builtin", 4, document("かな /組込/" ).entries)))
        }
        ValidatedDictionaryBackup.prepare(context, bytes.inputStream()).use { validated ->
            SQLiteDictionaryRepository(context, name()).use { target ->
                target.importSystem("old", "旧辞書", document("かな /旧/"))
                val before = target.dictionaryRevision()
                val first = target.restoreComplete(validated, before)
                assertEquals(before + 1, target.dictionaryRevision())
                assertEquals(5L, first.generations.getValue("builtin").generation)
                val snapshot = target.loadSnapshot()
                assertFalse(snapshot.allowFallback)
                assertTrue("disabled" in snapshot.storedSourceIds)
                assertEquals(listOf("個人", "組込"), snapshot.asComposite(listOf(SkkDictionarySource("new", 1, document("かな /追加/" ).entries))).lookup(DictionaryQuery("かな")).map { it.text })
                assertFalse(target.listSources().single { it.id == "disabled" }.enabled)
                val versions = records(export(target)).filterIsInstance<BackupRecord.SourceVersion>().associate { it.sourceId to it.lastGeneration }
                assertEquals(1L, versions["deleted"])
                assertEquals(1L, versions["old"])
                val second = target.restoreComplete(validated, target.dictionaryRevision())
                assertEquals(6L, second.generations.getValue("builtin").generation)
                assertThrows(StaleDictionaryGenerationException::class.java) { target.replacePersonal(document("かな /不正/"), first.generations.getValue("personal").generation) }
            }
        }
    }

    @Test fun `無効な保存IDは検索キーに行がなくても組み込みを復活させない`() {
        SQLiteDictionaryRepository(context, name()).use { repository ->
            repository.importSystem("builtin", "保存済み", document("べつ /別/"))
            repository.setSourceEnabled("builtin", false)
            val fallback = listOf(SkkDictionarySource("builtin", 1, document("かな /組込/" ).entries))
            assertTrue(repository.lookup("かな").asComposite(fallback).lookup(DictionaryQuery("かな")).isEmpty())
            assertFalse(records(export(repository, fallback)).filterIsInstance<BackupRecord.Candidate>().any { it.text == "組込" })
        }
    }

    @Test fun `全書込操作でrevisionが進み古い確認から復元できない`() {
        SQLiteDictionaryRepository(context, name()).use { repository ->
            val bytes = export(repository)
            ValidatedDictionaryBackup.prepare(context, bytes.inputStream()).use { staged ->
                val initial = repository.dictionaryRevision()
                repository.importSystem("system", "辞書", document("かな /候補/"))
                repository.setSourceEnabled("system", false)
                repository.setSystemOrder(listOf("system"))
                assertEquals(initial + 3, repository.dictionaryRevision())
                val before = export(repository)
                assertThrows(StaleDictionaryRevisionException::class.java) { repository.restoreComplete(staged, initial) }
                assertArrayEquals(before, export(repository))
            }
        }
    }

    @Test fun `行変更中と公開直前の例外は再接続後も全件を巻き戻す`() {
        val bytes = SQLiteDictionaryRepository(context, name()).use { source ->
            source.replacePersonal(document("かな /新候補/次候補/")); export(source)
        }
        for (point in DictionaryWritePoint.entries) {
            val databaseName = name()
            var enabled = false
            val before: ByteArray
            val revision: Long
            ValidatedDictionaryBackup.prepare(context, bytes.inputStream()).use { staged ->
                SQLiteDictionaryRepository(context, databaseName, DictionaryWriteFailpoint {
                    if (enabled && it == point) error("試験用障害")
                }).use { target ->
                    target.replacePersonal(document("かな /保持/"))
                    before = export(target)
                    revision = target.dictionaryRevision()
                    enabled = true
                    assertThrows(IllegalStateException::class.java) { target.restoreComplete(staged, revision) }
                }
            }
            SQLiteDictionaryRepository(context, databaseName).use { reopened ->
                assertArrayEquals(before, export(reopened)); assertEquals(revision, reopened.dictionaryRevision())
                assertTrue(reopened.loadSnapshot().allowFallback)
            }
        }
    }

    @Test fun `候補同一性重複と入力close失敗では検証済みハンドルを作らない`() {
        val original = SQLiteDictionaryRepository(context, name()).use { repository ->
            repository.replacePersonal(document("かな /一/二/")); export(repository)
        }.toString(Charsets.UTF_8)
        assertThrows(CompleteDictionaryBackupException::class.java) {
            ValidatedDictionaryBackup.prepare(context, original.replace("\"text\":\"二\"", "\"text\":\"一\"").byteInputStream())
        }
        assertThrows(java.io.IOException::class.java) {
            ValidatedDictionaryBackup.prepare(context, object : java.io.ByteArrayInputStream(original.toByteArray()) {
                override fun close() { throw java.io.IOException("試験用close失敗") }
            })
        }
    }

    @Test fun `最大世代は復元全体を拒否して既存データを保持する`() {
        val bytes = SQLiteDictionaryRepository(context, name()).use { repository -> export(repository) }
            .toString(Charsets.UTF_8).replace("\"generation\":0", "\"generation\":${Long.MAX_VALUE}")
            .replace("\"lastGeneration\":0", "\"lastGeneration\":${Long.MAX_VALUE}").toByteArray()
        ValidatedDictionaryBackup.prepare(context, bytes.inputStream()).use { staged ->
            SQLiteDictionaryRepository(context, name()).use { target ->
                target.replacePersonal(document("かな /保持/"))
                val before = export(target)
                assertThrows(ArithmeticException::class.java) { target.restoreComplete(staged, target.dictionaryRevision()) }
                assertArrayEquals(before, export(target))
            }
        }
    }

    @Test fun `削除済みソースの孤立抑止をそのまま復元する`() {
        val literal = SkkDictionaryCandidate("(skk-current-date)")
        val expression = literal.copy(dateExpression = true)
        val bytes = SQLiteDictionaryRepository(context, name()).use { source ->
            val dictionary = source.importSystem("gone", "削除辞書", SkkDictionaryDocument(
                listOf(SkkDictionaryEntry("きょう", listOf(literal, expression))),
                SkkDictionaryEncoding.UTF8,
            ))
            val origins = listOf(literal, expression).map { candidate ->
                StoredCandidateOriginRef(
                    dictionary.id, dictionary.generation, CandidateOriginKind.STORED_SYSTEM,
                    "きょう", candidate.text, null, candidate.dateExpression,
                )
            }
            source.deleteCandidate(DeleteCandidateRequest(0, origins), emptyMap())
            source.removeSystem(dictionary.id, dictionary.generation)
            export(source)
        }
        ValidatedDictionaryBackup.prepare(context, bytes.inputStream()).use { staged ->
            SQLiteDictionaryRepository(context, name()).use { target ->
                target.restoreComplete(staged, target.dictionaryRevision())
                val actual = records(export(target))
                val suppression = BackupRecord.Suppression("gone", "きょう", literal.text, null)
                assertEquals(
                    listOf(suppression, suppression.copy(dateExpression = true)),
                    actual.filterIsInstance<BackupRecord.Suppression>(),
                )
                assertFalse(target.listSources().any { it.id == "gone" })
                assertTrue(BackupRecord.SourceVersion("gone", 1) in actual)
            }
        }
    }

    @Test fun `検証後のステージング変更を本番書込前に拒否する`() {
        SQLiteDictionaryRepository(context, name()).use { target ->
            val bytes = export(target)
            ValidatedDictionaryBackup.prepare(context, bytes.inputStream()).use { staged ->
                val field = ValidatedDictionaryBackup::class.java.getDeclaredField("file").apply { isAccessible = true }
                val file = field.get(staged) as java.io.File
                java.io.RandomAccessFile(file, "rw").use { it.seek(file.length() - 1); it.write(123) }
                assertThrows(IllegalStateException::class.java) { target.restoreComplete(staged, target.dictionaryRevision()) }
                assertArrayEquals(bytes, export(target))
            }
        }
    }

    @Test fun `実SQLite容量不足は全置換を再接続後も巻き戻す`() {
        val bytes = SQLiteDictionaryRepository(context, name()).use { source ->
            source.replacePersonal(SkkDictionaryDocument(listOf(SkkDictionaryEntry("かな", listOf(SkkDictionaryCandidate("大".repeat(100_000))))), SkkDictionaryEncoding.UTF8))
            export(source)
        }
        val targetName = name()
        val before = SQLiteDictionaryRepository(context, targetName).use { target ->
            target.replacePersonal(document("かな /保持/")); export(target)
        }
        ValidatedDictionaryBackup.prepare(context, bytes.inputStream()).use { staged ->
            SQLiteDictionaryRepository(context, targetName, DictionaryWriteFailpoint { }, DictionaryDatabaseConfigurator { db ->
                val pages = db.rawQuery("PRAGMA page_count", null).use { it.moveToFirst(); it.getLong(0) }
                db.rawQuery("PRAGMA max_page_count=$pages", null).use { check(it.moveToFirst()) }
            }).use { target ->
                assertThrows(android.database.sqlite.SQLiteFullException::class.java) { target.restoreComplete(staged, target.dictionaryRevision()) }
            }
        }
        SQLiteDictionaryRepository(context, targetName).use { target -> assertArrayEquals(before, export(target)) }
    }

    @Test fun `v2移行は候補抑止台帳と無効順序を再接続後も保持する`() {
        val databaseName = name()
        createVersion2Fixture(databaseName)

        SQLiteDictionaryRepository(context, databaseName).use { repository ->
            assertEquals(0L, repository.dictionaryRevision())
            assertTrue(repository.loadSnapshot().allowFallback)
            assertEquals(
                listOf("personal" to 0, "disabled" to 0, "ordered" to 1),
                repository.listSources().map { it.id to it.order },
            )
            assertFalse(repository.listSources().single { it.id == "disabled" }.enabled)
            assertTrue(BackupRecord.SourceVersion("removed", 7) in records(export(repository)))

            assertEquals(8L, repository.importSystem("removed", "再取込辞書", document("かな /再取込/")).generation)
            assertEquals(1L, repository.dictionaryRevision())
        }

        SQLiteDictionaryRepository(context, databaseName).use { repository ->
            assertEquals(1L, repository.dictionaryRevision())
            assertTrue(repository.loadSnapshot().allowFallback)
            assertFalse(repository.listSources().single { it.id == "disabled" }.enabled)
            assertEquals(
                listOf("disabled" to 0, "ordered" to 1, "removed" to 2),
                repository.listSources().filter { it.kind == DictionarySourceKind.SYSTEM }.map { it.id to it.order },
            )
            assertEquals(
                listOf(CandidateSuppressionKey("disabled", "かk", "送り候補", "く")),
                repository.listCandidateSuppressions().suppressions.map { it.key },
            )
            val actual = records(export(repository))
            assertEquals(
                listOf(
                    BackupRecord.Candidate("disabled", "かk", 0, "送り候補", "抑止注釈", "く", SkkDictionarySection.OKURI_ARI),
                    BackupRecord.Candidate("ordered", "かな", 0, "通常候補", "通常注釈", null, SkkDictionarySection.OKURI_NASI),
                    BackupRecord.Candidate("removed", "かな", 0, "再取込", null, null, SkkDictionarySection.OKURI_NASI),
                ),
                actual.filterIsInstance<BackupRecord.Candidate>(),
            )
            assertEquals(8L, actual.filterIsInstance<BackupRecord.SourceVersion>()
                .single { it.sourceId == "removed" }.lastGeneration)
        }
    }

    private fun createVersion2Fixture(databaseName: String) {
        context.openOrCreateDatabase(databaseName, Context.MODE_PRIVATE, null).use { db ->
            createLegacyDictionaryTables(db)
            db.execSQL("""
                CREATE TABLE candidate_suppressions (
                    source_id TEXT NOT NULL, entry_key TEXT NOT NULL, candidate_text TEXT NOT NULL, okuri_condition TEXT NOT NULL,
                    PRIMARY KEY(source_id, entry_key, candidate_text, okuri_condition)
                )
            """.trimIndent())
            db.execSQL("CREATE INDEX suppressions_key_lookup ON candidate_suppressions(entry_key, source_id)")
            db.execSQL("""
                CREATE TABLE dictionary_source_versions (
                    source_id TEXT PRIMARY KEY NOT NULL, last_generation INTEGER NOT NULL
                )
            """.trimIndent())
            db.execSQL("INSERT INTO dictionary_sources VALUES ('personal', '個人辞書', 0, 0, 1, 0)")
            db.execSQL("INSERT INTO dictionary_sources VALUES ('disabled', '無効辞書', 1, 1, 0, 0)")
            db.execSQL("INSERT INTO dictionary_sources VALUES ('ordered', '順序付き辞書', 1, 1, 1, 1)")
            db.execSQL("INSERT INTO dictionary_candidates VALUES ('disabled', 'かk', 0, '送り候補', '抑止注釈', 'く')")
            db.execSQL("INSERT INTO dictionary_candidates VALUES ('ordered', 'かな', 0, '通常候補', '通常注釈', NULL)")
            db.execSQL("INSERT INTO candidate_suppressions VALUES ('disabled', 'かk', '送り候補', 'く')")
            db.execSQL("INSERT INTO dictionary_source_versions VALUES ('personal', 0), ('disabled', 1), ('ordered', 1), ('removed', 7)")
            db.version = 2
        }
    }

    @Test fun `v1移行で作られた世代台帳を完全バックアップに出力する`() {
        val databaseName = name()
        context.openOrCreateDatabase(databaseName, Context.MODE_PRIVATE, null).use { db ->
            createLegacyDictionaryTables(db)
            db.execSQL("INSERT INTO dictionary_sources VALUES ('personal', '個人辞書', 0, 1, 1, 0)")
            db.execSQL("INSERT INTO dictionary_candidates VALUES ('personal', 'かな', 0, '保持', NULL, NULL)")
            db.version = 1
        }
        SQLiteDictionaryRepository(context, databaseName).use { repository ->
            assertEquals(0L, repository.dictionaryRevision())
            assertEquals(1L, repository.listSources().single().generation)
            assertEquals("保持", repository.lookup("かな").asComposite().lookup(DictionaryQuery("かな")).single().text)
            assertTrue(repository.loadSnapshot().allowFallback)
            assertEquals(
                listOf(BackupRecord.SourceVersion("personal", 1)),
                records(export(repository)).filterIsInstance<BackupRecord.SourceVersion>(),
            )
        }
    }
}
