#!/usr/bin/env python3
"""固定エミュレーターで日常文の予測負荷と候補更新時間を比較します。"""
import argparse
from collections import defaultdict
import json
from pathlib import Path
import re
import signal
import subprocess
import tempfile
import time
import uuid

from benchmark import DICTIONARIES, HERE, build, digest, load_baseline_ranker
from results import KEYS, parse, require, write_tables
from run_measurement import e2e, enable_ime_with_hardware_keyboard, select_test_ime
from emulator_state import wait_for_process_exit

APP = "se.haya.skk.benchmark"
IME = f"{APP}/se.haya.skk.SkkInputMethodService"
EDITOR = "se.haya.skk.testeditor"


def write_json(path, value):
    path.write_text(json.dumps(value, indent=2) + "\n")


def stop(adb, default_ime):
    adb("shell", "ime", "set", default_ime)
    for package in (EDITOR, APP):
        adb("shell", "am", "force-stop", package)
        wait_for_process_exit(adb, package)


def setup(adb, output, install):
    token = uuid.uuid4().hex
    adb("shell", "am", "start", "-n", f"{APP}/se.haya.skk.RealProbe",
        "--es", "token", token, "--ez", "install", str(install).lower())
    deadline = time.monotonic() + 300
    while time.monotonic() < deadline:
        log = adb("logcat", "-d", "-v", "brief", "-s", "SKKR:I", "*:S")
        if f"ERROR token={token}" in log:
            output.with_suffix(".log").write_text(log)
            raise RuntimeError(f"辞書の検証に失敗しました: {output}")
        if match := re.search(rf"OK token={token} (.+)", log):
            result = json.loads(match[1])
            require(result["installed"] is install, "辞書操作が一致しません")
            write_json(output, result)
            return result
        time.sleep(.4)
    raise TimeoutError(f"端末の辞書確認がタイムアウトしました: {output}")


def trial(adb, folder, layout, interval, default_ime):
    folder.mkdir(parents=True)
    name = f"{layout}-extended-warm-{interval}"
    stop(adb, default_ime)
    require(adb("shell", "pm", "clear", EDITOR).strip() == "Success", "エディターを初期化できません")
    adb("shell", "setprop", "debug.skk.trial", name)
    select_test_ime(adb, IME)
    adb("shell", "am", "start", "-W", "-n", f"{EDITOR}/.InputTestActivity",
        "--ez", "prediction_measurement", "true", "--ez", f"{EDITOR}.SUPPRESS_LEARNING", "true")
    deadline = time.monotonic() + 110
    selection_deadline = time.monotonic() + 5
    recovered_selection = False
    while time.monotonic() < deadline:
        if time.monotonic() < selection_deadline:
            selected = adb("shell", "settings", "get", "secure", "default_input_method").strip()
            if selected != IME:
                require(not recovered_selection, f"エディター起動後に測定用 IME の選択を維持できません: {folder}")
                select_test_ime(adb, IME)
                recovered_selection = True
        pid = adb("shell", f'pidof {APP} || test "$?" -eq 1').strip()
        if pid.isdecimal():
            log = adb("logcat", "-d", f"--pid={pid}", "-v", "brief", "-s", "SKKP:I", "*:S")
            (folder / "skkp.log").write_text(log)
            if " DRAIN " in log or " ERROR " in log:
                break
        time.sleep(.4)
    else:
        raise TimeoutError(f"端末測定がタイムアウトしました: {folder}")
    result = parse(log, name)
    require(result["pid"] == int(pid), "試行の PID が一致しません")
    dump = adb("shell", "dumpsys", "meminfo", pid)
    (folder / "meminfo.txt").write_text(dump)
    pss = re.search(r"^\s*TOTAL\s+(\d+)\s", dump, re.M)
    require(pss and f"pid {pid} [{APP}]" in dump, f"PSS の対象が不正です: {folder}")
    result["pss_kib"] = int(pss[1])
    return result


def verify_install(before, artifact):
    require(before["asset_sha256"] == artifact["asset_sha256"], "端末の語彙が不一致です")
    require({row["id"]: row["sha256"] for row in before["sources"]} == DICTIONARIES,
            "端末の辞書ハッシュが不一致です")
    require([(row["id"], row["rows"], row["readings"], row["encoding"]) for row in before["sources"]]
            == [("personal", 1000, 1000, "UTF8"), ("standard", 240299, 175789, "EUC_JP")],
            "端末の辞書件数または文字コードが不一致です")
    require(before["history_q_rows"] == 10 and before["db_bytes"] > 0 and before["wal_bytes"] == 0,
            "履歴または SQLite の初期状態が不正です")


def verify_final(before, after):
    sources = [{key: value for key, value in row.items() if key not in ("sha256", "encoding")}
               for row in before["sources"]]
    require(after == {**before, "sources": sources, "installed": False}, "試行前後で辞書または履歴が変化しました")


def measure(adb, work, report, config, default_ime):
    adb("logcat", "-b", "main", "-G", "32M")
    adb("shell", "svc", "wifi", "disable")
    adb("shell", "svc", "data", "disable")
    enable_ime_with_hardware_keyboard(adb)
    adb("install", "-r", work / "editor.apk")
    groups = defaultdict(list)
    pids = set()
    variants = list(config["artifacts"])
    cells = [(layout, gap) for layout in KEYS for gap in config["gaps"]]
    for rep in range(1, config["repetitions"] + 1):
        # 順序による偏りを減らすため、モデルの順を交互にして最初の入力条件もずらします。
        for index, name in enumerate(variants if rep % 2 else variants[::-1]):
            folder = report / name / str(rep)
            folder.mkdir(parents=True)
            stop(adb, default_ime)
            adb("install", "-r", work / f"{name}.apk")
            require(adb("shell", "pm", "clear", APP).strip() == "Success", "辞書を初期化できません")
            before = setup(adb, folder / "install.json", True)
            verify_install(before, config["artifacts"][name])
            shift = (index + rep - 1) % len(cells)
            for layout, gap in cells[shift:] + cells[:shift]:
                case = folder / f"{layout}-{gap}"
                result = trial(adb, case, layout, gap, default_ime)
                require(result["pid"] not in pids, f"IME の PID が重複しています: {case}")
                pids.add(result["pid"])
                groups[name, layout, gap].append(result)
                write_json(case / "measurement.json", result)
                print(f"{name} {rep} 回目 {layout} {gap} ms: {result['keys']} 操作", flush=True)
            stop(adb, default_ime)
            verify_final(before, setup(adb, folder / "verify.json", False))
    write_tables(report, groups)
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sdk", type=Path, required=True, help="固定版エミュレーターの SDK")
    parser.add_argument("--build-sdk", type=Path, required=True, help="ビルド用の SDK")
    parser.add_argument("--dictionary", type=Path, required=True, help="展開済みの SKK-JISYO.L")
    parser.add_argument("--report", type=Path, required=True, help="新規の出力先")
    parser.add_argument("--port", type=int, default=5564, help="エミュレーターの偶数ポート")
    parser.add_argument("--repetitions", type=int, default=3, help="各条件の反復回数（既定は 3）")
    parser.add_argument("--gap", choices=(80, 200), type=int, help="打鍵間隔を一方に限定します（既定は両方）")
    parser.add_argument("--baseline-ranker", metavar="REV",
                        help="HEAD の語彙を共通に使い、指定コミットの順位付けと比較します")
    args = parser.parse_args()
    if args.port not in range(5554, 5585, 2) or args.repetitions < 1:
        parser.error("ポートは 5554〜5584 の偶数、反復回数は正の整数を指定してください")
    baseline_ranker = None
    if args.baseline_ranker is not None:
        try:
            baseline_ranker = load_baseline_ranker(args.baseline_ranker)
        except ValueError as error:
            parser.error(str(error))
    signal.signal(signal.SIGINT, e2e.terminate)
    signal.signal(signal.SIGTERM, e2e.terminate)
    report = args.report.resolve()
    report.mkdir(parents=True)
    with tempfile.TemporaryDirectory(prefix="skk-realistic-") as temp:
        work = Path(temp)
        config = build(work, args.build_sdk.resolve(), args.dictionary.resolve(), report,
                       baseline_ranker=baseline_ranker)
        config.update(gaps=[args.gap] if args.gap else [80, 200], repetitions=args.repetitions,
                      scripts={path.name: digest(path) for path in HERE.glob("*.py")})
        write_json(report / "config.json", config)
        environment = report / "emulator"
        e2e.claim_report(environment, args.port)

        def callback(device, env, output):
            def adb(*command, timeout=60):
                return subprocess.run([*device, *command], env=env, check=True,
                                      capture_output=True, text=True, timeout=timeout).stdout
            return measure(adb, work, report, config, (output / "default-ime.txt").read_text().strip())

        return e2e.run(args.sdk.resolve(), environment, args.port, e2e.MANIFEST.read_bytes(), callback=callback)


if __name__ == "__main__":
    raise SystemExit(main())
