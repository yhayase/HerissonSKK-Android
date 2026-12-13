"""専用エミュレーターの instrumentation を実行します。"""
import os
from pathlib import Path
import re
import subprocess
import sys


TIMEOUT_EXIT_CODE = 124


def instrumentation_succeeded(result):
    """スキップや途中終了を成功件数へ含めません。"""
    statuses = re.findall(r"^INSTRUMENTATION_STATUS_CODE: (-?\d+)\s*$", result, re.MULTILINE)
    summary = re.search(r"^OK \((\d+) tests?\)\s*$", result, re.MULTILINE)
    return (summary is not None and int(summary.group(1)) > 0
            and statuses.count("0") == int(summary.group(1))
            and statuses.count("1") == statuses.count("0")
            and all(code in ("0", "1") for code in statuses)
            and re.search(r"^INSTRUMENTATION_CODE: -1\s*$", result, re.MULTILINE) is not None
            and "FAILURES!!!" not in result)


def capture_ui_failure(serial, path):
    # 各ランナーが設定や辞書の復元を始める前の画面を保存します。
    for suffix, arguments in (
        (".failure.png", ["exec-out", "screencap", "-p"]),
        (".failure-windows.txt", ["shell", "dumpsys", "window", "windows"]),
    ):
        try:
            result = subprocess.run(["adb", "-s", serial, *arguments], check=True,
                                    stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=5)
            if result.stdout:
                path.with_suffix(suffix).write_bytes(result.stdout)
        except (OSError, subprocess.SubprocessError) as error:
            print(f"試験失敗時の画面情報を保存できませんでした ({suffix}): {error}", file=sys.stderr)


def run_instrumentation(serial, test_target, runner, *, timeout, extras=None):
    command = ["adb", "-s", serial, "shell", "am", "instrument", "-w", "-r",
               "-e", "class", test_target]
    for name, value in (extras or {}).items():
        command.extend(("-e", name, value))
    command.append(runner)
    print(f"instrumentation 実行対象: {test_target}", flush=True)
    log = os.environ.get("SKK_CI_INSTRUMENTATION_LOG")
    path = Path(log) if log else None
    if path is not None and not path.is_absolute():
        raise ValueError("SKK_CI_INSTRUMENTATION_LOG には絶対パスを指定してください")

    try:
        if path is None:
            return subprocess.run(command, check=True, text=True, stdout=subprocess.PIPE,
                                  stderr=subprocess.STDOUT, timeout=timeout).stdout

        # adb の出力を直接ファイルに書き込み、強制終了時にも改行前の出力を残します。
        with path.open("w+") as output:
            subprocess.run(command, check=True, stdout=output, stderr=subprocess.STDOUT,
                           timeout=timeout)
            output.seek(0)
            result = output.read()
        if not instrumentation_succeeded(result):
            capture_ui_failure(serial, path)
        return result
    except subprocess.TimeoutExpired as failure:
        if path is not None:
            capture_ui_failure(serial, path)
            partial = path.read_text(errors="replace") if path.is_file() else ""
        else:
            partial = failure.output or ""
            if isinstance(partial, bytes):
                partial = partial.decode(errors="replace")
        tests = re.findall(r"^INSTRUMENTATION_STATUS: test=(.+)$", partial, re.MULTILINE)
        print(f"最後に報告された試験: {tests[-1].strip() if tests else '未報告'}", file=sys.stderr)
        print(f"instrumentation がタイムアウトしました（{timeout} 秒）: {test_target}", file=sys.stderr, flush=True)
        raise SystemExit(TIMEOUT_EXIT_CODE) from None
    except subprocess.CalledProcessError:
        if path is not None:
            capture_ui_failure(serial, path)
        raise
