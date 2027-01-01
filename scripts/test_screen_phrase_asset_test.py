import hashlib
import lzma
from pathlib import Path
import tempfile
import unittest

from prediction import extend_phrase_asset as phrase
from prediction import extend_screen_asset as extension


class ScreenPhraseAssetTest(unittest.TestCase):
    def test_counts_use_attested_grammar_and_overlapping_prefixes(self):
        with tempfile.TemporaryDirectory() as temporary:
            bigram = Path(temporary) / "2.xz"
            trigram = Path(temporary) / "3.xz"
            bigram.write_bytes(lzma.compress(
                ("し まし\t5000000\n"
                 "し ます\t3000000\n"
                 "でき まし\t2000000\n"
                 "わかり ます\t500000\n"
                 "て いる\t4000000\n").encode()
            ))
            trigram.write_bytes(lzma.compress(
                ("し まし た\t4500000\n"
                 "でき まし た\t1500000\n"
                 "が でき まし\t400000\n"
                 "確認 し まし\t200000\n"
                 "確認 し ます\t900000\n"
                 "学校 し まし\t500000\n"
                 "て いる が\t9000000\n").encode()
            ))
            forms = set("し まし た ます が て いる".split())
            counts, successors = phrase.corpus_counts((bigram, trigram), forms, {"し", "でき", "わかり"}, {"確認"})
            self.assertEqual(4_500_000, counts["しました"])
            self.assertEqual(4_000_000, counts["ている"])
            self.assertNotIn("ているが", counts)
            self.assertEqual(1_500_000, successors["s:でき"]["ました"])
            self.assertEqual(500_000, successors["s:わかり"]["ます"])
            self.assertEqual(300_000, successors["s:ができ"]["ました"])
            self.assertEqual(180_000, successors["a:確認"]["しました"])
            self.assertEqual(900_000, successors["a:確認"]["します"])
            self.assertNotIn("a:学校", successors)

    def test_full_context_keeps_highest_base_rows_and_retains_word_counts(self):
        original = {(str(index), str(index)): index + 2 for index in range(12)}
        words = {key: ("hira", count, 0) for key, count in original.items()}
        words["ます", "ます"] = ("aux", 1_629, 0)
        merged, transitions = phrase.add_chunks(
            words,
            {"s:でき": original, "a:確認": original},
            {"ました": 4_000_000, "ません": 2_000_000, "します": 3_000_000, "しません": 1_999_999},
            {
                "s:でき": {"ました": 800_000, "ます": 7_000_000, "ません": 1_000_000},
                "a:確認": {"します": 6_000_000},
                "s:わかり": {"ます": 900_000},
            },
        )
        self.assertEqual(set(words) | {("ました", "ました"), ("ません", "ません"), ("します", "します")}, set(merged))
        self.assertEqual(("chunk", 1629, 0), merged["ます", "ます"])
        self.assertEqual(12, len(transitions["s:でき"]))
        self.assertTrue(set(original) - {("0", "0"), ("1", "1"), ("2", "2")} <= transitions["s:でき"].keys())
        self.assertEqual(original, transitions["a:確認"])
        self.assertNotIn("s:わかり", transitions)
        self.assertEqual(12, len(original))

    def test_bundle_contains_selected_chunks_and_successors(self):
        words, transitions = extension.read_base(extension.ASSET)
        chunks = set()
        for (reading, surface), (kind, count, _) in words.items():
            if kind == "chunk":
                self.assertEqual(reading, surface)
                self.assertIsNotNone(phrase.HIRAGANA.fullmatch(surface))
                self.assertGreaterEqual(count, 3)
                chunks.add(surface)
        self.assertTrue({"しました", "ました", "ません", "でした", "だった", "ている", "ています"} <= chunks)
        self.assertEqual(5_463, len(chunks))
        listing = ("\n".join(sorted(chunks)) + "\n").encode()
        self.assertEqual(
            "5fc585a31d489fa83fe62286c084002dcc182b214e49a732a771a2fead6fa91e",
            hashlib.sha256(listing).hexdigest(),
        )
        self.assertGreater(transitions["a:確認"]["ください", "ください"], 0)
        self.assertGreater(transitions["s:し"]["ました", "ました"], 0)
        for context in ("s:でき", "s:ができ", "s:わかり", "s:あり", "s:なり"):
            for target in ("ます", "ました", "ません"):
                self.assertGreater(transitions[context][target, target], 0)


if __name__ == "__main__":
    unittest.main()
