package se.haya.skk.dictionary

import android.text.Selection
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import java.io.File
import java.util.UUID
import java.util.concurrent.Executor
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import se.haya.skk.core.*
import se.haya.skk.core.dictionary.SkkDictionaryCodec
import se.haya.skk.core.dictionary.SkkDictionaryEncoding
import se.haya.skk.core.dictionary.SkkDictionaryImportPolicy
import se.haya.skk.core.dictionary.SkkDictionaryCandidate
import se.haya.skk.core.dictionary.SkkDictionaryDocument
import se.haya.skk.input.AsyncPredictionDictionary
import se.haya.skk.input.AsyncPredictionRevision
import se.haya.skk.input.EditorSession
import java.text.Normalizer
import java.util.zip.GZIPInputStream
import se.haya.skk.core.romaji.RomanPredictionExpansion
import se.haya.skk.core.romaji.RomanRuleSet

private data class Target(val cohort: String, val category: String, val reading: String, val surface: String)
private data class Step(val query: ScreenPredictionQuery, val replaceLength: Int)
private data class KeyState(val length: Int, val pending: String)
private data class KeyPath(val state: KeyState, val keys: String, val enter: Boolean = false)
private data class KeyTransition(val committed: String, val pending: String)

private val standard = RomanRuleSet.standard
private val directExpansions = RomanRuleSet::class.java.methods.single {
    it.name.startsWith("possibleDirectOutputs") && it.parameterCount == 2
}
private val keyAlphabet = "abcdefghijklmnopqrstuvwxyz'-/,.[]"
    .filter { it in standard.inputCharacters || it == '-' }
private val emptyDictionary = object : BasicSkkDictionary {
    override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
}

private class QwertyInput {
    private val transitions = mutableMapOf<Pair<String, Char>, KeyTransition?>()
    private val endings = mutableMapOf<String, String>()
    private val expansions = mutableMapOf<String, List<String>>()

    private fun engine(pending: String) = BasicSkkEngine(emptyDictionary, RegistrationPolicy()).also {
        if (pending.isNotEmpty()) {
            check(it.dispatch(BasicSkkAction.Text(pending)).commit.orEmpty().isEmpty())
            check(it.state.pendingRomaji == pending)
        }
    }

    private fun transition(pending: String, key: Char): KeyTransition? = transitions.getOrPut(pending to key) {
        val engine = engine(pending)
        val commit = engine.dispatch(BasicSkkAction.Text(key.toString())).commit.orEmpty()
        if (engine.state.phase == InputPhase.IDLE && engine.state.mode == InputMode.HIRAGANA) {
            KeyTransition(commit, engine.state.pendingRomaji)
        } else null
    }

    private fun ending(pending: String): String = endings.getOrPut(pending) {
        engine(pending).dispatch(BasicSkkAction.Enter).commit.orEmpty()
    }

    // 同じ読みを生成する最短の標準配列の経路を、文字順で一つ選びます。
    // 末尾の「ん」を Enter で確定する場合、Enter も打鍵に数えます。
    private fun shortestKeys(reading: String): Pair<String, Boolean>? {
        val start = KeyState(0, "")
        val seen = mutableSetOf(start)
        val queue = ArrayDeque(listOf(KeyPath(start, "")))
        while (queue.isNotEmpty()) {
            val (state, keys, enter) = queue.removeFirst()
            if (enter || state.length == reading.length && state.pending.isEmpty()) return keys to enter
            if (state.pending.isNotEmpty() && state.length < reading.length &&
                ending(state.pending) == reading.substring(state.length)) {
                queue.addLast(KeyPath(state, keys, enter = true))
            }
            for (key in keyAlphabet) {
                val next = transition(state.pending, key) ?: continue
                if (!reading.startsWith(next.committed, state.length)) continue
                val nextState = KeyState(state.length + next.committed.length, next.pending)
                if (seen.add(nextState)) queue.addLast(KeyPath(nextState, keys + key))
            }
        }
        return null
    }

    fun steps(reading: String): Pair<Int, List<Step?>>? {
        val (keys, enter) = shortestKeys(reading) ?: return null
        val engine = engine("")
        var context = ScreenPredictionContext(sentenceOpening = true)
        var committed = ""
        val steps = keys.map { key ->
            val output = engine.dispatch(BasicSkkAction.Text(key.toString())).commit.orEmpty()
            val previous = context
            context = context.afterDirectKana(output)
            committed += output
            check(reading.startsWith(committed))
            val pending = engine.state.pendingRomaji
            when {
                committed == reading -> null
                pending.isNotEmpty() -> {
                    val alternatives = expansions.getOrPut(pending) {
                        (directExpansions.invoke(standard, pending, PredictionQuery.MAX_PREFIXES)
                            as? RomanPredictionExpansion.Complete)?.outputs.orEmpty()
                    }
                    if (alternatives.isEmpty()) null
                    else Step(ScreenPredictionQuery(context, pending, direct = true,
                        alternativePrefixes = alternatives, options = PredictionOptions.EXTENDED), committed.length)
                }
                output.isNotEmpty() -> Step(ScreenPredictionQuery(previous, output, direct = true,
                    options = PredictionOptions.EXTENDED), committed.length)
                else -> null
            }
        }
        if (enter) committed += engine.dispatch(BasicSkkAction.Enter).commit.orEmpty()
        check(committed == reading && engine.state.pendingRomaji.isEmpty())
        val total = keys.length + if (enter) 1 else 0
        return total to steps.take(total - 1)
    }
}

private fun targets(cohort: String, file: File): List<Target> {
    val baseline = cohort == "baseline"
    val header = if (baseline) "category\treading\tsurface" else "category\tsurface"
    val lines = file.readLines().filterNot { it.isBlank() || it.startsWith('#') }
    check(lines.firstOrNull() == header) { "${file.path} の見出しが不正です" }
    return lines.drop(1).map { line ->
        val fields = line.split('\t')
        check(fields.size == if (baseline) 3 else 2) { line }
        val surface = fields.last()
        val reading = if (baseline) fields[1] else {
            Normalizer.normalize(surface, Normalizer.Form.NFKC).map { kana ->
                if (kana in 'ァ'..'ヶ') (kana.code - 0x60).toChar() else kana
            }.joinToString("")
        }
        check(reading.all { it in 'ぁ'..'ゖ' || it == 'ー' } && reading.isNotEmpty()) { line }
        Target(cohort, fields[0], reading, surface)
    }.also { check(it.isNotEmpty() && it.distinct().size == it.size) }
}

private fun kanaSteps(reading: String): List<Step> {
    var context = ScreenPredictionContext(sentenceOpening = true)
    return reading.dropLast(1).mapIndexed { index, kana ->
        val typed = kana.toString()
        val query = ScreenPredictionQuery(context, typed, direct = true, options = PredictionOptions.EXTENDED)
        context = context.afterDirectKana(typed)
        Step(query, index + 1)
    }
}

private fun installSimulatedHistory(manager: DictionaryManager, targets: List<Target>): Set<Pair<String, String>> {
    val bySurface = targets.associateBy(Target::surface)
    val qTargets = listOf("キーボード", "メッセージ", "アプリ", "スマートフォン", "ダウンロード", "アイコン",
        "トレーニング", "メール", "チャット", "ブラウザー")
        .map(bySurface::getValue)
    for ((index, target) in qTargets.withIndex()) {
        val engine = BasicSkkEngine(emptyDictionary, RegistrationPolicy())
        engine.dispatch(BasicSkkAction.StartReading)
        engine.dispatch(BasicSkkAction.Text(target.reading))
        val term = checkNotNull(engine.dispatch(BasicSkkAction.Text("q")).predictionCommit)
        check(term.katakana && term.reading == target.reading && term.surface == target.surface)
        repeat(1 + index % 3) {
            var result: PersonalWriteResult? = null
            manager.recordPredictionHistory(term.reading, term.surface, null, true, true,
                manager.captureInputWriteContext(), opening = true) { result = it }
            check(result == PersonalWriteResult.Applied)
        }
        check(manager.readBlocking {
            manager.katakanaPredictionHistory(term.reading, exact = true).any { it.surface == term.surface }
        })
    }
    val selectedForms = listOf("じぶん" to "自分", "かのじょ" to "彼女", "こころ" to "心", "なか" to "中")
    for ((reading, surface) in selectedForms) {
        check(bySurface.getValue(surface).reading == reading)
        val candidate = manager.readBlocking { manager.lookup(DictionaryQuery(reading, commonReading = true)) }.single {
            it.text == surface && !it.dateExpression && it.okuriCondition == null &&
                it.selection?.origins?.first()?.personal == true
        }
        val historyTarget = PredictionHistoryTarget(reading, candidate.text, candidate.okuriCondition, surface)
        check(manager.readBlocking { manager.predictionUsage(historyTarget) } == null)
        var result: PersonalWriteResult? = null
        manager.saveConfirmedCandidate(reading, SkkDictionaryCandidate(candidate.text, candidate.annotation,
            candidate.okuriCondition, candidate.annotationIsPersonal), historyTarget, true,
            manager.captureInputWriteContext()) { result = it }
        check(result == PersonalWriteResult.Applied)
        check(manager.readBlocking { manager.predictionUsage(historyTarget) } != null)
    }
    println("HISTORY q=${qTargets.joinToString { it.surface }} skk=${selectedForms.joinToString { it.second }}")
    return qTargets.map { it.reading to it.surface }.toSet() + selectedForms
}

private fun targetTerms(document: SkkDictionaryDocument?, targets: Set<Pair<String, String>>): Set<Pair<String, String>> {
    val matches = mutableSetOf<Pair<String, String>>()
    document?.entries?.forEach { entry ->
        for (candidate in entry.candidates) {
            val key = entry.key to candidate.text
            if (!candidate.dateExpression && candidate.okuriCondition == null && key in targets) matches += key
        }
    }
    return matches
}

private class ReplayQueue : Executor {
    private val pending = ArrayDeque<Runnable>()

    override fun execute(command: Runnable) {
        pending.addLast(command)
    }

    fun drain() {
        while (pending.isNotEmpty()) pending.removeFirst().run()
    }
}

private fun mandatoryCommits(
    scenario: String, dictionary: BasicSkkDictionary,
): List<String> = listOf("きーぼ" to "キーボード", "めっせ" to "メッセージ").map { (typed, surface) ->
    val connection = object : BaseInputConnection(View(RuntimeEnvironment.getApplication()), true) {
        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText =
            ExtractedText().apply {
                text = editable.toString()
                partialStartOffset = -1
                partialEndOffset = -1
                selectionStart = Selection.getSelectionStart(editable)
                selectionEnd = Selection.getSelectionEnd(editable)
            }
    }
    val editable = checkNotNull(connection.editable)
    Selection.setSelection(editable, 0)
    val worker = ReplayQueue()
    val callbacks = ReplayQueue()
    val session = EditorSession(1, connection, false, false, 0, 0, dictionary,
        screenPredictionEnabled = true, candidatePageSizeProvider = { 4 },
        dictionaryExecutor = worker, callbackExecutor = callbacks)
    try {
        session.setTouchCandidatePresentation(true)
        for (kana in typed) {
            session.handleTouch(BasicSkkAction.TouchText(kana.toString()))
            repeat(5) { worker.drain(); callbacks.drain() }
        }
        check(editable.toString() == typed)
        val menu = session.view.prediction
        val index = menu?.items?.indexOfFirst { it.committedText == surface && it.replaceLength == typed.length } ?: -1
        val operation = if (menu != null && index in menu.pageStart until menu.pageStart + menu.pageSize) {
            session.handleTouch(BasicSkkAction.CommitPrediction(index, menu.items[index], menu))
            repeat(5) { worker.drain(); callbacks.drain() }
            check(editable.toString() == surface)
            "committed"
        } else "unavailable_on_first_page"
        listOf(scenario, typed, surface, index + 1, operation, editable.toString()).joinToString("\t")
    } finally {
        session.close()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class PredictionQualityReplayTest {
    @Test fun replay() {
        val config = File(checkNotNull(System.getProperty("prediction.quality.config"))).readLines().map(::File)
        val (output, evaluation, mandatory, baseline, official) = config
        val personal = config[5]
        val targets = listOf("katakana", "mandatory", "baseline").zip(listOf(evaluation, mandatory, baseline))
            .flatMap { (cohort, file) -> targets(cohort, file) }
        check(targets.groupingBy(Target::cohort).eachCount() == mapOf("katakana" to 320, "mandatory" to 2, "baseline" to 150))
        val qwerty = QwertyInput()
        val readings = targets.map(Target::reading).distinct()
        val kanaPaths = readings.associateWith(::kanaSteps)
        val qwertyPaths = readings.associateWith { reading -> checkNotNull(qwerty.steps(reading)) { reading } }
        val targetPairs = targets.map { it.reading to it.surface }.toSet()
        val officialL = SkkDictionaryCodec.parse(official.readBytes(), SkkDictionaryEncoding.AUTO,
            SkkDictionaryImportPolicy.SKIP_KNOWN_UNSUPPORTED)
        check(officialL.encoding == SkkDictionaryEncoding.EUC_JP)
        val officialPairs = targetTerms(officialL, targetPairs)
        val personalDocument = SkkDictionaryCodec.parse(personal.readBytes(), SkkDictionaryEncoding.UTF8)
        val personalPairs = targetTerms(personalDocument, targetPairs)
        check(personalDocument.entries.size == 1000)
        check(officialL.entries.single { it.key == "れんらく" }.candidates.none { it.text == "連絡メモ" })
        check(officialL.entries.single { it.key == "あした" }.candidates.any { it.text == "明日" })
        println("OFFICIAL_L entries=${officialL.entries.size} candidates=${officialL.entries.sumOf { it.candidates.size }} warnings=${officialL.diagnostics.warnings.count}")

        val asset = checkNotNull(ScreenPredictionRanker::class.java.getResourceAsStream(
            "/se/haya/skk/core/prediction/screen-v1.tsv.gz"))
        val builtin = GZIPInputStream(asset).bufferedReader().useLines { lines ->
            lines.filter { it.startsWith("L\t") }.map {
                val fields = it.split('\t')
                fields[1] to fields[2]
            }.toSet()
        }
        output.resolve("ranks.tsv").printWriter().use { ranks ->
            output.resolve("queries.tsv").printWriter().use { queries ->
                output.resolve("mandatory-commits.tsv").printWriter().use { commits ->
                    ranks.println("scenario\tcohort\tcategory\treading\tsurface\tkana_ranks\tqwerty_total\tqwerty_ranks\tbuiltin_covered\tofficial_covered\tpersonal_covered\thistory_seeded")
                    queries.println("scenario\tquery_id\ttyped\tprefixes\tresult\titems\tdelegate_work_limits\tdelegate_result_limits\tprefix_reads")
                    commits.println("scenario\tinput\ttarget\trank\toperation\tfinal_text")
                    for (scenario in listOf("no-dictionary", "dictionary", "dictionary-history")) {
                        val useDictionaries = scenario != "no-dictionary"
                        val context = RuntimeEnvironment.getApplication()
                        val database = "prediction-quality-${UUID.randomUUID()}.db"
                        try {
                            SQLiteDictionaryRepository(context, database).use { repository ->
                                if (useDictionaries) {
                                    repository.importSystem("official-l", "SKK-JISYO.L", officialL)
                                    repository.replacePersonal(personalDocument)
                                }
                                val systemSources = repository.loadMetadata().sources.filter { it.kind == DictionarySourceKind.SYSTEM }
                                check(systemSources.map { it.id } == if (useDictionaries) listOf("official-l") else emptyList())
                                check(systemSources.all { it.enabled })
                                val direct = Executor { it.run() }
                                DictionaryManager(repository, direct, direct).use { manager ->
                                    manager.loadAsync()
                                    check(manager.status is DictionaryManagerStatus.Ready)
                                    check(manager.readBlocking { manager.allPredictionHistory().isEmpty() })
                                    if (useDictionaries) {
                                        manager.readBlocking {
                                            check(manager.lookup(DictionaryQuery("れんらく")).first().text == "連絡メモ")
                                            val overlap = manager.lookup(DictionaryQuery("あした")).first()
                                            check(overlap.text == "明日" && overlap.selection?.origins?.first()?.personal == true)
                                        }
                                    }
                                    val seeded = if (scenario == "dictionary-history") {
                                        installSimulatedHistory(manager, targets)
                                    } else emptySet()
                                    check(seeded.size == if (scenario == "dictionary-history") 14 else 0)
                                    mandatoryCommits(scenario, manager).forEach(commits::println)
                                    var workLimits = 0
                                    var resultLimits = 0
                                    val counted = object : BasicSkkDictionary by manager {
                                        override fun predict(query: PredictionQuery): PredictionSearchResult {
                                            val result = manager.predict(query)
                                            if (result is PredictionSearchResult.Indeterminate) {
                                                if (result.failure == PredictionSearchFailure.WORK_LIMIT) workLimits++
                                                if (result.failure == PredictionSearchFailure.RESULT_LIMIT) resultLimits++
                                            }
                                            return result
                                        }
                                    }
                                    AsyncPredictionDictionary(counted, direct, direct,
                                        { AsyncPredictionRevision(1, 1, 1) }) { _, _ -> }.use { dictionary ->
                                        val cache = mutableMapOf<ScreenPredictionQuery, PredictionSearchResult>()
                                        fun observe(screen: ScreenPredictionQuery) = cache.getOrPut(screen) {
                                            val reads = repository.readStats.prefixReads
                                            workLimits = 0
                                            resultLimits = 0
                                            val prefixes = screen.prefixes
                                            val result = dictionary.predict(PredictionQuery(prefixes.firstOrNull().orEmpty(),
                                                alternativePrefixes = prefixes.drop(1), commonReading = true,
                                                limit = 16, screen = screen))
                                            val failure = (result as? PredictionSearchResult.Indeterminate)?.failure
                                            check(failure == null || failure == PredictionSearchFailure.WORK_LIMIT ||
                                                failure == PredictionSearchFailure.RESULT_LIMIT) { "$scenario: $failure" }
                                            val ready = result as? PredictionSearchResult.Ready
                                            queries.println(listOf(scenario, cache.size + 1, screen.typed, prefixes.size,
                                                failure?.name ?: if (ready == null) "EMPTY" else "READY",
                                                ready?.items?.size ?: 0, workLimits, resultLimits,
                                                repository.readStats.prefixReads - reads).joinToString("\t"))
                                            result
                                        }
                                        fun measure(steps: List<Step?>, surface: String) = steps.joinToString(",") { step ->
                                            val observed = step?.let { observe(it.query) }
                                            val items = (observed as? PredictionSearchResult.Ready)?.items.orEmpty()
                                            (items.indexOfFirst { it.committedText == surface &&
                                                it.replaceLength == step?.replaceLength } + 1).toString()
                                        }
                                        for (target in targets) {
                                            val path = qwertyPaths.getValue(target.reading)
                                            val pair = target.reading to target.surface
                                            ranks.println(listOf(scenario, target.cohort, target.category, target.reading, target.surface,
                                                measure(kanaPaths.getValue(target.reading), target.surface), path.first,
                                                measure(path.second, target.surface), if (pair in builtin) 1 else 0,
                                                if (useDictionaries && pair in officialPairs) 1 else 0,
                                                if (useDictionaries && pair in personalPairs) 1 else 0,
                                                if (pair in seeded) 1 else 0).joinToString("\t"))
                                        }
                                    }
                                }
                            }
                        } finally {
                            context.deleteDatabase(database)
                        }
                    }
                }
            }
        }
    }
}
