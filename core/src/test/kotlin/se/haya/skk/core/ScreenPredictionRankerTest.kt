package se.haya.skk.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import se.haya.skk.core.dictionary.CandidateSelection
import se.haya.skk.core.dictionary.SelectedCandidateOrigin
import se.haya.skk.core.romaji.AzikRules
import se.haya.skk.core.romaji.RomanRuleSet
import se.haya.skk.core.romaji.RomajiRule

class ScreenPredictionRankerTest {
    @Test fun `個人履歴のない文脈でも語彙の遷移回数で候補の順位を変更する`() {
        val model = model(
            "L\tあ\t亜\tkanji\t1\t0",
            "L\tあ\t阿\tkanji\t1\t0",
            "T\ta:直前\tあ\t阿\t9",
        )
        val query = ScreenPredictionQuery(ScreenPredictionContext().afterCommit("直前"), "あ")
        assertEquals(listOf("阿", "亜"), model.rank(query).items.map { it.surface })
        val withoutContext = query.copy(options = query.options.copy(context = false))
        assertEquals(listOf("亜", "阿"), model.rank(withoutContext).items.map { it.surface })
    }

    @Test fun `配列を切り替えると同じ読みでも推定キー数に応じて候補順が変わる`() {
        val model = model(
            "L\tあいう\tあいう\thira\t8\t0",
            "L\tあか\t赤\tkanji\t8\t0",
        )
        val dictionary = QueryRecorder(model)
        var qwerty = false
        val engine = BasicSkkEngine(dictionary, RegistrationPolicy(), predictionQwerty = { qwerty })
        engine.dispatch(BasicSkkAction.SetTouchPrediction(true))
        val context = ScreenPredictionContext()
        engine.configureScreenPrediction(context, ScreenPredictionQuery(context, "あ", direct = true))

        fun suggestions() = engine.dispatch(BasicSkkAction.RefreshPrediction).view.prediction!!
            .items.map { it.committedText }

        assertEquals(listOf("赤", "あいう"), suggestions())
        qwerty = true
        assertEquals(listOf("あいう", "赤"), suggestions())
        assertEquals(listOf(false, true), dictionary.queries.map { it.qwerty })
    }

    @Test fun `追記だけが参照する接尾辞の履歴で既存の補完順を変えない`() {
        val model = model(
            "L\tか\t仮\tkanji\t1\t0",
            "L\tか\t加\tkanji\t2\t0",
        )
        val history = listOf(
            PredictionHistoryEntry("か", "仮", lastUsedSequence = 2),
            PredictionHistoryEntry("か", "加", lastUsedSequence = 1),
            PredictionHistoryEntry("べつ", "別", suffix = "か", lastUsedSequence = 100),
        )
        val query = ScreenPredictionQuery(ScreenPredictionContext(), "か", direct = true)
        val expected = listOf("仮", "加")
        assertEquals(expected, model.rank(query, history = history).items.map { it.surface })
        assertEquals(expected,
            model.rankIndexed(query, emptyMap(), HistoryIndex(history).view).items.map { it.surface })
    }

    @Test fun `直接入力の接続候補は完全一致の辞書候補と読みの補完の後に表示する`() {
        val model = model(
            "L\tき\t奇\tkanji\t200\t0",
            "L\tき\t機\tkanji\t300\t0",
            "L\tき\t気\tkanji\t400\t0",
            "L\tました\tました\tchunk\t20\t0",
            "L\tます\tます\tchunk\t20\t0",
            "L\tません\tません\tchunk\t20\t0",
            "T\ts:ができ\tました\tました\t20",
            "T\ts:ができ\tます\tます\t15",
            "T\ts:ができ\tません\tません\t10",
            "T\ts:でき\tました\tました\t8",
            "T\ts:でき\tます\tます\t7",
        )
        val context = ScreenPredictionContext().afterCommit("用意").afterDirectKana("がで")
        val query = ScreenPredictionQuery(context, "き", direct = true)
        val protected = skk("き", "器", used = 1)
        val sources = mapOf("き" to listOf(protected))
        val endings = setOf("ました", "ます", "ません")
        assertEquals(listOf("ができ", "でき", "き"), query.prefixes)
        val ranked = model.rank(query, sources).items
        assertSame(protected, ranked.first().skk)
        assertTrue(ranked.take(4).all { it.replaceLength == 1 })
        assertEquals(endings, ranked.drop(4).map { it.surface }.toSet())
        assertTrue(ranked.drop(4).all { it.replaceLength == 0 })
        val weak = model.rank(query.copy(context = ScreenPredictionContext().afterDirectKana("で")), sources).items
        assertTrue(weak.take(4).none { it.replaceLength == 0 })
        assertEquals(listOf("ました"), weak.drop(4).filter { it.replaceLength == 0 }.map { it.surface })
        val partial = query.copy(context = context.afterDirectKana("き"), typed = "ま")
        val completions = model.rank(partial).items
        assertEquals(endings, completions.map { it.surface }.toSet())
        assertTrue(completions.all { it.replaceLength == 1 })

        val options = query.options
        for (off in listOf(options.copy(direct = false), options.copy(vocabulary = false),
            options.copy(context = false), options.copy(continuation = false), PredictionOptions.TRADITIONAL)) {
            assertTrue(model.rank(query.copy(options = off), sources).items.none { it.surface in endings })
        }
        val pending = query.copy(typed = "k", alternativePrefixes = listOf("き"))
        assertTrue(model.rank(pending, sources).items.none { it.surface in endings })
    }

    @Test fun `2文字の接続候補は回数と割合の両方を満たし3文字では回数を満たせば表示する`() {
        val model = model(
            "L\tか\t蚊\tkanji\t1\t0",
            "L\tました\tました\tchunk\t20\t0",
            "T\ts:ができ\tか\t蚊\t1000",
            "T\ts:ができ\tました\tました\t2",
            "T\ts:でき\tか\t蚊\t793",
            "T\ts:でき\tました\tました\t8",
            "T\ts:みた\tか\t蚊\t792",
            "T\ts:みた\tました\tました\t8",
        )
        fun continuations(before: String, typed: String) = model.rank(
            ScreenPredictionQuery(ScreenPredictionContext().afterDirectKana(before), typed, direct = true),
        ).items.filter { it.replaceLength == 0 }.map { it.surface }

        assertEquals(listOf("ました"), continuations("がで", "き"))
        assertTrue(continuations("で", "き").isEmpty())
        assertEquals(listOf("ました"), continuations("み", "た"))
    }

    @Test fun `同梱モデルは直接入力のできからできますとできましたを補完する`() {
        val context = ScreenPredictionContext().afterDirectKana("で")
        for (qwerty in listOf(false, true)) {
            val query = ScreenPredictionQuery(context, "き", direct = true, qwerty = qwerty)
            val results = asset.rank(query).items
            assertEquals("できます", results.first().surface)
            assertEquals(2, results.first().replaceLength)
            assertEquals(2, results.single { it.surface == "できました" }.replaceLength)
        }
    }

    @Test fun `接続候補と補完で確定本文が重複する場合は長い読みの候補を残す`() {
        val model = model(
            "L\tしました\tしました\tchunk\t20\t0",
            "L\tました\tました\tchunk\t20\t0",
            "T\ts:い\tました\tました\t1",
            "T\ts:にし\tました\tました\t25",
            "T\ts:にま\tました\tました\t25",
        )
        val context = ScreenPredictionContext().afterCommit("に")
        val query = ScreenPredictionQuery(context, "し", direct = true)
        val source = skk("しました", "しました")
        val result = model.rank(query, mapOf("し" to listOf(source))).items.single()
        assertEquals("しました", result.surface)
        assertEquals(1, result.replaceLength)
        assertSame(source, result.skk)
        // 同じ表示文字列で確定後の本文が異なる場合も、読みの補完を残します。
        assertEquals(1, model.rank(query.copy(typed = "ま")).items.single().replaceLength)
        assertTrue(model.rank(query.copy(typed = "い")).items.isEmpty())
    }

    @Test fun `直接入力の未消化ローマ字は確定済みのかなで絞り込む`() {
        val model = model(
            "L\tあかい\t赤い\tkanji\t1\t0",
            "L\tあきる\t飽きる\tkanji\t1\t0",
            "L\tあさ\t朝\tkanji\t100\t100",
            "L\tあっけ\t呆気\tkanji\t1\t0",
            "L\tあっち\tあっち\thira\t100\t100",
            "L\tかき\t柿\tkanji\t100\t100",
        )
        val dictionary = QueryRecorder(model)
        val engine = BasicSkkEngine(dictionary, RegistrationPolicy()).also {
            it.dispatch(BasicSkkAction.SetTouchPrediction(true))
        }
        assertEquals("あ", engine.dispatch(BasicSkkAction.Text("a")).commit)
        val context = ScreenPredictionContext(sentenceOpening = true).afterDirectKana("あ")
        engine.dispatch(BasicSkkAction.Text("k"))
        engine.configureScreenPrediction(context, ScreenPredictionQuery(context, direct = true))
        val prediction = engine.dispatch(BasicSkkAction.RefreshPrediction).view.prediction!!
        assertEquals(PredictionPhase.DIRECT, prediction.phase)
        assertEquals(setOf("赤い", "飽きる", "呆気"), prediction.items.map { it.committedText }.toSet())
        assertTrue(prediction.items.all { it.replaceLength == 1 })
        assertTrue(dictionary.queries.single().prefixes.all { it.startsWith("あ") })
        assertNull(dictionary.lastZeroKind)

        engine.dispatch(BasicSkkAction.Text("k")).also { assertEquals("っ", it.commit) }
        val doubled = context.afterDirectKana("っ")
        engine.configureScreenPrediction(doubled, ScreenPredictionQuery(doubled, direct = true))
        val next = engine.dispatch(BasicSkkAction.RefreshPrediction).view.prediction!!
        assertEquals("呆気", next.items.single().committedText)
        assertEquals(2, next.items.single().replaceLength)
        assertEquals("呆気", engine.dispatch(BasicSkkAction.CommitPrediction(expectedView = next)).commit)
        assertEquals("", engine.state.pendingRomaji)
        assertEquals("あ", engine.dispatch(BasicSkkAction.Text("a")).commit)
    }

    @Test fun `語頭の未消化ローマ字は規則集合に応じて置換長ゼロで予測する`() {
        val model = model(
            "L\tきょう\t今日\tkanji\t1\t0",
            "L\tなつ\t夏\tkanji\t1\t0",
            "L\tん\tん\thira\t1\t0",
        )
        val custom = RomanRuleSet.compile(listOf(RomajiRule("qa", "な")))
        val cases = listOf(
            Triple(RomanRuleSet.standard, "ky", setOf("今日")),
            Triple(RomanRuleSet.standard, "n", setOf("夏", "ん")),
            Triple(AzikRules.ruleSet, "kg", setOf("今日")),
            Triple(custom, "q", setOf("夏")),
        )
        for ((rules, pending, expected) in cases) {
            val dictionary = QueryRecorder(model)
            val engine = BasicSkkEngine(dictionary, RegistrationPolicy(), romanRuleSet = rules).also {
                it.dispatch(BasicSkkAction.SetTouchPrediction(true))
            }
            val context = ScreenPredictionContext(sentenceOpening = true)
            engine.configureScreenPrediction(context, ScreenPredictionQuery(context, direct = true))
            assertNull(engine.dispatch(BasicSkkAction.RefreshPrediction).view.prediction)
            assertTrue(dictionary.queries.isEmpty())
            val prediction = engine.dispatch(BasicSkkAction.Text(pending, interpretCommands = false)).view.prediction!!
            assertEquals(pending, engine.state.pendingRomaji)
            assertEquals(expected, prediction.items.map { it.committedText }.toSet())
            assertTrue(prediction.items.all { it.replaceLength == 0 })
            assertNull(dictionary.lastZeroKind)
        }
    }

    @Test fun `未消化ローマ字の検索上限では長い接尾辞を優先し濁点ごと置換する`() {
        val context = ScreenPredictionContext().afterDirectKana("あいうえｶﾞ")
        val outputs = ('あ'..'そ').map(Char::toString)
        val query = ScreenPredictionQuery(context, "k", direct = true, alternativePrefixes = outputs)
        val views = query.views()
        assertEquals(PredictionQuery.MAX_PREFIXES, views.size)
        assertEquals(outputs.map { "あいうえが" + it }, views.take(outputs.size).map { it.prefix })
        assertTrue(views.take(outputs.size).all { it.replaceLength == 6 })
        assertTrue(views.last().replaceLength < 6)
        assertTrue(views.all { it.replaceLength >= 2 })
        assertTrue(views.zipWithNext().all { (left, right) -> left.replaceLength >= right.replaceLength })
    }

    private class QueryRecorder(private val model: ScreenPredictionRanker) : BasicSkkDictionary {
        val queries = mutableListOf<ScreenPredictionQuery>()
        var lastZeroKind: ScreenPredictionZeroKind? = null
            private set

        override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()

        override fun predict(query: PredictionQuery): PredictionSearchResult {
            val screen = checkNotNull(query.screen)
            queries += screen
            val ranked = model.rank(screen)
            lastZeroKind = ranked.zeroKind
            if (ranked.items.isEmpty()) return PredictionSearchResult.ConfirmedEmpty
            return PredictionSearchResult.Ready(ranked.items.map {
                PredictionCandidate(DictionaryCandidate(it.surface), it.surface,
                    PredictionHistoryTarget(it.reading, it.surface, null, it.surface), replaceLength = it.replaceLength)
            }, ranked.hasMore)
        }
    }

    @Test
    fun `同梱モデルは文脈と文の区切りに応じて候補順を変える`() {
        val flower = ScreenPredictionContext().afterCommit("花")
        val context = asset.rank(ScreenPredictionQuery(flower))
        assertEquals(listOf("の", "を", "が", "は"), context.page(0, 4).map { it.surface })
        assertEquals(ScreenPredictionZeroKind.CONTEXT, context.zeroKind)
        val prefix = asset.rank(ScreenPredictionQuery(flower, "の"))
        assertEquals(listOf("の", "のです", "のお", "のか"), prefix.page(0, 4).map { it.surface })
        assertNull(prefix.zeroKind)
        assertEquals(ScreenPredictionZeroKind.OPENING, asset.rank(ScreenPredictionQuery(ScreenPredictionContext())).zeroKind)

        val first = flower.afterCommit("。").afterCommit("」")
        val second = ScreenPredictionContext().afterCommit("私").afterCommit("？")
        assertNull(first.previousWord)
        val opening = asset.rank(ScreenPredictionQuery(first))
        assertEquals(opening.items, asset.rank(ScreenPredictionQuery(second)).items)
        assertEquals(listOf("「", "と", "が", "その"), opening.page(0, 4).map { it.surface })
        assertEquals(ScreenPredictionZeroKind.SENTENCE_OPENING, opening.zeroKind)
        assertEquals("、", asset.rank(ScreenPredictionQuery(flower.afterCommit("時"))).items.first().surface)
        assertTrue(asset.rank(ScreenPredictionQuery(first, "ところ")).items.any { it.surface == "ところで" })
    }

    @Test
    fun directSuffixesUseTheTextBeforeTheReplacementAndKeepLongerReadings() {
        val context = ScreenPredictionContext().afterCommit("名前").afterDirectKana("へこんにち")
        val query = ScreenPredictionQuery(context, "は", direct = true)
        assertEquals(listOf("へこんにちは", "んにちは", "にちは", "ちは", "は"), query.prefixes)
        val model = model(
            "L\tちは\t千葉\tkanji\t0\t0",
            "L\tは\tは\tparticle\t18\t0",
            "L\tへこんにちは\tへ今日は\tkanji\t0\t0",
            "T\ta:名前\tへこんにちは\tへ今日は\t10",
            "T\ts:んに\tちは\t千葉\t40",
        )
        val result = model.rank(query).items
        assertEquals(listOf("へ今日は", "千葉"), result.map { it.surface })
        assertEquals(listOf(6, 2), result.map { it.replaceLength })
        val chosen = result[1]
        val withLatest = context.afterDirectKana("は")
        assertEquals("名前", withLatest.previousWord(result.first().replaceLength))
        assertNull(withLatest.previousWord(chosen.replaceLength))
        val selected = withLatest.afterCommit(chosen.surface, chosen.replaceLength)
        assertEquals(listOf("a:千葉", "s:葉", "s:千葉", "s:に千葉"), selected.contextKeys())

        val longer = "よろしくおねがいしま".fold(ScreenPredictionContext()) { state, kana ->
            state.afterDirectKana(kana.toString())
        }
        val shipped = asset.rank(ScreenPredictionQuery(longer, "す", direct = true))
        val item = shipped.items.single { it.surface == "よろしくお願いします" }
        assertEquals("よろしくおねがいします".length, item.replaceLength)
        assertEquals(item, shipped.items.first())
    }

    @Test
    fun learnedAndRegisteredKanjiStayAtOrAboveTheirSkkPositionsAndKeepProvenance() {
        val model = model(
            "L\tか\tか\tparticle\t999\t0",
            "L\tか\t仮\tkanji\t999\t0",
            "L\tか\t佳\tkanji\t0\t0",
        )
        val first = skk("か", "佳", registration = true)
        val second = skk("か", "華", used = 2)
        val fourth = skk("か", "可", used = 1)
        val skk = listOf(first, second, skk("か", "仮"), fourth, skk("か", "嘉", used = 1))
        val query = ScreenPredictionQuery(ScreenPredictionContext(), "か")
        val sources = mapOf("か" to skk)
        val result = model.rankIndexed(query, sources, HistoryIndex(emptyList()).view)
        assertEquals(model.rank(query, sources).items, result.items)
        assertSame(first, result.items.first().skk)
        assertSame(second, result.items[1].skk)
        assertTrue(result.items.indexOfFirst { it.skk === fourth } <= 3)
        assertEquals(1, result.items.count { it.surface == "佳" })
        assertEquals(1, result.items.count { it.surface == "仮" })
        assertSame(skk[2], result.items.single { it.surface == "仮" }.skk)
    }

    @Test
    fun directDeduplicationAndSkkProtectionKeepTheLongerReplacement() {
        val model = model(
            "L\tちは\t千葉\tkanji\t1\t0",
            "L\tは\t花\tkanji\t1000\t0",
        )
        val context = ScreenPredictionContext().afterDirectKana("ち")
        val query = ScreenPredictionQuery(context, "は", direct = true)
        val shorter = skk("は", "千葉", registration = true)
        val protected = skk("は", "羽", used = 2)
        val shortOnly = mapOf("は" to listOf(shorter, protected))
        val result = model.rank(query, shortOnly)
        assertEquals(listOf("千葉", "羽", "花"), result.items.map { it.surface })
        assertEquals(2, result.items.first().replaceLength)
        assertNull(result.items.first().skk)
        assertSame(protected, result.items[1].skk)

        val sameLength = skk("ちは", "千葉")
        val withProvenance = model.rank(query, shortOnly + ("ちは" to listOf(sameLength)))
        assertSame(sameLength, withProvenance.items.first().skk)
        assertEquals(2, withProvenance.items.first().replaceLength)
    }

    @Test
    fun halfwidthVoicedKanaKeepBothRawUnitsAndDoNotProduceOrphanSuffixes() {
        val model = model("L\tが\t賀\tkanji\t1\t0")
        val context = ScreenPredictionContext().afterDirectKana("ｲｳｴｶ")
        val separatelyTyped = ScreenPredictionQuery(context, "ﾞ", direct = true)
        assertEquals(listOf("いうえが", "うえが", "えが", "が"), separatelyTyped.prefixes)
        val result = model.rank(separatelyTyped).items.single()
        assertEquals("賀", result.surface)
        assertEquals(2, result.replaceLength)

        val together = ScreenPredictionQuery(ScreenPredictionContext(), "ｶﾞ", direct = true)
        assertEquals(listOf("が"), together.prefixes)
        assertEquals(result, model.rank(together).items.single())
        assertTrue(ScreenPredictionQuery(ScreenPredictionContext(), "ﾞ", direct = true).prefixes.isEmpty())
        assertEquals(listOf("Ａぱ"), ScreenPredictionQuery(ScreenPredictionContext(), "Ａﾊﾟ", direct = true).prefixes)
    }

    @Test
    fun historyGeneratesRetainedSinglesButNotPairOnlyOrTemplateTerms() {
        val model = model(
            "L\tあ\tあ\thira\t2\t0",
            "L\tあ\t亜\tkanji\t1000\t0",
            "L\tあ\t阿\tkanji\t1\t0",
        )
        val history = listOf(
            PredictionHistoryEntry("あ", "あ", count = 3, lastUsedSequence = 2),
            PredictionHistoryEntry("あ", "あ", previousWord = "名", count = 1000, lastUsedSequence = 4),
            PredictionHistoryEntry("あ", "あ", previousWord = "前文", count = 1, lastUsedSequence = 2),
            PredictionHistoryEntry("あと", "アト", lastUsedSequence = 3, katakana = true),
            PredictionHistoryEntry("あお", "アオ", previousWord = "名", count = 1000, lastUsedSequence = 4),
            PredictionHistoryEntry("あさ", "朝", count = 1000, lastUsedSequence = 4),
            PredictionHistoryEntry("あがr", "上がる", count = 9999),
            PredictionHistoryEntry("あどれす#", "住所#0", count = 9999),
            PredictionHistoryEntry("あす", "(skk-current-date)", count = 9999),
        )
        val context = ScreenPredictionContext().afterCommit("名")
        val index = HistoryIndex(history)
        val scored = model.rankIndexed(ScreenPredictionQuery(context, "あ"), emptyMap(), index.view)
        assertEquals(listOf("朝", "あ", "アト", "亜", "阿"), scored.items.map { it.surface })
        val exact = model.rankIndexed(ScreenPredictionQuery(context, "あと"), emptyMap(), index.view)
        assertEquals(listOf("アト"), exact.items.map { it.surface })
        val zero = model.rankIndexed(ScreenPredictionQuery(context), emptyMap(), index.view)
        assertFalse(zero.items.any { it.surface == "アト" })
        assertFalse(zero.items.any { it.surface == "アオ" })
        assertTrue(zero.items.any { it.surface == "朝" })
    }

    @Test
    fun `記録を無効にしても読みの範囲外を含む履歴の頻度で順位を補正する`() {
        val model = model(
            "L\tあ\t亜\tkanji\t9\t0",
            "L\tあ\t阿\tkanji\t1\t0",
            "L\tい\t位\tkanji\t20\t0",
        )
        val query = ScreenPredictionQuery(ScreenPredictionContext(), "あ",
            options = PredictionOptions.EXTENDED.copy(learning = false))
        val history = listOf(
            PredictionHistoryEntry("あ", "亜", count = 1, lastUsedSequence = 1),
            PredictionHistoryEntry("あ", "阿", count = 2, lastUsedSequence = 1),
        )
        assertEquals(listOf("亜", "阿"), model.rank(query).items.map { it.surface })
        // 語彙全体の事前分布では、同じ読みの候補より個人の使用回数が順位に強く効きます。
        assertEquals(listOf("阿", "亜"), model.rank(query, history = history).items.map { it.surface })
    }

    @Test
    fun `記録を無効にしても文頭と直前の語と接尾辞の履歴を文脈設定に従って使う`() {
        val model = model(
            "L\tあ\t亜\tkanji\t2\t40",
            "L\tあ\t阿\tkanji\t1\t1",
        )
        val previous = ScreenPredictionContext().afterCommit("前の語")
        val options = PredictionOptions.EXTENDED.copy(learning = false)
        val opening = ScreenPredictionQuery(previous.afterCommit("。"), options = options)
        val continuation = ScreenPredictionQuery(previous, options = options)
        val openingHistory = PredictionHistoryEntry("あ", "阿", count = 99, opening = true)
        val pairHistory = PredictionHistoryEntry("あ", "阿", previousWord = "前の語", count = 99)
        val suffixHistory = PredictionHistoryEntry("あ", "阿", count = 99, suffix = "前の語")

        assertEquals("亜", model.rank(opening, history = listOf(pairHistory, suffixHistory)).items.first().surface)
        assertEquals("阿", model.rank(opening, history = listOf(openingHistory)).items.first().surface)
        assertEquals("亜", model.rank(continuation, history = listOf(openingHistory)).items.first().surface)
        assertEquals("阿", model.rank(continuation, history = listOf(openingHistory, pairHistory)).items.first().surface)
        assertEquals("阿", model.rank(continuation, history = listOf(openingHistory, suffixHistory)).items.first().surface)
        assertEquals("阿", model.rank(continuation, history = listOf(pairHistory, suffixHistory)).items.first().surface)
        val withoutContext = continuation.copy(options = continuation.options.copy(context = false))
        assertEquals("亜", model.rank(withoutContext, history = listOf(pairHistory, suffixHistory)).items.first().surface)
    }

    @Test
    fun `既存の予測履歴は記録を無効にしても参照しカタカナは個別に切り替える`() {
        val model = model("L\tあ\t亜\tkanji\t10\t0")
        val query = ScreenPredictionQuery(ScreenPredictionContext(), "あ")
        val history = listOf(
            PredictionHistoryEntry("あさ", "朝", count = 1000),
            PredictionHistoryEntry("あと", "アト", count = 1000, katakana = true),
        )
        val ordinary = skk("あ", "阿")
        val sources = mapOf("あ" to listOf(ordinary))
        fun surfaces(options: PredictionOptions) = model.rank(query.copy(options = options), sources, history)
            .items.map { it.surface }.toSet()

        assertEquals(setOf("阿"), surfaces(PredictionOptions.TRADITIONAL))
        assertEquals(setOf("阿", "朝"), surfaces(PredictionOptions(learning = true)))
        assertEquals(setOf("阿", "朝", "アト"), surfaces(PredictionOptions(katakana = true)))
        assertEquals(setOf("阿", "朝", "亜"), surfaces(PredictionOptions(vocabulary = true)))
    }

    @Test
    fun followsSupplementaryCodePointSuffixesAndUsesOnlyTheStrongestSuffixSignal() {
        val model = model(
            "L\tあ\t亜\tkanji\t100\t0",
            "L\tい\t位\tkanji\t4\t0",
            "L\tう\t雨\tkanji\t100\t0",
            "T\ta:𠮷\tあ\t亜\t3",
            "T\ta:𠮷\tい\t位\t3",
            "T\ta:𠮷\tう\t雨\t15",
            "T\ts:た𠮷\tい\t位\t31",
            "T\ts:𠮷\tい\t位\t7",
        )
        val context = ScreenPredictionContext().afterCommit("た").afterCommit("𠮷")
        assertEquals(listOf("a:𠮷", "s:𠮷", "s:た𠮷"), context.contextKeys())
        val result = model.rank(ScreenPredictionQuery(context))
        // 強い接尾辞だけを使うと中間になり、接尾辞を合算すると先頭になります。
        assertEquals(listOf("雨", "位", "亜"), result.items.map { it.surface })
    }

    @Test
    fun resultPagesAreStableBoundedAndImmutable() {
        val query = ScreenPredictionQuery(ScreenPredictionContext(), "か")
        val result = asset.rank(query)
        assertEquals(PredictionQuery.MAX_RESULTS, result.items.size)
        assertTrue(result.hasMore)
        assertEquals(result.items.size, result.items.distinctBy { it.surface }.size)
        assertEquals(result.items, (0 until result.items.size step 4).flatMap { result.page(it, 4) })
        assertEquals(result.items, asset.rank(query).items)
        assertThrows(UnsupportedOperationException::class.java) {
            (result.page(0, 4) as MutableList).clear()
        }
        assertTrue(result.page(result.items.size, Int.MAX_VALUE).isEmpty())
    }

    @Test
    fun cancellationPropagatesAndOversizedInputDoesNotSearch() {
        assertThrows(PredictionCancelledException::class.java) {
            val cancellation = PredictionCancellation()
            cancellation.run {
                cancellation.cancel()
                asset.rank(ScreenPredictionQuery(ScreenPredictionContext()))
            }
        }
        val oversized = "あ".repeat(PredictionHistoryEntry.MAX_WORD_CHARS + 1)
        val query = ScreenPredictionQuery(ScreenPredictionContext(), oversized)
        assertTrue(query.prefixes.isEmpty())
        assertTrue(asset.rank(query).items.isEmpty())
    }

    @Test
    fun `履歴差分を繰り返し反映しても全件からの再構築と同じ候補を返す`() {
        val model = model(
            "L\tあ\tあ\thira\t2\t1",
            "L\tあ\t亜\tkanji\t12\t3",
            "L\tあが\t吾賀\tkanji\t1\t0",
            "T\ta:𠮷\tあ\t亜\t4",
            "T\ts:が𠮷\tあ\t亜\t6",
        )
        val templates = listOf(
            PredictionHistoryEntry("あ", "亜"),
            PredictionHistoryEntry("あ", "亜", previousWord = "𠮷"),
            PredictionHistoryEntry("あ", "亜", suffix = "が𠮷"),
            PredictionHistoryEntry("あ", "亜", opening = true),
            PredictionHistoryEntry("あ", "ア"),
            PredictionHistoryEntry("あが", "吾賀"),
            PredictionHistoryEntry("あが", "吾賀", suffix = "𠮷"),
            PredictionHistoryEntry("あがr", "上がる"),
            PredictionHistoryEntry("あと", "アト", katakana = true),
            PredictionHistoryEntry("あす", "(skk-current-date)"),
            PredictionHistoryEntry("あどれす#", "住所"),
            PredictionHistoryEntry("あどれす", "住所#0"),
            PredictionHistoryEntry("あお", "空 白"),
        )
        val rows = templates.withIndex().associate { (id, row) -> id to row }.toMutableMap()
        val index = HistoryIndex(rows.values.toList())
        val random = Random(61)
        val context = ScreenPredictionContext().afterCommit("が").afterCommit("𠮷")
        val sources = mapOf("あ" to listOf(skk("あ", "登録", registration = true), skk("あ", "亜", used = 3)))
        val queries = listOf(
            ScreenPredictionQuery(context, "あ"),
            ScreenPredictionQuery(context, "あ", direct = true),
            ScreenPredictionQuery(context),
            ScreenPredictionQuery(context.afterCommit("。")),
            ScreenPredictionQuery(context.afterDirectKana("あ"), "k", direct = true, alternativePrefixes = listOf("が")),
            ScreenPredictionQuery(ScreenPredictionContext(), "あと"),
        )
        val options = listOf(
            PredictionOptions.EXTENDED,
            PredictionOptions.EXTENDED.copy(katakana = false),
            PredictionOptions.EXTENDED.copy(context = false, learning = false),
            PredictionOptions.EXTENDED.copy(vocabulary = false, learning = false),
            PredictionOptions.TRADITIONAL,
        )
        repeat(80) {
            val removals = rows.keys.shuffled(random).take(random.nextInt(3)).mapNotNull(rows::remove)
            val upserts = templates.indices.shuffled(random).take(random.nextInt(4)).map { id ->
                val template = templates[id]
                val row = template.copy(
                    lastUsedSequence = random.nextLong(8),
                    count = if (random.nextBoolean()) Int.MAX_VALUE else random.nextInt(1, 20),
                    katakana = template.katakana || id == 4 && random.nextBoolean(),
                )
                rows[id] = row
                row
            }
            assertTrue(index.applyDelta(upserts, removals))
            val history = rows.values.toList()
            val rebuilt = HistoryIndex(history).view
            for (query in queries) for (mode in options) {
                val configured = query.copy(options = mode)
                val expected = model.rank(configured, sources, history)
                for (view in listOf(index.view, rebuilt)) {
                    val actual = model.rankIndexed(configured, sources, view)
                    assertEquals(expected.items, actual.items)
                    assertEquals(expected.zeroKind, actual.zeroKind)
                    assertEquals(expected.hasMore, actual.hasMore)
                }
            }
        }
    }

    @Test
    fun `使用時点の同順位を保ち削除後も Unicode 順でページを返す`() {
        val model = model("L\tあ\t亜\tkanji\t1\t0")
        val latest = PredictionHistoryEntry("あ", "甲", lastUsedSequence = Long.MAX_VALUE)
        val tied = latest.copy(surface = "乙")
        val rows = List(PredictionQuery.MAX_RESULTS + 1) { i ->
            PredictionHistoryEntry("あ", String(Character.toChars(0x20000 + i)))
        } + PredictionHistoryEntry("あ", "豈") + latest + tied
        val index = HistoryIndex(rows)
        val options = PredictionOptions(learning = true)
        val query = ScreenPredictionQuery(ScreenPredictionContext(), "あ", options = options)
        assertEquals(Long.MAX_VALUE, index.view.clock(false, false, emptySet()))
        assertTrue(index.applyDelta(emptyList(), listOf(latest)))
        assertEquals(Long.MAX_VALUE, index.view.clock(false, false, emptySet()))
        assertFalse(index.applyDelta(listOf(tied.copy(count = 9)), listOf(latest)))
        assertEquals(tied, index.view.frequency(false)[HistoryTerm("あ", "乙")])
        assertTrue(index.applyDelta(emptyList(), listOf(tied)))
        assertEquals(0L, index.view.clock(false, false, emptySet()))
        val result = model.rankIndexed(query, emptyMap(), index.view)
        assertTrue(result.hasMore)
        assertEquals("豈", result.items.first().surface)
        assertEquals(model.rank(query, history = rows.dropLast(2)).items,
            (result.items.indices step 4).flatMap { result.page(it, 4) })
    }

    private fun skk(reading: String, text: String, registration: Boolean = false, used: Long? = null): PredictionCandidate {
        val selection = if (registration) CandidateSelection(
            1,
            listOf(SelectedCandidateOrigin("user", 1, true, reading, text, null)),
        ) else null
        return PredictionCandidate(
            DictionaryCandidate(text, selection = selection),
            text,
            PredictionHistoryTarget(reading, text, null, text),
            used,
        )
    }

    private fun model(vararg rows: String): ScreenPredictionRanker {
        val compressed = ByteArrayOutputStream()
        GZIPOutputStream(compressed).bufferedWriter(Charsets.UTF_8).use { sink ->
            sink.appendLine("screen-prediction\t1")
            rows.forEach { sink.appendLine(it) }
        }
        return ScreenPredictionRanker.read(ByteArrayInputStream(compressed.toByteArray()))
    }

    companion object {
        private val asset by lazy(ScreenPredictionRanker::load)
    }
}
