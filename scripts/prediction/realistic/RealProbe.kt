package se.haya.skk

import android.app.Activity
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import se.haya.skk.core.DictionaryQuery
import se.haya.skk.core.dictionary.SkkDictionaryCodec
import se.haya.skk.core.dictionary.SkkDictionaryEncoding
import se.haya.skk.core.dictionary.SkkDictionaryImportPolicy
import se.haya.skk.dictionary.DictionarySourceKind
import se.haya.skk.dictionary.SQLiteDictionaryRepository
import java.io.InputStream
import java.security.MessageDigest

/** 使い捨て APK で製品と同じ辞書保管庫を初期化し、内容と順序を確認します。 */
class RealProbe : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val token = checkNotNull(intent.getStringExtra("token"))
        val install = intent.getBooleanExtra("install", false)
        Thread {
            try {
                Log.i("SKKR", "OK token=$token ${verify(install)}")
            } catch (error: Throwable) {
                Log.e("SKKR", "ERROR token=$token", error)
            } finally {
                runOnUiThread { finish() }
            }
        }.start()
    }

    private fun digest(input: InputStream): String {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val length = input.read(buffer)
            if (length < 0) break
            hash.update(buffer, 0, length)
        }
        return hash.digest().joinToString("") { "%02x".format(it) }
    }

    private fun verify(install: Boolean): JSONObject {
        val inputs = listOf("personal" to "personal.skk", "standard" to "standard.skk")
        val expectedRows = mutableMapOf<String, Int>()
        val expectedReadings = mutableMapOf<String, Int>()
        val descriptions = linkedMapOf<String, JSONObject>()
        val seeds = listOf(
            "きーぼーど" to "キーボード", "めっせーじ" to "メッセージ", "あぷり" to "アプリ",
            "すまーとふぉん" to "スマートフォン", "だうんろーど" to "ダウンロード",
            "あいこん" to "アイコン", "とれーにんぐ" to "トレーニング", "めーる" to "メール",
            "ちゃっと" to "チャット", "ぶらうざー" to "ブラウザー",
        )
        SQLiteDictionaryRepository(this).use { repository ->
            for ((id, file) in inputs) {
                val description = JSONObject().put("id", id)
                descriptions[id] = description
                if (install) {
                    val bytes = assets.open(file).use { it.readBytes() }
                    val document = SkkDictionaryCodec.parse(bytes, SkkDictionaryEncoding.AUTO,
                        SkkDictionaryImportPolicy.SKIP_KNOWN_UNSUPPORTED)
                    expectedRows[id] = document.entries.sumOf { it.candidates.size }
                    expectedReadings[id] = document.entries.size
                    val source = if (id == "personal") repository.replacePersonal(document)
                        else repository.importSystem(id, id, document)
                    check(source.enabled && source.generation == 1L)
                    val example = repository.lookup(document.entries.first().key)
                    check((listOfNotNull(example.personal) + example.systems).any { it.id == id })
                    description.put("sha256", bytes.inputStream().use(::digest)).put("encoding", document.encoding.name)
                }
            }
            if (install) for ((reading, surface) in seeds) {
                repository.recordPredictionHistory(reading, surface, null, katakana = true) { true }
            }
            val meta = repository.loadMetadata()
            val systems = meta.sources.filter { it.kind == DictionarySourceKind.SYSTEM }.sortedBy { it.order }
            check(systems.map { it.id } == inputs.map { (id, _) -> id }.filterNot { it == "personal" })
            check(systems.zipWithNext().all { (first, second) -> first.order < second.order })
            val personal = meta.sources.single { it.kind == DictionarySourceKind.PERSONAL }
            for (source in listOf(personal) + systems) {
                check(source.enabled && source.generation == 1L)
                descriptions.getValue(source.id).put("enabled", source.enabled).put("order", source.order)
                    .put("generation", source.generation)
            }
            val standardKey = "あした"
            val priority = repository.lookup(standardKey).asComposite().lookup(DictionaryQuery(standardKey))
            check(priority.first().text == "明日")
            check(priority.first().selection?.origins?.first()?.personal == true)
            check(priority.first().selection?.origins?.any { it.dictionaryId == "standard" } == true)
            val uniqueKey = "れんらく"
            val unique = repository.lookup(uniqueKey).asComposite().lookup(DictionaryQuery(uniqueKey))
                .first { it.text == "連絡メモ" }
            check(unique.selection?.origins?.single()?.personal == true)
            val replay = repository.allPredictionHistory(meta.revision)
            check(replay.size == seeds.size && replay.all { it.katakana })
            check(replay.map { it.reading to it.surface }.toSet() == seeds.toSet())
        }
        val databaseFile = getDatabasePath("skk-dictionaries.db")
        SQLiteDatabase.openDatabase(databaseFile.path, null, SQLiteDatabase.OPEN_READONLY).use { database ->
            database.rawQuery("SELECT source_id,COUNT(*),COUNT(DISTINCT entry_key) FROM dictionary_candidates GROUP BY source_id", null).use {
                val found = mutableSetOf<String>()
                while (it.moveToNext()) {
                    val id = it.getString(0)
                    check(found.add(id) && id in descriptions)
                    val rows = it.getInt(1)
                    val readings = it.getInt(2)
                    if (install) check(rows == expectedRows.getValue(id) && readings == expectedReadings.getValue(id))
                    descriptions.getValue(id).put("rows", rows).put("readings", readings)
                }
                check(found == descriptions.keys)
            }
        }
        val vocabulary = se.haya.skk.core.ScreenPredictionRanker::class.java
            .getResourceAsStream("/se/haya/skk/core/prediction/screen-v1.tsv.gz")
        val vocabularyHash = checkNotNull(vocabulary).use(::digest)
        return JSONObject().put("asset_sha256", vocabularyHash).put("installed", install).put("db_bytes", databaseFile.length())
            .put("db_sha256", databaseFile.inputStream().use(::digest))
            .put("wal_bytes", getDatabasePath("skk-dictionaries.db-wal").length())
            .put("history_q_rows", seeds.size).put("sources", JSONArray(descriptions.values.toList()))
    }
}
