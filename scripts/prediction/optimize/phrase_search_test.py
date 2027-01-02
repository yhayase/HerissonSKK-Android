import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

import optuna
from optuna import distributions

from . import phrase_search, search


REPLAY_PARAMS = {
    "weakSlots": 0, "strongSlots": 3, "weakCount": 16, "strongCount": 1,
    "minContextLength": 3, "strongMinLength": 2, "weakShare": 0.05, "strongShare": 0.0,
    "promotionMaxRank": 8, "append": False, "promotion": True,
    "frequencyWeight": 0.60, "openingWeight": 0.10, "anchorWeight": 1.5, "suffixWeight": 0.5,
    "recentWeight": 0.75, "skkOrderWeight": 0.0, "keysWeight": -0.25,
    "chunkBonus": 1.5, "lengthBonus": 0.20,
}
TRANSITION_PARAMS = {"inventoryTransitionMinCount": 14_148, "inventoryTransitionScale": 0.5}


class MainTest(unittest.TestCase):
    def test_closes_replay_server_on_success_and_error(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            scenarios = root / "tune.tsv"
            scenarios.write_text("\t".join(search.SCENARIO_FIELDS) + "\n" + "".join(
                f"tune\t{domain}\tdoc\t{sentence}\tあ\tあ\n"
                for domain in ("web", "chat") for sentence in range(200)
            ), encoding="utf-8")
            input_file = root / "input"
            input_file.touch()
            for early in (False, True):
                output = root / f"output-{early}"
                argv = ["phrase_search.py", str(scenarios), str(input_file), str(output), "--pool", str(input_file),
                        "--c-asset", str(input_file), "--prior-asset", str(input_file)]
                server = Mock(spec=search.ReplayServer)
                with (
                    self.subTest(early=early),
                    patch.object(sys, "argv", argv),
                    patch.object(search, "C_ASSET_SHA256", search.digest(input_file)),
                    patch.object(phrase_search.inventory, "load_fixed_pool", return_value={"candidates": []}),
                    patch.object(phrase_search.inventory, "AssetFactory"),
                    patch.object(search, "ReplayServer", return_value=server),
                    patch.object(optuna.logging, "set_verbosity"),
                    patch.object(phrase_search, "run", side_effect=ValueError("試行失敗") if early else None) as run,
                ):
                    if early:
                        with self.assertRaisesRegex(ValueError, "試行失敗"):
                            phrase_search.main()
                        server.close.assert_called_once_with(early=True)
                    else:
                        phrase_search.main()
                        server.close.assert_called_once_with()
                    self.assertIs(run.call_args.args[1], server)


class SearchSpaceTest(unittest.TestCase):
    def test_all_phrases_and_the_exact_22_other_distributions(self):
        surfaces = [f"あ{i}" for i in range(3_512)]
        flags = {f"phrase_{surface}": i % 2 == 0 for i, surface in enumerate(surfaces)}
        trial = optuna.trial.FixedTrial({**flags, **TRANSITION_PARAMS, **REPLAY_PARAMS})
        asset, replay = phrase_search.trial_config(trial, surfaces)
        self.assertEqual(asset, {**flags, **TRANSITION_PARAMS})
        self.assertEqual(replay, REPLAY_PARAMS)
        self.assertEqual(len(trial.params), 3_534)
        ints = distributions.IntDistribution
        category = distributions.CategoricalDistribution
        floats = distributions.FloatDistribution
        self.assertEqual(trial.distributions, {
            **dict.fromkeys(flags, category([False, True])),
            "inventoryTransitionMinCount": ints(1, 14_148, log=True),
            "inventoryTransitionScale": category([0, 0.5, 1, 2]),
            "weakSlots": ints(0, 2), "strongSlots": ints(0, 3),
            "weakCount": category([4, 8, 16]), "strongCount": category([1, 2, 4]),
            "minContextLength": ints(1, 3), "strongMinLength": ints(2, 3),
            "weakShare": category([0, 0.01, 0.05]), "strongShare": category([0, 0.01, 0.05]),
            "promotionMaxRank": category([8, 16, 32, 2_147_483_647]),
            "append": category([True, False]), "promotion": category([True, False]),
            "frequencyWeight": floats(0.10, 0.60, step=0.05), "openingWeight": floats(0.10, 0.60, step=0.05),
            "anchorWeight": floats(0.5, 1.5, step=0.25), "suffixWeight": floats(0.5, 1.5, step=0.25),
            "recentWeight": floats(0, 0.75, step=0.05), "skkOrderWeight": floats(0, 1.5, step=0.25),
            "keysWeight": floats(-0.25, 0.50, step=0.05), "chunkBonus": floats(-0.5, 1.5, step=0.25),
            "lengthBonus": floats(0, 0.20, step=0.05),
        })

    def test_report_and_archive_follow_best_trial_with_failure_and_ratio_above_one(self):
        keys = [(domain, domain, "1", layout) for domain, layout in (
            ("web", "ten"), ("web", "qwerty"), ("chat", "ten"), ("chat", "qwerty"),
        )]
        surfaces = ("あい", "いう")
        params = {"phrase_あい": False, "phrase_いう": True, **TRANSITION_PARAMS, **REPLAY_PARAMS}
        baseline = {key: search.ReplayRow(20 if index == 0 else 10, 0, "ok")
                    for index, key in enumerate(keys)}
        best = {key: search.ReplayRow(8, 0, "ok") for key in keys[1:]}
        best[keys[0]] = search.ReplayRow(0, 0, "unsupported")
        worse = {key: search.ReplayRow(26 if index == 0 else 13, 0, "ok") for index, key in enumerate(keys)}

        def simulate(study, objective, **kwargs):
            self.assertEqual(kwargs, {"timeout": 1800})
            self.assertIs(type(study.sampler), optuna.samplers.TPESampler)
            self.assertEqual(study.get_trials(), [])
            for index in range(2):
                trial = optuna.trial.FixedTrial(params, number=index)
                value = objective(trial)
                study.add_trial(optuna.trial.create_trial(value=value, params=trial.params,
                                                           distributions=trial.distributions))

        def create_asset(path, config):
            path.write_text(json.dumps(config, ensure_ascii=False), encoding="utf-8")
            return {"sha256": search.digest(path)}

        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory)
            asset = output / "baseline.gz"
            replay = Mock()
            replay.run.side_effect = [(baseline, 1), (best, 2), (worse, 3)]
            factory = Mock()
            factory.write.side_effect = create_asset
            with patch.object(optuna.study.Study, "optimize", new=simulate):
                phrase_search.run(output, replay, asset, factory, surfaces, set(keys), {})
            self.assertEqual(replay.run.call_args_list[0].args, ("C", {"asset": str(asset)}))
            self.assertEqual(replay.run.call_args_list[1].args,
                             ("trial_0000", {**REPLAY_PARAMS, "asset": "trial_0000.tsv.gz"}))
            self.assertEqual(factory.write.call_args_list[0].args[1],
                             {name: value for name, value in params.items() if name not in REPLAY_PARAMS})
            report = json.loads((output / "report.json").read_text(encoding="utf-8"))
            winner = json.loads((output / "best-trial.json").read_text(encoding="utf-8"))
            self.assertTrue(report["complete"])
            self.assertEqual(report["best_trial"], 0)
            self.assertAlmostEqual(report["best_value"], 1.1)
            self.assertEqual(winner["params"], params)
            self.assertEqual(winner["cells"]["web/ten"]["actions_with_failure_charge"], 40)
            self.assertEqual(winner["cells"]["web/ten"]["failures"], 1)
            self.assertEqual((output / "selection-phrases.tsv").read_text(encoding="utf-8"), "surface\nいう\n")
            self.assertEqual((output / "selection.tsv.gz").read_bytes(), (output / "trial_0000.tsv.gz").read_bytes())
            self.assertEqual(search.frozen_asset(output / "selection.properties"), output / "selection.tsv.gz")
            storage = f"sqlite:///{output / 'study.sqlite3'}"
            self.assertEqual(optuna.get_all_study_names(storage=storage), [phrase_search.STUDY_NAME])
            study = optuna.load_study(study_name=phrase_search.STUDY_NAME, storage=storage)
            self.assertEqual(study.best_trial.params, params)
            self.assertEqual([trial.value for trial in study.trials], [row["value"] for row in report["trials"]])
            summary = (output / "summary.md").read_text(encoding="utf-8")
            for label in phrase_search.CELL_LABELS.values():
                self.assertIn(f"| {label} |", summary)


if __name__ == "__main__":
    unittest.main()
