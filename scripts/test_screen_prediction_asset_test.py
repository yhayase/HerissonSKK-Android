import collections
import gzip
import hashlib
from pathlib import Path
import tempfile
import unittest

from prediction import build_screen_asset as builder


def token(surface, reading, kind):
    return builder.Token(surface=surface, reading=reading, kind=kind)


def rows_from(text, kind):
    return [tuple(line.split("\t")[1:]) for line in text.splitlines() if line.startswith(f"{kind}\t")]


class ScreenPredictionAssetTest(unittest.TestCase):
    def test_aozora_extraction_checks_hash_and_removes_non_body_text(self):
        html = ('<html xmlns="http://www.w3.org/1999/xhtml"><body><h1>作品名</h1>'
                '<div class="main_text"><ruby><rb>桜</rb><rt>さくら</rt></ruby>が咲く。<br/>'
                '<span class="notes">入力者注</span><img class="gaiji"/>雨</div>'
                '<div class="bibliographical_information">底本</div></body></html>').encode("shift_jis")
        with tempfile.TemporaryDirectory() as temp_dir:
            source = Path(temp_dir) / "work.html"
            source.write_bytes(html)
            self.assertEqual("桜が咲く。\n〓雨\n", builder.read_body(source, hashlib.sha256(html).hexdigest()))
            with self.assertRaises(ValueError):
                builder.read_body(source, "0" * 64)

    def test_rolling_suffix_and_explicit_commit_do_not_cross_sentences(self):
        work = [token("桜", "さくら", "kanji"), token("が", "が", "particle"),
                token("咲く", "さく", "kanji"), token("。", "。", "punct"),
                token("」", "」", "punct"), token("しかし", "しかし", "conjunction"),
                token("猫", "ねこ", "kanji")]
        generated = builder.asset_text([work] * 3, [])
        transitions = rows_from(generated, "T")
        lexicon = rows_from(generated, "L")
        self.assertIn(("a:桜", "が", "が", "3"), transitions)
        self.assertIn(("s:桜が", "さく", "咲く", "3"), transitions)
        self.assertNotIn(("a:が", "さく", "咲く", "3"), transitions)
        self.assertIn(("しかし", "しかし", "conjunction", "3", "3"), lexicon)
        self.assertFalse(any(row[2] == "しかし" for row in transitions))
        self.assertFalse(any("。" in row[0] for row in transitions))
        self.assertFalse(any(row[2] == "桜" for row in transitions))

    def test_supplemental_words_have_no_invented_corpus_count(self):
        seed = [{"reading": "すまーとふぉん", "surface": "スマートフォン", "kind": "kata"}]
        generated = builder.asset_text([], seed)
        self.assertIn(("すまーとふぉん", "スマートフォン", "kata", "0", "0"), rows_from(generated, "L"))
        self.assertEqual([], rows_from(generated, "T"))
        with self.assertRaises(ValueError):
            builder.asset_text([], seed * 2)

    def test_gzip_ignores_destination_filename_and_replaces_old_file(self):
        with tempfile.TemporaryDirectory() as temp_dir:
            first = Path(temp_dir) / "first.tsv.gz"
            second = Path(temp_dir) / "second.tsv.gz"
            second.write_bytes(b"old asset")
            builder.write_gzip(first, b"test data")
            builder.write_gzip(second, b"test data")
            self.assertEqual(["first.tsv.gz", "second.tsv.gz"], sorted(p.name for p in first.parent.iterdir()))
            self.assertEqual(first.read_bytes(), second.read_bytes())
            self.assertEqual(b"test data", gzip.decompress(first.read_bytes()))

    def test_bundle_is_indexable_and_covers_supported_forms(self):
        with gzip.open(builder.ASSET, "rt", encoding="utf-8") as stream:
            text = stream.read()
        self.assertEqual(builder.HEADER, text.splitlines()[0])
        self.assertEqual({"L", "T"}, {line.split("\t", 1)[0] for line in text.splitlines()[1:]})
        words = rows_from(text, "L")
        self.assertEqual(builder.KINDS, {row[2] for row in words})
        self.assertIn(("すまーとふぉん", "スマートフォン", "kata", "0", "0"), words)
        self.assertTrue(any(len(reading) == 1 for reading, *_ in words))
        self.assertTrue(any(len(reading) >= 8 and int(total) > 0 for reading, _, _, total, _ in words))
        self.assertLessEqual(len(words), builder.MAX_WORDS)
        self.assertLessEqual(builder.ASSET.stat().st_size, 512 * 1024)
        self.assertEqual(
            "4964571f256601b464e3646a611dc20c8c9c949534d17dc701651c879df7d2d5",
            hashlib.sha256(builder.ASSET.read_bytes()).hexdigest(),
        )
        keys = [row[:2] for row in words]
        self.assertEqual(sorted(set(keys)), keys)
        self.assertTrue(all(0 <= int(start) <= int(total) for _, _, _, total, start in words))
        key_set = set(keys)
        transitions = collections.defaultdict(list)
        for context, reading, surface, frequency in rows_from(text, "T"):
            self.assertIn((reading, surface), key_set)
            self.assertGreaterEqual(int(frequency), builder.MIN_COUNT)
            transitions[context].append((-int(frequency), reading, surface))
        self.assertTrue(any(context.startswith("s:") for context in transitions))
        self.assertTrue(any(context.startswith("a:") for context in transitions))
        self.assertLessEqual(sum(context.startswith("s:") for context in transitions), builder.MAX_SUFFIXES)
        self.assertEqual(sorted(transitions), list(transitions))
        for group in transitions.values():
            self.assertLessEqual(len(group), builder.MAX_NEXT)
            self.assertEqual(sorted(set(group)), group)

    def test_notice_covers_fixed_source_cards(self):
        notice = (builder.ROOT / "core/src/main/resources/META-INF/Screen-Prediction.txt").read_text(encoding="utf-8")
        sources = list(builder.read_rows(builder.SOURCE_DIR / "aozora-sources.tsv"))
        self.assertEqual(len({row["id"] for row in sources}), len(sources))
        self.assertEqual({"lexicon": 11, "fit": 3, "dev": 2}, collections.Counter(row["split"] for row in sources))
        for row in sources:
            stem = row["url"].split("/files/")[-1].split("_")[0]
            card = row["url"].split("/files/")[0] + "/card" + stem + ".html"
            if row["split"] == "lexicon":
                self.assertIn(card, notice)
            self.assertLessEqual(int(row["first_year"]), 1930)
        self.assertIn("https://www.aozora.gr.jp/guide/kijyunn.html", notice)
        self.assertIn("Nara Institute of Science", notice)
        self.assertIn("NO WARRANTY", notice)


if __name__ == "__main__":
    unittest.main()
