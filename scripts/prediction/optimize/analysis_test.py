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


def write_asset(asset):
    with gzip.open(asset, "wt", encoding="utf-8") as out:
        for phrase in ("ました", *(f"仮の連語{i}" for i in range(20))):
            out.write(f"L\tよみ\t{phrase}\tchunk\t9\t1\n")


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
            "C": baseline, "B": baseline.copy(), "D": baseline.copy(),
            "A": {key: search.ReplayRow(12, 0, "ok") for key in keys},
        }
        if phase == "tune":
            models.update({name: baseline.copy() for name in search.one_factor_configs()})
            models.update({f"{name}_{i:03d}": baseline.copy() for name in search.JOINT_STUDIES for i in range(4)})
        candidate_label = None
        if candidate is not None:
            candidate_label = "tpe_001" if phase == "tune" else "selected_candidate"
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
            (directory / f"{label}.units.tsv").write_text(
                "\t".join(analysis.ordinary.UNIT_FIELDS) + "\n" + "".join(
                    "\t".join((label, *key, "1", str(row.total + row.saved), str(row.total), str(int(row.saved > 0))))
                    + "\n"
                    for key, row in sorted(replay.items()) if row.ok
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
        inputs = dict.fromkeys(search.SHARED_INPUTS, asset)
        pool = root / "pool.json"
        support = search.inventory.load_fit_support(search.HERE / "inventory-support.json")
        parts = ["あり", "ます"]
        pool.write_text(json.dumps({
            "version": search.inventory.POOL_VERSION,
            "base_sha256": search.digest(asset),
            "nwc_sha256": search.inventory.screen.NWC_SHA256,
            "ipadic_sha256": search.inventory.IPADIC_SHA256,
            "candidates": [{
                "surface": "".join(parts), "parts": parts,
                "documents": support["documents"][" ".join(parts)],
            }],
            "fit_support": support,
        }), encoding="utf-8")
        inputs.update(scenarios=scenarios, ordinary=Path(analysis.ordinary.__file__), pool=pool)
        if candidate is not None and phase == "test":
            inputs["candidate"] = candidate
            (directory / "selected_candidate.properties").write_bytes(candidate.read_bytes())
            candidate_asset = search.frozen_asset(candidate)
            if candidate_asset is not None:
                inputs["candidate_asset"] = candidate_asset
                (directory / search.SELECTION_ASSET).write_bytes(candidate_asset.read_bytes())
        ordinary = analysis.ordinary.Ordinary(scenarios, asset, directory, baseline)
        entries = {name: search.evaluate_model(paired, ordinary, name, replay) for name, replay in models.items()}
        studies = {}
        if phase == "tune":
            for name in search.JOINT_STUDIES:
                for index in range(4):
                    label = f"{name}_{index:03d}"
                    start = ["C", "narrow", "broad", None][index]
                    config = search.C_PROMOTION | search.C_RANKING
                    inventory = search.INVENTORY_STARTS[0 if index == 1 else 1]
                    inventory_params = search.inventory_params(inventory) if index else {}
                    use_base = index == 0
                    metadata = None
                    entry_config = config.copy()
                    if not use_base:
                        generated = directory / f"{label}.tsv.gz"
                        generated.write_bytes(asset.read_bytes())
                        metadata = {"path": generated.name, "sha256": search.digest(generated),
                                    "bytes": generated.stat().st_size, "config": inventory}
                        entry_config["asset"] = generated.name
                    search.write_properties(directory / f"{label}.properties", entry_config)
                    entries[label].update(
                        config=config, asset=metadata,
                        trial={"start": start, "params": {**config, **inventory_params}},
                    )
                unconstrained, eligible = search.best_entries(entries, [f"{name}_{i:03d}" for i in range(4)])
                studies[name] = {"trials": 4, "best_unconstrained": unconstrained, "best_eligible": eligible}
        report = {
            "phase": phase,
            "mode": "seeded",
            "complete": True,
            "seed": 77,
            "budget_per_sampler": 4,
            "independent_budget": 0,
            "optuna_version": "4.0",
            "selection_protocol": search.SELECTION_PROTOCOL,
            "selection_sha256": None,
            "selection_asset_sha256": None,
            "studies": studies,
            "best_unconstrained": studies["tpe"]["best_unconstrained"] if phase == "tune" else None,
            "selected": candidate_label if phase == "tune" else None,
            "replay_source": {"sha256": search.digest(asset), "git_head": phase},
            "inputs": {name: {"path": str(path), "sha256": search.digest(path)} for name, path in inputs.items()},
            "entries": entries,
            "manual_diagnostics": {"cells": search.manual_diagnostics(directory / "C.upper.tsv", baseline)},
        }
        if candidate_label is not None and phase == "tune":
            entry = entries[candidate_label]
            frozen = directory / "selection.properties"
            search.write_properties(frozen, search.selection_config(entry))
            report["selection_sha256"] = search.digest(frozen)
            report["selection_asset_sha256"] = entry["asset"]["sha256"]
            (directory / search.SELECTION_ASSET).write_bytes((directory / entry["asset"]["path"]).read_bytes())
        (directory / "report.json").write_text(json.dumps(report), encoding="utf-8")
        return directory

    def test_c_fallback_and_ordinary_units_on_fixed_support(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            asset = root / "C.gz"
            write_asset(asset)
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
            self.assertEqual(alternative["ordinary_units"]["lost"], 4)
            self.assertEqual(alternative["ordinary_units"]["added_actions"], 8)
            self.assertEqual(alternative["ordinary_units"]["cells"]["web/ten"]["lost_added_actions"], 2)
            self.assertEqual(summary["test"]["models"]["C"]["ordinary_units"]["added_actions"], 0)
            self.assertEqual(summary["test"]["models"]["C"]["ordinary_units"]["retained"], 4)
            serialized = json.dumps(summary, ensure_ascii=False)
            for private in ("private", temp, "読みました"):
                self.assertNotIn(private, serialized)

    def test_test_candidate_must_match_frozen_tune_selection(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            asset = root / "C.gz"
            write_asset(asset)
            tune = self.make_run(root, "tune", asset, candidate=True)
            frozen = tune / "selection.properties"
            test = self.make_run(root, "test", asset, frozen)
            summary = analysis.analyze(tune, test, None, None, asset)
            self.assertEqual(summary["selected_on_tune"], "tpe_001")
            self.assertEqual(summary["selected_test_model"], "selected_candidate")
            self.assertAlmostEqual(summary["test"]["models"]["selected_candidate"]["overall_savings_vs_c_fraction"], 0.1)
            original = frozen.read_bytes()
            frozen.write_text("chunkBonus=1.0\n", encoding="utf-8")
            with self.assertRaisesRegex(ValueError, r"SHA-256.*candidate"):
                analysis.analyze(tune, test, None, None, asset)

            rerun = root / "rerun"
            rerun.mkdir()
            candidate = rerun / "candidate.properties"
            candidate.write_bytes(original.replace(b"chunkBonus=0.0", b"chunkBonus=1.0"))
            (rerun / search.SELECTION_ASSET).write_bytes((tune / search.SELECTION_ASSET).read_bytes())
            test_with_replaced_candidate = self.make_run(rerun, "test", asset, candidate)
            frozen.write_bytes(original)
            with self.assertRaisesRegex(ValueError, r"SHA-256.*candidate"):
                analysis.analyze(tune, test_with_replaced_candidate, None, None, asset)

            (test / search.SELECTION_ASSET).write_bytes(b"tampered")
            with self.assertRaisesRegex(ValueError, r"SHA-256.*candidate_asset"):
                analysis.analyze(tune, test, None, None, asset)

    def test_test_shared_input_hashes_must_match_tune(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            asset = root / "C.gz"
            write_asset(asset)
            tune, test = (self.make_run(root, phase, asset) for phase in ("tune", "test"))
            report_path = test / "report.json"
            original = report_path.read_text(encoding="utf-8")
            for name in (*sorted(search.SHARED_INPUTS), "replay_source"):
                with self.subTest(name=name):
                    report = json.loads(original)
                    recorded = report[name] if name == "replay_source" else report["inputs"][name]
                    recorded["sha256"] = "0" * 64
                    report_path.write_text(json.dumps(report), encoding="utf-8")
                    with self.assertRaisesRegex(ValueError, name):
                        analysis.analyze(tune, test, None, None, asset)

    def test_analysis_recomputes_ordinary_units_and_tune_study_selection(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            asset = root / "C.gz"
            write_asset(asset)
            tune = self.make_run(root, "tune", asset)
            report_path = tune / "report.json"
            original = report_path.read_text(encoding="utf-8")
            report = json.loads(original)
            report["entries"]["A"]["ordinary_units"]["added_actions"] = 0
            report_path.write_text(json.dumps(report), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, r"集計が一致しません \(A\)"):
                analysis.analyze(tune, None, None, None, asset)

            report = json.loads(original)
            report["studies"]["tpe"]["best_eligible"] = "tpe_000"
            report_path.write_text(json.dumps(report), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, r"選定結果が一致しません \(tpe\)"):
                analysis.analyze(tune, None, None, None, asset)


if __name__ == "__main__":
    unittest.main()
