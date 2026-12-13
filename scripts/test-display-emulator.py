#!/usr/bin/env python3
"""専用エミュレーターで狭幅・大文字の IME 表示を検証し、画面設定を復元します。"""
import argparse
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time

from emulator_instrumentation import TIMEOUT_EXIT_CODE
from emulator_state import time_left, wait_for_state


def parse_size(value):
    physical = re.search(r"^Physical size: ([0-9]+)x([0-9]+)$", value, re.M)
    override = re.search(r"^Override size: ([0-9]+)x([0-9]+)$", value, re.M)
    if physical is None:
        raise RuntimeError("画面の物理サイズを確認できません")
    baseline = tuple(map(int, physical.groups()))
    previous = tuple(map(int, override.groups())) if override else None
    if any(dimension <= 0 for dimension in baseline + (previous or ())):
        raise RuntimeError("画面サイズが不正です")
    return baseline, previous


def parse_density(value):
    physical = re.search(r"^Physical density: ([0-9]+)$", value, re.M)
    override = re.search(r"^Override density: ([0-9]+)$", value, re.M)
    if physical is None:
        raise RuntimeError("画面密度を確認できません")
    density = int((override or physical).group(1))
    if density <= 0:
        raise RuntimeError("画面密度が不正です")
    return density


def restore_display(adb, previous_size, previous_font):
    failures = []
    actions = [lambda: adb("wm", "size", f"{previous_size[0]}x{previous_size[1]}" if previous_size else "reset"),
               lambda: adb("settings", "delete", "system", "font_scale") if previous_font == "null"
               else adb("settings", "put", "system", "font_scale", previous_font)]
    for action in actions:
        try:
            action()
        except BaseException as error:
            failures.append(str(error))
    try:
        wait_for_state("画面サイズの復元", previous_size, lambda end: parse_size(adb("wm", "size", timeout=time_left(end)))[1],
                       lambda size: size == previous_size, timeout=3)
    except (RuntimeError, subprocess.SubprocessError) as error:
        failures.append(str(error))
    try:
        matched = 0
        def font_state(deadline):
            nonlocal matched
            observed = adb("settings", "get", "system", "font_scale", timeout=time_left(deadline))
            matched = matched + 1 if observed == previous_font else 0
            if previous_font == "null" and observed == "1.0":
                # 構成変更の完了時に API 26 が既定値を再登録する場合があります。
                adb("settings", "delete", "system", "font_scale", timeout=time_left(deadline))
            return observed, matched

        wait_for_state("文字倍率の復元", (previous_font, 3), font_state,
                       lambda state: state == (previous_font, 3), timeout=3)
    except BaseException as error:
        failures.append(str(error))
    return failures


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--font-scale", choices=("1.3", "1.5", "2.0"), default="2.0",
                        help="端末が許可する文字倍率（API 30 の検証環境は 1.3）")
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-[0-9]+", args.serial):
        parser.error("専用エミュレーターを指定してください")
    root = Path(__file__).resolve().parents[1]

    def adb(*arguments, timeout=30):
        result = subprocess.run(["adb", "-s", args.serial, "shell", *arguments],
                                text=True, capture_output=True, timeout=timeout)
        if result.returncode:
            raise RuntimeError(f"ADB 操作が失敗しました: {arguments}: {result.stdout} {result.stderr}")
        return result.stdout.strip()

    if adb("getprop", "ro.kernel.qemu") != "1":
        raise RuntimeError("専用エミュレーターとして確認できません")
    physical, previous_size = parse_size(adb("wm", "size"))
    density = parse_density(adb("wm", "density"))
    previous_font = adb("settings", "get", "system", "font_scale")
    if previous_font != "null" and not re.fullmatch(r"[0-9]+(?:\.[0-9]+)?", previous_font):
        raise RuntimeError("開始時の文字倍率を確認できません")
    width = max(1, round(240 * density / 160))
    height = max((previous_size or physical)[1], round(640 * density / 160))
    target_size = f"{width}x{height}"
    report = root / "test-editor/build/reports/display-e2e" / args.serial / datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")
    report.mkdir(parents=True, exist_ok=False)
    metadata = dict(serial=args.serial, api=adb("getprop", "ro.build.version.sdk"),
                    physical_size=physical, previous_override=previous_size,
                    density=density, previous_font_scale=previous_font,
                    requested_size=target_size, requested_width_dp=240, requested_font_scale=args.font_scale)
    (report / "metadata.json").write_text(json.dumps(metadata, ensure_ascii=False, indent=2) + "\n")
    primary = None
    touched = False
    try:
        touched = True
        adb("wm", "size", target_size)
        adb("settings", "put", "system", "font_scale", args.font_scale)
        def display_state(deadline):
            physical_size, override = parse_size(adb("wm", "size", timeout=time_left(deadline)))
            font = adb("settings", "get", "system", "font_scale", timeout=time_left(deadline))
            return override or physical_size, font

        wait_for_state("狭幅・大文字の試験設定", ((width, height), args.font_scale), display_state,
                       lambda state: state[0] == (width, height) and state[1] != "null" and
                       float(state[1]) == float(args.font_scale))
        # どちらの試験も狭幅・大文字のまま実行し、生ログと失敗時の画面を別に残します。
        suites = (
            ("settings", "se.haya.skk.CustomizationSettingsUiTest",
             ("--test-method", "keyboardOnlyCandidateLabelsSaveDiscardAndReset")),
            ("candidate", "se.haya.skk.testeditor.CandidateDisplayE2eTest", ()),
        )
        for name, test_class, arguments in suites:
            env = os.environ.copy()
            log = Path(env.get("SKK_CI_INSTRUMENTATION_LOG", report / "instrumentation.txt"))
            if name == "settings" or "SKK_CI_INSTRUMENTATION_LOG" not in env:
                env["SKK_CI_INSTRUMENTATION_LOG"] = str(log.with_name(f"{log.stem}.{name}{log.suffix}"))
            completed = subprocess.run([sys.executable, str(root / "scripts/test-customization-emulator.py"),
                                        "--serial", args.serial, "--test-class", test_class, *arguments],
                                       cwd=root, text=True, stdout=subprocess.PIPE,
                                       # 外側で打ち切ると子の finally による状態復元を中断します。
                                       stderr=subprocess.STDOUT, env=env)
            (report / f"{name}-runner.txt").write_text(completed.stdout)
            print(completed.stdout)
            if completed.returncode == TIMEOUT_EXIT_CODE:
                raise SystemExit(TIMEOUT_EXIT_CODE)
            if completed.returncode:
                raise RuntimeError(f"狭幅・大文字の試験が失敗しました: {test_class}")
    except BaseException as error:
        primary = error
    finally:
        failures = []
        if touched:
            failures = restore_display(adb, previous_size, previous_font)
        (report / "recovery.json").write_text(json.dumps(dict(restored=not failures, errors=failures), ensure_ascii=False, indent=2) + "\n")
        if failures:
            raise RuntimeError(f"画面設定の復元に失敗しました: {report}: {failures}; 試験={primary!r}")
    if primary:
        raise primary
    print(f"表示試験結果: {report}")


if __name__ == "__main__":
    main()
