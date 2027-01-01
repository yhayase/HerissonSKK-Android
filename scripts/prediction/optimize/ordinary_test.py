from dataclasses import dataclass
import gzip
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

if __package__:
    from . import ordinary
else:
    import ordinary


@dataclass(frozen=True)
class Result:
    total: int
    saved: int
    ok: bool


class OrdinaryTest(unittest.TestCase):
    TEN = ("web", "doc", "1", "ten")
    QWERTY = ("web", "doc", "1", "qwerty")
    CHAT_TEN = ("chat", "doc", "1", "ten")
    CHAT_QWERTY = ("chat", "doc", "1", "qwerty")
    BASE_UNITS = [(4, 2, 1), (8, 2, 1), (6, 6, 0), (7, 3, 1), (4, 4, 0), (2, 2, 0)]
    TRIAL_UNITS = [(4, 4, 0), (8, 8, 0), (6, 2, 1), (7, 5, 1), (4, 5, 0), (2, 2, 0)]

    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.path = Path(directory.name)
        self.scenarios = self.path / "scenarios.tsv"
        self.asset = self.path / "asset.gz"
        with gzip.open(self.asset, "wt", encoding="utf-8") as asset:
            for suffix in range(21):
                asset.write(f"L\tよみ\t接尾辞{suffix}\tchunk\t0\t0\n")
            asset.write("L\tよみ\t通常の語\tword\t0\t0\n")
        self.scenarios.write_text(
            "split\tdomain\tdoc\tsentence\tsurface\treading\n" +
            "".join(f"tune\tweb\tdoc\t1\t{surface}\tよみ\n" for surface in (
                "最初", "直前が変わる接尾辞0", "接尾辞0の続き", "通常の語", "読書", "最後",
            )) +
            "tune\tchat\tdoc\t1\t会話\tかいわ\n",
            encoding="utf-8",
        )
        self.baseline_units = {self.TEN: self.BASE_UNITS, self.QWERTY: self.BASE_UNITS,
                               self.CHAT_QWERTY: [(3, 3, 0)]}
        self.baseline = self.write_results("C", self.baseline_units)
        self.baseline[self.CHAT_TEN] = Result(0, 0, False)

    def write_results(self, label, by_pair):
        rows = {}
        with (self.path / f"{label}.units.tsv").open("w", encoding="utf-8") as output:
            output.write("model\tdomain\tdoc\tsentence\tlayout\tintent\tmanual\tactual\tpredicted\n")
            for key, units in by_pair.items():
                for intent, amounts in enumerate(units, start=1):
                    output.write("\t".join(map(str, (label, *key, intent, *amounts))) + "\n")
                rows[key] = Result(sum(actual for _, actual, _ in units),
                                   sum(manual - actual for manual, actual, _ in units), True)
        return rows

    def test_reports_selection_changes_and_actual_costs_on_matching_ordinary_units(self):
        metric = ordinary.Ordinary(self.scenarios, self.asset, self.path, self.baseline)
        trial = self.write_results(
            "trial", {self.TEN: self.TRIAL_UNITS, self.QWERTY: self.BASE_UNITS,
                      self.CHAT_QWERTY: [(3, 2, 1)], self.CHAT_TEN: [(3, 1, 1)]},
        )
        result = metric.evaluate("trial", trial)
        self.assertEqual(
            {field: result[field] for field in (
                "support_units", "matched_units", "unmatched_units", "new_failures", "added_actions",
                "lost", "gained", "retained", "unselected",
            )},
            {"support_units": 11, "matched_units": 11, "unmatched_units": 0, "new_failures": 0,
             "added_actions": 0, "lost": 1, "gained": 2, "retained": 3, "unselected": 5},
        )
        web_ten = result["cells"]["web/ten"]
        self.assertEqual(web_ten["added_actions"], 1)
        self.assertEqual(web_ten["lost_added_actions"], 2)
        self.assertEqual(web_ten["gained_added_actions"], -4)
        self.assertEqual(web_ten["retained_added_actions"], 2)
        self.assertEqual(web_ten["unselected_added_actions"], 1)
        self.assertEqual(result["cells"]["chat/ten"]["support_units"], 0)
        self.assertEqual(result["cells"]["chat/qwerty"]["added_actions"], -1)
        self.assertEqual(metric.evaluate("C", self.baseline)["added_actions"], 0)

    def test_pool_ending_is_excluded_even_when_absent_from_baseline_asset(self):
        metric = ordinary.Ordinary(self.scenarios, self.asset, self.path, self.baseline, {"読書"})
        trial = self.write_results("trial", {**self.baseline_units, self.TEN: self.TRIAL_UNITS})
        result = metric.evaluate("trial", trial)
        self.assertEqual(result["support_units"], 9)
        self.assertEqual(result["cells"]["web/ten"]["added_actions"], 0)
        self.assertTrue(metric.intents[self.TEN][2])

    def test_counts_one_prediction_covering_multiple_units_with_a_single_action_cost(self):
        metric = ordinary.Ordinary(self.scenarios, self.asset, self.path, self.baseline)
        grouped = [(4, 4, 1), (8, 0, 1), (6, 0, 1), *self.BASE_UNITS[3:]]
        trial = self.write_results("trial", {**self.baseline_units, self.TEN: grouped})

        cell = metric.evaluate("trial", trial)["cells"]["web/ten"]
        self.assertEqual((cell["gained"], cell["retained"]), (1, 2))
        self.assertEqual(cell["added_actions"], -4)

    def test_rejects_a_covered_unit_without_a_prior_tap_and_a_group_without_savings(self):
        metric = ordinary.Ordinary(self.scenarios, self.asset, self.path, self.baseline)
        for first_units, message in (
            ([(4, 0, 1), (8, 2, 1)], "先行する候補選択がありません"),
            ([(4, 4, 0), (8, 0, 1)], "先行する候補選択がありません"),
            ([(4, 12, 1), (8, 0, 1)], "選択で操作数が減っていません"),
        ):
            with self.subTest(first_units=first_units):
                trial = self.write_results(
                    "trial", {**self.baseline_units, self.TEN: first_units + self.BASE_UNITS[2:]},
                )
                with self.assertRaisesRegex(ValueError, message):
                    metric.evaluate("trial", trial)

    def test_failed_and_missing_pairs_explicitly_remove_units_from_matched_costs(self):
        metric = ordinary.Ordinary(self.scenarios, self.asset, self.path, self.baseline)
        trial = self.write_results("trial", {self.QWERTY: self.BASE_UNITS})
        trial[self.TEN] = Result(1, 0, False)
        result = metric.evaluate("trial", trial)
        self.assertEqual(result["new_failures"], 2)
        self.assertEqual(result["unmatched_units"], 6)
        self.assertEqual(result["matched_units"], 5)
        self.assertEqual(result["lost"], 0)
        self.assertEqual(result["added_actions"], 0)
        self.assertEqual(result["cells"]["web/ten"]["new_failures"], 1)
        self.assertEqual(result["cells"]["chat/qwerty"]["new_failures"], 1)

    def test_rejects_missing_duplicate_and_unexpected_units_even_with_valid_sentence_totals(self):
        metric = ordinary.Ordinary(self.scenarios, self.asset, self.path, self.baseline)
        trial = self.write_results("trial", self.baseline_units)
        path = self.path / "trial.units.tsv"
        lines = path.read_text(encoding="utf-8").splitlines(keepends=True)
        for contents, message in (
            (lines[:-1], "文節がそろっていません"),
            (lines + [lines[1]], "文節が重複しています"),
            (lines + [lines[-1].replace("\tqwerty\t", "\tten\t")], "文節と成功した再生結果の組が不正です"),
        ):
            with self.subTest(message=message):
                path.write_text("".join(contents), encoding="utf-8")
                with self.assertRaisesRegex(ValueError, message):
                    metric.evaluate("trial", trial)

    def test_rejects_changed_unit_manual_cost_even_if_sentence_totals_match(self):
        metric = ordinary.Ordinary(self.scenarios, self.asset, self.path, self.baseline)
        trial_units = self.BASE_UNITS.copy()
        trial_units[0] = (5, 2, 1)
        trial_units[1] = (7, 2, 1)
        trial = self.write_results("trial", {**self.baseline_units, self.TEN: trial_units})
        self.assertEqual(trial[self.TEN], self.baseline[self.TEN])
        with self.assertRaisesRegex(ValueError, "文節の手入力操作数が一致しません"):
            metric.evaluate("trial", trial)


if __name__ == "__main__":
    unittest.main()
