package se.haya.skk.dictionary

import java.util.LinkedHashMap
import se.haya.skk.core.BasicSkkDictionary
import se.haya.skk.core.CompletionQuery
import se.haya.skk.core.DictionaryCandidate
import se.haya.skk.core.DictionaryQuery
import se.haya.skk.core.PredictionHistoryTarget
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.PredictionCancellation
import se.haya.skk.core.PredictionCancelledException
import se.haya.skk.core.PredictionQuery
import se.haya.skk.core.PredictionSearchResult
import se.haya.skk.core.dictionary.DeferredDictionaryReadException
import se.haya.skk.core.dictionary.DictionaryReadScope
import se.haya.skk.core.dictionary.DictionaryUnavailableException
import se.haya.skk.core.dictionary.DictionaryUnavailableReason
import se.haya.skk.core.dictionary.SkkDictionarySource

/** 空検索も件数へ含め、直近の検索結果だけを保持する上限付きキャッシュです。 */
internal data class DictionaryCacheStats(val entries: Int, val candidateRecords: Int, val retainedChars: Long) {
    companion object {
        const val MAX_ENTRIES = 128
        const val MAX_CANDIDATE_RECORDS = 4_096
        const val MAX_RETAINED_CHARS = 524_288L
    }
}

/** SQLite を正本とし、主スレッドのキャッシュミスは読み込み要求として返します。 */
internal class SQLiteSkkDictionary(
    private val repository: SQLiteDictionaryRepository,
    private val metadata: DictionaryMetadata,
    private val fallbackSystems: List<SkkDictionarySource>,
) : BasicSkkDictionary {
    private data class HistoryQuery(
        val prefix: String, val previousWord: String?, val exact: Boolean, val katakanaOnly: Boolean = false,
    )
    private data class Key(
        val reading: String? = null,
        val completion: CompletionQuery? = null,
        val prediction: PredictionQuery? = null,
        val usage: PredictionHistoryTarget? = null,
        val history: HistoryQuery? = null,
        val allHistory: Boolean = false,
    )
    private data class ScopedKey(val owner: Any, val key: Key)
    private data class UsageValue(val sequence: Long?)
    private val scopeOwner = Any()
    private data class Cached(val value: Any?, val records: Int, val chars: Long, val error: RuntimeException? = null)
    private val cache = LinkedHashMap<Key, Cached>(16, 0.75f, true)
    private var records = 0
    private var chars = 0L

    val stats: DictionaryCacheStats
        @Synchronized get() = DictionaryCacheStats(cache.size, records, chars)

    override fun lookup(query: DictionaryQuery): List<DictionaryCandidate> {
        val snapshot = get(Key(reading = query.readingKey)) {
            val value = repository.lookup(query.readingKey, metadata.revision)
            var count = 0
            var size = query.readingKey.length.toLong()
            (listOfNotNull(value.personal) + value.systems).forEach { source ->
                size += source.id.length
                source.entriesForBackup().forEach { entry ->
                    size += entry.key.length
                    entry.candidates.forEach { candidate ->
                        count++
                        size += candidate.text.length + (candidate.annotation?.length ?: 0) +
                            (candidate.okuriCondition?.length ?: 0)
                    }
                }
            }
            value.suppressions.forEach { suppression ->
                count++
                size += suppression.key.let { it.sourceId.length + it.entryKey.length + it.templateText.length +
                    (it.okuriCondition?.length ?: 0) }
            }
            Cached(value.asComposite(fallbackSystems), count, size)
        } as BasicSkkDictionary
        return snapshot.lookup(query)
    }

    @Suppress("UNCHECKED_CAST")
    override fun complete(query: CompletionQuery): List<String> = get(Key(completion = query)) {
        val result = repository.complete(query, metadata.revision, fallbackSystems)
        Cached(result, result.size, query.prefix.length.toLong() + result.sumOf { it.length.toLong() })
    } as List<String>

    override fun predict(query: PredictionQuery): PredictionSearchResult = get(Key(prediction = query)) {
        val result = repository.predict(query, metadata.revision, fallbackSystems)
        val items = (result as? PredictionSearchResult.Ready)?.items.orEmpty()
        Cached(result, items.size, query.prefix.length.toLong() + items.sumOf {
            it.committedText.length.toLong() + (it.candidate.annotation?.length ?: 0)
        })
    } as PredictionSearchResult

    private data class EmptyPredictionsKey(val owner: Any, val queries: List<PredictionQuery>)

    override fun confirmedEmptyPredictions(queries: List<PredictionQuery>): Set<PredictionQuery> {
        PredictionCancellation.check()
        val scope = DictionaryReadScope.current ?: return emptySet()
        if (queries.size !in 2..PredictionQuery.MAX_PREFIXES) return emptySet()
        val key = EmptyPredictionsKey(scopeOwner, queries)
        @Suppress("UNCHECKED_CAST")
        (scope.get(key) as? Set<PredictionQuery>)?.let { return it }
        val knownEmpty = mutableSetOf<PredictionQuery>()
        val uncached = queries.filter { query ->
            PredictionCancellation.check()
            val predictionKey = Key(prediction = query)
            val scopedKey = ScopedKey(scopeOwner, predictionKey)
            val existing = (scope.get(scopedKey) as? Cached)
                ?: synchronized(this) { cache[predictionKey] }?.also { scope.put(scopedKey, it) }
            if (existing?.value == PredictionSearchResult.ConfirmedEmpty) knownEmpty += query
            existing == null
        }
        if (uncached.size < 2) return knownEmpty
        throw DeferredDictionaryReadException {
            val empty = try {
                repository.confirmedEmptyPredictions(uncached, metadata.revision, fallbackSystems)
            } catch (cancelled: PredictionCancelledException) {
                throw cancelled
            } catch (_: RuntimeException) {
                // 空判定に失敗した場合は各読みの通常検索に委ねます。
                emptySet()
            }
            PredictionCancellation.check()
            for (query in empty) {
                PredictionCancellation.check()
                val predictionKey = Key(prediction = query)
                remember(predictionKey, scope, ScopedKey(scopeOwner, predictionKey),
                    Cached(PredictionSearchResult.ConfirmedEmpty, 0, keyChars(predictionKey)))
            }
            scope.put(key, knownEmpty + empty)
        }
    }

    override fun predictionUsage(target: PredictionHistoryTarget): Long? = get(Key(usage = target)) {
        Cached(UsageValue(repository.predictionUsage(target, metadata.revision)), 1,
            (target.readingKey.length + target.templateText.length + target.committedText.length).toLong())
    }.let { (it as UsageValue).sequence }

    @Suppress("UNCHECKED_CAST")
    override fun predictionHistory(prefix: String, previousWord: String?, exact: Boolean): List<PredictionHistoryEntry> {
        val key = Key(history = HistoryQuery(prefix, previousWord, exact))
        return get(key) {
            val result = repository.predictionHistory(prefix, previousWord, exact, metadata.revision)
            Cached(result, result.size, keyChars(key) + result.sumOf {
                it.reading.length.toLong() + it.surface.length + (it.previousWord?.length ?: 0)
            })
        } as List<PredictionHistoryEntry>
    }

    @Suppress("UNCHECKED_CAST")
    override fun allPredictionHistory(): List<PredictionHistoryEntry> = get(Key(allHistory = true)) {
        val result = repository.allPredictionHistory(metadata.revision)
        Cached(result, result.size, result.sumOf {
            it.reading.length.toLong() + it.surface.length + (it.previousWord?.length ?: 0) + (it.suffix?.length ?: 0)
        })
    } as List<PredictionHistoryEntry>

    @Suppress("UNCHECKED_CAST")
    override fun katakanaPredictionHistory(prefix: String, exact: Boolean): List<PredictionHistoryEntry> {
        val key = Key(history = HistoryQuery(prefix, null, exact, katakanaOnly = true))
        return get(key) {
            val result = repository.katakanaPredictionHistory(prefix, exact, metadata.revision)
            Cached(result, result.size, prefix.length.toLong() + result.sumOf { it.reading.length.toLong() + it.surface.length })
        } as List<PredictionHistoryEntry>
    }

    private fun get(key: Key, read: () -> Cached): Any {
        PredictionCancellation.check()
        if (keyChars(key) > DictionaryCacheStats.MAX_RETAINED_CHARS) {
            throw DictionaryUnavailableException(DictionaryUnavailableReason.FAILED)
        }
        val scope = DictionaryReadScope.current
        val scopedKey = ScopedKey(scopeOwner, key)
        (scope?.get(scopedKey) as? Cached)?.let { return unpack(it) }
        synchronized(this) { cache[key] }?.let {
            scope?.put(scopedKey, it)
            return unpack(it)
        }
        throw DeferredDictionaryReadException {
            // I/O 中にはキャッシュや管理器のモニターを保持しません。
            val loaded = try {
                read().also { PredictionCancellation.check() }
            } catch (cancelled: PredictionCancelledException) {
                throw cancelled
            } catch (failure: RuntimeException) {
                Cached(null, 0, keyChars(key), failure)
            }
            PredictionCancellation.check()
            // 再実行中の #4 などは同じ操作の読込結果を固定します。操作終了時に必ず解放します。
            // 大きな一見出しも検索できますが、長寿命の LRU へは入れません。
            remember(key, scope, scopedKey, loaded)
        }
    }

    private fun remember(key: Key, scope: DictionaryReadScope?, scopedKey: ScopedKey, loaded: Cached) {
        scope?.put(scopedKey, loaded)
        synchronized(this) {
            if (loaded.records > DictionaryCacheStats.MAX_CANDIDATE_RECORDS ||
                loaded.chars > DictionaryCacheStats.MAX_RETAINED_CHARS) return@synchronized
            cache.remove(key)?.let { records -= it.records; chars -= it.chars }
            while (cache.isNotEmpty() && (cache.size >= DictionaryCacheStats.MAX_ENTRIES ||
                records + loaded.records > DictionaryCacheStats.MAX_CANDIDATE_RECORDS ||
                chars + loaded.chars > DictionaryCacheStats.MAX_RETAINED_CHARS)) {
                val oldest = cache.entries.iterator().next()
                records -= oldest.value.records
                chars -= oldest.value.chars
                cache.remove(oldest.key)
            }
            cache[key] = loaded
            records += loaded.records
            chars += loaded.chars
        }
    }

    private fun keyChars(key: Key): Long = when {
        key.reading != null -> key.reading.length.toLong()
        key.completion != null -> key.completion.prefix.length.toLong()
        key.prediction != null -> key.prediction.prefix.length.toLong()
        key.history != null -> key.history.prefix.length.toLong() + (key.history.previousWord?.length ?: 0)
        key.allHistory -> 0
        else -> key.usage!!.let { (it.readingKey.length + it.templateText.length + it.committedText.length).toLong() }
    }

    private fun unpack(value: Cached): Any {
        value.error?.let { failure ->
            if (failure is se.haya.skk.core.CompletionException || failure is DictionaryUnavailableException) throw failure
            throw DictionaryUnavailableException(DictionaryUnavailableReason.FAILED)
        }
        return checkNotNull(value.value)
    }
}
