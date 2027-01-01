#!/usr/bin/env python3
"""EditorSession の再生で連語予測の設定を比較します。"""

import argparse
import csv
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from dataclasses import dataclass
import hashlib
import json
import math
import os
from pathlib import Path
from queue import SimpleQueue
import re
import shutil
import signal
import subprocess
from threading import Lock
import time

import optuna

if __package__:
    from . import inventory, ordinary
else:
    import inventory
    import ordinary

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
C_ASSET = ROOT / "core/src/main/resources/se/haya/skk/core/prediction/screen-v1.tsv.gz"
REPLAY_BUILD_FILES = (
    "build.gradle.kts", "settings.gradle.kts", "gradle.properties", "gradlew",
    "app/build.gradle.kts", "core/build.gradle.kts", "test-editor/build.gradle.kts",
    "gradle/verification-metadata.xml",
    "gradle/wrapper/gradle-wrapper.jar", "gradle/wrapper/gradle-wrapper.properties",
)
FIELDS = ["model", "domain", "doc", "sentence", "layout", "total", "saved", "status"]
SELECTION_PROTOCOL = {
    "objective": "equal_cell_mean_action_ratio_vs_c",
    "require_improvement": True,
    "max_new_failures": 0,
    "max_pooled_ordinary_added_actions": 0,
}
SHARED_INPUTS = frozenset({
    "dictionary", "asset_c", "asset_a", "learned", "ranker_patch", "search", "ordinary",
    "replay_script", "replay", "replay_driver", "personal_dictionary", "replay_init", "inventory", "pool",
})
JOINT_STUDIES = ("tpe", "tpe_multivariate", "random")
SELECTION_ASSET = "selection.tsv.gz"
C_CHUNKS = 21
MAX_CHUNKS = 35
# 語彙数の候補が 14 通りと 36 通りのどちらでも、各値に同数の区間を割り当てます。
CAP_BINS = math.lcm(MAX_CHUNKS - C_CHUNKS, MAX_CHUNKS + 1)
INVENTORY_DEFAULTS = {
    "inventoryMinDocuments": 0, "inventorySupportWeight": 0.0,
    "inventoryTransitionMinCount": 100_000, "inventoryTransitionScale": 1.0,
}
INVENTORY_STARTS = (
    {
        "inventoryMinCount": 8_000_000, "inventoryMinAssociation": 0.02,
        "inventoryMaxParts": 2, "inventoryMaxLength": 4, "inventoryMaxChunks": 8,
        "inventoryRetainC": False, **INVENTORY_DEFAULTS,
    },
    {
        "inventoryMinCount": 25_000, "inventoryMinAssociation": 0.001,
        "inventoryMaxParts": 3, "inventoryMaxLength": 6, "inventoryMaxChunks": 35,
        "inventoryRetainC": True, **INVENTORY_DEFAULTS,
    },
)
C_PROMOTION = {
    "weakSlots": 1, "strongSlots": 3, "weakCount": 8, "strongCount": 2,
    "minContextLength": 1, "strongMinLength": 2, "weakShare": 0.0, "strongShare": 0.0,
    "promotionMaxRank": 2_147_483_647, "append": True, "promotion": True,
}
C_RANKING = {
    "frequencyWeight": 0.25, "openingWeight": 0.25, "anchorWeight": 1.0, "suffixWeight": 1.0,
    "recentWeight": 0.25, "skkOrderWeight": 0.0, "keysWeight": 0.0,
    "chunkBonus": 0.0, "lengthBonus": 0.0,
}
INDEPENDENT_STUDIES = ("inventory", "promotion", "ranking")
SCENARIO_FIELDS = ["split", "domain", "doc", "sentence", "surface", "reading"]
BASELINE_NAMES = {
    "A": "e62b934 の語彙と #77 の再生経路。直接追記と連語昇格を無効化",
    "B": "C の語彙を使用。直接追記と連語昇格を無効化",
    "C": "#77 の現在の語彙、直接追記、連語昇格、順位重み",
    "D": "#67 の混合係数を現在のクエリに移植した近似。#77 の辞書候補保護と昇格を維持",
}
LEARNED_FIELDS = (
    "log_frequency", "log_opening", "log_anchor", "anchor_fraction", "weighted_log_suffix",
    "suffix_fraction", "suffix_length", "replacement", "append", "chunk", "estimated_keys",
    "append_suffix", "estimated_keys_suffix",
)


@dataclass(frozen=True)
class ReplayRow:
    total: int
    saved: int
    status: str

    @property
    def ok(self):
        return self.status == "ok"


def expected_pairs(path, phase):
    with path.open(encoding="utf-8", newline="") as source:
        rows = csv.reader(source, delimiter="\t", quoting=csv.QUOTE_NONE)
        header = next(rows, None)
        if header is None:
            raise ValueError(f"再生入力が空です {path}")
        if header != SCENARIO_FIELDS:
            raise ValueError(f"再生入力のヘッダーが不正です {path}")
        pairs = set()
        for row in rows:
            if len(row) != len(SCENARIO_FIELDS) or not all(row):
                raise ValueError(f"再生入力の行が不正です {path}:{rows.line_num}")
            split, domain, doc, sentence, _, _ = row
            if split != phase:
                raise ValueError(f"再生入力の分割 {split!r} が計測フェーズ {phase!r} と一致しません {path}:{rows.line_num}")
            pairs.update((domain, doc, sentence, layout) for layout in ("ten", "qwerty"))
        if not pairs:
            raise ValueError(f"再生入力に文がありません {path}")
        return pairs


def read_rows(path, model):
    rows = {}
    with path.open(encoding="utf-8", newline="") as source:
        cells = csv.DictReader(source, delimiter="\t", quoting=csv.QUOTE_NONE)
        if cells.fieldnames != FIELDS:
            raise ValueError(f"再生結果のヘッダーが不正です {path}")
        for row in cells:
            if None in row or None in row.values():
                raise ValueError(f"再生結果の列数が不正です {path}:{cells.line_num}")
            key = tuple(row[name] for name in ("domain", "doc", "sentence", "layout"))
            if not all(key) or key[-1] not in {"ten", "qwerty"} or key in rows or row["model"] != model:
                raise ValueError(f"再生結果の組が不正です {path}:{cells.line_num}")
            data = ReplayRow(int(row["total"]), int(row["saved"]), row["status"])
            if not data.status or data.ok and data.total <= 0:
                raise ValueError(f"再生結果の操作数または状態が不正です {path}:{cells.line_num}")
            rows[key] = data
    if not rows:
        raise ValueError(f"再生結果が空です {path}")
    return rows


class Paired:
    def __init__(self, baseline):
        self.baseline = baseline
        self.support = {}
        self.baseline_failures = {}
        self.manual_actions = {}
        for key, row in baseline.items():
            cell = key[0], key[3]
            self.support.setdefault(cell, [])
            if row.ok:
                self.support[cell].append(key)
                manual = row.total + row.saved
                if manual <= 0:
                    raise ValueError("基準 C の手入力の操作数が不正です")
                self.manual_actions[cell] = self.manual_actions.get(cell, 0) + manual
            else:
                self.baseline_failures[cell] = self.baseline_failures.get(cell, 0) + 1
        if any(not keys for keys in self.support.values()):
            raise ValueError("基準 C で成功した文がない条件があります")
        if any(
            (domain, doc, sentence, other) not in baseline
            for domain, doc, sentence, layout in baseline
            for other in ["qwerty" if layout == "ten" else "ten"]
        ):
            raise ValueError("基準 C の文の両配列がそろっていません")

    def evaluate(self, trial):
        cells = {}
        ratios = []
        delta_per_sentence = []
        new_failures = 0
        for (domain, layout), keys in self.support.items():
            baseline_actions = 0
            actions = 0
            wins = losses = failures = 0
            for key in keys:
                prior = self.baseline[key]
                replayed = trial.get(key)
                baseline_actions += prior.total
                if replayed is None or not replayed.ok:
                    # 未完了の文には、基準と同数の追加操作と失敗を計上します。
                    actions += prior.total * 2
                    failures += 1
                    losses += 1
                    delta_per_sentence.append((key, prior.total))
                    continue
                delta = replayed.total - prior.total
                actions += replayed.total
                wins += delta < 0
                losses += delta > 0
                if delta:
                    delta_per_sentence.append((key, delta))
            ratio = actions / baseline_actions
            ratios.append(ratio)
            new_failures += failures
            cells[f"{domain}/{layout}"] = {
                "pairs": len(keys),
                "baseline_actions": baseline_actions,
                "actions_with_failure_charge": actions,
                "action_ratio": ratio,
                "added_actions": actions - baseline_actions,
                "losses": losses,
                "wins": wins,
                "loss_rate": losses / len(keys),
                "failures": failures,
                "baseline_failures": self.baseline_failures.get((domain, layout), 0),
                "manual_actions": self.manual_actions[domain, layout],
                "manual_relative_savings": 1 - actions / self.manual_actions[domain, layout],
            }
        average = math.fsum(ratios) / len(ratios)
        return {
            "action_ratio": average,
            "new_failures": new_failures,
            "baseline_failure_rows": [
                {"domain": key[0], "doc": key[1], "sentence": key[2], "layout": key[3], "status": row.status}
                for key, row in sorted(self.baseline.items()) if not row.ok
            ] if trial is self.baseline else [],
            "trial_failure_rows": [
                {"domain": key[0], "doc": key[1], "sentence": key[2], "layout": key[3],
                 "status": trial[key].status if key in trial else "missing"}
                for key, row in sorted(self.baseline.items()) if row.ok and (key not in trial or not trial[key].ok)
            ],
            "missing_rows": len(self.baseline.keys() - trial.keys()),
            "unexpected_rows": len(trial.keys() - self.baseline.keys()),
            "recovered_baseline_failures": sum(
                not old.ok and key in trial and trial[key].ok for key, old in self.baseline.items()
            ),
            "cells": cells,
            "paired_deltas": [
                {"domain": key[0], "doc": key[1], "sentence": key[2], "layout": key[3], "actions": delta}
                for key, delta in sorted(delta_per_sentence)
            ],
        }


def evaluate_model(paired, ordinary_units, label, rows):
    result = paired.evaluate(rows)
    if result["unexpected_rows"]:
        raise ValueError(f"基準にない再生結果が含まれます {label}")
    units = ordinary_units.evaluate(label, rows)
    result["ordinary_units"] = units
    result["eligible"] = (
        result["action_ratio"] < 1 and result["new_failures"] == 0 and units["added_actions"] <= 0
    )
    return result


def best_entries(entries, labels):
    ranked = sorted(labels, key=lambda label: entries[label]["action_ratio"])
    return ranked[0], next((label for label in ranked if entries[label]["eligible"]), None)


def manual_diagnostics(path, baseline):
    cells = {}
    seen = set()
    with path.open(encoding="utf-8", newline="") as source:
        reader = csv.DictReader(source, delimiter="\t", quoting=csv.QUOTE_NONE)
        fields = ["model", "domain", "doc", "sentence", "layout", "manual", "saved_upper", "status"]
        if reader.fieldnames != fields:
            raise ValueError(f"手入力の再生結果のヘッダーが不正です {path}")
        for row in reader:
            key = tuple(row[name] for name in ("domain", "doc", "sentence", "layout"))
            if key in seen or key not in baseline or row["model"] != "C":
                raise ValueError(f"手入力の再生結果の組が不正です {path}:{reader.line_num}")
            seen.add(key)
            cell = cells.setdefault(f"{key[0]}/{key[3]}", {
                "manual_successes": 0, "manual_failures": 0, "paired_successes": 0,
                "paired_manual_actions": 0, "paired_c_actions": 0, "paired_upper_saved": 0,
            })
            manual = int(row["manual"])
            upper = int(row["saved_upper"])
            actual = baseline[key]
            if row["status"] == "ok":
                if manual <= 0 or not 0 <= upper < manual:
                    raise ValueError(f"手入力の操作数または上限値が不正です {path}:{reader.line_num}")
                cell["manual_successes"] += 1
                if actual.ok:
                    if actual.total + actual.saved != manual:
                        raise ValueError(f"基準 C と手入力の操作数が一致しません {path}:{reader.line_num}")
                    cell["paired_successes"] += 1
                    cell["paired_manual_actions"] += manual
                    cell["paired_c_actions"] += actual.total
                    cell["paired_upper_saved"] += upper
            else:
                if actual.ok:
                    raise ValueError(f"基準 C の成功結果に手入力の失敗が含まれます {path}:{reader.line_num}")
                cell["manual_failures"] += 1
    if seen != baseline.keys():
        raise ValueError(f"基準 C と手入力の文・配列の組が一致しません {path}")
    for cell in cells.values():
        manual = cell["paired_manual_actions"]
        cell["paired_c_savings_fraction"] = 1 - cell["paired_c_actions"] / manual
        cell["paired_upper_savings_fraction"] = cell["paired_upper_saved"] / manual
    return cells


def atomic_write(path, body):
    pending = path.with_name(path.name + ".tmp")
    pending.write_text(body, encoding="utf-8")
    pending.replace(path)


def write_properties(path, config):
    def encode(value):
        if isinstance(value, bool):
            return str(value).lower()
        return str(value).replace("\\", "\\\\").replace("\r", "\\r").replace("\n", "\\n")
    atomic_write(path, "".join(f"{key}={encode(value)}\n" for key, value in sorted(config.items())))


class ReplayServer:
    def __init__(self, scenarios, dictionary, output, mode, timeout, run_output=None):
        self.requests = output / "requests"
        self.requests.mkdir()
        self.output = run_output if run_output is not None else output
        self.timeout = timeout
        self.log = (output / "replay.log").open("w", encoding="utf-8")
        try:
            self.process = subprocess.Popen(
                [HERE / "replay.sh", scenarios, dictionary, output, mode, "--serve"],
                stdout=self.log, stderr=subprocess.STDOUT, start_new_session=True,
            )
        except BaseException:
            self.log.close()
            raise

    def run(self, label, config):
        output = self.output / f"{label}.tsv"
        request = self.requests / f"{label}.request.tsv"
        ack = self.requests / f"{label}.done.tsv"
        config_path = self.output / f"{label}.properties"
        if isinstance(config, Path):
            if config != config_path:
                atomic_write(config_path, config.read_text(encoding="utf-8"))
        else:
            write_properties(config_path, config)
        if any(character in str(self.output) for character in "\r\n\t"):
            raise ValueError("出力パスには改行やタブを使えません")
        atomic_write(request, f"{config_path}\t{output}\n")
        start = time.monotonic()
        while True:
            if ack.is_file():
                status = ack.read_text(encoding="utf-8").rstrip("\r\n")
                if status != "OK":
                    raise RuntimeError(f"{label} の再生に失敗しました [{status}] {self.log.name}")
                return read_rows(output, label), time.monotonic() - start
            if self.process.poll() is not None:
                raise RuntimeError(f"再生サーバーが終了しました ({self.process.returncode}) {self.log.name}")
            if time.monotonic() - start > self.timeout:
                raise TimeoutError(f"{label} の再生が制限時間を超えました {self.log.name}")
            time.sleep(0.15)

    def __exit__(self, exc_type, _exc_value, _traceback):
        self.close(early=exc_type is not None)

    def close(self, early=False):
        (self.requests / "stop").touch()
        try:
            status = self.process.wait(timeout=10 if early else 60)
            if status and not early:
                raise RuntimeError(f"再生サーバーの終了に失敗しました ({status}) {self.log.name}")
        except subprocess.TimeoutExpired:
            os.killpg(self.process.pid, signal.SIGTERM)
            try:
                self.process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                os.killpg(self.process.pid, signal.SIGKILL)
                self.process.wait()
            if not early:
                raise RuntimeError(f"再生サーバーを強制終了しました {self.log.name}")
        finally:
            self.log.close()


def digest(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def replay_source(root):
    paths = [Path(name) for name in REPLAY_BUILD_FILES]
    excluded = {".git", ".gradle", ".kotlin", "build"}
    for source in ("app/src", "core/src"):
        for directory, dirs, files in (root / source).walk():
            dirs[:] = [name for name in dirs if name not in excluded]
            for name in files:
                path = directory / name
                if name not in excluded and not path.is_symlink() and path.is_file():
                    paths.append(path.relative_to(root))
    tree = hashlib.sha256()
    for path in sorted(paths):
        tree.update(os.fsencode(path.as_posix()) + b"\0")
        tree.update(bytes.fromhex(digest(root / path)))

    provenance = {"sha256": tree.hexdigest()}
    if (root / ".git").exists():
        try:
            head = subprocess.run(
                ["git", "rev-parse", "--verify", "HEAD"], cwd=root,
                stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, encoding="utf-8", check=True,
            )
        except (OSError, subprocess.CalledProcessError):
            pass
        else:
            provenance["git_head"] = head.stdout.strip()
    return provenance


def fixed_configs(args):
    disabled = {"append": False, "promotion": False}
    configs = {"C": {}, "A": dict(disabled, asset=args.prior_asset), "B": disabled}
    weights = json.loads(args.learned.read_text(encoding="utf-8"))
    if set(weights) != set(LEARNED_FIELDS) or not all(
        isinstance(weight, (int, float)) and math.isfinite(weight) for weight in weights.values()
    ):
        raise ValueError("学習済み係数の形式が不正です")
    configs["D"] = {"learned": True, **{f"learned.{name}": weight for name, weight in weights.items()}}
    return configs


def one_factor_configs():
    return {
        "inventory_mask": {"chunkMinFrequency": 800},
        "inventory_trim": {"chunkMinFrequency": 800, "keepLowFrequencyWords": False},
        "append_off": {"append": False},
        "promotion_off": {"promotion": False},
        "ranking_bonus": {"chunkBonus": 0.75},
    }


def inventory_config(trial):
    return {
        "inventoryMinCount": trial.suggest_int("inventoryMinCount", 25_000, 8_000_000, log=True),
        "inventoryMinAssociation": trial.suggest_categorical("inventoryMinAssociation", [0.0, 0.001, 0.005, 0.02, 0.05]),
        "inventoryMaxParts": trial.suggest_int("inventoryMaxParts", 2, 3),
        "inventoryMaxLength": trial.suggest_int("inventoryMaxLength", 3, 6),
        "inventoryCapBin": trial.suggest_int("inventoryCapBin", 0, CAP_BINS - 1),
        "inventoryRetainC": trial.suggest_categorical("inventoryRetainC", [False, True]),
        "inventoryMinDocuments": trial.suggest_categorical("inventoryMinDocuments", [0, 2, 8, 24]),
        "inventorySupportWeight": trial.suggest_float("inventorySupportWeight", 0.0, 1.0, step=0.25),
        "inventoryTransitionMinCount": trial.suggest_categorical("inventoryTransitionMinCount", [100_000, 250_000, 1_000_000]),
        "inventoryTransitionScale": trial.suggest_categorical("inventoryTransitionScale", [0.0, 0.5, 1.0, 2.0]),
    }


def cap_range(retain_c):
    minimum = C_CHUNKS + 1 if retain_c else 0
    return minimum, CAP_BINS // (MAX_CHUNKS - minimum + 1)


def inventory_params(config):
    params = dict(config)
    cap = params.pop("inventoryMaxChunks")
    minimum, width = cap_range(params["inventoryRetainC"])
    if not minimum <= cap <= MAX_CHUNKS:
        raise ValueError("連語数の上限が設定範囲外です")
    params["inventoryCapBin"] = (cap - minimum) * width + width // 2
    return params


def effective_inventory(params):
    config = {key: params[key] for key in INVENTORY_STARTS[0] if key != "inventoryMaxChunks"}
    cap_bin = params["inventoryCapBin"]
    if type(cap_bin) is not int or not 0 <= cap_bin < CAP_BINS:
        raise ValueError("連語数の区間が設定範囲外です")
    minimum, width = cap_range(config["inventoryRetainC"])
    config["inventoryMaxChunks"] = minimum + cap_bin // width
    return config


def promotion_config(trial):
    return {
        "weakSlots": trial.suggest_int("weakSlots", 0, 2),
        "strongSlots": trial.suggest_int("strongSlots", 0, 3),
        "weakCount": trial.suggest_categorical("weakCount", [4, 8, 16]),
        "strongCount": trial.suggest_categorical("strongCount", [1, 2, 4]),
        "minContextLength": trial.suggest_int("minContextLength", 1, 3),
        "strongMinLength": trial.suggest_int("strongMinLength", 2, 3),
        "weakShare": trial.suggest_categorical("weakShare", [0.0, 0.01, 0.05]),
        "strongShare": trial.suggest_categorical("strongShare", [0.0, 0.01, 0.05]),
        "promotionMaxRank": trial.suggest_categorical("promotionMaxRank", [8, 16, 32, C_PROMOTION["promotionMaxRank"]]),
        "append": trial.suggest_categorical("append", [True, False]),
        "promotion": trial.suggest_categorical("promotion", [True, False]),
    }


def ranking_config(trial):
    return {
        "frequencyWeight": trial.suggest_float("frequencyWeight", 0.10, 0.60, step=0.05),
        "openingWeight": trial.suggest_float("openingWeight", 0.10, 0.60, step=0.05),
        "anchorWeight": trial.suggest_float("anchorWeight", 0.5, 1.5, step=0.25),
        "suffixWeight": trial.suggest_float("suffixWeight", 0.5, 1.5, step=0.25),
        "recentWeight": trial.suggest_float("recentWeight", 0.0, 0.75, step=0.05),
        "skkOrderWeight": trial.suggest_float("skkOrderWeight", 0.0, 1.5, step=0.25),
        "keysWeight": trial.suggest_float("keysWeight", -0.25, 0.50, step=0.05),
        "chunkBonus": trial.suggest_float("chunkBonus", -0.5, 1.5, step=0.25),
        "lengthBonus": trial.suggest_float("lengthBonus", 0.0, 0.20, step=0.05),
    }


def study_budgets(joint, independent):
    budgets = dict.fromkeys(JOINT_STUDIES, joint)
    if independent:
        budgets.update(dict.fromkeys(INDEPENDENT_STUDIES, independent))
    return budgets


def enqueue_starts(study, name):
    promotion = C_PROMOTION if name in (*JOINT_STUDIES, "promotion") else {}
    ranking = C_RANKING if name in (*JOINT_STUDIES, "ranking") else {}
    study.enqueue_trial({**promotion, **ranking}, user_attrs={"start": "C"})
    if name in (*JOINT_STUDIES, "inventory"):
        for label, config in zip(("narrow", "broad"), INVENTORY_STARTS):
            study.enqueue_trial({**inventory_params(config), **promotion, **ranking}, user_attrs={"start": label})


def combined_params(entries, independent):
    combined = {}
    for name in INDEPENDENT_STUDIES:
        summary = independent[name]
        label = summary["best_eligible"] or summary["best_unconstrained"]
        combined.update(entries[label]["trial"]["params"])
    return combined


def selection_config(entry):
    config = entry["config"].copy()
    if entry.get("asset") is not None:
        config.update(asset=SELECTION_ASSET, assetSha256=entry["asset"]["sha256"])
    return config


def frozen_asset(config_path):
    settings = config_path.read_text(encoding="utf-8").splitlines()
    assets = [line.removeprefix("asset=") for line in settings if line.startswith("asset=")]
    checksums = [line.removeprefix("assetSha256=") for line in settings if line.startswith("assetSha256=")]
    if not assets and not checksums:
        return None
    if assets != [SELECTION_ASSET] or len(checksums) != 1 or not re.fullmatch(r"[0-9a-f]{64}", checksums[0]):
        raise ValueError("選定済み設定の語彙または SHA-256 が不正です")
    asset = config_path.parent / SELECTION_ASSET
    if digest(asset) != checksums[0]:
        raise ValueError("選定済み語彙の SHA-256 が一致しません (candidate_asset)")
    return asset


def measure(args, report, server, expected):
    entries = report["entries"]
    report_path = args.output / "report.json"
    report_lock = Lock()

    def save():
        atomic_write(report_path, json.dumps(report, ensure_ascii=False, allow_nan=False, indent=2) + "\n")

    baseline, baseline_time = server.run("C", {})
    if baseline.keys() != expected:
        raise ValueError("再生入力と基準 C の文・配列の組が一致しません")
    paired = Paired(baseline)
    pool_endings = {item["surface"] for item in args.loaded_pool["candidates"]} if args.loaded_pool else ()
    ordinary_units = ordinary.Ordinary(args.scenarios, C_ASSET, args.output, baseline, pool_endings)
    entries["C"] = {"seconds": baseline_time, "config": {},
                    **evaluate_model(paired, ordinary_units, "C", baseline)}
    report["manual_diagnostics"] = {
        "method": "手入力を実際に再生し、各文節を 1 操作で確定できる想定で上限を計算",
        "cells": manual_diagnostics(args.output / "C.upper.tsv", baseline),
    }
    save()

    def evaluate(label, config, *, replay=server, asset=None, trial_record=None):
        replay_config = config
        if asset is not None:
            replay_config = dict(config, asset=asset["path"])
        rows, seconds = replay.run(label, replay_config)
        result = evaluate_model(paired, ordinary_units, label, rows)
        if trial_record is not None and trial_record["start"] == "C" and (
            rows != baseline or result["ordinary_units"] != entries["C"]["ordinary_units"]
        ):
            raise ValueError(f"基準 C の設定を再生した試行の結果が一致しません ({label})")
        recorded_config = ({key: str(value) if isinstance(value, Path) else value for key, value in config.items()}
                           if isinstance(config, dict) else str(config))
        entry = {"seconds": seconds, "config": recorded_config, **result}
        if trial_record is not None:
            entry.update(trial=trial_record, asset=asset)
        with report_lock:
            entries[label] = entry
            save()
        print(f"{label}: {result['action_ratio']:.7f} losses={sum(cell['losses'] for cell in result['cells'].values())}"
              f" ordinary_added_actions={result['ordinary_units']['added_actions']}"
              f" failures={result['new_failures']} elapsed={seconds:.1f}s", flush=True)
        return result

    if args.baseline_only:
        report["complete"] = True
        save()
        return
    for label, config in fixed_configs(args).items():
        if label != "C":
            evaluate(label, config)
    if args.phase == "test":
        if args.candidate:
            if args.candidate_asset is not None:
                shutil.copyfile(args.candidate_asset, args.output / SELECTION_ASSET)
            copied = args.output / "selected_candidate.properties"
            atomic_write(copied, args.candidate.read_text(encoding="utf-8"))
            candidate_asset = frozen_asset(copied)
            if digest(copied) != report["inputs"]["candidate"]["sha256"]:
                raise ValueError("test で使用する設定の SHA-256 が計測開始時と一致しません")
            if candidate_asset is not None and digest(candidate_asset) != report["inputs"]["candidate_asset"]["sha256"]:
                raise ValueError("test で使用する語彙の SHA-256 が計測開始時と一致しません")
            evaluate("selected_candidate", copied)
        report["complete"] = True
        save()
        return
    for label, config in one_factor_configs().items():
        evaluate(label, config)
    if args.fixed_only:
        report["complete"] = True
        save()
        return

    storage = optuna.storages.RDBStorage("sqlite:///" + str(args.output / "study.sqlite3"))
    budgets = study_budgets(args.trials, args.independent_trials)
    studies = {}
    for name, budget in budgets.items():
        if name == "random":
            sampler = optuna.samplers.RandomSampler(seed=args.seed)
        else:
            sampler = optuna.samplers.TPESampler(
                seed=args.seed, n_startup_trials=min(5, budget - 1),
                multivariate=name == "tpe_multivariate", group=name == "tpe_multivariate",
            )
        study = optuna.create_study(direction="minimize", sampler=sampler, storage=storage, study_name=name)
        enqueue_starts(study, name)
        studies[name] = study

    def optimize(name, replay):
        study = studies[name]
        has_inventory = name in (*JOINT_STUDIES, "inventory")
        factory = inventory.AssetFactory(C_ASSET, args.loaded_pool) if has_inventory else None
        completed = []

        def objective(trial):
            label = f"{name}_{trial.number:03d}"
            start = trial.user_attrs.get("start")
            use_base = start == "C" or (start == "independent" and combined is not None and
                                        "inventoryCapBin" not in combined)
            inventory_parameters = inventory_config(trial) if has_inventory and not use_base else {}
            config = {}
            if name in (*JOINT_STUDIES, "promotion"):
                config.update(promotion_config(trial))
            if name in (*JOINT_STUDIES, "ranking"):
                config.update(ranking_config(trial))
            asset = None
            if inventory_parameters:
                path = args.output / f"{label}.tsv.gz"
                effective = effective_inventory(inventory_parameters)
                asset = {"path": path.name, "config": effective, **factory.write(path, effective)}
                if asset["sha256"] != digest(path):
                    raise ValueError(f"生成した語彙の SHA-256 が一致しません ({label})")
            result = evaluate(label, config, replay=replay, asset=asset,
                              trial_record={"start": start, "params": trial.params})
            completed.append(label)
            trial.set_user_attr("entry", label)
            trial.set_user_attr("eligible", result["eligible"])
            trial.set_user_attr("new_failures", result["new_failures"])
            trial.set_user_attr("ordinary_added_actions", result["ordinary_units"]["added_actions"])
            if asset is not None:
                trial.set_user_attr("asset_sha256", asset["sha256"])
            return result["action_ratio"]

        study.optimize(objective, n_trials=budgets[name], n_jobs=1)
        unconstrained, eligible = best_entries(entries, completed)
        with report_lock:
            report["studies"][name] = {
                "trials": len(completed), "best_unconstrained": unconstrained, "best_eligible": eligible,
            }
            save()
        return completed

    # 各 JVM の設定は逐次切り替え、相互に独立した探索だけを並行します。
    workers = min(args.study_workers, max(len(JOINT_STUDIES), len(INDEPENDENT_STUDIES)))
    available = SimpleQueue()
    available.put(server)
    with ExitStack() as stack:
        for index in range(1, workers):
            worker_dir = args.output / f"replay-worker-{index}"
            worker_dir.mkdir()
            worker = ReplayServer(args.scenarios, args.dictionary, worker_dir, args.mode, args.timeout, args.output)
            stack.push(worker.__exit__)
            available.put(worker)
        executor = stack.enter_context(ThreadPoolExecutor(max_workers=workers))

        def run_study(name):
            replay = available.get()
            try:
                return optimize(name, replay)
            finally:
                available.put(replay)

        def run_wave(names):
            jobs = {name: executor.submit(run_study, name) for name in names}
            return {name: job.result() for name, job in jobs.items()}

        combined = None
        independent = run_wave(name for name in INDEPENDENT_STUDIES if name in studies)
        if independent:
            combined = combined_params(entries, report["studies"])
            for name in JOINT_STUDIES:
                studies[name].enqueue_trial(combined, user_attrs={"start": "independent"})

        joint = run_wave(JOINT_STUDIES)
    searched = [label for labels in (*joint.values(), *independent.values()) for label in labels]
    report["best_unconstrained"], report["selected"] = best_entries(entries, searched)
    if report["selected"] is not None:
        frozen = args.output / "selection.properties"
        entry = entries[report["selected"]]
        if entry["asset"] is not None:
            shutil.copyfile(args.output / entry["asset"]["path"], args.output / SELECTION_ASSET)
            report["selection_asset_sha256"] = entry["asset"]["sha256"]
        write_properties(frozen, selection_config(entry))
        frozen_asset(frozen)
        report["selection_sha256"] = digest(frozen)
    report["complete"] = True
    save()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("scenarios", type=Path)
    parser.add_argument("dictionary", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--phase", choices=("tune", "test"), default="tune")
    parser.add_argument("--mode", choices=("fresh", "seeded", "learning"), default="fresh")
    parser.add_argument("--trials", type=int, default=12, help="各サンプラーに共通する試行数")
    parser.add_argument("--independent-trials", type=int, default=4, help="単一要因ごとの試行数。0 で省略します")
    parser.add_argument("--study-workers", type=int, default=1, help="同時に稼働させる再生 JVM の数")
    parser.add_argument("--seed", type=int, default=77)
    parser.add_argument("--timeout", type=float, default=1800, help="リプレイの要求ごとの制限時間（秒）")
    parser.add_argument("--pool", type=Path, help="探索対象の固定した広い連語候補集合")
    parser.add_argument("--prior-asset", type=Path, help="e62b934 の同梱資産")
    parser.add_argument("--learned", type=Path, default=HERE / "search-learned.json")
    parser.add_argument("--candidate", type=Path, help="選定済みの設定ファイル（test 専用）")
    quick = parser.add_mutually_exclusive_group()
    quick.add_argument("--baseline-only", action="store_true", help="基準 C だけを測ります")
    quick.add_argument("--fixed-only", action="store_true", help="A/B/C/D と単一要因の違いを測ります")
    args = parser.parse_args()
    if not math.isfinite(args.timeout) or args.timeout <= 0 or args.study_workers < 1:
        parser.error("--timeout は正の有限数、--study-workers は 1 以上にします")
    if args.phase == "tune" and not args.baseline_only and not args.fixed_only:
        if args.independent_trials != 0 and args.independent_trials < 4:
            parser.error("--independent-trials は 0 または 4 以上にします")
        if args.trials < (5 if args.independent_trials else 4):
            parser.error("--trials は 4 以上、独立探索を使う場合は 5 以上にします")
    if not args.baseline_only and args.prior_asset is None:
        parser.error("A の計測には --prior-asset が必要です")
    if args.candidate and (args.phase != "test" or args.baseline_only):
        parser.error("--candidate は test でのみ指定できます")
    for name in ("scenarios", "dictionary", "prior_asset", "learned", "candidate", "pool"):
        path = getattr(args, name)
        if path is not None:
            if not path.is_file():
                parser.error(f"入力ファイルが見つかりません {path}")
            setattr(args, name, path.resolve())
    try:
        expected = expected_pairs(args.scenarios, args.phase)
    except (OSError, ValueError) as error:
        parser.error(str(error))
    if not args.baseline_only and {domain for domain, *_ in expected} != {"web", "chat"}:
        parser.error(f"再生入力の領域は web と chat の2種類にします {args.scenarios}")
    if args.pool is None and not args.baseline_only and not args.fixed_only:
        parser.error("探索と最終評価には --pool が必要です")
    try:
        args.loaded_pool = inventory.load_pool(args.pool) if args.pool is not None else None
        args.candidate_asset = frozen_asset(args.candidate) if args.candidate is not None else None
        if args.loaded_pool is not None:
            inventory.AssetFactory(C_ASSET, args.loaded_pool)
    except (OSError, ValueError, KeyError) as error:
        parser.error(str(error))
    args.output = args.output.resolve()
    args.output.mkdir(parents=True, exist_ok=True)
    if next(args.output.iterdir(), None) is not None:
        parser.error(f"空の出力ディレクトリを指定します {args.output}")
    inputs = {"scenarios": args.scenarios, "dictionary": args.dictionary, "asset_c": C_ASSET,
              "ranker_patch": HERE / "ranker.patch", "search": Path(__file__),
              "ordinary": HERE / "ordinary.py",
              "replay_script": HERE / "replay.sh", "replay": HERE / "SentenceReplay.kt",
              "replay_driver": HERE / "SentenceReplayTest.kt"}
    if not args.baseline_only:
        inputs.update(asset_a=args.prior_asset, learned=args.learned)
    if args.pool:
        inputs.update(pool=args.pool, inventory=HERE / "inventory.py")
    if args.candidate:
        inputs["candidate"] = args.candidate
        if args.candidate_asset is not None:
            inputs["candidate_asset"] = args.candidate_asset
    input_digests = {name: {"path": str(path), "sha256": digest(path)} for name, path in inputs.items()}
    for name, path in {
        "personal_dictionary": Path("scripts/prediction/fixtures/personal.skk"),
        "replay_init": Path("scripts/prediction/optimize/replay.init.gradle"),
    }.items():
        input_digests[name] = {"path": path.as_posix(), "sha256": digest(ROOT / path)}
    report = {
        "phase": args.phase, "mode": args.mode, "seed": args.seed, "budget_per_sampler": args.trials,
        "independent_budget": args.independent_trials,
        "study_workers": args.study_workers,
        "optuna_version": optuna.__version__,
        "baselines": BASELINE_NAMES,
        "learned_approximation": {
            "weight_source": "#67 domain-results.json, validation.best_chat_share=0.25",
            "features": "現在のビューの接尾辞行と語彙統計。未確定ローマ字の長さを 1 と近似",
            "guards": "長い読みの優先、辞書候補の保護、直接入力の連語昇格を維持",
        },
        "inputs": input_digests, "replay_source": replay_source(ROOT),
        "selection_protocol": SELECTION_PROTOCOL,
        "entries": {}, "studies": {}, "selected": None, "selection_sha256": None,
        "selection_asset_sha256": None, "complete": False,
    }
    server = ReplayServer(args.scenarios, args.dictionary, args.output, args.mode, args.timeout)
    try:
        measure(args, report, server, expected)
    except BaseException:
        server.close(early=True)
        raise
    else:
        server.close()


if __name__ == "__main__":
    main()
