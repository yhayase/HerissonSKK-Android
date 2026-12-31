import gzip
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest

from prediction.quality.run import ASSET, BASE, HARNESS, HERE as QUALITY, ROOT, extract_revision
from prediction.quality.summarize import baseline_losses, metrics, read_tsv


class PredictionQualityTest(unittest.TestCase):
    def test_fixture_contains_fixed_top_ranked_old_asset_words(self):
        raw = subprocess.check_output(["git", "show", f"{BASE}:{ASSET}"], cwd=ROOT)
        terms = [line.split("\t") for line in gzip.decompress(raw).decode().splitlines() if line.startswith("L\t")]
        rows = read_tsv(QUALITY / "baseline.tsv")
        categories = ("kanji", "hira", "particle", "aux", "conjunction")
        self.assertEqual(len(rows), 150)
        for category in categories:
            ranked = sorted((-int(count), reading, surface)
                            for _, reading, surface, tag, count, _ in terms if tag == category and len(reading) >= 2)
            self.assertEqual(
                [(row["reading"], row["surface"]) for row in rows if row["category"] == category],
                [(reading, surface) for _, reading, surface in ranked[:30]],
            )

    def test_archive_uses_the_requested_commit(self):
        with TemporaryDirectory() as directory:
            source = Path(directory)
            extract_revision(BASE, source)
            expected = subprocess.check_output(["git", "show", f"{BASE}:{ASSET}"], cwd=ROOT)
            self.assertEqual((source / ASSET).read_bytes(), expected)
            self.assertFalse((source / "app/src/test/java/se/haya/skk/dictionary" / HARNESS.name).exists())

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
