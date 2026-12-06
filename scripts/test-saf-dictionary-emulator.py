#!/usr/bin/env python3
"""専用エミュレーターで、SAF 辞書置換・IME 変換・書出しの復元付き E2E を実行します。"""
import argparse
from datetime import datetime, timezone
import hashlib
import importlib.util
import json
from pathlib import Path
import re
import subprocess
import sys


sys.dont_write_bytecode = True

from emulator_instrumentation import run_instrumentation


def load_completion_parser(root):
    path = root / "scripts/test-emulator.py"
    spec = importlib.util.spec_from_file_location("skk_test_emulator", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module.instrumentation_succeeded


def select_test_ime(adb, ime):
    if ime not in adb("shell", "ime", "list", "-a", "-s").splitlines():
        # APK のインストール後、InputMethodManager がパッケージ追加の通知を処理するまで待ちます。
        print(adb("shell", "am", "wait-for-broadcast-idle", timeout=30), end="")
        registered = adb("shell", "ime", "list", "-a", "-s").splitlines()
        if ime not in registered:
            raise RuntimeError(f"試験用 IME が登録されていません: {ime}（端末の登録: {registered}）")
    print(adb("shell", "ime", "enable", ime), end="")
    print(adb("shell", "ime", "set", ime), end="")
    selected = adb("shell", "settings", "get", "secure", "default_input_method").strip()
    if selected != ime:
        raise RuntimeError(f"試験用 IME を選択できませんでした: {selected}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="専用エミュレーターの adb シリアル")
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-[0-9]+", args.serial):
        parser.error("個人辞書を一時的に置換するため、専用エミュレーターだけを指定してください")
    root = Path(__file__).resolve().parents[1]
    succeeded = load_completion_parser(root)

    def adb(*arguments, timeout=300):
        return subprocess.run(["adb", "-s", args.serial, *arguments], check=True,
                              text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                              timeout=timeout).stdout

    ime = "se.haya.skk/.SkkInputMethodService"
    previous = adb("shell", "settings", "get", "secure", "default_input_method").strip()
    enabled = ime in adb("shell", "ime", "list", "-s").splitlines()
    apks = (
        "app/build/outputs/apk/debug/app-debug.apk",
        "test-editor/build/outputs/apk/debug/test-editor-debug.apk",
        "test-editor/build/outputs/apk/androidTest/debug/test-editor-debug-androidTest.apk",
    )
    for apk in apks:
        print(adb("install", "-r", str(root / apk)), end="")
    try:
        select_test_ime(adb, ime)
        result = run_instrumentation(
            args.serial,
            "se.haya.skk.testeditor.SafDictionaryE2eTest",
            "se.haya.skk.testeditor.test/androidx.test.runner.AndroidJUnitRunner",
            timeout=300,
        )
        report_root = root / "test-editor/build/reports/saf-dictionary-e2e"
        report_root.mkdir(parents=True, exist_ok=True)
        (report_root / "latest.txt").write_text(result)
        history = report_root / args.serial / datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")
        history.mkdir(parents=True, exist_ok=False)
        (history / "instrumentation.txt").write_text(result)
        metadata = {
            "serial": args.serial,
            "api": adb("shell", "getprop", "ro.build.version.sdk").strip(),
            "source_commit": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip(),
            "source_dirty": bool(subprocess.check_output(["git", "status", "--porcelain"], cwd=root, text=True)),
            "apk_sha256": {apk: hashlib.sha256((root / apk).read_bytes()).hexdigest() for apk in apks},
        }
        (history / "metadata.json").write_text(json.dumps(metadata, ensure_ascii=False, indent=2) + "\n")
        print(result)
        if not succeeded(result):
            raise SystemExit("SAF 辞書 E2E が失敗・スキップ、または完了しませんでした。Downloads の recovery JSON を確認してください")
        print(f"SAF 辞書 E2E 結果: {history}")
    finally:
        try:
            if previous and previous != "null":
                adb("shell", "ime", "set", previous)
        finally:
            if not enabled:
                adb("shell", "ime", "disable", ime)


if __name__ == "__main__":
    main()
