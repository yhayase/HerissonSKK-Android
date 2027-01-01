from collections import Counter
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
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
                            "--phase", "tune", "--prior-asset", dictionary,
                        ],
                        capture_output=True, encoding="utf-8", check=False,
                    )
                    self.assertEqual(result.returncode, 2, result.stderr)
                    self.assertIn(message, result.stderr)
                    self.assertFalse(output.exists())


class ReportInputsTest(unittest.TestCase):
    def test_report_hashes_personal_dictionary_and_gradle_init_script(self):
        with tempfile.TemporaryDirectory() as temp:
            directory = Path(temp)
            path = directory / "scenarios.tsv"
            path.write_text(ScenarioSplitTest.HEADER + ScenarioSplitTest.TUNE_ROW, encoding="utf-8")
            dictionary = directory / "dictionary"
            dictionary.touch()
            argv = [search.__file__, str(path), str(dictionary), str(directory / "output"), "--baseline-only"]
            with (
                patch.object(sys, "argv", argv),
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
    def test_parallel_studies_evaluate_and_freeze_the_same_inventory_starts(self):
        self.check_parallel_studies(retain_baseline=False)

    def test_combined_start_uses_c_only_when_independent_inventory_selects_it(self):
        self.check_parallel_studies(retain_baseline=True)

    def check_parallel_studies(self, retain_baseline):
        keys = {(domain, domain, "1", layout) for domain in ("web", "chat") for layout in ("ten", "qwerty")}
        baseline = dict.fromkeys(keys, ReplayRow(10, 2, "ok"))

        class Replay:
            def __init__(self, *_args):
                pass

            def run(self, label, config):
                asset = config.get("asset")
                if isinstance(asset, str):
                    candidate = output / asset
                    if not candidate.is_file() or candidate.name != f"{label}.tsv.gz":
                        raise AssertionError(candidate)
                improved = isinstance(asset, str) and asset.endswith("_001.tsv.gz")
                total = 9 if improved and not (retain_baseline and label.startswith("inventory_")) else 10
                return dict.fromkeys(keys, ReplayRow(total, 12 - total, "ok")), 0.0

            def __exit__(self, *_args):
                pass

        class Factory:
            def __init__(self, *_args):
                pass

            def write(self, path, config):
                path.write_text(json.dumps(config, sort_keys=True), encoding="utf-8")
                return {"sha256": search.digest(path)}

        with tempfile.TemporaryDirectory() as temp:
            output = Path(temp)
            args = SimpleNamespace(
                output=output, scenarios=None, dictionary=None, mode="fresh", timeout=1,
                loaded_pool={"candidates": []}, baseline_only=False, fixed_only=False,
                phase="tune", trials=5, independent_trials=4, study_workers=3,
                seed=77, prior_asset=search.C_ASSET, learned=search.HERE / "search-learned.json",
            )
            report = {"entries": {}, "studies": {}, "selection_sha256": None, "selection_asset_sha256": None}
            metric = Mock()
            metric.evaluate.return_value = {"added_actions": 0}
            with (
                patch.object(search.ordinary, "Ordinary", return_value=metric),
                patch.object(search, "manual_diagnostics", return_value={}),
                patch.object(search, "ReplayServer", Replay),
                patch.object(search.inventory, "AssetFactory", Factory),
            ):
                search.measure(args, report, Replay(), baseline.keys())

            self.assertTrue(report["complete"])
            self.assertEqual(report["selected"], "tpe_001")
            frozen = output / "selection.properties"
            self.assertEqual(search.frozen_asset(frozen), output / search.SELECTION_ASSET)
            self.assertEqual(report["selection_sha256"], search.digest(frozen))
            self.assertEqual(report["selection_asset_sha256"], search.digest(search.frozen_asset(frozen)))
            for name in search.JOINT_STUDIES:
                trials = [report["entries"][f"{name}_{i:03d}"] for i in range(5)]
                self.assertEqual([entry["trial"]["start"] for entry in trials], ["C", "narrow", "broad", "independent", None])
                self.assertEqual(trials[1]["asset"]["config"], search.INVENTORY_STARTS[0])
                self.assertEqual(trials[2]["asset"]["config"], search.INVENTORY_STARTS[1])
                self.assertIsNone(trials[0]["asset"])
                if retain_baseline:
                    self.assertIsNone(trials[3]["asset"])
                    self.assertNotIn("inventoryCapBin", trials[3]["trial"]["params"])
                else:
                    self.assertEqual(trials[3]["asset"]["config"], search.INVENTORY_STARTS[0])
                self.assertIsNotNone(trials[4]["asset"])
                self.assertNotIn("inventoryUseBase", trials[4]["trial"]["params"])
                self.assertEqual(report["studies"][name]["trials"], 5)
            for name in search.INDEPENDENT_STUDIES:
                self.assertEqual(report["studies"][name]["trials"], 4)
                self.assertEqual(report["entries"][f"{name}_000"]["action_ratio"], 1)

    def test_each_inventory_branch_samples_every_cap_uniformly(self):
        for retain, minimum in ((True, 22), (False, 0)):
            config = {**search.INVENTORY_STARTS[1], "inventoryRetainC": retain}
            params = search.inventory_params(config)
            caps = Counter(
                search.effective_inventory({**params, "inventoryCapBin": bin_index})["inventoryMaxChunks"]
                for bin_index in range(search.CAP_BINS)
            )
            self.assertEqual(caps, dict.fromkeys(range(minimum, 36), search.CAP_BINS // (36 - minimum)))
            for cap in range(minimum, 36):
                expected = {**config, "inventoryMaxChunks": cap}
                self.assertEqual(search.effective_inventory(search.inventory_params(expected)), expected)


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
        self.assertTrue(result["eligible"])
        self.assertEqual(result["cells"]["chat/ten"]["wins"], 100)
        self.assertEqual(result["cells"]["web/ten"]["wins"], 0)

    def test_sentence_losses_and_lost_predictions_do_not_block_when_ordinary_cost_is_balanced(self):
        alternative = self.baseline.copy()
        for key in self.keys[:8]:
            alternative[key] = ReplayRow(199 if int(key[2]) % 2 else 201, 20, "ok")
        alternative[self.keys[-1]] = ReplayRow(100, 20, "ok")
        result = self.evaluate(alternative, lost=2, gained=1)
        self.assertLess(result["action_ratio"], 1)
        self.assertEqual(result["cells"]["web/ten"]["loss_rate"], 0.02)
        self.assertEqual(result["ordinary_units"]["lost"], 2)
        self.assertTrue(result["eligible"])

    def test_cell_regression_does_not_block_when_the_average_and_ordinary_cost_improve(self):
        alternative = {key: ReplayRow(190, 20, "ok") if key[0] == "chat" else row
                       for key, row in self.baseline.items()}
        alternative[self.keys[0]] = ReplayRow(260, 20, "ok")
        result = self.evaluate(alternative, ordinary_added_actions=-2)
        self.assertLess(result["action_ratio"], 1)
        self.assertEqual(result["cells"]["web/ten"]["loss_rate"], 0.01)
        self.assertGreater(result["cells"]["web/ten"]["action_ratio"], 1.0025)
        self.assertTrue(result["eligible"])

    def test_added_ordinary_actions_block_even_when_the_whole_sentence_cost_improves(self):
        better = {key: ReplayRow(170, 20, "ok") for key in self.keys}
        best = {key: ReplayRow(100, 20, "ok") for key in self.keys}
        entries = {
            "better": self.evaluate(better),
            "best": self.evaluate(best, ordinary_added_actions=1),
            "C": self.evaluate(self.baseline, ordinary_added_actions=-3),
        }
        self.assertFalse(entries["best"]["eligible"])
        self.assertFalse(entries["C"]["eligible"])
        self.assertEqual(search.best_entries(entries, entries), ("best", "better"))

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
        self.assertFalse(result["eligible"])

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
