package se.haya.skk.core.numeric

import se.haya.skk.core.BasicSkkDictionary
import se.haya.skk.core.CompletionQuery
import se.haya.skk.core.DictionaryCandidate
import se.haya.skk.core.DictionaryQuery
import se.haya.skk.core.NumericLearningTarget
import se.haya.skk.core.RegistrationPreparation
import se.haya.skk.core.PredictionCandidate
import se.haya.skk.core.PredictionHistoryTarget
import se.haya.skk.core.PredictionCancellation
import se.haya.skk.core.PredictionCancelledException
import se.haya.skk.core.PredictionQuery
import se.haya.skk.core.PredictionSearchFailure
import se.haya.skk.core.PredictionSearchResult
import se.haya.skk.core.rankPredictionCandidates
import se.haya.skk.core.dictionary.DeferredDictionaryReadException
import se.haya.skk.core.dictionary.CandidateSelection
import se.haya.skk.core.dictionary.SelectedCandidateOrigin
import se.haya.skk.core.dictionary.SkkDictionaryCandidate

enum class NumericLookupFailure { EXTRACTION, EXPANSION }

class NumericLookupException(val failure: NumericLookupFailure) : RuntimeException("数値を展開できません")

/** 数値を含む読みだけを正規化キーで検索し、表示候補を安全に展開します。 */
class NumericSkkDictionary(
    private val raw: BasicSkkDictionary,
    private val predictionsIncludeUsage: Boolean = false,
) : BasicSkkDictionary {
    override val conversionScopePublication: Any? get() = raw.conversionScopePublication

    override fun complete(query: CompletionQuery): List<String> = raw.complete(query)

    override fun predictionUsage(target: PredictionHistoryTarget): Long? = raw.predictionUsage(target)

    override fun confirmedEmptyPredictions(queries: List<PredictionQuery>): Set<PredictionQuery> =
        raw.confirmedEmptyPredictions(queries.filter { query ->
            PredictionCancellation.check()
            val extraction = NumericConversion.extract(query.prefix)
            !extraction.isUsable || !extraction.hasNumericSpans
        })

    override fun predict(query: PredictionQuery): PredictionSearchResult {
        PredictionCancellation.check()
        val extraction = try { NumericConversion.extract(query.prefix) } catch (cancelled: PredictionCancelledException) {
            throw cancelled
        } catch (deferred: DeferredDictionaryReadException) {
            throw deferred
        } catch (_: RuntimeException) {
            return PredictionSearchResult.Indeterminate(PredictionSearchFailure.INVALID_INPUT)
        }
        if (!extraction.isUsable || !extraction.hasNumericSpans) {
            val result = raw.predict(query)
            // 使用順を含めて順位付け済みの辞書では、未使用（null）も確定した結果です。
            return if (predictionsIncludeUsage) result else attachUsage(result, query.limit)
        }
        // 数値を含む現在の読みは、通常変換と同じ経路でテンプレートを展開します。
        val expanded = try { lookup(DictionaryQuery(query.prefix, abbrev = query.abbrev, commonReading = query.commonReading)) } catch (cancelled: PredictionCancelledException) {
            throw cancelled
        } catch (deferred: DeferredDictionaryReadException) {
            throw deferred
        } catch (_: RuntimeException) {
            return PredictionSearchResult.Indeterminate(PredictionSearchFailure.UNAVAILABLE)
        }
        val values = expanded.filterNot { it.dateExpression }.mapIndexed { order, candidate ->
            val target = candidate.learningTarget?.let {
                PredictionHistoryTarget(it.query.readingKey, it.templateText, it.okuriCondition, candidate.text)
            } ?: PredictionHistoryTarget(query.prefix, candidate.text, candidate.okuriCondition, candidate.text)
            PredictionCandidate(candidate, candidate.text, target, raw.predictionUsage(target), candidateOrder = order)
        }
        return rankPredictionCandidates(values, query.limit)
    }

    private fun attachUsage(result: PredictionSearchResult, limit: Int): PredictionSearchResult = when (result) {
        is PredictionSearchResult.Ready -> when (val ranked = rankPredictionCandidates(
            result.items.filterNot { it.candidate.dateExpression || it.historyTarget.dateExpression }
                .map { it.copy(lastUsedSequence = if (it.candidate.predictionOnlySource) null else raw.predictionUsage(it.historyTarget)) }, limit)) {
            is PredictionSearchResult.Ready -> ranked.copy(hasMore = ranked.hasMore || result.hasMore)
            else -> ranked
        }
        PredictionSearchResult.ConfirmedEmpty -> result
        is PredictionSearchResult.Indeterminate -> result
    }

    override fun lookup(query: DictionaryQuery): List<DictionaryCandidate> {
        val extraction = extract(query)
        if (!extraction.hasNumericSpans) return raw.lookup(query)
        val normalized = query.copy(readingKey = checkNotNull(extraction.lookupKey))
        val templates = raw.lookup(normalized)
        if (templates.isEmpty()) return emptyList()
        if (templates.size > MAX_TEMPLATES) throw NumericLookupException(NumericLookupFailure.EXPANSION)
        val output = linkedMapOf<Pair<String, Boolean>, DictionaryCandidate>()
        var anySuccess = false
        var total = 0L
        var totalOrigins = 0L
        for (template in templates) {
            PredictionCancellation.check()
            if (template.dateExpression) {
                val identity = template.text to true
                val previous = output[identity]
                if (previous == null) {
                    total += template.text.length
                    if (output.size >= NumericConversion.MAX_VARIANTS || total > NumericConversion.MAX_TOTAL_OUTPUT_CHARS) {
                        throw NumericLookupException(NumericLookupFailure.EXPANSION)
                    }
                    val originCount = template.selection?.origins?.size ?: 0
                    ensureOriginLimit(totalOrigins + originCount)
                    totalOrigins += originCount
                    output[identity] = template.copy(
                        learningTarget = NumericLearningTarget(normalized, template.text, template.annotation,
                            template.okuriCondition, template.annotationIsPersonal, template.entrySection, dateExpression = true),
                        selection = template.selection?.asNumericTemplate(),
                    )
                } else {
                    val previousCount = previous.selection?.origins?.size ?: 0
                    val merged = mergeSelections(previous.selection, template.selection,
                        (MAX_SELECTION_ORIGINS - (totalOrigins - previousCount)).toInt())
                    totalOrigins += (merged?.origins?.size ?: 0) - previousCount
                    ensureOriginLimit(totalOrigins)
                    output[identity] = previous.copy(selection = merged)
                }
                anySuccess = true
                continue
            }
            val expanded = NumericConversion.expand(template.asSkk(), extraction.spans) { number ->
                // #4 の内側候補は表示材料であり、削除対象は外側テンプレートだけです。
                raw.lookup(DictionaryQuery(number)).filterNot { it.dateExpression }.map { it.asSkk() }
            }
            if (expanded.candidates.isEmpty()) continue
            anySuccess = true
            for (value in expanded.candidates) {
                PredictionCancellation.check()
                val identity = value.text to false
                val previous = output[identity]
                if (previous == null) {
                    total += value.text.length
                    if (output.size >= NumericConversion.MAX_VARIANTS ||
                        total > NumericConversion.MAX_TOTAL_OUTPUT_CHARS
                    ) {
                        throw NumericLookupException(NumericLookupFailure.EXPANSION)
                    }
                    val originCount = template.selection?.origins?.size ?: 0
                    ensureOriginLimit(totalOrigins + originCount)
                    val selection = template.selection?.asNumericTemplate()
                    totalOrigins += originCount
                    output[identity] = DictionaryCandidate(
                        value.text,
                        value.annotation,
                        value.okuriCondition,
                        NumericLearningTarget(normalized, template.text, template.annotation, template.okuriCondition, template.annotationIsPersonal, template.entrySection),
                        selection,
                        value.annotationIsPersonal,
                        template.entrySection,
                    )
                } else {
                    val previousCount = previous.selection?.origins?.size ?: 0
                    val otherOrigins = totalOrigins - previousCount
                    val merged = mergeSelections(
                        previous.selection,
                        template.selection,
                        (MAX_SELECTION_ORIGINS - otherOrigins).toInt(),
                    )
                    totalOrigins += (merged?.origins?.size ?: 0) - (previous.selection?.origins?.size ?: 0)
                    ensureOriginLimit(totalOrigins)
                    output[identity] = previous.copy(selection = merged)
                }
            }
        }
        if (!anySuccess || output.isEmpty()) throw NumericLookupException(NumericLookupFailure.EXPANSION)
        return output.values.toList()
    }

    override fun registrationQuery(original: DictionaryQuery): DictionaryQuery {
        val extraction = extract(original)
        return if (extraction.hasNumericSpans) {
            original.copy(readingKey = checkNotNull(extraction.lookupKey))
        } else {
            raw.registrationQuery(original)
        }
    }

    override fun prepareRegistration(original: DictionaryQuery, templateText: String): RegistrationPreparation {
        val extraction = extract(original)
        if (!extraction.hasNumericSpans) return raw.prepareRegistration(original, templateText)
        val expanded = NumericConversion.expand(SkkDictionaryCandidate(templateText), extraction.spans) { number ->
            raw.lookup(DictionaryQuery(number)).filterNot { it.dateExpression }.map { it.asSkk() }
        }
        val committed = expanded.candidates.firstOrNull()?.text
            ?: throw NumericLookupException(NumericLookupFailure.EXPANSION)
        return RegistrationPreparation(committed)
    }

    private fun extract(query: DictionaryQuery) = NumericConversion.extract(query.readingKey).also {
        if (!it.isUsable) throw NumericLookupException(NumericLookupFailure.EXTRACTION)
    }

    private fun DictionaryCandidate.asSkk() = SkkDictionaryCandidate(text, annotation, okuriCondition, annotationIsPersonal, dateExpression)

    private fun CandidateSelection.asNumericTemplate() = CandidateSelection(
        personalGeneration,
        origins,
        numericTemplate = true,
    )

    private fun mergeSelections(
        first: CandidateSelection?,
        second: CandidateSelection?,
        maximumOrigins: Int,
    ): CandidateSelection? {
        if (first == null || second == null) return null
        if (first.personalGeneration != second.personalGeneration) {
            throw NumericLookupException(NumericLookupFailure.EXPANSION)
        }
        val origins = LinkedHashSet(first.origins)
        second.origins.forEach { origin ->
            origins += origin
            if (origins.size > maximumOrigins) {
                throw NumericLookupException(NumericLookupFailure.EXPANSION)
            }
        }
        return CandidateSelection(first.personalGeneration, origins.toList(), numericTemplate = true)
    }

    private fun ensureOriginLimit(totalOrigins: Long) {
        if (totalOrigins > MAX_SELECTION_ORIGINS) {
            throw NumericLookupException(NumericLookupFailure.EXPANSION)
        }
    }

    private companion object {
        const val MAX_TEMPLATES = 1_024
        const val MAX_SELECTION_ORIGINS = 4_096
    }
}
