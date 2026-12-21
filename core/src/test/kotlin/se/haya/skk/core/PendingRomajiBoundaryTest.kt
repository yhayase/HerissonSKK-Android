package se.haya.skk.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import se.haya.skk.core.romaji.RomajiRule
import se.haya.skk.core.romaji.RomanRuleSet

class PendingRomajiBoundaryTest {
    private fun engine(mode: InputMode = InputMode.HIRAGANA) = BasicSkkEngine(
        BasicSkkDictionary { emptyList() }, RegistrationPolicy(), initialMode = mode,
    )

    @Test fun `かな各モードで継続できない数字は一度だけ入力される`() {
        for ((mode, nasal, doubled) in listOf(
            Triple(InputMode.HIRAGANA, "ん", "っ"),
            Triple(InputMode.KATAKANA, "ン", "ッ"),
            Triple(InputMode.HALFWIDTH, "ﾝ", "ｯ"),
        )) {
            for ((input, output) in listOf("k1" to "1", "ky1" to "1", "n1" to nasal + "1", "kk1" to doubled + "1")) {
                val engine = engine(mode)
                assertEquals(input, output, engine.dispatch(BasicSkkAction.Text(input)).commit)
                assertEquals("", engine.state.pendingRomaji)
            }
        }
        val reading = engine()
        reading.dispatch(BasicSkkAction.Text("Kak1"))
        assertEquals("か1", reading.state.reading)
        assertEquals(InputPhase.READING, reading.state.phase)
        assertEquals("か1", reading.currentView.composing)
    }

    @Test fun `確定操作は未完成の残余を消費し終端出力は現在の文字種で確定する`() {
        for (action in listOf(BasicSkkAction.Enter, BasicSkkAction.Kana, BasicSkkAction.CommitTouchReading,
            BasicSkkAction.ToDirect, BasicSkkAction.ToFullwidth)) {
            for ((input, expected) in listOf("k" to null, "ky" to null, "n" to "ン")) {
                val idle = engine(InputMode.KATAKANA)
                idle.dispatch(BasicSkkAction.Text(input))
                val result = idle.dispatch(action)
                assertTrue(result.handled)
                assertEquals(expected, result.commit)
                assertNull(result.view.composing)
            }
            for ((input, expected) in listOf("Kak" to "カ", "Kaky" to "カ", "Kan" to "カン")) {
                val reading = engine(InputMode.KATAKANA)
                reading.dispatch(BasicSkkAction.Text(input))
                assertEquals(expected, reading.dispatch(action).commit)
            }
        }
    }

    @Test fun `終端表示判定は現在の規則と残余を使い入力状態を変更しない`() {
        val rules = RomanRuleSet.compile(listOf(
            RomajiRule("n", "", terminalOutput = ""),
            RomajiRule("j", "", "a"), RomajiRule("ja", "じ"),
            RomajiRule("a", "あ"),
            RomajiRule("p", "", "k"), RomajiRule("pa", "ぱ"), RomajiRule("ka", "か"),
        ))
        for ((input, output) in listOf("n" to null, "j" to "あ", "p" to null, "k" to null)) {
            val engine = BasicSkkEngine(BasicSkkDictionary { emptyList() }, RegistrationPolicy(), romanRuleSet = rules)
            engine.dispatch(BasicSkkAction.Text(input))
            val before = engine.state
            assertEquals(input, output != null, engine.currentPendingHasTerminalOutput)
            assertEquals(before, engine.state)
            val result = engine.dispatch(BasicSkkAction.Enter)
            assertTrue(result.handled)
            assertEquals(output, result.commit)
            assertFalse(engine.currentPendingHasTerminalOutput)
        }
    }

    @Test fun `送りの未完成部分を捨てても送り開始と後続文字を保持する`() {
        for (literal in listOf("1", "😀")) {
            val engine = engine()
            engine.dispatch(BasicSkkAction.Text("KaK" + literal))
            assertEquals(InputPhase.READING, engine.state.phase)
            assertEquals("か", engine.state.reading)
            assertEquals('k', engine.state.okuriConsonant)
            assertEquals(literal, engine.state.okuri)
            assertEquals("", engine.state.pendingRomaji)
        }
    }

    @Test fun `送り仮名がないときの句読点は自動変換せず送り側へ入力する`() {
        for (punctuation in listOf(".", "。")) {
            val queries = mutableListOf<DictionaryQuery>()
            val engine = BasicSkkEngine { query ->
                queries += query
                listOf(DictionaryCandidate("書"))
            }
            val inserted = engine.dispatch(BasicSkkAction.Text("KaK" + punctuation))
            assertTrue(queries.isEmpty())
            assertNull(inserted.notice)
            assertEquals(InputPhase.READING, engine.state.phase)
            assertEquals("か", engine.state.reading)
            assertEquals("。", engine.state.okuri)
            assertEquals("", engine.state.pendingRomaji)
            assertEquals("か。", engine.dispatch(BasicSkkAction.Enter).commit)

            engine.dispatch(BasicSkkAction.Text("KaK" + punctuation))
            engine.dispatch(BasicSkkAction.ConvertNext)
            assertEquals(listOf(DictionaryQuery("かk", "。")), queries)
            assertEquals("書。", engine.dispatch(BasicSkkAction.Enter).commit)
        }
    }

    @Test fun `略語と直接入力の文字は変更しない`() {
        assertEquals("ky1", engine(InputMode.DIRECT).dispatch(BasicSkkAction.Text("ky1")).commit)
        val abbrev = engine()
        abbrev.dispatch(BasicSkkAction.Text("/ky1"))
        assertEquals("ky1", abbrev.dispatch(BasicSkkAction.CommitTouchReading).commit)
        val katakanaAbbrev = engine(InputMode.KATAKANA)
        katakanaAbbrev.dispatch(BasicSkkAction.Text("/かな"))
        assertEquals("かな", katakanaAbbrev.dispatch(BasicSkkAction.CommitTouchReading).commit)
    }

    @Test fun `登録本文では未完成入力の破棄と登録保存を別々に処理する`() {
        val engine = BasicSkkEngine(BasicSkkDictionary { emptyList() }, RegistrationPolicy(enabled = true))
        engine.dispatch(BasicSkkAction.Text("Ka "))
        engine.dispatch(BasicSkkAction.Text("文k"))
        val discarded = engine.dispatch(BasicSkkAction.Enter)
        assertTrue(discarded.handled)
        assertTrue(discarded.effects.isEmpty())
        assertEquals("文", discarded.view.registration?.body)
        assertTrue(engine.dispatch(BasicSkkAction.Enter).effects.single() is BasicSkkEffect.SaveRegistration)
    }
}
