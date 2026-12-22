package se.haya.skk.core.romaji

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RomanizerTest {
    @Test
    fun `K01 kana と kitte を変換する`() {
        val romanizer = Romanizer()

        assertEquals("かな", romanizer.feed("kana"))
        assertEquals("", romanizer.pending)
        assertEquals("きって", romanizer.feed("kitte"))
        assertEquals("", romanizer.pending)
    }

    @Test
    fun `K01 n の終端と未消化文字の削除を扱う`() {
        val romanizer = Romanizer()

        assertEquals("", romanizer.feed("n"))
        assertEquals("n", romanizer.pending)
        assertEquals("ん", romanizer.finish())
        assertEquals("", romanizer.feed("k"))
        assertTrue(romanizer.backspacePending())
        assertEquals("", romanizer.pending)
        assertFalse(romanizer.backspacePending())
    }

    @Test
    fun `終端は n だけをんにし未完成の k と ky を破棄する`() {
        val romanizer = Romanizer()

        romanizer.feed("k")
        assertEquals("", romanizer.finish())
        romanizer.feed("ky")
        assertEquals("", romanizer.finish())
    }

    @Test
    fun `撥音は子音の前で確定し次のかなを処理する`() {
        val romanizer = Romanizer()

        assertEquals("んば", romanizer.feed("nba"))
        assertEquals("", romanizer.pending)
    }

    @Test
    fun `規則にない接続は古い接頭辞を捨てて現在の文字から再開する`() {
        val romanizer = Romanizer()

        assertEquals("", romanizer.feed("zc"))
        assertEquals("c", romanizer.pending)

        romanizer.reset()
        assertEquals("", romanizer.feed("k"))
        assertEquals("", romanizer.feed("y"))
        assertEquals("ky", romanizer.pending)
        assertEquals("", romanizer.feed("t"))
        assertEquals("t", romanizer.pending)
        assertEquals("た", romanizer.feed("a"))
        assertEquals("", romanizer.pending)

        assertEquals("", romanizer.feed("s"))
        assertEquals("", romanizer.feed("h"))
        assertEquals("sh", romanizer.pending)
        assertEquals("", romanizer.feed("k"))
        assertEquals("k", romanizer.pending)
        assertEquals("か", romanizer.feed("a"))
        assertEquals("", romanizer.pending)
    }

    @Test
    fun `基本行と濁音半濁音と拗音小書きを変換する`() {
        val romanizer = Romanizer()

        assertEquals("あいうえおかきくけこさしすせそたちつてとなにぬねのはひふへほまみむめもやゆよらりるれろわを", romanizer.feed("aiueokakikukekosashisusesotachitsutetonaninuneno hahifuhehomamimumemoyayuyorarirurerowawo".replace(" ", "")))
        assertEquals("がぎぐげござじずぜぞだぢづでどばびぶべぼぱぴぷぺぽ", romanizer.feed("gagigugegozajizuzezodadidudedo babibubebopapipupepo".replace(" ", "")))
        assertEquals("じゃじじゅじぇじょ", romanizer.feed("jajijujejo"))
        assertEquals("きゃしゅちょにゃひゅみょりゃぎゅじゃびょぴゃぢゅ", romanizer.feed("kyashuchonyahyumyoryagyujabyopyadyu"))
        assertEquals("ぁぃぅぇぉゃゅょっ", romanizer.feed("xaxixuxexoxyaxyuxyoxtsu"))
    }

    @Test
    fun `DDSKK 標準規則の xtu と xtsu を小さいつへ変換する`() {
        val romanizer = Romanizer()

        assertEquals("っっ", romanizer.feed("xtuxtsu"))
        assertEquals("ッ", KanaTransforms.hiraganaToKatakana(Romanizer().feed("xtu")))
    }

    @Test
    fun `標準の拡張かなと長音濁点記号を変換する`() {
        // 入力操作で確認した出力を、規則生成とは独立した期待値として保持します。
        val examples = """
            bye:びぇ byi:びぃ che:ちぇ cya:ちゃ cye:ちぇ cyi:ちぃ cyo:ちょ cyu:ちゅ
            dha:でゃ dhe:でぇ dhi:でぃ dho:でょ dhu:でゅ dye:ぢぇ dyi:ぢぃ
            fya:ふゃ fye:ふぇ fyi:ふぃ fyo:ふょ fyu:ふゅ
            gye:ぎぇ gyi:ぎぃ hye:ひぇ hyi:ひぃ jye:じぇ jyi:じぃ kye:きぇ kyi:きぃ
            mye:みぇ myi:みぃ nye:にぇ nyi:にぃ pye:ぴぇ pyi:ぴぃ rye:りぇ ryi:りぃ
            she:しぇ sye:しぇ syi:しぃ tha:てぁ the:てぇ thi:てぃ tho:てょ thu:てゅ
            tye:ちぇ tyi:ちぃ va:う゛ぁ ve:う゛ぇ vi:う゛ぃ vo:う゛ぉ vu:う゛
            xwa:ゎ xwe:ゑ xwi:ゐ zye:じぇ zyi:じぃ zn:ー z;:゛ z::゜ z{:〖 z}:〗
        """.trimIndent().split(Regex("\\s+"))

        examples.forEach { example ->
            val separator = example.lastIndexOf(':')
            val input = example.substring(0, separator)
            val expected = example.substring(separator + 1)
            val romanizer = Romanizer()
            assertEquals(input, expected, romanizer.feed(input))
            assertEquals(input, "", romanizer.pending)
        }
    }

    @Test
    fun `xk の接頭辞を保持して削除後も小書き入力を続ける`() {
        val romanizer = Romanizer()

        assertEquals("かけ", romanizer.feed("xkaxke"))
        assertEquals("", romanizer.feed("xk"))
        assertEquals("xk", romanizer.pending)
        assertTrue(romanizer.backspacePending())
        assertEquals("x", romanizer.pending)
        assertEquals("ぁ", romanizer.feed("a"))
        assertEquals("", romanizer.pending)
    }

    @Test
    fun `拡張かなの継続を撥音の残余より優先する`() {
        val romanizer = Romanizer()

        assertEquals("", romanizer.feed("ny"))
        assertEquals("ny", romanizer.pending)
        assertEquals("にぇ", romanizer.feed("e"))
        assertEquals("ん", romanizer.feed("nk"))
        assertEquals("k", romanizer.pending)
        assertEquals("きぃ", romanizer.feed("yi"))
        assertEquals("んてぃんう゛ぁ", romanizer.feed("nthinva"))
        assertEquals("", romanizer.pending)
    }

    @Test
    fun `m の重複は撥音を出力し次の m を残す`() {
        val romanizer = Romanizer()

        assertEquals("", romanizer.feed("m"))
        assertEquals("ん", romanizer.feed("m"))
        assertEquals("m", romanizer.pending)
        assertEquals("ま", romanizer.feed("a"))
        assertEquals("がんま", romanizer.feed("gamma"))
        assertEquals("っは", romanizer.feed("hha"))
        assertEquals("", romanizer.pending)
    }

    @Test
    fun `拡張かなの濁点表現を文字種変換でも保持する`() {
        val hiragana = Romanizer().feed("vavivuvevo")

        assertEquals("う゛ぁう゛ぃう゛う゛ぇう゛ぉ", hiragana)
        assertEquals("ウ゛ァウ゛ィウ゛ウ゛ェウ゛ォ", KanaTransforms.hiraganaToKatakana(hiragana))
        assertEquals("ｳﾞｧｳﾞｨｳﾞｳﾞｪｳﾞｫ", KanaTransforms.toHalfwidthKana(hiragana))
        assertEquals("ﾞﾟ", KanaTransforms.toHalfwidthKana(Romanizer().feed("z;z:")))
        assertEquals("゛゜", KanaTransforms.hiraganaToKatakana(Romanizer().feed("z;z:")))
        assertEquals("ティシェヮヰヱ", KanaTransforms.hiraganaToKatakana(Romanizer().feed("thishexwaxwixwe")))
    }

    @Test
    fun `設定した規則を注入できる`() {
        val romanizer = Romanizer(listOf(RomajiRule("ka", "か゚")))
        val overridden = Romanizer(listOf(RomajiRule("xtu", "小")))

        assertEquals("か゚", romanizer.feed("ka"))
        assertEquals("小", overridden.feed("xtu"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `同じ入力の規則は拒否する`() {
        Romanizer(listOf(RomajiRule("ka", "か"), RomajiRule("ka", "カ")))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `残余の循環を拒否する`() {
        Romanizer(listOf(RomajiRule("a", "あ", "b"), RomajiRule("b", "び", "a")))
    }

    @Test
    fun `接頭辞が重なる規則と促音の残余を許可する`() {
        val romanizer = Romanizer(
            listOf(
                RomajiRule("k", "く"),
                RomajiRule("ka", "か"),
                RomajiRule("tt", "っ", "t"),
                RomajiRule("te", "て"),
            ),
        )

        assertEquals("か", romanizer.feed("ka"))
        assertEquals("って", romanizer.feed("tte"))
    }

    @Test
    fun `接頭辞が重なる規則は次の文字で一致しなければ短い規則を出力する`() {
        val romanizer = Romanizer(listOf(RomajiRule("a", "A"), RomajiRule("ab", "B")))

        assertEquals("Ac", romanizer.feed("ac"))
        assertEquals("B", romanizer.feed("ab"))
    }

    @Test
    fun `接頭辞が重なる規則は終端で短い完全一致を出力する`() {
        val romanizer = Romanizer(listOf(RomajiRule("a", "A"), RomajiRule("ab", "B")))

        assertEquals("", romanizer.feed("a"))
        assertEquals("A", romanizer.finish())
    }

    @Test
    fun `終端で選んだ完全一致の残余も処理する`() {
        val romanizer = Romanizer(
            listOf(RomajiRule("a", "A", "c"), RomajiRule("ab", "B"), RomajiRule("c", "C")),
        )

        assertEquals("", romanizer.feed("a"))
        assertEquals("AC", romanizer.finish())
    }

    @Test
    fun `DDSKK に合わせて wi we ye を拡張かなへ変換する`() {
        val romanizer = Romanizer()

        assertEquals("うぃうぇいぇ", romanizer.feed("wiweye"))
    }

    @Test
    fun `終端専用規則は長い規則がなくても finish まで保留する`() {
        val romanizer = Romanizer(listOf(RomajiRule("n", "", terminalOutput = "ん")))

        assertEquals("", romanizer.feed("n"))
        assertEquals("n", romanizer.pending)
        assertEquals("ん", romanizer.finish())
    }

    @Test(expected = IllegalArgumentException::class)
    fun `終端出力と通常出力を併用する規則は拒否する`() {
        Romanizer(listOf(RomajiRule("n", "n", terminalOutput = "ん")))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `終端出力と残余を併用する規則は拒否する`() {
        Romanizer(listOf(RomajiRule("n", "", "n", terminalOutput = "ん")))
    }

    @Test
    fun `残余の処理は一文字入力ごとに有限回で完了する`() {
        val romanizer = Romanizer(
            listOf(
                RomajiRule("a", "あ", "b"),
                RomajiRule("b", "び", "c"),
                RomajiRule("c", "し"),
            ),
        )

        assertEquals("あびし", romanizer.feed("a"))
    }

    @Test
    fun `長い残余から終端規則を繰り返し適用できる`() {
        val romanizer = Romanizer(
            listOf(RomajiRule("ba", "あ", "nnnnnnnn"), RomajiRule("n", "", terminalOutput = "ん")),
        )

        assertEquals("あ" + "ん".repeat(7), romanizer.feed("ba"))
        assertEquals("n", romanizer.pending)
        assertEquals("ん", romanizer.finish())
        assertEquals("", romanizer.pending)
    }

    @Test
    fun `長い残余から残余なしの通常規則を繰り返し適用できる`() {
        val romanizer = Romanizer(
            listOf(RomajiRule("ba", "あ", "nnnnnnnn"), RomajiRule("n", "ん")),
        )

        assertEquals("あ" + "ん".repeat(8), romanizer.feed("ba"))
        assertEquals("", romanizer.pending)
        assertEquals("", romanizer.finish())
    }

    @Test(expected = IllegalStateException::class)
    fun `未消化文字を伴う残余の循環は実行時に停止する`() {
        val romanizer = Romanizer(
            listOf(RomajiRule("ab", "あ", "a"), RomajiRule("ac", "か", "abcc")),
        )

        romanizer.feed("ac")
    }
}
