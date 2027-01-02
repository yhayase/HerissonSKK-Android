from datetime import datetime, timedelta
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from threading import local
from types import SimpleNamespace
from unittest.mock import Mock, patch

if __package__:
    from . import search
else:
    import search

Paired, ReplayRow = search.Paired, search.ReplayRow
manual_diagnostics, read_rows = search.manual_diagnostics, search.read_rows


class ScenarioSplitTest(unittest.TestCase):
    HEADER = "split\tdomain\tdoc\tsentence\tsurface\treading\n"
    TUNE_ROW = "tune\tweb\tw1\t1\t空\tそら\n"
    CHAT_ROW = "tune\tchat\tc1\t1\t雲\tくも\n"
    TEST_ROW = "test\tweb\tw2\t2\t海\tうみ\n"

    def test_matching_phase_keeps_both_layouts_for_each_sentence(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "test.tsv"
            path.write_text(self.HEADER + self.TEST_ROW, encoding="utf-8")
            self.assertEqual(
                search.expected_pairs(path, "test"),
                {("web", "w2", "2", "ten"), ("web", "w2", "2", "qwerty")},
            )

    def test_cli_rejects_invalid_scenarios_before_creating_output(self):
        cases = (
            ("wrong", self.HEADER + self.TEST_ROW, "'test' が計測フェーズ 'tune' と一致しません"),
            ("mixed", self.HEADER + self.TUNE_ROW + self.TEST_ROW, "scenarios.tsv:3"),
            ("empty", "", "再生入力が空です"),
            ("header_only", self.HEADER, "再生入力に文がありません"),
            ("missing_domain", self.HEADER + self.TUNE_ROW, "再生入力の領域"),
            ("extra_domain", self.HEADER + self.TUNE_ROW + self.CHAT_ROW + "tune\tnews\tn1\t1\t雪\tゆき\n",
             "再生入力の領域"),
        )
        with tempfile.TemporaryDirectory() as temp:
            directory = Path(temp)
            dictionary = directory / "dictionary"
            dictionary.touch()
            path = directory / "scenarios.tsv"
            output = directory / "output"
            for name, contents, message in cases:
                with self.subTest(name=name):
                    path.write_text(contents, encoding="utf-8")
                    result = subprocess.run(
                        [
                            sys.executable, search.__file__, path, dictionary, output,
                            "--phase", "tune", "--prior-asset", dictionary, "--c-asset", dictionary,
                        ],
                        capture_output=True, encoding="utf-8", check=False,
                    )
                    self.assertEqual(result.returncode, 2, result.stderr)
                    self.assertIn(message, result.stderr)
                    self.assertFalse(output.exists())


class AndroidReplayArgumentsTest(unittest.TestCase):
    def test_baseline_requires_pinned_asset_but_bundled_does_not(self):
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / "dummy"
            path.touch()
            driver = search.HERE / "android_replay.py"
            command = [sys.executable, driver, "--input", path, "--dictionary", path, "--sdk", path,
                       "--build-sdk", path, "--report", path, "--port", "1"]
            cases = [
                (["--model", "C", "--config", path], "基準 C には --asset"),
                (["--model", "C", "--config", path, "--asset", path], "基準 C の SHA-256 が一致しません"),
                ([], "--port に"),
            ]
            for options, message in cases:
                with self.subTest(message=message):
                    result = subprocess.run([*command, *options], capture_output=True, encoding="utf-8")
                    self.assertEqual(2, result.returncode)
                    self.assertIn(message, result.stderr)


class ReportInputsTest(unittest.TestCase):
    def test_cli_rejects_nonbaseline_asset(self):
        with tempfile.TemporaryDirectory() as temp:
            directory = Path(temp)
            scenarios = directory / "tune.tsv"
            scenarios.write_text(ScenarioSplitTest.HEADER + ScenarioSplitTest.TUNE_ROW, encoding="utf-8")
            different_asset = directory / "different.gz"
            different_asset.touch()
            output = directory / "output"
            result = subprocess.run(
                [sys.executable, search.__file__, scenarios, different_asset, output, "--baseline-only",
                 "--c-asset", different_asset], capture_output=True, encoding="utf-8", check=False,
            )
            self.assertEqual(2, result.returncode)
            self.assertIn("基準 C の SHA-256 が一致しません", result.stderr)
            self.assertFalse(output.exists())

    def test_report_hashes_personal_dictionary_and_gradle_init_script(self):
        with tempfile.TemporaryDirectory() as temp:
            directory = Path(temp)
            path = directory / "scenarios.tsv"
            path.write_text(ScenarioSplitTest.HEADER + ScenarioSplitTest.TUNE_ROW, encoding="utf-8")
            dictionary = directory / "dictionary"
            dictionary.touch()
            argv = [search.__file__, str(path), str(dictionary), str(directory / "output"), "--baseline-only", "--c-asset", str(dictionary)]
            with (
                patch.object(sys, "argv", argv),
                patch.object(search, "C_ASSET_SHA256", search.digest(dictionary)),
                patch.object(search, "ReplayServer"),
                patch.object(search, "measure") as measure,
            ):
                search.main()

        report = measure.call_args.args[1]
        for name, relative in (
            ("personal_dictionary", "scripts/prediction/fixtures/personal.skk"),
            ("replay_init", "scripts/prediction/optimize/replay.init.gradle"),
        ):
            with self.subTest(name=name):
                self.assertEqual(report["inputs"][name], {
                    "path": relative, "sha256": search.digest(search.ROOT / relative),
                })
        self.assertEqual(report["inputs"]["ordinary"]["sha256"], search.digest(search.HERE / "ordinary.py"))
        self.assertEqual(report["selection_protocol"], search.SELECTION_PROTOCOL)
        self.assertEqual(report["minutes"], 30)
        self.assertRegex(report["replay_source"]["sha256"], r"^[0-9a-f]{64}$")

    def test_source_digest_includes_working_files_without_git(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            for name in (*search.REPLAY_BUILD_FILES, "app/src/main/App.kt", "core/src/main/Core.kt"):
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text("before", encoding="utf-8")

            baseline = search.replay_source(root)
            self.assertNotIn("git_head", baseline)
            (root / "local.properties").write_text("unrelated", encoding="utf-8")
            self.assertEqual(search.replay_source(root), baseline)

            for name in ("app/src/main/App.kt", "core/src/main/Core.kt", "settings.gradle.kts"):
                with self.subTest(name=name):
                    path = root / name
                    path.write_text("after", encoding="utf-8")
                    self.assertNotEqual(search.replay_source(root)["sha256"], baseline["sha256"])
                    path.write_text("before", encoding="utf-8")
                    self.assertEqual(search.replay_source(root), baseline)

            app = root / "app/src/main/App.kt"
            app.rename(app.with_name("Renamed.kt"))
            self.assertNotEqual(search.replay_source(root)["sha256"], baseline["sha256"])


class OptunaPipelineTest(unittest.TestCase):
    KEYS = {
        (domain, domain, "1", layout)
        for domain in ("web", "chat") for layout in ("ten", "qwerty")
    }

    def test_inventory_suggests_shared_log_thresholds_across_the_observed_ranges(self):
        factory = SimpleNamespace(max_count=400, max_transition_count=200)
        distributions = search.optuna.distributions
        for params in (
            {"inventoryMinCount": 1, "inventoryMinProbability": 1 / 400,
             "inventoryTransitionMinCount": 1, "inventoryTransitionScale": 0.0},
            {"inventoryMinCount": 401, "inventoryMinProbability": 1.0,
             "inventoryTransitionMinCount": 201, "inventoryTransitionScale": 2.0},
        ):
            with self.subTest(params=params):
                trial = search.optuna.trial.FixedTrial(params)
                self.assertEqual(search.inventory_config(trial, factory), params)
                self.assertEqual(trial.distributions, {
                    "inventoryMinCount": distributions.IntDistribution(1, 401, log=True),
                    "inventoryMinProbability": distributions.FloatDistribution(1 / 400, 1.0, log=True),
                    "inventoryTransitionMinCount": distributions.IntDistribution(1, 201, log=True),
                    "inventoryTransitionScale": distributions.CategoricalDistribution([0.0, 0.5, 1.0, 2.0]),
                })

    def run_studies(self, output, *, primary_totals=(7, 8), primary_failure=False):
        keys = self.KEYS
        ready = set()

        class Replay:
            def __init__(self, *_args):
                pass

            def wait_ready(self):
                ready.add(self)

            def run(self, label, config):
                if self not in ready:
                    raise AssertionError("再生サーバーが起動していません")
                asset = config.get("asset")
                if isinstance(asset, str):
                    candidate = output / asset
                    if not candidate.is_file() or candidate.name != f"{label}.tsv.gz":
                        raise AssertionError(candidate)
                if label in ("C", "B", "D") or label.startswith(("promotion_", "ranking_")):
                    if asset != output / "C.gz":
                        raise AssertionError(asset)
                total = {"tpe_000": 13, "tpe_001": primary_totals[0], "tpe_002": primary_totals[1],
                         "random_002": 6}.get(label, 10)
                search.write_properties(output / f"{label}.properties", config)
                rows = dict.fromkeys(keys, ReplayRow(total, 14 - total, "ok"))
                if primary_failure and label == "tpe_001":
                    rows["web", "web", "1", "ten"] = ReplayRow(0, 0, "unsupported")
                return rows, 0.0

            def __exit__(self, *_args):
                pass

        class Factory:
            max_count, max_transition_count = 400, 200

            def write(self, path, config):
                path.write_text(json.dumps(config, sort_keys=True), encoding="utf-8")
                return {"sha256": search.digest(path)}

        # 実際の Optuna を使い、各スタディが時間制限に達するまで時計を 10 秒ずつ進めます。
        class StudyClock:
            ticks = local()

            @classmethod
            def now(cls):
                seconds = getattr(cls.ticks, "seconds", 0)
                cls.ticks.seconds = seconds + 10
                return datetime(2027, 1, 1) + timedelta(seconds=seconds)

        args = SimpleNamespace(
            output=output, scenarios=None, dictionary=None, mode="seeded", timeout=1,
            loaded_pool={"candidates": []}, asset_factory=Factory(), baseline_only=False, fixed_only=False,
            phase="tune", minutes=1, study_workers=3,
            prior_asset=output / "A.gz", c_asset=output / "C.gz", learned=search.HERE / "search-learned.json",
        )
        report = {"entries": {}, "studies": {}, "selection_sha256": None, "selection_asset_sha256": None}
        metric = Mock()
        metric.evaluate.side_effect = lambda label, rows: {"added_actions": 1 if label == "tpe_001" else 0}
        optimize = search.optuna.study.Study.optimize
        optimize_calls = []

        def observed_optimize(study, objective, **kwargs):
            self.assertEqual(len(ready), args.study_workers)
            optimize_calls.append((study.study_name, kwargs))
            return optimize(study, objective, **kwargs)

        with (
            patch.object(search.ordinary, "Ordinary", return_value=metric),
            patch.object(search, "manual_diagnostics", return_value={}),
            patch.object(search, "ReplayServer", Replay),
            patch.object(search.optuna, "create_study", wraps=search.optuna.create_study) as create_study,
            patch.object(search.optuna.samplers, "RandomSampler", wraps=search.optuna.samplers.RandomSampler) as random_sampler,
            patch.object(search.optuna.study.Study, "optimize", new=observed_optimize),
            patch.object(search.optuna.study._optimize, "datetime", SimpleNamespace(datetime=StudyClock)),
        ):
            search.measure(args, report, Replay(), keys)

        random_sampler.assert_called_once_with()
        self.assertEqual(len(create_study.call_args_list), len(search.STUDY_NAMES))
        for call in create_study.call_args_list:
            expected = {"storage", "study_name"}
            if call.kwargs["study_name"] == "random":
                expected.add("sampler")
            self.assertEqual(call.args, ())
            self.assertEqual(call.kwargs.keys(), expected)

        self.assertEqual(dict(optimize_calls), dict.fromkeys(search.STUDY_NAMES, {"timeout": 60}))
        self.assertEqual(set(report["studies"]), set(search.STUDY_NAMES))
        self.assertEqual(
            set(report["entries"]), set("ABCD") | {
                f"{name}_{index:03d}" for name in search.STUDY_NAMES for index in range(3)
            },
        )
        self.assertTrue(report["complete"])
        self.assertEqual(json.loads((output / "report.json").read_text(encoding="utf-8")), report)
        storage = f"sqlite:///{output / 'study.sqlite3'}"
        for name in search.STUDY_NAMES:
            study = search.optuna.load_study(storage=storage, study_name=name)
            self.assertEqual(
                report["studies"][name],
                {"trials": 3, "best_trial": f"{name}_{study.best_trial.number:03d}"},
            )
            for trial in study.trials:
                label = f"{name}_{trial.number:03d}"
                entry = report["entries"][label]
                self.assertEqual(entry["trial"], {"params": trial.params})
                self.assertNotIn("fixed_params", trial.system_attrs)
                self.assertFalse(trial.user_attrs)
                self.assertEqual(entry["action_ratio"], trial.value)
                if name in (*search.JOINT_STUDIES, "inventory"):
                    self.assertEqual(entry["asset"]["config"], {
                        key: value for key, value in trial.params.items() if key not in entry["config"]
                    })
                    self.assertEqual(len(entry["asset"]["config"]), 4)
                    self.assertEqual((output / entry["asset"]["path"]).read_text(encoding="utf-8"),
                                     json.dumps(entry["asset"]["config"], sort_keys=True))
                else:
                    self.assertIsNone(entry["asset"])
                    self.assertEqual(entry["config"], trial.params)
        return report

    def test_archives_primary_best_with_ordinary_added_actions_and_replay_failure(self):
        with tempfile.TemporaryDirectory() as temp:
            output = Path(temp)
            report = self.run_studies(output, primary_totals=(3, 8), primary_failure=True)
            self.assertEqual(report["selected"], "tpe_001")
            selected = report["entries"][report["selected"]]
            self.assertEqual(selected["new_failures"], 1)
            self.assertEqual(selected["ordinary_units"]["added_actions"], 1)
            self.assertLess(selected["action_ratio"], report["entries"]["tpe_002"]["action_ratio"])
            self.assertLess(report["entries"]["random_002"]["action_ratio"], selected["action_ratio"])
            frozen = output / "selection.properties"
            asset = search.frozen_asset(frozen)
            self.assertEqual(asset, output / search.SELECTION_ASSET)
            self.assertEqual(asset.read_bytes(), (output / selected["asset"]["path"]).read_bytes())
            self.assertEqual(report["selection_sha256"], search.digest(frozen))
            self.assertEqual(report["selection_asset_sha256"], search.digest(asset))

    def test_archives_primary_best_even_when_it_does_not_improve_baseline(self):
        with tempfile.TemporaryDirectory() as temp:
            output = Path(temp)
            report = self.run_studies(output, primary_totals=(11, 12))
            self.assertEqual(report["selected"], "tpe_001")
            self.assertEqual(report["entries"][report["selected"]]["action_ratio"], 1.1)
            self.assertIsNotNone(search.frozen_asset(output / "selection.properties"))


class CandidateReplayTest(unittest.TestCase):
    def test_assetless_candidate_escapes_fallback_path_and_preserves_properties(self):
        original = b"# selected\r\npromotion=false\r\n"
        keys = {(domain, domain, "1", layout)
                for domain in ("web", "chat") for layout in ("ten", "qwerty")}
        rows = dict.fromkeys(keys, ReplayRow(10, 1, "ok"))
        for failed in (False, True):
            with self.subTest(failed=failed), tempfile.TemporaryDirectory() as temporary:
                output = Path(temporary)
                candidate = output / "candidate.properties"
                candidate.write_bytes(original)
                c_asset = output / r"c\release.gz"
                c_asset.touch()
                args = SimpleNamespace(
                    output=output, scenarios=None, loaded_pool=None, c_asset=c_asset, baseline_only=False,
                    phase="test", candidate=candidate, candidate_asset=None,
                )
                report = {"entries": {}, "inputs": {"candidate": {"sha256": search.digest(candidate)}}}

                def run(label, config):
                    if label == "selected_candidate":
                        expected = b"asset=" + output.as_posix().encode("utf-8") + rb"/c\\release.gz"
                        self.assertEqual(original + b"\n\n" + expected + b"\n", config.read_bytes())
                        if failed:
                            raise RuntimeError("再生失敗")
                    return rows, 0.0

                server = Mock()
                server.run.side_effect = run
                with (
                    patch.object(search.ordinary, "Ordinary"),
                    patch.object(search, "fixed_configs", return_value={}),
                    patch.object(search, "manual_diagnostics", return_value={}),
                    patch.object(search, "evaluate_model", return_value={
                        "action_ratio": 1.0, "cells": {}, "ordinary_units": {"added_actions": 0},
                        "new_failures": 0,
                    }),
                ):
                    if failed:
                        with self.assertRaisesRegex(RuntimeError, "再生失敗"):
                            search.measure(args, report, server, keys)
                    else:
                        search.measure(args, report, server, keys)
                self.assertEqual(original, candidate.read_bytes())
                self.assertEqual(original, (output / "selected_candidate.properties").read_bytes())


class PairedReplayTest(unittest.TestCase):
    def setUp(self):
        self.keys = [
            (domain, f"{domain}-doc", str(sentence), layout)
            for domain in ("web", "chat")
            for sentence in range(100)
            for layout in ("ten", "qwerty")
        ]
        self.baseline = {key: ReplayRow(200, 20, "ok") for key in self.keys}
        self.paired = Paired(self.baseline)

    def evaluate(self, trial, ordinary_added_actions=0, lost=0, gained=0, paired=None):
        ordinary = Mock()
        ordinary.evaluate.return_value = {"added_actions": ordinary_added_actions, "lost": lost, "gained": gained}
        result = search.evaluate_model(paired or self.paired, ordinary, "candidate", trial)
        ordinary.evaluate.assert_called_once_with("candidate", trial)
        return result

    def test_uses_all_cells_with_equal_weight(self):
        baseline = {
            key: ReplayRow(100 if key[0] == "chat" else 200, 20, "ok")
            for key in self.keys
        }
        alternative = {
            key: ReplayRow(50 if key[0] == "chat" else 200, 20, "ok")
            for key in self.keys
        }
        result = self.evaluate(alternative, paired=Paired(baseline))
        self.assertAlmostEqual(result["action_ratio"], 0.75)
        self.assertEqual(result["cells"]["chat/ten"]["wins"], 100)
        self.assertEqual(result["cells"]["web/ten"]["wins"], 0)

    def test_reports_sentence_losses_and_lost_predictions(self):
        alternative = self.baseline.copy()
        for key in self.keys[:8]:
            alternative[key] = ReplayRow(199 if int(key[2]) % 2 else 201, 20, "ok")
        alternative[self.keys[-1]] = ReplayRow(100, 20, "ok")
        result = self.evaluate(alternative, lost=2, gained=1)
        self.assertLess(result["action_ratio"], 1)
        self.assertEqual(result["cells"]["web/ten"]["loss_rate"], 0.02)
        self.assertEqual(result["ordinary_units"]["lost"], 2)

    def test_reports_cell_regression_with_average_improvement(self):
        alternative = {key: ReplayRow(190, 20, "ok") if key[0] == "chat" else row
                       for key, row in self.baseline.items()}
        alternative[self.keys[0]] = ReplayRow(260, 20, "ok")
        result = self.evaluate(alternative, ordinary_added_actions=-2)
        self.assertLess(result["action_ratio"], 1)
        self.assertEqual(result["cells"]["web/ten"]["loss_rate"], 0.01)
        self.assertGreater(result["cells"]["web/ten"]["action_ratio"], 1.0025)

    def test_failures_are_penalized_and_baseline_support_stays_fixed(self):
        failed = self.keys[0]
        baseline_failure = self.keys[-1]
        self.baseline[baseline_failure] = ReplayRow(0, 0, "unsupported")
        alternative = {key: ReplayRow(100, 20, "ok") for key in self.keys if key != failed}
        result = self.evaluate(alternative, paired=Paired(self.baseline))
        self.assertEqual(result["new_failures"], 1)
        self.assertEqual(result["recovered_baseline_failures"], 1)
        self.assertEqual(result["cells"]["chat/qwerty"]["pairs"], 99)
        self.assertLess(result["action_ratio"], 1)
        self.assertEqual(result["cells"]["web/ten"]["actions_with_failure_charge"], 10300)

    def test_manual_replay_and_upper_bound_agree_with_baseline(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "C.upper.tsv"
            path.write_text(
                "model\tdomain\tdoc\tsentence\tlayout\tmanual\tsaved_upper\tstatus\n"
                "C\tweb\tw\ts\tten\t13\t9\tok\n",
                encoding="utf-8",
            )
            diagnostics = manual_diagnostics(path, {("web", "w", "s", "ten"): ReplayRow(11, 2, "ok")})
            self.assertEqual(diagnostics["web/ten"]["paired_upper_saved"], 9)
            self.assertEqual(diagnostics["web/ten"]["paired_manual_actions"], 13)
            self.assertAlmostEqual(diagnostics["web/ten"]["paired_c_savings_fraction"], 2 / 13)

    def test_rejects_duplicate_or_wrong_model_rows(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "C.tsv"
            header = "model\tdomain\tdoc\tsentence\tlayout\ttotal\tsaved\tstatus\n"
            row = "C\tweb\tdoc\t1\tten\t100\t1\tok\n"
            path.write_text(header + row + row, encoding="utf-8")
            with self.assertRaises(ValueError):
                read_rows(path, "C")
            path.write_text(header + row, encoding="utf-8")
            with self.assertRaises(ValueError):
                read_rows(path, "D")


if __name__ == "__main__":
    unittest.main()
