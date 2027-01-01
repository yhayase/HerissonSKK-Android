import gzip
import json
from pathlib import Path
import tempfile
import unittest

import optuna

if __package__:
    from . import analysis
else:
    import analysis


search = analysis.search


BASELINE_CHUNKS = {"ました", *(f"あ{chr(code)}" for code in range(ord("あ"), ord("あ") + 20))}
CANDIDATES = [
    {"surface": "あ", "count": 10, "association": 1.0, "successors": {}},
    {"surface": "あります", "count": 5, "association": 0.5, "successors": {"a:猫": 2}},
    {"surface": "ありましたらおしえてください", "count": 1, "association": 0.1, "successors": {}},
]
SURFACES = {candidate["surface"] for candidate in CANDIDATES}
INVENTORY_SPACE = search.inventory_space(10, 2)


def write_asset(asset, chunks=BASELINE_CHUNKS):
    with gzip.open(asset, "wt", encoding="utf-8") as out:
        out.write(f"{search.inventory.screen.HEADER}\n")
        for surface in sorted(chunks):
            out.write(f"L\t{surface}\t{surface}\tchunk\t9\t1\n")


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
        trial_names = {}
        if phase == "tune":
            for name in search.STUDY_NAMES:
                trial_names[f"{name}_000"] = name
            trial_names["tpe_001"] = search.PRIMARY_STUDY
            models.update({label: baseline.copy() for label in trial_names})
            models["tpe_000"] = {
                key: search.ReplayRow(11, 1, "ok") if row.ok else row for key, row in baseline.items()
            }
            models["random_000"] = {
                key: search.ReplayRow(8, 4, "ok") if row.ok else row for key, row in baseline.items()
            }
        elif candidate is not None:
            models["selected_candidate"] = {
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
        inventory_module = search.inventory
        pool.write_text(json.dumps({
            "version": inventory_module.POOL_VERSION,
            "base_sha256": search.digest(asset),
            "fit_sha256": search.digest(search.HERE / inventory_module.FIT_MANIFEST),
            "fit_document_count": 1,
            "fit_corpus_sha256": "0" * 64,
            "excluded_manifests": inventory_module.excluded_manifests(),
            "candidates": CANDIDATES,
        }), encoding="utf-8")
        inputs.update(scenarios=scenarios, ordinary=Path(analysis.ordinary.__file__), pool=pool)
        if candidate is not None and phase == "test":
            inputs["candidate"] = candidate
            (directory / "selected_candidate.properties").write_bytes(candidate.read_bytes())
            candidate_asset = search.frozen_asset(candidate)
            if candidate_asset is not None:
                inputs["candidate_asset"] = candidate_asset
                (directory / search.SELECTION_ASSET).write_bytes(candidate_asset.read_bytes())
        ordinary = analysis.ordinary.Ordinary(scenarios, asset, directory, baseline, SURFACES)
        entries = {name: search.evaluate_model(paired, ordinary, name, replay) for name, replay in models.items()}
        studies = {}
        selected = None
        if phase == "tune":
            storage = optuna.storages.RDBStorage(f"sqlite:///{directory / 'study.sqlite3'}")
            archives = {name: optuna.create_study(study_name=name, storage=storage) for name in search.STUDY_NAMES}
            for label, name in trial_names.items():
                config = {}
                if name in (*search.JOINT_STUDIES, "promotion"):
                    config.update(search.C_PROMOTION)
                if name in (*search.JOINT_STUDIES, "ranking"):
                    config.update(search.C_RANKING)
                inventory = {}
                if name in (*search.JOINT_STUDIES, "inventory"):
                    inventory = {
                        "inventoryMinCount": 11 if label == "tpe_000" else 1,
                        "inventoryMinProbability": 0.1,
                        "inventoryTransitionMinCount": 2,
                        "inventoryTransitionScale": 1.0,
                    }
                params = config | inventory
                metadata = None
                replay_config = config.copy()
                if inventory:
                    generated = directory / f"{label}.tsv.gz"
                    chunks = set() if label == "tpe_000" else SURFACES
                    write_asset(generated, chunks)
                    metadata = {"path": generated.name, "sha256": search.digest(generated),
                                "bytes": generated.stat().st_size, "config": inventory, "chunks": sorted(chunks)}
                    replay_config["asset"] = generated.name
                search.write_properties(directory / f"{label}.properties", replay_config)
                entry = entries[label]
                entry.update(config=config, asset=metadata, trial={"params": params})
                archives[name].add_trial(optuna.trial.create_trial(
                    value=entry["action_ratio"],
                    params=params,
                    distributions={
                        key: INVENTORY_SPACE.get(key, optuna.distributions.CategoricalDistribution([value]))
                        for key, value in params.items()
                    },
                ))
            for name, archive in archives.items():
                studies[name] = {
                    "trials": len(archive.trials), "best_trial": f"{name}_{archive.best_trial.number:03d}",
                }
            selected = studies[search.PRIMARY_STUDY]["best_trial"]
            storage.remove_session()
            storage.engine.dispose()
        report = {
            "phase": phase,
            "mode": "seeded",
            "complete": True,
            "minutes": 5 if phase == "tune" else None,
            "optuna_version": optuna.__version__,
            "selection_protocol": search.SELECTION_PROTOCOL,
            "deployment_diagnostics": search.DEPLOYMENT_DIAGNOSTICS,
            "selection_sha256": None,
            "selection_asset_sha256": None,
            "studies": studies,
            "selected": selected,
            "replay_source": {"sha256": search.digest(asset), "git_head": phase},
            "inputs": {name: {"path": str(path), "sha256": search.digest(path)} for name, path in inputs.items()},
            "entries": entries,
            "manual_diagnostics": {"cells": search.manual_diagnostics(directory / "C.upper.tsv", baseline)},
        }
        if selected is not None:
            entry = entries[selected]
            frozen = directory / "selection.properties"
            search.write_properties(frozen, search.selection_config(entry))
            report["selection_sha256"] = search.digest(frozen)
            report["selection_asset_sha256"] = entry["asset"]["sha256"]
            (directory / search.SELECTION_ASSET).write_bytes((directory / entry["asset"]["path"]).read_bytes())
        (directory / "report.json").write_text(json.dumps(report), encoding="utf-8")
        return directory

    def test_ordinary_units_on_fixed_support(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            asset = root / "C.gz"
            write_asset(asset)
            tune = self.make_run(root, "tune", asset)
            test = self.make_run(root, "test", asset, tune / "selection.properties")
            summary = analysis.analyze(tune, test, None, None, asset)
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
            tune = self.make_run(root, "tune", asset)
            frozen = tune / "selection.properties"
            test = self.make_run(root, "test", asset, frozen)
            summary = analysis.analyze(tune, test, None, None, asset)
            self.assertEqual(summary["selected_on_tune"], "tpe_001")
            models = summary["tune"]["models"]
            self.assertFalse(models["tpe_001"]["eligible"])
            self.assertLess(models["random_000"]["overall_action_ratio_vs_c"], models["tpe_001"]["overall_action_ratio_vs_c"])
            self.assertEqual(models["tpe_000"]["asset"]["chunks"], [])
            self.assertEqual(models["tpe_001"]["asset"]["chunks"], sorted(SURFACES))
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
            tune = self.make_run(root, "tune", asset)
            test = self.make_run(root, "test", asset, tune / "selection.properties")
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
            report["studies"]["tpe"]["best_trial"] = "tpe_000"
            report_path.write_text(json.dumps(report), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, r"選定結果が一致しません \(tpe\)"):
                analysis.analyze(tune, None, None, None, asset)

    def test_inventory_verifies_both_thresholds_without_a_chunk_limit(self):
        with tempfile.TemporaryDirectory() as temp:
            directory = Path(temp)
            label = "inventory_000"
            surfaces = {"あ", "ありましたらおしえてください",
                        *(f"あ{chr(code)}" for code in range(ord("あ"), ord("あ") + 40))}
            candidates = [
                {"surface": surface, "count": 5, "association": 0.25, "successors": {}}
                for surface in surfaces - {"あ"}
            ] + [
                {"surface": "あ", "count": 20, "association": 1.0, "successors": {}},
                {"surface": "あああ", "count": 2, "association": 0.1, "successors": {}},
                {"surface": "い", "count": 1, "association": 1.0, "successors": {}},
            ]
            path = directory / f"{label}.tsv.gz"
            write_asset(path, surfaces)
            params = {
                "inventoryMinCount": 2,
                "inventoryMinProbability": 0.25,
                "inventoryTransitionMinCount": 1,
                "inventoryTransitionScale": 1.0,
            }
            space = search.inventory_space(20, 0)
            trial = optuna.trial.create_trial(value=1.0, params=params, distributions=space)
            entry = {
                "action_ratio": 1.0, "trial": {"params": params}, "config": {},
                "asset": {"path": path.name, "sha256": search.digest(path), "bytes": path.stat().st_size,
                          "config": params, "chunks": sorted(surfaces)},
            }
            search.write_properties(directory / f"{label}.properties", {"asset": path.name})
            analysis.check_trial(directory, "inventory", label, entry, trial, candidates, space)
            for rejected in ("あああ", "い"):
                with self.subTest(rejected=rejected):
                    chunks = surfaces | {rejected}
                    write_asset(path, chunks)
                    entry["asset"].update(sha256=search.digest(path), bytes=path.stat().st_size, chunks=sorted(chunks))
                    with self.assertRaisesRegex(ValueError, r"選んだ連語と再生用語彙が一致しません"):
                        analysis.check_trial(directory, "inventory", label, entry, trial, candidates, space)

    def test_archive_checks_trial_count_params_and_objective(self):
        with tempfile.TemporaryDirectory(prefix="探索 #") as temp:
            root = Path(temp)
            asset = root / "C.gz"
            write_asset(asset)
            tune = self.make_run(root, "tune", asset)
            database = tune / "study.sqlite3"
            digest = search.digest(database)
            analysis.analyze(tune, None, None, None, asset)
            self.assertEqual(digest, search.digest(database))

            report_path = tune / "report.json"
            original = report_path.read_text(encoding="utf-8")
            report = json.loads(original)
            report["studies"]["tpe"]["trials"] += 1
            report_path.write_text(json.dumps(report), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, r"選定結果が一致しません \(tpe\)"):
                analysis.analyze(tune, None, None, None, asset)

            report = json.loads(original)
            report["entries"]["tpe_001"]["trial"]["params"].pop("inventoryMinProbability")
            report_path.write_text(json.dumps(report), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, r"設定が一致しません \(tpe_001\)"):
                analysis.analyze(tune, None, None, None, asset)

            report = json.loads(original)
            entry = report["entries"]["tpe_000"]
            entry["action_ratio"] = 1
            with analysis.optuna_archive(tune) as storage:
                trial = optuna.load_study(study_name="tpe", storage=storage).trials[0]
                with self.assertRaisesRegex(ValueError, r"目的値が一致しません \(tpe_000\)"):
                    analysis.check_trial(tune, "tpe", "tpe_000", entry, trial, CANDIDATES, INVENTORY_SPACE)

            report = json.loads(original)
            metadata = report["entries"]["tpe_000"]["asset"]
            bundle = tune / metadata["path"]
            write_asset(bundle, {"あります"})
            metadata.update(sha256=search.digest(bundle), bytes=bundle.stat().st_size)
            report_path.write_text(json.dumps(report), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, r"選んだ連語と再生用語彙が一致しません \(tpe_000\)"):
                analysis.analyze(tune, None, None, None, asset)
            write_asset(bundle, set())
            original_report = json.loads(original)
            original_report["entries"]["tpe_000"]["asset"].update(
                sha256=search.digest(bundle), bytes=bundle.stat().st_size,
            )
            original = json.dumps(original_report)

            report_path.write_text(original, encoding="utf-8")
            database.unlink()
            with self.assertRaisesRegex(ValueError, r"study\.sqlite3"):
                analysis.analyze(tune, None, None, None, asset)


if __name__ == "__main__":
    unittest.main()
