import collections
import gzip
import hashlib
import lzma
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

from prediction import build_screen_asset as builder
from prediction import extend_screen_asset as extension
from prediction import rebuild_screen_asset as rebuild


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
        self.assertEqual(builder.KINDS | {"chunk"}, {row[2] for row in words})
        self.assertIn(("すまーとふぉん", "スマートフォン", "kata", "0", "0"), words)
        self.assertTrue(any(len(reading) == 1 for reading, *_ in words))
        self.assertTrue(any(len(reading) >= 8 and int(total) > 0 for reading, _, _, total, _ in words))
        # 同梱資産には実行時の上限と配布サイズの上限を適用します。
        self.assertLessEqual(len(words), 13_032)
        self.assertLessEqual(builder.ASSET.stat().st_size, 512 * 1024)
        self.assertEqual(
            "933436c1a54dcf1faf38ab49fec31ce4a3557792d4d1920e4c5622e9810b7344",
            hashlib.sha256(builder.ASSET.read_bytes()).hexdigest(),
        )
        keys = [row[:2] for row in words]
        self.assertEqual(sorted(set(keys)), keys)
        self.assertTrue(all(0 <= int(start) <= int(total) for _, _, _, total, start in words))
        key_set = set(keys)
        transitions = collections.defaultdict(list)
        for context, reading, surface, frequency in rows_from(text, "T"):
            self.assertIn((reading, surface), key_set)
            self.assertGreaterEqual(int(frequency), 2)
            transitions[context].append((-int(frequency), reading, surface))
        self.assertTrue(any(context.startswith("s:") for context in transitions))
        self.assertTrue(any(context.startswith("a:") for context in transitions))
        self.assertLessEqual(len(transitions), 20_000)
        self.assertEqual(sorted(transitions), list(transitions))
        for group in transitions.values():
            self.assertLessEqual(len(group), 12)
            self.assertEqual(sorted(set(group)), group)

    def test_added_words_and_contexts_cover_daily_vocabulary(self):
        words, transitions = extension.read_base(builder.ASSET)
        for key in [("きーぼーど", "キーボード"), ("めっせーじ", "メッセージ")]:
            kind, frequency, opening = words[key]
            self.assertEqual(("kata", 0), (kind, opening))
            self.assertGreater(frequency, 0)
        self.assertGreater(transitions["a:音楽"]["そふと", "ソフト"], 0)
        self.assertGreater(transitions["a:メッセージ"]["を", "を"], 0)
        self.assertNotIn(("ぺーじ", "ページ"), transitions.get("a:この", {}))
        self.assertNotIn(("まがじん", "マガジン"), transitions.get("a:メール", {}))
        self.assertNotIn(("ばっく", "バック"), transitions.get("a:トラック", {}))
        surfaces = {surface for _, surface in words}
        self.assertTrue({"ピエロ", "イエロー", "クレープ", "パチンコ"} <= surfaces)
        self.assertTrue({"アダルト", "アダルトサイト", "トラックバック", "トラバ",
                         "プライバシーポリシー", "アフィリエイト"}.isdisjoint(surfaces))

    def test_ngram_generation_preserves_base_rows_and_needs_an_explicit_context(self):
        previous, following = ("じかい", "次回"), ("ちゅうもん", "注文")
        words = {previous: ("kanji", 4, 0), following: ("kanji", 4, 0)}
        transitions = {"a:次回": {following: 3}, "s:次回": {following: 6}}
        compound = extension.Candidate("コーヒーメーカー", 100_000, False)
        page = extension.Candidate("ページ", 100_000, True)
        words["この", "この"] = ("hira", 4, 0)
        with tempfile.TemporaryDirectory() as temporary:
            paths = [Path(temporary) / f"{order}.xz" for order in (1, 2, 3)]
            paths[1].write_bytes(lzma.compress(
                "次回 注文\t12000\nこの ページ\t1000000\n次回 ページ\t1000000\n".encode()
            ))
            paths[2].write_bytes(lzma.compress(
                "次回 コーヒー メーカー\t16000\nコーヒー メーカー 注文\t8000\n".encode()
            ))
            rows, scale, matched = extension.context_data(
                paths, words, transitions, [compound, page],
                {("コーヒー", "メーカー"): compound.surface},
            )
        self.assertEqual((4000, 1), (scale, matched))
        self.assertEqual({"a:次回": {compound.key: 16000}, "a:コーヒーメーカー": {following: 8000}}, rows)
        merged_words = words | {compound.key: ("kata", 5, 0), page.key: ("kata", 5, 0)}
        ranked = extension.ranked_transitions(merged_words, transitions, rows, {}, scale)
        blob, contexts, count = extension.compact_text(merged_words, transitions, ranked)
        self.assertEqual((3, 4), (contexts, count))
        result = rows_from(gzip.decompress(blob).decode(), "T")
        self.assertIn(("a:次回", "ちゅうもん", "注文", "3"), result)
        self.assertIn(("s:次回", "ちゅうもん", "注文", "6"), result)
        self.assertIn(("a:次回", *compound.key, "4"), result)
        self.assertIn(("a:コーヒーメーカー", "ちゅうもん", "注文", "2"), result)

    def test_pinned_input_hash_rejects_a_modified_file(self):
        with tempfile.TemporaryDirectory() as temporary:
            source = Path(temporary) / "1.xz"
            source.write_bytes(b"fixture")
            digest = hashlib.sha256(b"fixture").hexdigest()
            extension.check_hash(source, digest)
            source.write_bytes(b"changed fixture")
            with self.assertRaises(ValueError):
                extension.check_hash(source, digest)

    def test_rebuild_rejects_a_modified_base_before_generating_an_asset(self):
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            base = directory / "base.tsv.gz"
            base.write_bytes(gzip.compress(b"modified base"))
            output = directory / "rebuilt"
            result = subprocess.run(
                [sys.executable, builder.SOURCE_DIR / "rebuild_screen_asset.py",
                 "--base", base, "--inputs", directory, "--ipadic", directory, "--output-dir", output],
                capture_output=True, text=True, encoding="utf-8",
            )
            self.assertNotEqual(0, result.returncode)
            self.assertIn(f"固定版と SHA-256 が一致しません [{base}]", result.stderr)
            self.assertFalse((output / builder.ASSET.name).exists())

    def test_rebuild_preserves_an_existing_output_directory(self):
        with tempfile.TemporaryDirectory() as temporary:
            output = Path(temporary)
            original = output / builder.ASSET.name
            original.write_bytes(b"existing asset")
            result = subprocess.run(
                [sys.executable, builder.SOURCE_DIR / "rebuild_screen_asset.py",
                 "--inputs", output, "--ipadic", output, "--output-dir", output],
                capture_output=True, text=True, encoding="utf-8",
            )
            self.assertNotEqual(0, result.returncode)
            self.assertIn("新規ディレクトリーを指定してください", result.stderr)
            self.assertEqual(b"existing asset", original.read_bytes())

    def test_rebuild_uses_rebuilt_assets_and_bundled_support(self):
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            base = directory / "base.tsv.gz"
            base.write_bytes(b"base")
            output = directory / "rebuilt"
            args = ["rebuild_screen_asset.py", "--base", str(base), "--inputs", str(directory),
                    "--ipadic", str(directory), "--output-dir", str(output)]
            steps = {
                "extend_screen_asset.py": (b"base", b"katakana"),
                "extend_phrase_asset.py": (b"katakana", b"phrase"),
                "inventory.py": (b"phrase", b"pool"),
            }

            def run(command, *, check):
                self.assertTrue(check)
                script = command[1].name
                source, result = steps.pop(script)
                self.assertEqual(source, command[command.index("--base") + 1].read_bytes())
                if script == "inventory.py":
                    self.assertEqual(rebuild.SUPPORT, command[command.index("--fit-support") + 1])
                    self.assertNotIn("--fit-units", command)
                command[command.index("--output") + 1].write_bytes(result)

            def select(phrase, katakana, pool, destination):
                self.assertEqual(b"phrase", phrase.read_bytes())
                self.assertEqual(b"katakana", katakana.read_bytes())
                self.assertEqual(b"pool", pool.read_bytes())
                destination.write_bytes(b"selected")
                return {}

            with patch.object(sys, "argv", args), patch.object(rebuild, "git_asset", return_value=b"selected") as git:
                with patch.object(rebuild.subprocess, "run", side_effect=run), patch("builtins.print"):
                    with patch.object(rebuild, "check_hash") as check_hash:
                        with patch.object(rebuild, "write_selected_asset", side_effect=select):
                            rebuild.main()

            git.assert_called_once_with("HEAD")
            check_hash.assert_any_call(output / "phrase.tsv.gz", rebuild.PHRASE_SHA256)
            check_hash.assert_any_call(rebuild.SUPPORT, rebuild.SUPPORT_SHA256)
            self.assertFalse(steps)
            self.assertEqual(b"selected", (output / builder.ASSET.name).read_bytes())

    def test_selected_asset_rejects_modified_pool(self):
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            pool = directory / "pool.json"
            pool.write_text("{}", encoding="utf-8")
            output = directory / builder.ASSET.name
            with self.assertRaisesRegex(ValueError, "固定版と SHA-256 が一致しません"):
                rebuild.write_selected_asset(directory / "phrase.tsv.gz", directory / "katakana.tsv.gz", pool, output)
            self.assertFalse(output.exists())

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
        self.assertIn("https://www.s-yata.jp/corpus/nwc2010/ngrams/", notice)
        self.assertIn("二次配布", notice)
        self.assertIn("https://github.com/ku-nlp/KWDLC/tree/c6ae49d29eca4e1134c6676d682adf5ed6a25f5a", notice)
        self.assertIn("https://github.com/nu-dialogue/real-persona-chat/tree/28d0b6b3865b29cabc26c230a2db37cdf315e937",
                      notice)
        self.assertIn("https://creativecommons.org/licenses/by-sa/4.0/deed.ja", notice)
        self.assertIn("Adj.csv", notice)
        self.assertIn("Nara Institute of Science", notice)
        self.assertIn("NO WARRANTY", notice)


if __name__ == "__main__":
    unittest.main()
