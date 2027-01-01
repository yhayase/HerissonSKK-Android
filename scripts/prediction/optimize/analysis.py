#!/usr/bin/env python3
"""完了した再生結果から、基準 C と対にした集計を JSON で出力します。"""

import argparse
import json
from pathlib import Path
import re
from tempfile import TemporaryDirectory

import numpy as np

if __package__:
    from . import ordinary, search
else:
    import ordinary
    import search


DOMAINS = ("web", "chat")
LAYOUTS = ("ten", "qwerty")
CELLS = {f"{domain}/{layout}" for domain in DOMAINS for layout in LAYOUTS}
MODEL_LABEL = re.compile(
    r"(?:[ABCD]|inventory_mask|inventory_trim|append_off|promotion_off|ranking_bonus|selected_candidate"
    r"|(?:tpe|random|inventory|promotion|ranking)_[0-9]+)"
)
DRAWS = 10_000
SEED = 77


def overall_intervals(paired, results, draws=DRAWS, seed=SEED):
    """文書または会話を領域ごとに復元抽出し、配列とモデルの対応を保ちます。"""
    labels = list(results)
    documents = {
        domain: sorted({key[1] for layout in LAYOUTS for key in paired.support[domain, layout]})
        for domain in DOMAINS
    }
    clusters = {domain: len(docs) for domain, docs in documents.items()}
    if min(clusters.values()) < 2:
        return dict.fromkeys(labels), clusters, 0
    rng = np.random.default_rng(seed)
    effect = np.zeros((draws, len(labels)))
    for domain, docs in documents.items():
        indexes = {doc: i for i, doc in enumerate(docs)}
        # 各クラスタの配列別に、基準操作数とモデルごとの削減操作数を保持します。
        totals = np.zeros((len(docs), len(LAYOUTS), 1 + len(labels)), dtype=np.int64)
        layout_indexes = {layout: i for i, layout in enumerate(LAYOUTS)}
        for layout, i in layout_indexes.items():
            for key in paired.support[domain, layout]:
                totals[indexes[key[1]], i, 0] += paired.baseline[key].total
        for column, label in enumerate(labels, start=1):
            for row in results[label]["paired_deltas"]:
                if row["domain"] == domain:
                    totals[indexes[row["doc"]], layout_indexes[row["layout"]], column] -= row["actions"]
        for start in range(0, draws, 128):
            stop = min(start + 128, draws)
            sampled = rng.integers(len(docs), size=(stop - start, len(docs)))
            sums = totals[sampled].sum(axis=1)
            cost = sums[:, :, :1]
            ratios = np.divide(sums[:, :, 1:], cost, where=cost > 0,
                               out=np.full(sums[:, :, 1:].shape, np.nan))
            effect[start:stop] += ratios.sum(axis=1) / len(CELLS)
    valid = effect[np.isfinite(effect[:, 0])]
    intervals = np.quantile(valid, [0.025, 0.975], axis=0).T.tolist() if len(valid) else [None] * len(labels)
    return dict(zip(labels, intervals)), clusters, len(valid)


def load_report(directory, phase):
    report = json.loads((directory / "report.json").read_text(encoding="utf-8"))
    if report["phase"] != phase or report["complete"] is not True:
        raise ValueError(f"完了した {phase} の report.json が必要です")
    if not set("ABCD") <= report["entries"].keys() or any(
        not MODEL_LABEL.fullmatch(label) for label in report["entries"]
    ):
        raise ValueError("再生済みのモデルまたはその識別子が不正です")
    if report["selection_protocol"] != search.SELECTION_PROTOCOL:
        raise ValueError("報告書の選定条件が一致しません")
    expected_inputs = search.SHARED_INPUTS | {"scenarios"}
    if phase == "test" and "selected_candidate" in report["entries"]:
        expected_inputs |= {"candidate"}
    if report["inputs"].keys() != expected_inputs:
        raise ValueError(f"{phase} の計測入力の項目が一致しません")
    for name, sha256 in {
        **{name: recorded["sha256"] for name, recorded in report["inputs"].items()},
        "replay_source": report["replay_source"]["sha256"],
    }.items():
        if not re.fullmatch(r"[0-9a-f]{64}", sha256):
            raise ValueError(f"{phase} の計測入力の SHA-256 が不正です ({name})")
    return report


def checked_input(report, name, override=None):
    recorded = report["inputs"][name]
    path = override if override is not None else Path(recorded["path"])
    if search.digest(path) != recorded["sha256"]:
        raise ValueError(f"計測時と入力の SHA-256 が一致しません ({name})")
    return path


def summarize(directory, report, scenarios_path, asset):
    scenarios = checked_input(report, "scenarios", scenarios_path)
    asset = checked_input(report, "asset_c", asset)
    checked_input(report, "ordinary", Path(ordinary.__file__))
    expected = search.expected_pairs(scenarios, report["phase"])
    baseline = search.read_rows(directory / "C.tsv", "C")
    if baseline.keys() != expected:
        raise ValueError("再生入力と基準 C の文・配列の組が一致しません")
    paired = search.Paired(baseline)
    if {f"{domain}/{layout}" for domain, layout in paired.support} != CELLS:
        raise ValueError("領域と配列の組が四つそろっていません")
    ordinary_units = ordinary.Ordinary(scenarios, asset, directory, baseline)
    results = {}
    for label, entry in sorted(report["entries"].items()):
        rows = baseline if label == "C" else search.read_rows(directory / f"{label}.tsv", label)
        result = search.evaluate_model(paired, ordinary_units, label, rows)
        if any(entry.get(name) != value for name, value in result.items()):
            raise ValueError(f"再生と検索の集計が一致しません ({label})")
        results[label] = result

    intervals, clusters, valid = overall_intervals(paired, results)
    manual = search.manual_diagnostics(directory / "C.upper.tsv", baseline)
    if manual != report["manual_diagnostics"]["cells"]:
        raise ValueError("再生と検索の手入力集計が一致しません")
    return {
        "mode": report["mode"],
        "bootstrap_document_or_dialogue_counts": clusters,
        "bootstrap_valid_draws": valid,
        "manual_diagnostics": manual,
        "models": {
            label: {
                "overall_action_ratio_vs_c": result["action_ratio"],
                "overall_savings_vs_c_fraction": 1 - result["action_ratio"],
                "overall_savings_vs_c_bootstrap_95": intervals[label],
                "eligible": result["eligible"],
                "new_failures": result["new_failures"],
                "recovered_baseline_failures": result["recovered_baseline_failures"],
                "cells": {name: {**cell, "savings_vs_c_fraction": 1 - cell["action_ratio"]}
                          for name, cell in sorted(result["cells"].items())},
                "ordinary_units": result["ordinary_units"],
            }
            for label, result in results.items()
        },
    }


def check_tune_selection(directory, report):
    entries = report["entries"]
    joint = report["budget_per_sampler"]
    independent = report["independent_budget"]
    if type(joint) is not int or joint < 2 or type(independent) is not int or independent < 0:
        raise ValueError("tune の試行数が不正です")
    budgets = dict.fromkeys(search.JOINT_STUDIES, joint)
    if independent:
        budgets.update(dict.fromkeys(search.INDEPENDENT_STUDIES, independent))
    if report["studies"].keys() != budgets.keys():
        raise ValueError("tune の探索の種類が一致しません")
    searched = []
    for name, budget in budgets.items():
        labels = [f"{name}_{i:03d}" for i in range(budget)]
        if any(label not in entries for label in labels):
            raise ValueError(f"tune の試行結果がそろっていません ({name})")
        unconstrained, eligible = search.best_entries(entries, labels)
        if report["studies"][name] != {
            "trials": budget, "best_unconstrained": unconstrained, "best_eligible": eligible,
        }:
            raise ValueError(f"tune の探索別の選定結果が一致しません ({name})")
        searched.extend(labels)
    if entries.keys() != set("ABCD") | search.one_factor_configs().keys() | set(searched):
        raise ValueError("tune の計測済みモデルが一致しません")
    unconstrained, selected = search.best_entries(entries, searched)
    if (report["best_unconstrained"], report["selected"]) != (unconstrained, selected):
        raise ValueError("tune の選定結果が一致しません")
    frozen = directory / "selection.properties"
    if selected is None:
        if report["selection_sha256"] is not None or frozen.exists():
            raise ValueError("基準 C を維持する tune に選定設定が含まれます")
        return "C", unconstrained
    with TemporaryDirectory() as temp:
        canonical = Path(temp) / "selection.properties"
        search.write_properties(canonical, entries[selected]["config"])
        if not search.digest(frozen) == report["selection_sha256"] == search.digest(canonical):
            raise ValueError("tune で固定した設定の SHA-256 が一致しません (candidate)")
    return selected, unconstrained


def check_test(directory, tune_report, test_report, selected):
    if tune_report["mode"] != test_report["mode"]:
        raise ValueError("tune と test の再生モードが一致しません")
    if tune_report["replay_source"]["sha256"] != test_report["replay_source"]["sha256"]:
        raise ValueError("tune と test の再生ソースの SHA-256 が一致しません (replay_source)")
    for name in sorted(search.SHARED_INPUTS):
        if tune_report["inputs"][name]["sha256"] != test_report["inputs"][name]["sha256"]:
            raise ValueError(f"tune と test の入力の SHA-256 が一致しません ({name})")
    test_label = "C" if selected == "C" else "selected_candidate"
    if test_report["entries"].keys() != set("ABCD") | {test_label}:
        raise ValueError("test で計測したモデルが tune の選定結果と一致しません")
    if test_report["studies"] or test_report["selected"] is not None or test_report["selection_sha256"] is not None:
        raise ValueError("test の報告書に探索または選定結果が含まれます")
    if selected != "C":
        checked_input(test_report, "candidate", directory / "selected_candidate.properties")
        if test_report["inputs"]["candidate"]["sha256"] != tune_report["selection_sha256"]:
            raise ValueError("tune と test の設定の SHA-256 が一致しません (candidate)")
    return test_label


def analyze(tune, test, tune_scenarios, test_scenarios, asset):
    tune_report = load_report(tune, "tune")
    tune_summary = summarize(tune, tune_report, tune_scenarios, asset)
    selected, unconstrained = check_tune_selection(tune, tune_report)
    output = {
        "selected_on_tune": selected,
        "best_unconstrained_on_tune": unconstrained,
        "selection_protocol": search.SELECTION_PROTOCOL,
        "tune_search": {name: tune_report[name] for name in
                        ("seed", "budget_per_sampler", "independent_budget", "optuna_version", "studies",
                         "selection_sha256")},
        "bootstrap": {"draws": DRAWS, "seed": SEED, "level": 0.95},
        "methods": {
            "paired_support": "基準 C が成功した文・配列を全モデルに使用し、新規失敗や欠落には C の操作数の倍を計上します。",
            "overall_savings": "基準 C に対する操作削減率を領域・配列の四条件で等重み平均します。",
            "bootstrap": "領域内で文書または会話を復元抽出し、モデル・配列を同時に集計した百分位区間です。"
                         "四条件の分母がそろった標本を使用します。いずれかの領域で文書または会話が一つ以下なら区間は null です。"
                         "tune の区間は同じデータでの探索後の記述値です。",
            "ordinary_units": "C の連語に該当しない入力単位を文・配列・単位位置で対応させ、"
                              "両モデルで再生できた単位の操作数差を全条件で合計します。",
        },
        "tune": tune_summary,
    }
    if test is not None:
        test_report = load_report(test, "test")
        output["selected_test_model"] = check_test(test, tune_report, test_report, selected)
        output["test"] = summarize(test, test_report, test_scenarios, asset)
    return output


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("tune", type=Path, help="完了した tune の出力ディレクトリー")
    parser.add_argument("--test", type=Path, help="完了した test の出力ディレクトリー")
    parser.add_argument("--tune-scenarios", type=Path, help="移動した tune の再生入力")
    parser.add_argument("--test-scenarios", type=Path, help="移動した test の再生入力")
    parser.add_argument("--asset-c", default=search.C_ASSET, type=Path, help="基準 C の同梱語彙")
    args = parser.parse_args()
    if args.test_scenarios is not None and args.test is None:
        parser.error("--test-scenarios には --test が必要です")
    try:
        output = analyze(args.tune, args.test, args.tune_scenarios, args.test_scenarios, args.asset_c)
    except (OSError, ValueError, KeyError) as error:
        parser.error(str(error))
    print(json.dumps(output, ensure_ascii=False, indent=2, allow_nan=False))


if __name__ == "__main__":
    main()
