package se.haya.skk.core.romaji

import java.util.Collections

sealed interface RomanPredictionExpansion {
    data class Complete(val outputs: List<String>) : RomanPredictionExpansion
    data object Indeterminate : RomanPredictionExpansion
}

/** 検証と索引構築を一度だけ終え、複数の入力状態で再利用できるローマ字規則集合です。 */
class RomanRuleSet private constructor(
    private val byInput: Map<String, RomajiRule>,
    private val byPrefix: Map<String, List<RomajiRule>>,
    private val prefixes: Set<String>,
    private val longerPrefixes: Set<String>,
    inputCharacters: Set<Char>,
) {
    val ruleCount: Int get() = byInput.size
    /** zL は標準の矢印規則だけを例外とし、通常の読み・送り開始を保ちます。 */
    val supportsSkkCaseConventions: Boolean = byInput.values.all { rule ->
        rule == RomajiRule("zL", "⇒") ||
            (rule.input.none { it.isUpperCase() } && rule.remaining.none { it.isUpperCase() })
    }

    /** 規則入力に現れる文字です。呼出側から変更できないコピーを公開します。 */
    val inputCharacters: Set<Char> = Collections.unmodifiableSet(LinkedHashSet(inputCharacters))

    fun accepts(character: Char): Boolean = character in inputCharacters

    /** 後続文字にしか現れない記号を、単独入力の句読点処理から奪いません。 */
    fun canStart(character: Char): Boolean = character.toString() in prefixes

    /** 未消化入力を完成へ進める文字を、途中のモード切替より先に判定します。 */
    fun continues(pending: String, text: String): Boolean =
        pending.isNotEmpty() && pending.length + text.length <= MAX_INPUT_LENGTH && pending + text in prefixes

    /** n+l など、後続キーを消費せず次の入力の残余に戻す規則かを返します。 */
    fun retainsFollowingKey(pending: String, text: String): Boolean =
        pending.isNotEmpty() && text.length == 1 &&
            exact(pending + text)?.remaining == text.lowercase()

    /** 予測に使えるかなを、実行時と同じ残余規則から有界に列挙します。 */
    fun possibleOutputs(pending: String, limit: Int = 64): RomanPredictionExpansion =
        possibleOutputs(pending, limit, expandResidual = false)

    /** 直接入力では残余もかなへ進めます。同じ経路で出力を伴う規則と適用後の残余がともに一致したら反復を止めます。 */
    internal fun possibleDirectOutputs(pending: String, limit: Int): RomanPredictionExpansion =
        possibleOutputs(pending, limit, expandResidual = true)

    private class ProductivePredictionPath(
        val input: String,
        val remaining: String,
        val previous: ProductivePredictionPath?,
    ) {
        fun contains(input: String, remaining: String): Boolean {
            var step: ProductivePredictionPath? = this
            while (step != null) {
                if (step.input == input && step.remaining == remaining) return true
                step = step.previous
            }
            return false
        }
    }

    private data class PredictionState(
        val pending: String,
        val output: String = "",
        val path: ProductivePredictionPath? = null,
    )

    private fun possibleOutputs(pending: String, limit: Int, expandResidual: Boolean): RomanPredictionExpansion {
        if (pending.isEmpty() || limit <= 0) return RomanPredictionExpansion.Complete(emptyList())
        val result = linkedSetOf<String>()
        val initial = PredictionState(pending)
        val queue = ArrayDeque<PredictionState>()
        val discovered = linkedSetOf(initial)
        val edges = linkedMapOf<PredictionState, MutableSet<PredictionState>>()
        queue += initial
        fun enqueue(state: PredictionState, target: PredictionState) {
            edges.getOrPut(state) { linkedSetOf() } += target
            if (discovered.add(target)) queue += target
        }
        var work = 0
        while (queue.isNotEmpty()) {
            val state = queue.removeFirst()
            if (expandResidual && result.any { state.output.startsWith(it) }) continue
            val matching = byPrefix[state.pending]
            val fallback = expandResidual && matching == null
            val rules = if (fallback) {
                // 規則の接頭辞にならない残余は、変換器と同じく一致した先頭の規則だけを適用します。
                work += state.pending.length
                if (work > MAX_PREDICTION_WORK) return RomanPredictionExpansion.Indeterminate
                listOfNotNull(longestCompletedPrefix(state.pending))
            } else matching.orEmpty()
            for (rule in rules) {
                if (++work > MAX_PREDICTION_WORK) return RomanPredictionExpansion.Indeterminate
                val output = rule.terminalOutput ?: rule.output
                val remaining = if (fallback) rule.remaining + state.pending.drop(rule.input.length) else rule.remaining
                if (output.isNotEmpty()) {
                    val followsResidual = expandResidual && remaining.isNotEmpty()
                    if (followsResidual && state.path?.contains(rule.input, remaining) == true) continue
                    val completed = state.output + output
                    if (completed.length > MAX_PREDICTION_OUTPUT_CHARS) {
                        return RomanPredictionExpansion.Indeterminate
                    }
                    if (followsResidual) {
                        enqueue(state, PredictionState(
                            remaining, completed, ProductivePredictionPath(rule.input, remaining, state.path),
                        ))
                        continue
                    }
                    if (expandResidual) {
                        if (result.any { completed.startsWith(it) }) continue
                        result.removeAll { it.startsWith(completed) }
                    }
                    if (result.add(completed) && result.size > limit) {
                        return RomanPredictionExpansion.Indeterminate
                    }
                } else if (remaining.isNotEmpty()) {
                    enqueue(state, state.copy(pending = remaining))
                }
            }
        }
        val indegree = discovered.associateWith { 0 }.toMutableMap()
        edges.values.forEach { targets -> targets.forEach { target -> indegree[target] = indegree.getValue(target) + 1 } }
        val acyclic = ArrayDeque(indegree.filterValues { it == 0 }.keys)
        var resolvedStates = 0
        while (acyclic.isNotEmpty()) {
            val state = acyclic.removeFirst()
            resolvedStates++
            edges[state].orEmpty().forEach { target ->
                indegree[target] = indegree.getValue(target) - 1
                if (indegree.getValue(target) == 0) acyclic += target
            }
        }
        if (resolvedStates != discovered.size) return RomanPredictionExpansion.Indeterminate
        return RomanPredictionExpansion.Complete(result.toList())
    }

    internal val maxRewrites: Int get() = ruleCount + 1
    internal fun exact(value: String): RomajiRule? = byInput[value]
    internal fun hasPrefix(value: String): Boolean = value in prefixes
    internal fun hasLongerPrefix(value: String): Boolean = value in longerPrefixes
    internal fun longestCompletedPrefix(value: String): RomajiRule? =
        (minOf(value.length - 1, MAX_INPUT_LENGTH) downTo 1).firstNotNullOfOrNull { length ->
            byInput[value.substring(0, length)]?.takeIf { it.terminalOutput == null }
        }

    companion object {
        const val MAX_RULES = 4_096
        const val MAX_INPUT_LENGTH = 16
        const val MAX_OUTPUT_LENGTH = 64
        const val MAX_TOTAL_UTF16_UNITS = 1_048_576
        const val MAX_PREDICTION_WORK = 50_000
        const val MAX_PREDICTION_OUTPUT_CHARS = 1_024

        /** 標準規則は初回だけコンパイルし、各 Romanizer で共有します。 */
        val standard: RomanRuleSet by lazy {
            compile(StandardRomajiRules.rules)
        }

        fun compile(rules: Collection<RomajiRule>): RomanRuleSet {
            require(rules.isNotEmpty()) { "ローマ字規則は一件以上必要です" }
            require(rules.size <= MAX_RULES) { "ローマ字規則は${MAX_RULES}件までです" }

            val copied = rules.map { it.copy() }
            var totalUnits = 0L
            val byInput = LinkedHashMap<String, RomajiRule>(copied.size)
            copied.forEach { rule ->
                validateRule(rule)
                totalUnits += rule.input.length.toLong() + rule.output.length + rule.remaining.length +
                    (rule.terminalOutput?.length ?: 0)
                require(totalUnits <= MAX_TOTAL_UTF16_UNITS) {
                    "ローマ字規則の文字列合計は$MAX_TOTAL_UTF16_UNITS UTF-16コード単位までです"
                }
                require(byInput.put(rule.input, rule) == null) {
                    "ローマ字規則の入力は重複できません: ${rule.input}"
                }
            }
            validateNoResidualCycle(byInput)

            val prefixes = HashSet<String>()
            val longerPrefixes = HashSet<String>()
            val byPrefix = LinkedHashMap<String, MutableList<RomajiRule>>()
            val inputCharacters = LinkedHashSet<Char>()
            byInput.keys.forEach { input ->
                inputCharacters += input.toList()
                for (length in 1..input.length) {
                    val prefix = input.substring(0, length)
                    prefixes += prefix
                    byPrefix.getOrPut(prefix) { mutableListOf() } += byInput.getValue(input)
                }
                for (length in 1 until input.length) longerPrefixes += input.substring(0, length)
            }
            return RomanRuleSet(
                byInput = Collections.unmodifiableMap(LinkedHashMap(byInput)),
                byPrefix = Collections.unmodifiableMap(byPrefix.mapValues { (_, rules) ->
                    Collections.unmodifiableList(ArrayList(rules))
                }),
                prefixes = Collections.unmodifiableSet(prefixes),
                longerPrefixes = Collections.unmodifiableSet(longerPrefixes),
                inputCharacters = inputCharacters,
            )
        }

        private fun validateRule(rule: RomajiRule) {
            require(rule.input.length in 1..MAX_INPUT_LENGTH && (rule.input.all(::isGraphicalAscii) ||
                rule.input.length >= 2 && rule.input.last() == ' ' && rule.input.dropLast(1).all(::isGraphicalAscii))) {
                "ローマ字規則の入力は${MAX_INPUT_LENGTH}文字以内のASCII図形文字にします（末尾の空白1文字だけ許可）: ${rule.input}"
            }
            require(rule.remaining.length <= MAX_INPUT_LENGTH && rule.remaining.all(::isGraphicalAscii)) {
                "ローマ字規則の残余は${MAX_INPUT_LENGTH}文字以内のASCII図形文字にします: ${rule.input}"
            }
            require(rule.output.length <= MAX_OUTPUT_LENGTH && isValidUtf16(rule.output)) {
                "ローマ字規則の出力が不正または長すぎます: ${rule.input}"
            }
            require(rule.terminalOutput == null ||
                rule.terminalOutput.length <= MAX_OUTPUT_LENGTH && isValidUtf16(rule.terminalOutput)
            ) { "ローマ字規則の終端出力が不正または長すぎます: ${rule.input}" }
            require(rule.output.isNotEmpty() || rule.terminalOutput != null || rule.remaining.isNotEmpty()) {
                "ローマ字規則には出力、終端出力、または残余が必要です: ${rule.input}"
            }
            require(rule.terminalOutput == null || (rule.output.isEmpty() && rule.remaining.isEmpty())) {
                "終端出力を持つローマ字規則は出力と残余を持てません: ${rule.input}"
            }
        }

        /** Kahn 法を使い、4,096 段の入力でも JVM の再帰スタックへ依存しません。 */
        private fun validateNoResidualCycle(byInput: Map<String, RomajiRule>) {
            val inputs = byInput.keys.toList()
            val indices = inputs.withIndex().associate { (index, input) -> input to index }
            val edges = Array(inputs.size) { mutableSetOf<Int>() }
            val indegree = IntArray(inputs.size)
            inputs.forEachIndexed { source, input ->
                val remaining = byInput.getValue(input).remaining
                for (length in 1..minOf(remaining.length, MAX_INPUT_LENGTH)) {
                    val targetInput = remaining.substring(0, length)
                    val target = indices[targetInput] ?: continue
                    if (byInput.getValue(targetInput).terminalOutput != null) continue
                    if (edges[source].add(target)) indegree[target]++
                }
            }
            val queue = ArrayDeque<Int>()
            indegree.forEachIndexed { index, degree -> if (degree == 0) queue.addLast(index) }
            var visited = 0
            while (queue.isNotEmpty()) {
                val source = queue.removeFirst()
                visited++
                edges[source].forEach { target ->
                    indegree[target]--
                    if (indegree[target] == 0) queue.addLast(target)
                }
            }
            require(visited == inputs.size) { "ローマ字規則の残余に循環があります" }
        }

        private fun isGraphicalAscii(character: Char): Boolean = character.code in 0x21..0x7e

        private fun isValidUtf16(value: String): Boolean {
            var index = 0
            while (index < value.length) {
                val character = value[index]
                if (Character.isLowSurrogate(character)) return false
                if (Character.isHighSurrogate(character)) {
                    if (index + 1 >= value.length || !Character.isLowSurrogate(value[index + 1])) return false
                    index++
                }
                index++
            }
            return true
        }
    }
}
