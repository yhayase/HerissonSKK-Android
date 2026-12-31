"""測定ログを検査し、試行全体と各入力区間を集計します。"""
from collections import defaultdict
import csv
import math
import re
from statistics import median

PHASES = ("first", "immediate_repeat", "different", "later_repeat", "short_first", "short_repeat",
          "personal", "kana_commit", "skk")
KEYS = {"qwerty": 133, "ten": 87}
RECORD = re.compile(r"\bSKKP\s*\(\s*\d+\)\s*:\s*(\w+)\s+(.*)")


def require(condition, message):
    if not condition:
        raise ValueError(message)


def parse(log, name):
    events = defaultdict(list)
    for line in log.splitlines():
        if match := RECORD.search(line):
            kind, body = match.groups()
            fields = dict(item.split("=", 1) for item in body.split() if "=" in item)
            require(fields["trial"] == name, "別の試行のログが混在しています")
            events[kind].append(fields)
    require(not events["ERROR"], f"端末側の測定エラー: {events['ERROR']}")
    markers = ("VOCAB", "BEGIN", "END", "DRAIN")
    require(all(len(events[key]) == 1 for key in markers), "語彙の準備または測定区間が一件ではありません")
    vocab, begin, end, drain = (events[key][0] for key in markers)
    require({row["pid"] for rows in events.values() for row in rows} == {begin["pid"]}, "PID が混在しています")
    start, finish = int(begin["start_ms"]), int(end["end_ms"])
    require(vocab["completed"] == begin["vocabulary_ready"] == "true" and
            int(vocab["start_ms"]) <= int(vocab["time_ms"]) <= start <= finish <= int(drain["time_ms"]),
            "語彙の準備または試行の時刻が不正です")
    count = KEYS[name.split("-")[0]]
    require(int(begin["keys"]) == int(end["keys"]) == count and end["text_ok"] == "true" and
            begin["outstanding_tasks"] == drain["outstanding_tasks"] == "0", "本文、操作数または未完了処理が不正です")
    require([(row["phase"], row["state"]) for row in events["PHASE"]] ==
            [(phase, state) for phase in PHASES for state in ("begin", "end")], "入力区間が不一致です")
    phases = {}
    previous = start
    offset = 0
    for index, phase in enumerate(PHASES):
        opening, closing = events["PHASE"][index * 2:index * 2 + 2]
        low, high = int(opening["start_ms"]), int(closing["end_ms"])
        require(previous <= low <= high <= finish and closing["text_ok"] == "true", f"区間または本文が不正です: {phase}")
        previous = high
        require(opening["cache_id"] == closing["cache_id"] == begin["cache_id"], "辞書キャッシュが変わりました")
        size = int(opening["keys"])
        keys = events["KEY"][offset:offset + size]
        require(size > 0 and int(closing["keys"]) == size and int(opening["first_key"]) == offset + 1 and
                int(closing["last_key"]) == offset + size and len(keys) == size and
                all(row["phase"] == phase and int(row["index"]) == i and low <= int(row["start_ms"]) <= high
                    for i, row in enumerate(keys, offset + 1)), f"区間の操作が不正です: {phase}")
        offset += size
        workers = [row for row in events["WORK"] if row["phase"] == phase]
        samples = []
        for row in events["CANDIDATES"]:
            if row["phase"] != phase or row["origin"] != "worker" or int(row["count"]) == 0:
                continue
            requested, updated = int(row["request_ms"]), int(row["time_ms"])
            require(low <= requested <= updated <= high, "候補の更新時刻が不正です")
            require(any(work["completed"] == "true" and
                        requested <= int(work["start_ms"]) <= int(work["time_ms"]) <= updated
                        for work in workers), f"候補更新に対応するワーカーの完了記録がありません: {phase}")
            samples.append(updated - requested)
        phases[phase] = metrics(size, workers, samples)

    require(offset == count == len(events["KEY"]), "合計操作数が一致しません")
    samples = [ms for phase in phases.values() for ms in phase["updates_ms"]]
    require(samples, "非同期の候補更新がありません")
    # 区間の間で空欄に戻す処理も試行全体の負荷に含めます。
    workers = [row for row in events["WORK"] if int(row["start_ms"]) >= start]
    return {
        "pid": int(begin["pid"]), "phases": phases,
        "vocabulary_load_ms": int(vocab["time_ms"]) - int(vocab["start_ms"]),
        **metrics(count, workers, samples),
    }


def metrics(keys, workers, samples):
    return {
        "keys": keys, "updates_ms": samples, "worker_attempts": len(workers),
        "worker_cancelled": sum(row["completed"] == "false" for row in workers),
        "worker_cpu_ns": sum(int(row["cpu_ns"]) for row in workers),
        "worker_selects": sum(int(row["sql_reads"]) for row in workers),
    }


def summarize(rows):
    samples = sorted(ms for row in rows for ms in row["updates_ms"])
    require(len({row["keys"] for row in rows}) == 1, "試行間で操作数が一致しません")
    return {
        "keys": rows[0]["keys"], "reps": len(rows),
        "worker_cpu_ms_per_key": round(median(row["worker_cpu_ns"] / 1e6 / row["keys"] for row in rows), 4),
        "worker_selects": median(row["worker_selects"] for row in rows),
        "worker_attempts": sum(row["worker_attempts"] for row in rows),
        "worker_cancelled": sum(row["worker_cancelled"] for row in rows),
        "worker_updates": len(samples),
        "worker_update_p95_ms": samples[math.ceil(len(samples) * .95) - 1] if samples else "",
    }


def write_tables(report, groups):
    sessions, phases = [], []
    for (variant, layout, gap), trials in sorted(groups.items()):
        condition = {"variant": variant, "layout": layout, "gap_ms": gap}
        sessions.append({
            **condition, **summarize(trials),
            "vocabulary_load_ms": median(row["vocabulary_load_ms"] for row in trials),
            "pss_kib": median(row["pss_kib"] for row in trials),
        })
        for phase in PHASES:
            phases.append({**condition, "phase": phase, **summarize([row["phases"][phase] for row in trials])})
    for name, table in (("sessions", sessions), ("phases", phases)):
        with (report / f"{name}.tsv").open("w", newline="") as dest:
            writer = csv.DictWriter(dest, fieldnames=table[0].keys(), delimiter="\t", lineterminator="\n")
            writer.writeheader()
            writer.writerows(table)
