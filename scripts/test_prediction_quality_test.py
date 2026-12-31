from collections import Counter
from hashlib import sha256
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from prediction.quality import run as quality
from prediction.quality.run import ASSET, HERE as QUALITY
from prediction.quality.summarize import baseline_losses, metrics, read_tsv


class PredictionQualityTest(unittest.TestCase):
    def test_fixture_contains_fixed_top_ranked_old_asset_words(self):
        fixture = QUALITY / "baseline.tsv"
        rows = read_tsv(fixture)
        categories = ("kanji", "hira", "particle", "aux", "conjunction")
        self.assertEqual(Counter(row["category"] for row in rows), dict.fromkeys(categories, 30))
        for row in rows:
            self.assertEqual(tuple(row), ("category", "reading", "surface"))
            self.assertGreaterEqual(len(row["reading"]), 2)
            self.assertTrue(row["surface"])

        # run.BASE の資産から、読みが2文字以上の語を対象に、頻度の降順と読み・表記の昇順で
        # 各分類の上位30件を抽出しました。分類順に並べたヘッダー付き UTF-8 TSV（改行は LF）の SHA-256 です。
        self.assertEqual(
            sha256(fixture.read_bytes().replace(b"\r\n", b"\n")).hexdigest(),
            "cc67791d5aabc44425f3b3280f01b5094ee9bcf474503c1b03411df962da2626",
        )

    def test_archive_uses_the_requested_commit(self):
        with TemporaryDirectory() as directory:
            repository = Path(directory) / "repository"
            repository.mkdir()

            def git(*args):
                return subprocess.check_output(["git", *args], cwd=repository).decode().strip()

            git("init", "--quiet")
            asset = repository / ASSET
            asset.parent.mkdir(parents=True)
            asset.write_bytes(b"baseline asset")
            git("add", ASSET)
            git("-c", "user.name=Test", "-c", "user.email=test@example.invalid",
                "commit", "--quiet", "--no-gpg-sign", "-m", "初版")
            baseline = git("rev-parse", "HEAD")

            asset.write_bytes(b"updated asset")
            added = repository / "added.txt"
            added.touch()
            git("add", ASSET, added.name)
            git("-c", "user.name=Test", "-c", "user.email=test@example.invalid",
                "commit", "--quiet", "--no-gpg-sign", "-m", "更新")

            source = Path(directory) / "source"
            with patch.object(quality, "ROOT", repository):
                quality.extract_revision(baseline, source)
            self.assertEqual((source / ASSET).read_bytes(), b"baseline asset")
            self.assertFalse((source / added.name).exists())

    def test_wrong_dictionary_is_rejected_before_creating_output(self):
        with TemporaryDirectory() as directory:
            fixture = Path(directory) / "sample.skk"
            fixture.write_text("あ /亜/\n", encoding="utf-8")
            output = Path(directory) / "output"
            result = subprocess.run(
                [sys.executable, QUALITY / "run.py", "--dictionary", fixture, "--output", output],
                cwd=directory, capture_output=True, text=True,
            )
            self.assertEqual(result.returncode, 2)
            self.assertIn("SHA-256", result.stderr)
            self.assertFalse(output.exists())

    def test_savings_include_selection_after_first_top_four_hit(self):
        row = {"reading": "きーぼーど", "kana_ranks": "0,4,1,2",
               "qwerty_total": "8", "qwerty_ranks": "0,9,4,3,2,1,1"}
        self.assertEqual(metrics(row), {
            "kana_first_top4": 2,
            "kana_saved": 3,
            "kana_net_saved": 2,
            "qwerty_first_top4": 3,
            "qwerty_keys_saved": 5,
            "qwerty_net_saved": 4,
        })
        missed = dict(row, kana_ranks="0,5,7,16", qwerty_ranks="0,0,6,5,0,7,5")
        self.assertEqual(metrics(missed)["kana_saved"], 0)
        self.assertIsNone(metrics(missed)["qwerty_first_top4"])

    def test_reports_regressions_even_when_new_rank_is_missing(self):
        row = {"scenario": "dictionary", "cohort": "baseline", "category": "kanji",
               "reading": "じぶん", "surface": "自分", "kana_ranks": "2,1", "qwerty_ranks": "0,5,3"}
        changed = dict(row, kana_ranks="4,0", qwerty_ranks="0,6,1")
        losses = baseline_losses([row], [changed])
        self.assertEqual([(loss["layout"], loss["step"], loss["head_rank"], loss["lost_top4"])
                          for loss in losses], [("kana", 1, 4, 0), ("kana", 2, 0, 1), ("qwerty", 2, 6, 0)])
