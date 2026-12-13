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
SAF_SETTINGS_TIMEOUT = re.compile(
    r"^\s*(?:INSTRUMENTATION_STATUS: stack=|Caused by: |Suppressed: )?"
    r"java\.lang\.AssertionError: (?:辞書管理の保存後に設定画面へ戻りません\s*$|"
    r"辞書管理の保存（期待=前面の設定一覧「設定」、)",
    re.MULTILINE,
)
CUSTOMIZATION_CLASSES = (
    "CustomizationE2eTest", "CandidateDisplayE2eTest", "TouchInputTest",
    "TenKeyInputTest", "PhysicalPopupLifecycleTest", "SettingsLayoutTest",
    "KeyboardVisibilityTest", "RegistrationModalTest", "CustomizationSettingsUiTest",
)
APP_TESTS = ("SettingsLayoutTest", "CustomizationSettingsUiTest")


def suites():
    yield "physical-unicode", "test-emulator.py", []
    for name in CUSTOMIZATION_CLASSES:
        package = "se.haya.skk" if name in APP_TESTS else "se.haya.skk.testeditor"
        yield name, "test-customization-emulator.py", ["--test-class", f"{package}.{name}"]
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
    instrumentation = report / f"{name}.instrumentation.txt"
    instrumentation.unlink(missing_ok=True)
    env = dict(os.environ, PYTHONUNBUFFERED="1", SKK_CI_INSTRUMENTATION_LOG=str(instrumentation))
    interruption = None
    with (report / f"{name}.log").open("wb") as log:
        with subprocess.Popen(command, cwd=ROOT, stdout=log, stderr=subprocess.STDOUT,
                              start_new_session=True, env=env) as process:
            try:
                code = process.wait(timeout=timeout)
            except (subprocess.TimeoutExpired, KeyboardInterrupt, SystemExit) as exc:
                # 使い捨て端末で、入れ子のランナーと adb も含めて終了します。
                try:
                    os.killpg(process.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                process.wait()
                if isinstance(exc, subprocess.TimeoutExpired):
                    code = 124
                else:
                    interruption = exc
                    code = exc.code if isinstance(exc, SystemExit) else 130
    outcome = "interrupted" if interruption else {0: "passed", 124: "timed_out"}.get(code, "failed")
    status.update(status=outcome, exit_code=code)
    status["seconds"] = round(time.monotonic() - started, 2)
    record.write_text(json.dumps(status, indent=2) + "\n")
    print(f"{name}: {status['status']} ({status['seconds']} 秒)", flush=True)
    if interruption:
        raise interruption
    if code and name == "saf-dictionary" and instrumentation.is_file():
        log_text = instrumentation.read_text(encoding="utf-8", errors="replace")
        if SAF_SETTINGS_TIMEOUT.search(log_text):
            print(
                "辞書管理の保存後、設定画面への待機がタイムアウトしました。\n"
                "関連する変更 https://github.com/yhayase/HerissonSKK-Android/pull/20\n"
                "関連する報告 https://github.com/yhayase/HerissonSKK-Android/issues/19",
                flush=True,
            )
    return status["exit_code"]


def terminate(signum, _frame):
    raise SystemExit(128 + signum)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--report-dir", type=Path, default=REPORT)
    available = tuple(suites())
    parser.add_argument("--suite", action="append", choices=[name for name, _, _ in available],
                        help="指定したスイートを実行します（複数指定可）")
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-[0-9]+", args.serial):
        parser.error("専用エミュレーターを指定してください")
    report = args.report_dir.resolve()
    report.mkdir(parents=True, exist_ok=True)
    signal.signal(signal.SIGTERM, terminate)
    adb = ["adb", "-s", args.serial]
    api = subprocess.check_output(adb + ["shell", "getprop", "ro.build.version.sdk"],
                                  text=True, timeout=20).strip()
    (report / "api.txt").write_text(api + "\n")
    if api != "30":
        parser.error(f"試験には API 30 が必要です（実測 {api}）")
    for name, script, arguments in available:
        if args.suite and name not in args.suite:
            continue
        timeout = 1020 if name == "TenKeyInputTest" and os.environ.get("GITHUB_ACTIONS") == "true" else 720
        code = run_suite(report, name, [sys.executable, str(ROOT / "scripts" / script),
                                        "--serial", args.serial, *arguments], timeout=timeout)
        if code:
            return code
    return 0


if __name__ == "__main__":
    sys.exit(main())
