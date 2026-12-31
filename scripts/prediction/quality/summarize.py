"""各語の順位から候補到達と入力短縮を集計します。"""
import csv
from collections import Counter, defaultdict

ASSETS = ("base", "head")
SCENARIOS = ("no-dictionary", "dictionary", "dictionary-history")
COHORTS = {"katakana": 320, "mandatory": 2, "baseline": 150}


def read_tsv(path):
    with path.open(encoding="utf-8", newline="") as stream:
        return list(csv.DictReader(stream, delimiter="\t"))


def write_tsv(path, rows, fields=None):
    with path.open("w", encoding="utf-8", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=fields or list(rows[0]), delimiter="\t", lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)


def ranks(row, layout):
    return [int(rank) for rank in row[f"{layout}_ranks"].split(",")] if row[f"{layout}_ranks"] else []


def first_top4(positions):
    return next((step for step, rank in enumerate(positions, start=1) if 1 <= rank <= 4), None)


def metrics(row):
    kana = ranks(row, "kana")
    qwerty = ranks(row, "qwerty")
    kana_total = len(row["reading"])
    qwerty_total = int(row["qwerty_total"])
    if len(kana) != kana_total - 1 or len(qwerty) != qwerty_total - 1:
        raise RuntimeError(f"入力途中の順位が不足しています。{row['reading']} / {row['surface']}")
    kana_first = first_top4(kana)
    qwerty_first = first_top4(qwerty)
    kana_saved = kana_total - kana_first if kana_first else 0
    qwerty_saved = qwerty_total - qwerty_first if qwerty_first else 0
    return {
        "kana_first_top4": kana_first,
        "kana_saved": kana_saved,
        "kana_net_saved": kana_saved - 1 if kana_first else 0,
        "qwerty_first_top4": qwerty_first,
        "qwerty_keys_saved": qwerty_saved,
        "qwerty_net_saved": qwerty_saved - 1 if qwerty_first else 0,
    }


def target_key(row):
    return tuple(row[field] for field in ("scenario", "cohort", "category", "reading", "surface"))


def require_counts(asset, rows):
    expected = Counter({(scenario, cohort): count for scenario in SCENARIOS for cohort, count in COHORTS.items()})
    if Counter((row["scenario"], row["cohort"]) for row in rows) != expected:
        raise RuntimeError(f"{asset} の対象語数が一致しません")
    if len({target_key(row) for row in rows}) != len(rows):
        raise RuntimeError(f"{asset} の対象語が重複しています")


def summarize(details):
    groups = defaultdict(list)
    for row in details:
        groups[row["asset"], row["scenario"], row["cohort"], "合計"].append(row)
        groups[row["asset"], row["scenario"], row["cohort"], row["category"]].append(row)
    summaries = []
    for (asset, scenario, cohort, category), rows in groups.items():
        result = dict(asset=asset, scenario=scenario, cohort=cohort, category=category, targets=len(rows))
        for field in ("builtin_covered", "official_covered", "personal_covered", "history_seeded",
                      "kana_saved", "kana_net_saved", "qwerty_keys_saved", "qwerty_net_saved"):
            result[field] = sum(int(row[field]) for row in rows)
        for layout in ("kana", "qwerty"):
            result[f"{layout}_top4"] = sum(row[f"{layout}_first_top4"] is not None for row in rows)
            for count in (1, 2, 3):
                eligible = [positions[count - 1] for row in rows
                            if len(positions := ranks(row, layout)) >= count]
                result[f"{layout}_{count}_eligible"] = len(eligible)
                result[f"{layout}_{count}_top4"] = sum(0 < rank <= 4 for rank in eligible)
        summaries.append(result)
    return summaries


def baseline_losses(base, head):
    losses = []
    for before, after in zip(base, head, strict=True):
        scenario, cohort, category, reading, surface = target_key(before)
        if target_key(before) != target_key(after):
            raise RuntimeError("新旧の資産で対象語が一致しません")
        if cohort != "baseline":
            continue
        for layout in ("kana", "qwerty"):
            for step, (old_rank, new_rank) in enumerate(zip(ranks(before, layout), ranks(after, layout), strict=True), 1):
                if old_rank and (not new_rank or new_rank > old_rank):
                    losses.append(dict(scenario=scenario, category=category, reading=reading, surface=surface,
                                       layout=layout, step=step, base_rank=old_rank, head_rank=new_rank,
                                       lost_top4=int(old_rank <= 4 and not 1 <= new_rank <= 4)))
    return losses


def report(output):
    details = []
    by_asset = {}
    queries = []
    commits = []
    for asset in ASSETS:
        rows = read_tsv(output / asset / "ranks.tsv")
        require_counts(asset, rows)
        by_asset[asset] = rows
        details.extend(dict(asset=asset, **row, **metrics(row)) for row in rows)
        queries.extend(dict(asset=asset, **row) for row in read_tsv(output / asset / "queries.tsv"))
        rows = read_tsv(output / asset / "mandatory-commits.tsv")
        if Counter(row["scenario"] for row in rows) != Counter({scenario: 2 for scenario in SCENARIOS}):
            raise RuntimeError(f"{asset} の確定結果数が一致しません")
        commits.extend(dict(asset=asset, **row) for row in rows)
    write_tsv(output / "per-word.tsv", details)
    write_tsv(output / "mandatory-commits.tsv", commits)
    write_tsv(output / "summary.tsv", summarize(details))
    write_tsv(output / "baseline-losses.tsv", baseline_losses(by_asset["base"], by_asset["head"]),
              ("scenario", "category", "reading", "surface", "layout", "step", "base_rank", "head_rank", "lost_top4"))
    budgets = []
    for asset in ASSETS:
        for scenario in SCENARIOS:
            rows = [row for row in queries if row["asset"] == asset and row["scenario"] == scenario]
            budgets.append(dict(asset=asset, scenario=scenario, queries=len(rows),
                                final_work_limit=sum(row["result"] == "WORK_LIMIT" for row in rows),
                                final_result_limit=sum(row["result"] == "RESULT_LIMIT" for row in rows),
                                delegate_work_limits=sum(int(row["delegate_work_limits"]) for row in rows),
                                delegate_result_limits=sum(int(row["delegate_result_limits"]) for row in rows),
                                repository_prefix_reads=sum(int(row["prefix_reads"]) for row in rows)))
    write_tsv(output / "budgets.tsv", budgets)
