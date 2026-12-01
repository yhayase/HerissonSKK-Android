"""専用エミュレーターの instrumentation を実行します。"""
import os
from pathlib import Path
import subprocess
import sys


TIMEOUT_EXIT_CODE = 124


def run_instrumentation(serial, test_target, runner, *, timeout):
    command = ["adb", "-s", serial, "shell", "am", "instrument", "-w", "-r",
               "-e", "class", test_target, runner]
    print(f"instrumentation 実行対象: {test_target}", flush=True)
    try:
        log = os.environ.get("SKK_CI_INSTRUMENTATION_LOG")
        if not log:
            return subprocess.run(command, check=True, text=True, stdout=subprocess.PIPE,
                                  stderr=subprocess.STDOUT, timeout=timeout).stdout

        path = Path(log)
        if not path.is_absolute():
            raise ValueError("SKK_CI_INSTRUMENTATION_LOG には絶対パスを指定してください")
        # adb の出力を直接ファイルに書き込み、強制終了時にも改行前の出力を残します。
        with path.open("w+") as output:
            subprocess.run(command, check=True, stdout=output, stderr=subprocess.STDOUT,
                           timeout=timeout)
            output.seek(0)
            return output.read()
    except subprocess.TimeoutExpired:
        print(f"instrumentation がタイムアウトしました（{timeout} 秒）: {test_target}",
              file=sys.stderr, flush=True)
        raise SystemExit(TIMEOUT_EXIT_CODE) from None
