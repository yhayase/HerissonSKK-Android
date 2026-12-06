#!/usr/bin/env python3
"""固定 API 30 上で新旧の試験を同じアプリ APK で比較します。"""

import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess

PILOTS = ("physical-unicode", "SettingsLayoutTest", "saf-dictionary")
APP_APK = Path("app/build/outputs/apk/debug/app-debug.apk")


def sha256(path):
    with path.open("rb") as file:
        return hashlib.file_digest(file, "sha256").hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", type=Path, required=True)
    parser.add_argument("--candidate", type=Path, required=True)
    parser.add_argument("--sdk-root", type=Path, required=True)
    parser.add_argument("--report-dir", type=Path, required=True)
    parser.add_argument("--runs", type=int, default=2)
    parser.add_argument("--suite", action="append", choices=PILOTS)
    parser.add_argument("--port", type=int, default=5554)
    parser.add_argument("--prepare-kvm", action="store_true")
    args = parser.parse_args()
    args.report_dir.mkdir(parents=True, exist_ok=True)
    baseline = args.baseline.resolve()
    candidate = args.candidate.resolve()
    old_hash = sha256(baseline / APP_APK)
    new_hash = sha256(candidate / APP_APK)
    if old_hash != new_hash:
        raise RuntimeError(f"同じアプリ APK が必要です（旧 {old_hash}、新 {new_hash}）")
    (args.report_dir / "app-apk-sha256.txt").write_text(new_hash + "\n")
    # 新旧のテストで同じ起動処理とパッケージ登録待機を使います。
    for name in ("run-pinned-android-e2e.py", "test-ci-emulator.py", "test-saf-dictionary-emulator.py"):
        shutil.copyfile(candidate / "scripts" / name, baseline / "scripts" / name)
    launcher = baseline / "scripts/test-ci-emulator.py"
    launcher.write_text(launcher.read_text().replace(
        'package = "se.haya.skk" if name == "SettingsLayoutTest" else "se.haya.skk.testeditor"',
        'package = "se.haya.skk.testeditor"',
    ))
    records = []
    for attempt in range(1, args.runs + 1):
        for suite in args.suite or PILOTS:
            variants = (("before", baseline), ("after", candidate))
            for label, root in variants if attempt % 2 else reversed(variants):
                report = args.report_dir / f"{suite}-{attempt}-{label}"
                if args.prepare_kvm:
                    subprocess.run(["sudo", "setfacl", "-m", f"u:{os.getuid()}:rw", "/dev/kvm"], check=True)
                run = subprocess.run([
                    "python3", "scripts/run-pinned-android-e2e.py",
                    "--sdk-root", str(args.sdk_root.resolve()), "--port", str(args.port),
                    "--report-dir", str(report.resolve()), "--suite", suite,
                ], cwd=root, check=False)
                status_record = report / f"{suite}.json"
                status = json.loads(status_record.read_text()) if status_record.is_file() else {}
                records.append({"suite": suite, "attempt": attempt, "variant": label,
                                "exit_code": run.returncode, **{key: status.get(key) for key in ("status", "seconds")}})
                (args.report_dir / "comparison.json").write_text(json.dumps(records, indent=2) + "\n")
    for record in records:
        print(json.dumps(record, ensure_ascii=False), flush=True)
    return int(any(record["variant"] == "after" and record["status"] != "passed" for record in records))


if __name__ == "__main__":
    raise SystemExit(main())
