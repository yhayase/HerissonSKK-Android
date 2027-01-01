package se.haya.skk.dictionary

import android.content.Context
import android.text.Selection
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import java.io.File
import java.io.PrintWriter
import java.util.UUID
import java.util.concurrent.Executor
import se.haya.skk.core.*
import se.haya.skk.core.dictionary.SkkDictionaryCandidate
import se.haya.skk.core.dictionary.SkkDictionaryCodec
import se.haya.skk.core.dictionary.SkkDictionaryEncoding
import se.haya.skk.core.dictionary.SkkDictionaryImportPolicy
import se.haya.skk.core.romaji.RomanRuleSet
import se.haya.skk.input.EditorSession
import se.haya.skk.input.TenKeyController

private const val PAGE_SIZE = 4
private val inlineExecutor = Executor { it.run() }
private val kanaKeys = "abcdefghijklmnopqrstuvwxyz'-/,.[]!?(){}<>:;_+@#%&"
private val qwertyKanaRun = Regex("[ぁ-ゖー、。「」（）]+")
private val emptyDictionary = BasicSkkDictionary { emptyList() }
private val tenKey = TenKeyController()
private val kanaFlicks = tenKey.rows().flatMap { row ->
    TenKeyController.Direction.entries.flatMap { direction ->
        listOf(null, TenKeyController.Direction.LEFT, TenKeyController.Direction.RIGHT).mapNotNull {
            tenKey.output(row, direction, it)
        }
    }
}.toSet()
private val alphaFlicks = TenKeyController.ALPHA.flatten().toSet()
private val numberFlicks = TenKeyController.NUMBER.flatten().filter(String::isNotEmpty).toSet()

internal data class ReplayKey(val split: String, val domain: String, val doc: String, val sentence: String)
internal data class ReplayIntent(val surface: String, val reading: String) {
    val directHiragana get() = surface == reading && surface.isNotEmpty() && surface.all { it in 'ぁ'..'ゖ' }
}
internal data class ReplaySentence(val key: ReplayKey, val intents: List<ReplayIntent>)

internal fun readReplaySentences(input: File): List<ReplaySentence> {
    val groups = linkedMapOf<ReplayKey, MutableList<ReplayIntent>>()
    input.bufferedReader().use { source ->
        require(source.readLine() == "split\tdomain\tdoc\tsentence\tsurface\treading") {
            "入力の見出しが不正です: $input"
        }
        var previous: ReplayKey? = null
        source.lineSequence().forEach { line ->
            val fields = line.split('\t')
            require(fields.size == 6 && fields.all(String::isNotEmpty)) { "入力行が不正です: $line" }
            val key = ReplayKey(fields[0], fields[1], fields[2], fields[3])
            require(previous == key || key !in groups) { "文の行が連続していません: $key" }
            groups.getOrPut(key) { mutableListOf() }.add(ReplayIntent(fields[4], fields[5]))
            previous = key
        }
    }
    require(groups.isNotEmpty()) { "入力に文がありません: $input" }
    return groups.map { (key, intents) -> ReplaySentence(key, intents) }
}

private class ReplayQueue : Executor {
    private val pending = ArrayDeque<Runnable>()
    override fun execute(command: Runnable) { pending.addLast(command) }
    val isEmpty get() = pending.isEmpty()
    fun drain() {
        while (pending.isNotEmpty()) pending.removeFirst().run()
    }
}

private data class KeyState(val length: Int, val pending: String)
private data class KeyPath(val state: KeyState, val keys: String)
private data class KeyTransition(val committed: String, val pending: String)

internal class QwertyPaths {
    private val transitions = mutableMapOf<Pair<String, Char>, KeyTransition?>()
    private val endings = mutableMapOf<String, String>()
    private val paths = mutableMapOf<Pair<String, Boolean>, String?>()

    private fun engine(pending: String) = BasicSkkEngine(emptyDictionary, RegistrationPolicy(),
        romanRuleSet = RomanRuleSet.standard).also {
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

    fun shortest(reading: String, conversion: Boolean): String? = paths.getOrPut(reading to conversion) {
        val start = KeyState(0, "")
        val seen = mutableSetOf(start)
        val queue = ArrayDeque(listOf(KeyPath(start, "")))
        while (queue.isNotEmpty()) {
            val (state, keys) = queue.removeFirst()
            if (state.length == reading.length && state.pending.isEmpty()) return@getOrPut keys
            // 変換と仮名種の確定だけが、後続の操作で末尾の n を確定します。
            if (conversion && state.pending.isNotEmpty() && state.length < reading.length &&
                endings.getOrPut(state.pending) { engine(state.pending).dispatch(BasicSkkAction.Enter).commit.orEmpty() } ==
                reading.substring(state.length)
            ) {
                return@getOrPut keys
            }
            for (key in kanaKeys) {
                val next = transition(state.pending, key) ?: continue
                if (!reading.startsWith(next.committed, state.length)) continue
                val nextState = KeyState(state.length + next.committed.length, next.pending)
                if (seen.add(nextState)) queue.addLast(KeyPath(nextState, keys + key))
            }
        }
        null
    }
}

private class ReplayConnection(context: Context) : BaseInputConnection(View(context), true) {
    init { Selection.setSelection(checkNotNull(editable), 0) }
    override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText =
        ExtractedText().apply {
            text = editable.toString()
            partialStartOffset = -1
            partialEndOffset = -1
            selectionStart = Selection.getSelectionStart(editable)
            selectionEnd = Selection.getSelectionEnd(editable)
        }
}

private data class IntentResult(val cost: Int, val failure: String? = null, val predicted: Boolean = false)
private data class ReplayOutcome(val costs: List<IntentResult>, val verified: Boolean) {
    val total get() = costs.sumOf(IntentResult::cost)
    val failure get() = costs.firstNotNullOfOrNull(IntentResult::failure) ?: if (verified) null else "final_text"
}
private class IntentFailure(val reason: String) : RuntimeException(reason)

private fun traceCell(value: Any?): String = value?.toString().orEmpty().replace("\\", "\\\\")
    .replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r")

private fun katakana(text: String) = text.map { if (it in 'ぁ'..'ゖ') it + 0x60 else it }.joinToString("")

private class ReplayEditor(
    context: Context,
    private val manager: DictionaryManager,
    private val paths: QwertyPaths,
    private val qwerty: Boolean,
    private val predictions: Boolean,
    private val learning: Boolean,
    private val trace: (Int, String, String, List<PredictionCandidate>, Int?, String) -> Unit,
) {
    private val connection = ReplayConnection(context)
    private val worker = ReplayQueue()
    private val callbacks = ReplayQueue()
    private var writeFailed = false
    private var cost = 0
    private var expected = ""
    private var face = TenKeyController.Face.KANA
    private var katakanaFace = false
    private var session = createSession()

    private fun createSession(): EditorSession {
        val at = checkNotNull(connection.editable).length
        val options = if (predictions) PredictionOptions.EXTENDED else PredictionOptions(learning = learning, katakana = learning)
        return EditorSession(1, connection, false, learning, at, at, manager,
            screenPredictionEnabled = predictions, touchPredictionOptions = options,
            predictionQwerty = { qwerty },
            candidatePageSizeProvider = { PAGE_SIZE }, dictionaryExecutor = worker, callbackExecutor = callbacks,
            candidateLearner = if (!learning) null else { request, complete ->
                manager.savePersonalCandidate(request.query.readingKey,
                    SkkDictionaryCandidate(request.candidate.text, request.candidate.annotation,
                        request.query.okuri ?: request.candidate.okuriCondition,
                        request.candidate.annotationIsPersonal, request.candidate.dateExpression),
                    true, manager.captureInputWriteContext(), request.historyTarget,
                    section = request.candidate.entrySection, selection = request.candidate.selection) { result ->
                    complete(when (result) {
                        PersonalWriteResult.Applied -> RegistrationSaveOutcome.Applied
                        PersonalWriteResult.SavedButNotApplied -> RegistrationSaveOutcome.SavedButNotApplied
                        is PersonalWriteResult.Failed -> {
                            writeFailed = true
                            RegistrationSaveOutcome.Failed(RegistrationSaveFailure.GENERAL)
                        }
                    })
                }
            },
            predictionHistoryRecorder = if (!learning) null else { entry, previous, suffix, opening ->
                manager.recordPredictionHistory(entry.reading, entry.surface, previous, entry.katakana, true,
                    manager.captureInputWriteContext(), suffix, opening) {
                    if (it != PersonalWriteResult.Applied) writeFailed = true
                }
            }).also { it.setTouchCandidatePresentation(true); drain() }
    }

    private fun drain() {
        repeat(32) {
            if (worker.isEmpty && callbacks.isEmpty) return
            worker.drain()
            callbacks.drain()
        }
        error("入力イベントの処理が完了しません")
    }

    private fun action(body: () -> Boolean) {
        cost++
        val handled = body()
        drain()
        if (!handled || session.failed || !session.active) throw IntentFailure("editor_action")
        if (writeFailed) throw IntentFailure("learning_write")
    }

    private fun touch(action: BasicSkkAction) = action { session.handleTouch(action) }
    private fun text(text: String) = action { session.handleTouchText(text) }
    private fun space(fullWidth: Boolean = false) = action { session.handleTouchSpaceOrConvert(fullWidth) }

    private fun useTenFace(target: TenKeyController.Face, katakana: Boolean = false) {
        cost += (target.ordinal - face.ordinal + TenKeyController.Face.entries.size) %
            TenKeyController.Face.entries.size
        face = target
        if (target == TenKeyController.Face.KANA && katakana != katakanaFace) {
            cost++
            katakanaFace = katakana
        }
    }

    private fun visible(intent: Int, step: String, match: (String) -> Int?): Int? {
        if (!predictions) return null
        val menu = session.view.prediction ?: return null
        val items = menu.items.drop(menu.pageStart).take(minOf(menu.pageSize, PAGE_SIZE))
        val edited = connection.editable.toString()
        val pending = session.engine.state.pendingRomaji
        val committed = if (pending.isNotEmpty() && edited.endsWith(pending)) edited.dropLast(pending.length) else edited
        var selectedEnd: Int? = null
        var selectedText = ""
        val chosen = items.indexOfFirst { item ->
            val completed = when (menu.phase) {
                PredictionPhase.READING ->
                    if (edited.startsWith(expected)) expected + item.committedText else null
                PredictionPhase.DIRECT -> {
                    val replacement = item.replaceLength
                    if (committed.startsWith(expected) && replacement != null &&
                        replacement in 0..(committed.length - expected.length)
                    ) committed.dropLast(replacement) + item.committedText else null
                }
                PredictionPhase.CONTINUATION -> if (edited == expected) expected + item.committedText else null
            }
            if (completed == null) return@indexOfFirst false
            selectedEnd = match(completed)
            selectedText = completed
            selectedEnd != null
        }
        trace(intent, step, menu.phase.name, items, chosen.takeIf { it >= 0 }?.plus(1), menu.failure?.name.orEmpty())
        if (chosen < 0) return null
        touch(BasicSkkAction.CommitPrediction(menu.pageStart + chosen, items[chosen], menu))
        if (connection.editable.toString() != selectedText || session.engine.state.phase != InputPhase.IDLE ||
            session.engine.state.pendingRomaji.isNotEmpty()) throw IntentFailure("prediction_text")
        return selectedEnd
    }

    private fun manual(intent: ReplayIntent, visit: (String) -> Boolean) {
        val (surface, reading) = intent
        if (reading == "-") throw IntentFailure("unsupported")
        val isKatakana = reading != surface && katakana(reading) == surface
        val conversion = reading != surface && !isKatakana
        if (qwerty) {
            if (isKatakana || conversion) {
                val keys = paths.shortest(reading, conversion = true) ?: throw IntentFailure("qwerty_reading")
                val initial = keys.firstOrNull()?.takeIf { it in 'a'..'z' && it !in "ql" }
                    ?: throw IntentFailure("qwerty_reading")
                text(initial.uppercaseChar().toString())
                if (visit("reading")) return
                for (key in keys.drop(1)) {
                    text(key.toString())
                    if (visit("reading")) return
                }
                if (isKatakana) {
                    text("q")
                    return
                }
            } else {
                // 拗音や撥音を含むかな列は、音節の前後を通して最短の打鍵を選びます。
                var offset = 0
                while (offset < surface.length) {
                    val run = qwertyKanaRun.matchAt(surface, offset)?.value
                    if (run != null) {
                        val keys = paths.shortest(run, conversion = false) ?: throw IntentFailure("qwerty_direct")
                        for (key in keys) {
                            text(key.toString())
                            if (visit("typing")) return
                        }
                        offset += run.length
                        continue
                    }
                    val character = surface[offset++]
                    when {
                        character == ' ' || character == '　' -> space(character == '　')
                        character in '!'..'~' || character in '！'..'～' -> {
                            val fullWidth = character in '！'..'～'
                            val range = if (fullWidth) '！'..'～' else '!'..'~'
                            text(if (fullWidth) "L" else "l")
                            text(if (fullWidth) (character - 0xfee0).toString() else character.toString())
                            while (offset < surface.length && surface[offset] in range) {
                                val next = surface[offset++]
                                text(if (fullWidth) (next - 0xfee0).toString() else next.toString())
                            }
                            action { session.handleTouchSetInputMode(InputMode.HIRAGANA) }
                        }
                        else -> throw IntentFailure("qwerty_direct")
                    }
                    if (visit("typing")) return
                }
            }
        } else {
            if (conversion) {
                if (reading.any { it.toString() !in kanaFlicks }) throw IntentFailure("ten_reading")
                useTenFace(TenKeyController.Face.KANA)
                touch(BasicSkkAction.StartTouchReading())
                if (visit("reading")) return
                for (character in reading) {
                    touch(BasicSkkAction.TouchText(character.toString()))
                    if (visit("reading")) return
                }
            } else {
                val desired = if (isKatakana) reading else surface
                for ((index, character) in desired.withIndex()) {
                    val key = character.toString()
                    val typed = if (isKatakana) surface[index].toString() else key
                    when {
                        key in kanaFlicks -> {
                            useTenFace(TenKeyController.Face.KANA, isKatakana)
                            touch(BasicSkkAction.TouchText(typed))
                        }
                        key == " " || key == "　" -> space(key == "　")
                        key.lowercase() in alphaFlicks -> {
                            useTenFace(TenKeyController.Face.ALPHA)
                            touch(BasicSkkAction.TouchText(key))
                        }
                        key in numberFlicks -> {
                            useTenFace(TenKeyController.Face.NUMBER)
                            touch(BasicSkkAction.TouchText(key))
                        }
                        else -> throw IntentFailure("ten_direct")
                    }
                    if (visit("typing")) return
                }
            }
        }
        if (!conversion) return
        space()
        while (true) {
            val menu = session.view.candidate ?: throw IntentFailure("conversion_missing")
            val match = menu.pageItems.firstOrNull { it.committedText == surface }
            if (match != null) {
                action { session.handleTouchCandidateRow(BasicSkkAction.SelectCandidate(match.index, match.candidate)) }
                return
            }
            if (!menu.canNextPage) throw IntentFailure("candidate_missing")
            touch(BasicSkkAction.NextCandidatePage)
        }
    }

    fun run(sentence: ReplaySentence, manualCosts: List<IntentResult>?): ReplayOutcome {
        try {
            val intents = sentence.intents
            val target = intents.joinToString("") { it.surface }
            val offsets = intents.runningFold(0) { offset, intent -> offset + intent.surface.length }
            val baseline = manualCosts?.runningFold(0) { total, result -> total + result.cost }
            val predictableEnds = IntArray(intents.size)
            for (index in intents.indices.reversed()) {
                predictableEnds[index] = when {
                    manualCosts?.get(index)?.failure != null -> index
                    index + 1 < intents.size && intents[index].directHiragana && intents[index + 1].directHiragana ->
                        predictableEnds[index + 1]
                    else -> index + 1
                }
            }
            val costs = mutableListOf<IntentResult>()
            while (costs.size < intents.size) {
                val index = costs.size
                val intent = intents[index]
                val before = cost
                var predicted = false
                var end = index + 1
                fun predict(step: String): Boolean {
                    val selected = visible(index, step) { text ->
                        if (baseline == null || predictableEnds[index] <= index || !target.startsWith(text)) {
                            null
                        } else {
                            val boundary = offsets.binarySearch(text.length, index + 1, predictableEnds[index] + 1)
                            boundary.takeIf { it > index && baseline[it] - baseline[index] > cost - before + 1 }
                        }
                    } ?: return false
                    end = selected
                    predicted = true
                    return true
                }
                val failure = try {
                    if (!predict("start")) manual(intent, ::predict)
                    if (connection.editable.toString() != target.substring(0, offsets[end]) ||
                        session.engine.state.phase != InputPhase.IDLE || session.engine.state.pendingRomaji.isNotEmpty()
                    ) throw IntentFailure("editor_text")
                    null
                } catch (failure: IntentFailure) {
                    // 評価対象外の文節を入力先で補い、既存の確定本文を残して入力を続けます。
                    session.close()
                    drain()
                    connection.finishComposingText()
                    val edited = checkNotNull(connection.editable)
                    val preserved = expected.commonPrefixWith(edited).length
                    edited.replace(preserved, edited.length, expected.drop(preserved) + intent.surface)
                    Selection.setSelection(edited, edited.length)
                    writeFailed = false
                    session = createSession()
                    trace(index, "fallback", "", emptyList(), null, failure.reason)
                    failure.reason
                }
                expected = target.substring(0, offsets[end])
                costs.add(IntentResult(cost - before, failure, predicted))
                // 先頭の文節に実操作を記録し、同じ候補で確定した後続の文節にも採用を記録します。
                repeat(end - index - 1) { costs.add(IntentResult(0, predicted = true)) }
            }
            return ReplayOutcome(costs, connection.editable.toString() == expected)
        } finally {
            session.close()
            drain()
        }
    }
}

internal class SentenceReplay(
    private val context: Context,
    official: File,
    personal: File,
) : AutoCloseable {
    private val base = "optimize-${UUID.randomUUID()}.db"
    private val seededBase = "optimize-${UUID.randomUUID()}.db"
    private val paths = QwertyPaths()

    init {
        val dictionary = SkkDictionaryCodec.parse(official.readBytes(), SkkDictionaryEncoding.AUTO,
            SkkDictionaryImportPolicy.SKIP_KNOWN_UNSUPPORTED)
        require(dictionary.encoding == SkkDictionaryEncoding.EUC_JP) { "EUC-JP の SKK-JISYO.L が必要です" }
        SQLiteDictionaryRepository(context, base).use { repository ->
            repository.importSystem("official-l", "SKK-JISYO.L", dictionary)
        }
        context.getDatabasePath(base).copyTo(context.getDatabasePath(seededBase))
        SQLiteDictionaryRepository(context, seededBase).use { repository ->
            repository.replacePersonal(SkkDictionaryCodec.parse(personal.readBytes(), SkkDictionaryEncoding.UTF8))
        }
    }

    private fun <T> database(scenario: String, block: (DictionaryManager) -> T): T {
        val name = "optimize-${UUID.randomUUID()}.db"
        context.getDatabasePath(if (scenario == "fresh") base else seededBase).copyTo(context.getDatabasePath(name))
        try {
            return SQLiteDictionaryRepository(context, name).use { repository ->
                DictionaryManager(repository, inlineExecutor, inlineExecutor).use { manager ->
                    manager.loadAsync()
                    check(manager.status is DictionaryManagerStatus.Ready)
                    if (scenario == "seeded") seedHistory(manager)
                    block(manager)
                }
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private fun seedHistory(manager: DictionaryManager) {
        val katakanaTerms = listOf("きーぼーど", "めっせーじ", "あぷり", "すまーとふぉん", "だうんろーど",
            "あいこん", "とれーにんぐ", "めーる", "ちゃっと", "ぶらうざー")
        for ((index, reading) in katakanaTerms.withIndex()) {
            repeat(1 + index % 3) {
                manager.recordPredictionHistory(reading, katakana(reading), null, true, true,
                    manager.captureInputWriteContext(), opening = true) { check(it == PersonalWriteResult.Applied) }
            }
        }
        for ((reading, surface) in listOf("じぶん" to "自分", "かのじょ" to "彼女", "こころ" to "心", "なか" to "中")) {
            val candidate = manager.readBlocking { manager.lookup(DictionaryQuery(reading, commonReading = true)) }
                .first { it.text == surface && !it.dateExpression && it.okuriCondition == null }
            val target = PredictionHistoryTarget(reading, candidate.text, candidate.okuriCondition, surface)
            manager.saveConfirmedCandidate(reading, SkkDictionaryCandidate(candidate.text, candidate.annotation,
                candidate.okuriCondition, candidate.annotationIsPersonal), target, true, manager.captureInputWriteContext()) {
                check(it == PersonalWriteResult.Applied)
            }
        }
    }

    private var cachedSentences: List<ReplaySentence>? = null
    private val cachedManual = mutableMapOf<String, Map<String, List<ReplayOutcome>>>()

    fun evaluate(
        sentences: List<ReplaySentence>,
        model: String,
        scenario: String,
        output: File,
        trace: File,
        setLayout: (Boolean) -> Unit = {},
    ) {
        require(scenario in setOf("fresh", "seeded", "learning"))
        val learning = scenario == "learning"
        val unsupported = sentences.map { sentence ->
            !learning && sentence.intents.any { it.reading == "-" }
        }
        val skipped = ReplayOutcome(listOf(IntentResult(0, "unsupported")), verified = false)
        val layouts = listOf("ten", "qwerty")
        if (cachedSentences !== sentences) {
            cachedManual.clear()
            cachedSentences = sentences
        }
        val manual = cachedManual[scenario] ?: layouts.associateWith { layout ->
            database(scenario) { manager ->
                sentences.mapIndexed { index, sentence ->
                    if (unsupported[index]) return@mapIndexed skipped
                    ReplayEditor(context, manager, paths, layout == "qwerty", false, learning) { _, _, _, _, _, _ -> }
                        .run(sentence, null)
                }
            }
        }.also { cachedManual[scenario] = it }
        output.parentFile?.mkdirs()
        trace.parentFile?.mkdirs()
        output.printWriter().use { results ->
            trace.printWriter().use { observed ->
                results.println("model\tdomain\tdoc\tsentence\tlayout\ttotal\tsaved\tstatus")
                observed.println("model\tdomain\tdoc\tsentence\tlayout\tintent\tstep\tphase\ttop4\tselected\tstatus")
                val upper = File(output.parentFile, output.nameWithoutExtension + ".upper.tsv")
                upper.printWriter().use { bounds ->
                    bounds.println("model\tdomain\tdoc\tsentence\tlayout\tmanual\tsaved_upper\tstatus")
                    for (layout in layouts) for ((index, sentence) in sentences.withIndex()) {
                        val key = sentence.key
                        val baseline = manual.getValue(layout)[index]
                        val minimum = sentence.intents.withIndex().count { (index, intent) ->
                            !intent.directHiragana || index == 0 || !sentence.intents[index - 1].directHiragana
                        }
                        val upperSaved = if (baseline.failure == null) baseline.total - minimum else 0
                        bounds.row(listOf(model, key.domain, key.doc, key.sentence, layout, baseline.total,
                            upperSaved, baseline.failure ?: "ok"))
                    }
                }
                val unitsFile = File(output.parentFile, output.nameWithoutExtension + ".units.tsv")
                unitsFile.printWriter().use { units ->
                    units.println("model\tdomain\tdoc\tsentence\tlayout\tintent\tmanual\tactual\tpredicted")
                    for (layout in layouts) {
                        val qwerty = layout == "qwerty"
                        setLayout(qwerty)
                        database(scenario) { manager ->
                            for ((index, sentence) in sentences.withIndex()) {
                                val key = sentence.key
                                val prefix = listOf(model, key.domain, key.doc, key.sentence, layout)
                                val baseline = manual.getValue(layout)[index]
                                if (unsupported[index]) {
                                    results.row(prefix + listOf(0, 0, "unsupported"))
                                    observed.row(prefix + listOf("", "skip", "", "", "", "unsupported"))
                                    continue
                                }
                                val actual = ReplayEditor(context, manager, paths, qwerty, true, learning) {
                                        intent, step, phase, items, selected, status ->
                                    val top4 = items.joinToString("|") {
                                        traceCell(it.committedText).replace("|", "\\|") + ":${it.replaceLength}"
                                    }
                                    observed.row(prefix + listOf(intent + 1, step, phase, top4, selected ?: "", status))
                                }.run(sentence, baseline.costs)
                                val failure = actual.failure ?: baseline.failure
                                val saved = if (failure == null) baseline.total - actual.total else 0
                                results.row(prefix + listOf(actual.total, saved, failure ?: "ok"))
                                if (failure == null) {
                                    actual.costs.forEachIndexed { unit, result ->
                                        units.row(prefix + listOf(unit + 1, baseline.costs[unit].cost, result.cost,
                                            if (result.predicted) 1 else 0))
                                    }
                                }
                            }
                        }
                    }
                    check(!units.checkError()) { "文節ごとの再生結果を保存できません $unitsFile" }
                }
            }
        }
    }

    override fun close() {
        context.deleteDatabase(base)
        context.deleteDatabase(seededBase)
    }
}

private fun PrintWriter.row(cells: List<Any>) = println(cells.joinToString("\t", transform = ::traceCell))
