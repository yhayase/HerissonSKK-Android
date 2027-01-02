#!/usr/bin/env python3
"""固定した連語候補の収録可否と推薦設定を一つのスタディで最適化します。"""

import argparse
from collections import Counter
import json
from pathlib import Path
import shutil

import optuna

if __package__:
    from . import inventory, search
else:
    import inventory
    import search

OPTUNA_VERSION = "5.1.0"
STUDY_NAME = "phrase3512"
STUDY_TIMEOUT = 1800
CELL_LABELS = {
    "web/ten": "Web・10キー",
    "web/qwerty": "Web・QWERTY",
    "chat/ten": "チャット・10キー",
    "chat/qwerty": "チャット・QWERTY",
}


def trial_config(trial, surfaces):
    asset = {f"phrase_{surface}": trial.suggest_categorical(f"phrase_{surface}", [False, True])
             for surface in surfaces}
    asset["inventoryTransitionMinCount"] = trial.suggest_int("inventoryTransitionMinCount", 1, 14_148, log=True)
    asset["inventoryTransitionScale"] = trial.suggest_categorical("inventoryTransitionScale", [0.0, 0.5, 1.0, 2.0])
    replay = {**search.promotion_config(trial), **search.ranking_config(trial)}
    return asset, replay


def write_json(path, body):
    search.atomic_write(path, json.dumps(body, ensure_ascii=False, allow_nan=False, indent=2) + "\n")


def summary(best, trial_count, selected_count):
    ratio = best["action_ratio"]
    lines = [
        "# ひらがな連語の同時最適化結果",
        "",
        f"Optuna {OPTUNA_VERSION} の既定の TPE を使い、実行時間に {STUDY_TIMEOUT:,} 秒を指定しました。",
        f"連語候補は出現 {inventory.MIN_PHRASE_COUNT} 回以上かつ確率 "
        f"{inventory.MIN_PHRASE_PROBABILITY:.2%} 以上の {inventory.PHRASE_COUNT:,} 件です。",
        f"連語ごとの収録可否と22変数を同時に探索し、{trial_count:,} 試行を完了しました。",
        "",
        f"最良試行は **{best['number']}** です。目的値は **{ratio:.9f}**、"
        f"基準 C に対する操作削減率は **{1 - ratio:.3%}**、収録連語は **{selected_count:,} 件**です。",
        "",
        "| 条件 | 基準 C の成功文 | 基準 C の操作数 | 最良試行の操作数 | 操作比 | 操作削減率 | 最良試行の失敗文 |",
        "| --- | ---: | ---: | ---: | ---: | ---: | ---: |",
    ]
    for key, label in CELL_LABELS.items():
        cell = best["cells"][key]
        lines.append(
            f"| {label} | {cell['pairs']:,} | {cell['baseline_actions']:,} | "
            f"{cell['actions_with_failure_charge']:,} | {cell['action_ratio']:.9f} | "
            f"{1 - cell['action_ratio']:.3%} | {cell['failures']:,} |"
        )
    lines.extend([
        "",
        "基準 C が成功した文と配列を比較に使いました。最良試行だけが失敗した組には基準 C の2倍の操作数を計上しました。",
        "目的値は4条件の操作比の単純平均です。",
        "",
        "- 最良試行の全パラメータと目的値は [best-trial.json](best-trial.json) にあります。",
        "- 収録連語は [selection-phrases.tsv](selection-phrases.tsv) にあります。",
        "- 生成辞書と再生設定は [selection.tsv.gz](selection.tsv.gz) と [selection.properties](selection.properties) にあります。",
        "- 試行一覧は [report.json](report.json)、Optuna の試行記録は [study.sqlite3](study.sqlite3) にあります。",
        "",
    ])
    return "\n".join(lines)


def run(output, replay, c_asset, factory, surfaces, expected, inputs):
    report_path = output / "report.json"
    replay.wait_ready()
    baseline, seconds = replay.run("C", {"asset": str(c_asset)})
    if baseline.keys() != expected:
        raise ValueError("再生入力と基準 C の文・配列の組が一致しません")
    paired = search.Paired(baseline)
    report = {
        "study": STUDY_NAME,
        "optuna_version": OPTUNA_VERSION,
        "timeout_seconds": STUDY_TIMEOUT,
        "mode": "seeded",
        "objective": "equal_cell_mean_action_ratio_vs_c",
        "pool": {"min_count": inventory.MIN_PHRASE_COUNT, "min_probability": inventory.MIN_PHRASE_PROBABILITY,
                 "size": len(surfaces)},
        "inputs": inputs,
        "baseline": {"replay": "C.tsv", "seconds": seconds, **paired.evaluate(baseline)},
        "trials": [],
        "complete": False,
    }
    write_json(report_path, report)
    storage = optuna.storages.InMemoryStorage()
    study = optuna.create_study(study_name=STUDY_NAME, storage=storage)

    def objective(trial):
        label = f"trial_{trial.number:04d}"
        asset_config, replay_config = trial_config(trial, surfaces)
        path = output / f"{label}.tsv.gz"
        asset = {"path": path.name, **factory.write(path, asset_config)}
        if asset["sha256"] != search.digest(path):
            raise ValueError(f"生成辞書の SHA-256 が一致しません ({label})")
        rows, seconds = replay.run(label, {**replay_config, "asset": path.name})
        result = paired.evaluate(rows)
        if result["unexpected_rows"]:
            raise ValueError(f"基準 C にない文・配列の組が含まれます ({label})")
        entry = {
            "number": trial.number, "params": trial.params, "asset": asset, "config": replay_config,
            "replay": f"{label}.tsv", "properties": f"{label}.properties", "replay_seconds": seconds,
            **result,
        }
        record = f"{label}.json"
        write_json(output / record, entry)
        report["trials"].append({"number": trial.number, "value": result["action_ratio"], "record": record})
        write_json(report_path, report)
        print(f"試行 {trial.number}: {result['action_ratio']:.9f} 失敗 {result['new_failures']} 件 再生 {seconds:.1f} 秒",
              flush=True)
        return result["action_ratio"]

    try:
        study.optimize(objective, timeout=STUDY_TIMEOUT)
    finally:
        # 探索中のパラメータ保存をメモリで行い、試行記録を探索後に SQLite へ保存します。
        optuna.copy_study(from_study_name=STUDY_NAME, from_storage=storage,
                          to_storage=f"sqlite:///{output / 'study.sqlite3'}")
    winner = study.best_trial
    best = json.loads((output / f"trial_{winner.number:04d}.json").read_text(encoding="utf-8"))
    selected = [surface for surface in surfaces if winner.params[f"phrase_{surface}"]]
    shutil.copyfile(output / best["asset"]["path"], output / search.SELECTION_ASSET)
    settings = output / "selection.properties"
    search.write_properties(settings, search.selection_config(best))
    search.frozen_asset(settings)
    search.atomic_write(output / "selection-phrases.tsv", "surface\n" + "".join(f"{phrase}\n" for phrase in selected))
    write_json(output / "best-trial.json", best)
    search.atomic_write(output / "summary.md", summary(best, len(report["trials"]), len(selected)))
    report.update(complete=True, best_trial=winner.number, best_value=winner.value, selected_phrases=len(selected),
                  selection_asset_sha256=best["asset"]["sha256"], selection_properties_sha256=search.digest(settings))
    write_json(report_path, report)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("scenarios", type=Path, help="検証用の文と入力単位の TSV")
    parser.add_argument("dictionary", type=Path, help="SKK-JISYO.L")
    parser.add_argument("output", type=Path, help="空の出力ディレクトリ")
    parser.add_argument("--pool", required=True, type=Path, help="訓練原文から抽出した固定の連語候補集合")
    parser.add_argument("--c-asset", required=True, type=Path, help="基準 C の辞書")
    parser.add_argument("--prior-asset", required=True, type=Path, help="連語追加前の辞書")
    args = parser.parse_args()
    if optuna.__version__ != OPTUNA_VERSION:
        parser.error(f"Optuna {OPTUNA_VERSION} が必要です（現在 {optuna.__version__}）")
    paths = {}
    for name in ("scenarios", "dictionary", "pool", "c_asset", "prior_asset"):
        path = getattr(args, name).resolve()
        if not path.is_file():
            parser.error(f"入力ファイルが見つかりません {path}")
        paths[name] = path
    try:
        search.check_c_asset(paths["c_asset"])
        expected = search.expected_pairs(paths["scenarios"], "tune")
        if Counter((domain, layout) for domain, _, _, layout in expected) != dict.fromkeys(
            ((domain, layout) for domain in ("web", "chat") for layout in ("ten", "qwerty")), 200
        ):
            raise ValueError("検証用の文は Web とチャットの各200文を指定します")
        pool = inventory.load_fixed_pool(paths["pool"])
        surfaces = tuple(row["surface"] for row in pool["candidates"])
        factory = inventory.AssetFactory(paths["c_asset"], pool, prior_path=paths["prior_asset"])
    except (OSError, ValueError, KeyError) as error:
        parser.error(str(error))

    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    if next(output.iterdir(), None) is not None:
        parser.error(f"空の出力ディレクトリを指定します {output}")
    paths["personal_dictionary"] = search.ROOT / "scripts/prediction/fixtures/personal.skk"
    inputs = {name: {"path": str(path), "sha256": search.digest(path)} for name, path in paths.items()}
    optuna.logging.set_verbosity(optuna.logging.WARNING)
    replay = search.ReplayServer(paths["scenarios"], paths["dictionary"], output, "seeded", STUDY_TIMEOUT)
    try:
        run(output, replay, paths["c_asset"], factory, surfaces, expected, inputs)
    except BaseException:
        replay.close(early=True)
        raise
    else:
        replay.close()


if __name__ == "__main__":
    main()
