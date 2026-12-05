#!/usr/bin/env python3
"""PR 検証用の使い捨て API 30 エミュレーターで端末試験を順に実行します。"""
import argparse
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import time


ROOT = Path(__file__).resolve().parents[1]
REPORT = ROOT / "build/reports/android-ci"
CUSTOMIZATION_CLASSES = (
    "CustomizationE2eTest", "CandidateDisplayE2eTest", "TouchInputTest",
    "TenKeyInputTest", "PhysicalPopupLifecycleTest", "SettingsLayoutTest",
    "KeyboardVisibilityTest", "RegistrationModalTest",
)
SAF_SETTINGS_TIMEOUT = "java.lang.AssertionError: 辞書管理の保存後に設定画面へ戻りません"


def suites():
    yield "physical-unicode", "test-emulator.py", []
    for name in CUSTOMIZATION_CLASSES:
        yield name, "test-customization-emulator.py", ["--test-class", f"se.haya.skk.testeditor.{name}"]
    yield "saf-dictionary", "test-saf-dictionary-emulator.py", []
    yield "narrow-display", "test-display-emulator.py", ["--font-scale", "1.3"]
    yield "candidate-view", "test-view-emulator.py", []
    yield "dictionary", "test-dictionary-emulator.py", []
    yield "dictionary-settings", "test-dictionary-settings-emulator.py", []
    yield "complete-backup", "test-complete-backup-emulator.py", []
    yield "provider-failure", "test-complete-backup-emulator.py", ["--provider-failure"]


def run_suite(report, name, command, timeout):
    started = time.monotonic()
    status = {"suite": name, "command": command, "status": "running"}
    record = report / f"{name}.json"
    record.write_text(json.dumps(status, indent=2) + "\n")
    print(f"開始: {name}", flush=True)
    instrumentation_log = report / f"{name}.instrumentation.txt"
    if name == "saf-dictionary":
        # 試験開始前に失敗した場合に、前回の失敗を今回のものとして扱わないようにします。
        instrumentation_log.unlink(missing_ok=True)
    env = dict(os.environ, PYTHONUNBUFFERED="1",
               SKK_CI_INSTRUMENTATION_LOG=str(instrumentation_log))
    with (report / f"{name}.log").open("wb") as log:
        with subprocess.Popen(command, cwd=ROOT, stdout=log, stderr=subprocess.STDOUT,
                              start_new_session=True, env=env) as process:
            try:
                code = process.wait(timeout=timeout)
            except subprocess.TimeoutExpired:
                # 使い捨て端末で、入れ子のランナーと adb も含めて終了します。
                os.killpg(process.pid, signal.SIGKILL)
                process.wait()
                code = 124
    status.update(status={0: "passed", 124: "timed_out"}.get(code, "failed"), exit_code=code)
    status["seconds"] = round(time.monotonic() - started, 2)
    record.write_text(json.dumps(status, indent=2) + "\n")
    print(f"{name}: {status['status']} ({status['seconds']} 秒)", flush=True)
    if code and name == "saf-dictionary":
        try:
            lines = instrumentation_log.read_text(encoding="utf-8", errors="replace").splitlines()
        except OSError:
            lines = []
        timeout_lines = {
            SAF_SETTINGS_TIMEOUT,
            f"INSTRUMENTATION_STATUS: stack={SAF_SETTINGS_TIMEOUT}",
            f"Caused by: {SAF_SETTINGS_TIMEOUT}",
            f"Suppressed: {SAF_SETTINGS_TIMEOUT}",
        }
        if any(line.lstrip(" \t") in timeout_lines for line in lines):
            print(
                "辞書管理の保存後、設定画面に戻るまでの待機がタイムアウトしました。\n"
                "修正内容 https://github.com/yhayase/HerissonSKK-Android/pull/20\n"
                "関連する報告 https://github.com/yhayase/HerissonSKK-Android/issues/19",
                flush=True,
            )
    return status["exit_code"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-[0-9]+", args.serial):
        parser.error("専用エミュレーターを指定してください")
    REPORT.mkdir(parents=True, exist_ok=True)
    adb = ["adb", "-s", args.serial]
    api = subprocess.check_output(adb + ["shell", "getprop", "ro.build.version.sdk"],
                                  text=True, timeout=20).strip()
    (REPORT / "api.txt").write_text(api + "\n")
    if api != "30":
        parser.error(f"試験には API 30 が必要です（実測 {api}）")
    for name, script, arguments in suites():
        timeout = 1020 if name == "TenKeyInputTest" and os.environ.get("GITHUB_ACTIONS") == "true" else 720
        code = run_suite(REPORT, name, [sys.executable, str(ROOT / "scripts" / script),
                                        "--serial", args.serial, *arguments], timeout=timeout)
        if code:
            return code
    return 0


if __name__ == "__main__":
    sys.exit(main())
