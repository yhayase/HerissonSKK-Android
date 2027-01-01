"""基準 C と固定の候補集合の連語で終わらない文節について、予測の採用と操作数の変化を測ります。"""

import csv
from dataclasses import dataclass
import gzip


SCENARIO_FIELDS = ("split", "domain", "doc", "sentence", "surface", "reading")
UNIT_FIELDS = ("model", "domain", "doc", "sentence", "layout", "intent", "manual", "actual", "predicted")
LAYOUTS = ("ten", "qwerty")


def phrase_endings(asset):
    with gzip.open(asset, "rt", encoding="utf-8", newline="") as source:
        phrases = {row[2] for row in csv.reader(source, delimiter="\t", quoting=csv.QUOTE_NONE)
                   if len(row) >= 4 and row[0] == "L" and row[3] == "chunk"}
    if len(phrases) != 21 or "" in phrases:
        raise ValueError("基準 C の語彙に 21 種類の連語が必要です")
    return tuple(sorted(phrases))


def tsv_rows(path, fields):
    with path.open(encoding="utf-8", newline="") as source:
        reader = csv.reader(source, delimiter="\t", quoting=csv.QUOTE_NONE)
        if next(reader, None) != list(fields):
            raise ValueError(f"ヘッダーが不正です {path}")
        for row in reader:
            if len(row) != len(fields) or not all(row):
                raise ValueError(f"列が不正です {path}:{reader.line_num}")
            yield row, reader.line_num


def ordinary_intents(path, phrases):
    endings = frozenset(phrases)
    lengths = sorted(set(map(len, endings)))
    groups = {}
    previous = None
    for (_, domain, doc, sentence, surface, _), line in tsv_rows(path, SCENARIO_FIELDS):
        key = domain, doc, sentence
        if key != previous and key in groups:
            raise ValueError(f"文の行が連続していません {path}:{line}")
        matches = any(surface[-length:] in endings for length in lengths if length <= len(surface))
        groups.setdefault(key, []).append(not matches)
        previous = key
    if not groups:
        raise ValueError(f"再生入力に文がありません {path}")
    return {key + (layout,): tuple(ordinary) for key, ordinary in groups.items() for layout in LAYOUTS}


@dataclass(frozen=True)
class UnitResult:
    manual: int
    actual: int
    predicted: bool


def read_units(path, label, rows, intents):
    units = {}
    for (model, domain, doc, sentence, layout, intent, manual, actual, predicted), line in tsv_rows(path, UNIT_FIELDS):
        key = domain, doc, sentence, layout
        if model != label or key not in rows or key not in intents or not rows[key].ok:
            raise ValueError(f"文節と成功した再生結果の組が不正です {path}:{line}")
        try:
            index, manual, actual = int(intent), int(manual), int(actual)
        except ValueError as error:
            raise ValueError(f"文節番号または操作数が整数ではありません {path}:{line}") from error
        if (not 1 <= index <= len(intents[key]) or manual < 1 or actual < 0 or predicted not in ("0", "1")
                or actual == 0 and predicted == "0"):
            raise ValueError(f"文節番号、操作数または採用状態が不正です {path}:{line}")
        group = units.setdefault(key, {})
        if index in group:
            raise ValueError(f"文節が重複しています {path}:{line}")
        group[index] = UnitResult(manual, actual, predicted == "1")

    ordered = {}
    for key, replayed in rows.items():
        if not replayed.ok:
            continue
        group = units.get(key, {})
        if len(group) != len(intents[key]):
            raise ValueError(f"成功した再生結果の文節がそろっていません {path}: {key}")
        values = tuple(group[index] for index in range(1, len(group) + 1))
        for index, unit in enumerate(values):
            if unit.actual == 0 and (index == 0 or not values[index - 1].predicted):
                raise ValueError(f"操作数が 0 の文節に先行する候補選択がありません {path}: {key}")
            if unit.predicted and unit.actual > 0:
                # まとめて確定した後続文節も含め、候補の選択で操作数が減ったことを確認します。
                manual = unit.manual
                next_index = index + 1
                while next_index < len(values) and values[next_index].actual == 0:
                    manual += values[next_index].manual
                    next_index += 1
                if unit.actual >= manual:
                    raise ValueError(f"候補の選択で操作数が減っていません {path}: {key}")
        if (sum(unit.actual for unit in values) != replayed.total or
                sum(unit.manual - unit.actual for unit in values) != replayed.saved):
            raise ValueError(f"文節と文の操作数が一致しません {path}: {key}")
        ordered[key] = values
    return ordered


PREDICTION_CHANGES = {
    (True, False): "lost",
    (False, True): "gained",
    (True, True): "retained",
    (False, False): "unselected",
}
METRICS = (
    "support_units", "matched_units", "unmatched_units", "new_failures", "added_actions",
    *PREDICTION_CHANGES.values(),
    *(f"{change}_added_actions" for change in PREDICTION_CHANGES.values()),
)


class Ordinary:
    def __init__(self, scenarios_path, asset_path, output_dir, baseline_rows, pool_endings=()):
        phrases = tuple(sorted(set(phrase_endings(asset_path)).union(pool_endings)))
        self.intents = ordinary_intents(scenarios_path, phrases)
        if baseline_rows.keys() != self.intents.keys():
            raise ValueError("再生入力と基準 C の文・配列の組が一致しません")
        self.output_dir = output_dir
        self.baseline = read_units(output_dir / "C.units.tsv", "C", baseline_rows, self.intents)
        self.cells = sorted({f"{key[0]}/{key[3]}" for key in self.intents})

    def evaluate(self, label, rows):
        if rows.keys() - self.intents.keys():
            raise ValueError(f"再生入力にない文・配列の組が含まれます {label}")
        trial = self.baseline if label == "C" else read_units(
            self.output_dir / f"{label}.units.tsv", label, rows, self.intents
        )
        cells = {cell: dict.fromkeys(METRICS, 0) for cell in self.cells}
        for key, baseline_units in self.baseline.items():
            cell = cells[f"{key[0]}/{key[3]}"]
            ordinary = self.intents[key]
            count = sum(ordinary)
            cell["support_units"] += count
            if key not in trial:
                # 未完了の文は失敗として数え、採用の有無と操作数は成功した対から求めます。
                cell["new_failures"] += 1
                cell["unmatched_units"] += count
                continue
            cell["matched_units"] += count
            for baseline, observed, include in zip(baseline_units, trial[key], ordinary):
                if baseline.manual != observed.manual:
                    raise ValueError(f"基準 C と文節の手入力操作数が一致しません {label}: {key}")
                if include:
                    change = PREDICTION_CHANGES[baseline.predicted, observed.predicted]
                    delta = observed.actual - baseline.actual
                    cell[change] += 1
                    cell[f"{change}_added_actions"] += delta
                    cell["added_actions"] += delta
        totals = {metric: sum(cell[metric] for cell in cells.values()) for metric in METRICS}
        return {**totals, "cells": cells}
