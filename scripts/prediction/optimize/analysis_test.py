import gzip
import json
from pathlib import Path
import tempfile
import unittest

if __package__:
    from . import analysis
else:
    import analysis


search = analysis.search


class AnalysisTest(unittest.TestCase):
    def test_bootstrap_keeps_layouts_paired_within_each_cluster(self):
        keys = [(domain, doc, "1", layout) for domain in analysis.DOMAINS
                for doc in ("one", "two") for layout in analysis.LAYOUTS]
        paired = search.Paired({key: search.ReplayRow(10, 2, "ok") for key in keys})
        trial = {
            key: search.ReplayRow(10 + (2 if (key[1] == "one") == (key[3] == "ten") else -2), 2, "ok")
            for key in keys
        }
        intervals, counts, valid = analysis.overall_intervals(paired, {"A": paired.evaluate(trial)}, draws=500)
        self.assertEqual(counts, {"web": 2, "chat": 2})
        self.assertEqual(valid, 500)
        self.assertEqual(intervals["A"], [0, 0])

        trial = {
            key: search.ReplayRow(8 if key[1] == "one" else 12, 2, "ok")
            for key in keys
        }
        intervals, _, _ = analysis.overall_intervals(paired, {"A": paired.evaluate(trial)}, draws=500)
        self.assertEqual(intervals["A"], [-0.2, 0.2])

    def test_bootstrap_requires_at_least_two_clusters_per_domain(self):
        baseline = {
            (domain, doc, "1", layout): search.ReplayRow(10, 2, "ok")
            for domain, docs in (("web", ("one", "two")), ("chat", ("one",)))
            for doc in docs for layout in analysis.LAYOUTS
        }
        paired = search.Paired(baseline)
        intervals, counts, valid = analysis.overall_intervals(paired, {"C": paired.evaluate(baseline)})
        self.assertEqual(counts, {"web": 2, "chat": 1})
        self.assertEqual(intervals, {"C": None})
        self.assertEqual(valid, 0)

    def make_run(self, root, phase, asset, candidate=None):
        directory = root / phase
        directory.mkdir()
        scenarios = directory / "private.tsv"
        sentences = [
            (domain, f"{phase}-private-{domain}-{sentence}", sentence, text)
            for domain in analysis.DOMAINS
            for sentence, text in (("1", "読んだ"), ("2", "読みました"), ("3", "猫"))
        ]
        scenarios.write_text(
            "\t".join(search.SCENARIO_FIELDS) + "\n" + "".join(
                f"{phase}\t{domain}\t{doc}\t{sentence}\t{text}\tよみ\n"
                for domain, doc, sentence, text in sentences
            ),
            encoding="utf-8",
        )
        keys = search.expected_pairs(scenarios, phase)
        baseline = {
            key: search.ReplayRow(0, 0, "unsupported") if key[2] == "3" else search.ReplayRow(10, 2, "ok")
            for key in keys
        }
        models = {
            "C": baseline, "B": baseline, "D": baseline,
            "A": {key: search.ReplayRow(12, 0, "ok") for key in keys},
        }
        candidate_label = None
        if candidate is not None:
            candidate_label = "tpe_000" if phase == "tune" else "selected_candidate"
            models[candidate_label] = {
                key: search.ReplayRow(9, 3, "ok") if row.ok else row for key, row in baseline.items()
            }
        paired = search.Paired(baseline)
        for label, replay in models.items():
            (directory / f"{label}.tsv").write_text(
                "\t".join(search.FIELDS) + "\n" + "".join(
                    "\t".join((label, *key, str(row.total), str(row.saved), row.status)) + "\n"
                    for key, row in sorted(replay.items())
                ),
                encoding="utf-8",
            )
        (directory / "C.upper.tsv").write_text(
            "model\tdomain\tdoc\tsentence\tlayout\tmanual\tsaved_upper\tstatus\n" + "".join(
                "\t".join(("C", *key, "12", "11", "ok") if row.ok else ("C", *key, "0", "0", row.status)) + "\n"
                for key, row in sorted(baseline.items())
            ),
            encoding="utf-8",
        )
        inputs = {"scenarios": scenarios, "asset_c": asset}
        if candidate is not None and phase == "test":
            inputs["candidate"] = candidate
        report = {
            "phase": phase,
            "mode": "seeded",
            "complete": True,
            "best_unconstrained": candidate_label or "D",
            "selected": candidate_label if phase == "tune" else None,
            "inputs": {name: {"path": str(path), "sha256": search.digest(path)} for name, path in inputs.items()},
            "entries": {name: paired.evaluate(replay) for name, replay in models.items()},
        }
        if candidate_label is not None and phase == "tune":
            report["entries"][candidate_label]["config"] = {"chunkBonus": 0.75}
        (directory / "report.json").write_text(json.dumps(report), encoding="utf-8")
        return directory

    def test_c_fallback_and_phrase_proxy_on_fixed_support(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            asset = root / "C.gz"
            with gzip.open(asset, "wt", encoding="utf-8") as out:
                out.write("L\tました\tました\tchunk\t9\t1\nL\tよんだ\t読んだ\tkanji\t7\t0\n")
            tune, test = (self.make_run(root, phase, asset) for phase in ("tune", "test"))
            summary = analysis.analyze(tune, test, None, None, asset)
            self.assertEqual(summary["selected_on_tune"], "C")
            self.assertEqual(summary["selected_test_model"], "C")
            alternative = summary["test"]["models"]["A"]
            self.assertAlmostEqual(alternative["overall_savings_vs_c_fraction"], -0.2)
            self.assertEqual(alternative["overall_savings_vs_c_bootstrap_95"], [-0.2, -0.2])
            self.assertEqual(alternative["recovered_baseline_failures"], 4)
            self.assertEqual(alternative["cells"]["web/ten"]["pairs"], 2)
            self.assertEqual(alternative["cells"]["web/ten"]["actions_with_failure_charge"], 24)
            self.assertEqual(alternative["ordinary_sentence_harm_proxy"]["web"], {
                "ordinary_sentences": 1,
                "harmed_ordinary_sentences": 1,
                "cells": {layout: {"ordinary_pairs": 1, "harmed_ordinary_pairs": 1} for layout in analysis.LAYOUTS},
            })
            serialized = json.dumps(summary, ensure_ascii=False)
            for private in ("private", temp, "読みました"):
                self.assertNotIn(private, serialized)

    def test_test_candidate_must_match_frozen_tune_selection(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            asset = root / "C.gz"
            with gzip.open(asset, "wt", encoding="utf-8") as out:
                out.write("L\tました\tました\tchunk\t9\t1\n")
            candidate = root / "candidate"
            candidate.write_text("chunkBonus=0.75\n", encoding="utf-8")
            tune, test = (self.make_run(root, phase, asset, candidate) for phase in ("tune", "test"))
            frozen = tune / "selection.properties"
            frozen.write_bytes(candidate.read_bytes())
            summary = analysis.analyze(tune, test, None, None, asset)
            self.assertEqual(summary["selected_on_tune"], "tpe_000")
            self.assertEqual(summary["selected_test_model"], "selected_candidate")
            self.assertAlmostEqual(summary["test"]["models"]["selected_candidate"]["overall_savings_vs_c_fraction"], 0.1)
            frozen.write_text("chunkBonus=1.0\n", encoding="utf-8")
            with self.assertRaisesRegex(ValueError, r"SHA-256.*candidate"):
                analysis.analyze(tune, test, None, None, asset)

            rerun = root / "rerun"
            rerun.mkdir()
            test_with_replaced_candidate = self.make_run(rerun, "test", asset, frozen)
            with self.assertRaisesRegex(ValueError, r"SHA-256.*candidate"):
                analysis.analyze(tune, test_with_replaced_candidate, None, None, asset)


if __name__ == "__main__":
    unittest.main()
