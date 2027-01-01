#!/usr/bin/env python3
"""完了した再生結果から、基準 C と対にした集計を JSON で出力します。"""

import argparse
import csv
import gzip
import json
from pathlib import Path
import re
from tempfile import TemporaryDirectory

import numpy as np

if __package__:
    from . import search
else:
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


def phrase_endings(asset):
    with gzip.open(asset, "rt", encoding="utf-8") as source:
        phrases = {fields[2] for fields in csv.reader(source, delimiter="\t", quoting=csv.QUOTE_NONE)
                   if len(fields) >= 4 and fields[0] == "L" and fields[3] == "chunk"}
    if not phrases or "" in phrases:
        raise ValueError("基準 C の語彙に連語の表記がありません")
    return tuple(sorted(phrases))


def phrase_sentences(scenarios, phrases):
    with scenarios.open(encoding="utf-8", newline="") as source:
        return {(row["domain"], row["doc"], row["sentence"])
                for row in csv.DictReader(source, delimiter="\t", quoting=csv.QUOTE_NONE)
                if row["surface"].endswith(phrases)}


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


def exposure_proxy(paired, results, cohort):
    domains = {}
    for domain in DOMAINS:
        ordinary = {key[:3] for layout in LAYOUTS for key in paired.support[domain, layout]} - cohort
        harmed = {layout: set() for layout in LAYOUTS}
        for row in results["paired_deltas"]:
            key = row["domain"], row["doc"], row["sentence"]
            if key in ordinary and row["actions"] > 0:
                harmed[row["layout"]].add(key)
        domains[domain] = {
            "ordinary_sentences": len(ordinary),
            "harmed_ordinary_sentences": len(set.union(*harmed.values())),
            "cells": {
                layout: {
                    "ordinary_pairs": sum(key[:3] in ordinary for key in paired.support[domain, layout]),
                    "harmed_ordinary_pairs": len(harmed[layout]),
                }
                for layout in LAYOUTS
            },
        }
    return domains


def load_report(directory, phase):
    report = json.loads((directory / "report.json").read_text(encoding="utf-8"))
    if report["phase"] != phase or report["complete"] is not True:
        raise ValueError(f"完了した {phase} の report.json が必要です")
    if not set("ABCD") <= report["entries"].keys() or any(
        not MODEL_LABEL.fullmatch(label) for label in report["entries"]
    ):
        raise ValueError("再生済みのモデルまたはその識別子が不正です")
    return report


def checked_input(report, name, override=None):
    recorded = report["inputs"][name]
    path = override if override is not None else Path(recorded["path"])
    if search.digest(path) != recorded["sha256"]:
        raise ValueError(f"計測時と入力の SHA-256 が一致しません ({name})")
    return path


def summarize(directory, report, scenarios_path, asset):
    scenarios = checked_input(report, "scenarios", scenarios_path)
    phrases = phrase_endings(checked_input(report, "asset_c", asset))
    expected = search.expected_pairs(scenarios, report["phase"])
    cohort = phrase_sentences(scenarios, phrases)
    baseline = search.read_rows(directory / "C.tsv", "C")
    if baseline.keys() != expected:
        raise ValueError("再生入力と基準 C の文・配列の組が一致しません")
    paired = search.Paired(baseline)
    if {f"{domain}/{layout}" for domain, layout in paired.support} != CELLS:
        raise ValueError("領域と配列の組が四つそろっていません")
    results = {}
    for label, entry in sorted(report["entries"].items()):
        rows = baseline if label == "C" else search.read_rows(directory / f"{label}.tsv", label)
        result = paired.evaluate(rows)
        if result["unexpected_rows"] or result["cells"] != entry["cells"]:
            raise ValueError(f"再生と検索の集計が一致しません ({label})")
        results[label] = result

    intervals, clusters, valid = overall_intervals(paired, results)
    return {
        "mode": report["mode"],
        "bootstrap_document_or_dialogue_counts": clusters,
        "bootstrap_valid_draws": valid,
        "manual_diagnostics": search.manual_diagnostics(directory / "C.upper.tsv", baseline),
        "phrase_ending_surfaces": len(phrases),
        "models": {
            label: {
                "overall_savings_vs_c_fraction": 1 - result["action_ratio"],
                "overall_savings_vs_c_bootstrap_95": intervals[label],
                "passes_cost_loss_and_failure_limits": result["eligible"],
                "new_failures": result["new_failures"],
                "recovered_baseline_failures": result["recovered_baseline_failures"],
                "cells": {name: {**cell, "savings_vs_c_fraction": 1 - cell["action_ratio"]}
                          for name, cell in sorted(result["cells"].items())},
                "ordinary_sentence_harm_proxy": exposure_proxy(paired, result, cohort),
            }
            for label, result in results.items()
        },
    }


def analyze(tune, test, tune_scenarios, test_scenarios, asset):
    tune_report = load_report(tune, "tune")
    unconstrained = tune_report["best_unconstrained"]
    selected = tune_report["selected"] or "C"
    if unconstrained not in tune_report["entries"] or selected not in tune_report["entries"]:
        raise ValueError("探索結果に選定モデルがありません")
    if selected != "C" and tune_report["entries"][selected]["eligible"] is not True:
        raise ValueError("選定モデルが tune の許容条件を満たしていません")
    output = {
        "selected_on_tune": selected,
        "best_unconstrained_on_tune": unconstrained,
        "bootstrap": {"draws": DRAWS, "seed": SEED, "level": 0.95},
        "methods": {
            "paired_support": "基準 C が成功した文・配列を全モデルに使用し、新規失敗や欠落には C の操作数の倍を計上します。",
            "overall_savings": "基準 C に対する操作削減率を領域・配列の四条件で等重み平均します。",
            "bootstrap": "領域内で文書または会話を復元抽出し、モデル・配列を同時に集計した百分位区間です。"
                         "四条件の分母がそろった標本を使用します。いずれかの領域で文書または会話が一つ以下なら区間は null です。"
                         "tune の区間は同じデータでの探索後の記述値です。",
            "ordinary_sentence_harm_proxy": "C の連語表記で終わる入力単位を一つでも含む文を除き、"
                                            "操作数が増えた文や新たに失敗した文を数えます。"
                                            "同じ入力状態での候補の順位や選択可否の変化はトレースから判定できません。",
        },
        "tune": summarize(tune, tune_report, tune_scenarios, asset),
    }
    if test is not None:
        test_report = load_report(test, "test")
        if tune_report["mode"] != test_report["mode"]:
            raise ValueError("tune と test の再生モードが一致しません")
        test_label = "C" if selected == "C" else "selected_candidate"
        if ("selected_candidate" in test_report["entries"]) != (selected != "C"):
            raise ValueError("test で計測したモデルが tune の選定結果と一致しません")
        if selected != "C":
            checked_input(test_report, "candidate", tune / "selection.properties")
            with TemporaryDirectory() as temp:
                canonical = Path(temp) / "selection.properties"
                search.write_properties(canonical, tune_report["entries"][selected]["config"])
                checked_input(test_report, "candidate", canonical)
        output["selected_test_model"] = test_label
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
