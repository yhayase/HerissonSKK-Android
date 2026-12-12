"""端末の設定変更を一度行い、次の試験が使う状態の反映を確認します。"""
import shlex
import subprocess
import sys
import time


def wait_for_state(stage, expected, observe, matches, *, timeout=15):
    started = time.monotonic()
    deadline = started + timeout
    observed = "未観測"
    while True:
        try:
            observed = observe(deadline)
        except (OSError, subprocess.SubprocessError, ValueError, RuntimeError) as error:
            print(f"{stage}の状態を取得できません（期待={expected}、直前の観測={observed!r}、原因={error}）", file=sys.stderr)
            raise
        remaining = deadline - time.monotonic()
        if remaining >= 0 and matches(observed):
            return observed
        if remaining <= 0:
            raise RuntimeError(
                f"{stage}の待機が終了しました（経過 {time.monotonic() - started:.2f} 秒、"
                f"期待={expected}、最終観測={observed!r}）"
            )
        time.sleep(min(0.1, remaining))


def time_left(deadline):
    return max(0.001, deadline - time.monotonic())


def wait_for_ime_state(adb, ime, selected, enabled):
    def read(deadline):
        current = adb("shell", "settings", "get", "secure", "default_input_method", timeout=time_left(deadline)).strip()
        active = adb("shell", "ime", "list", "-s", timeout=time_left(deadline)).splitlines()
        return current, active

    wait_for_state("IME の選択と有効化", f"選択={selected}、{ime} の有効状態={enabled}", read,
                   lambda state: (selected is None or state[0] == selected) and (ime in state[1]) == enabled)


def wait_for_selected_ime(adb, selected):
    wait_for_state("既定 IME の切替", selected,
                   lambda end: adb("shell", "settings", "get", "secure", "default_input_method", timeout=time_left(end)).strip(),
                   lambda observed: observed == selected)


def select_test_ime(adb, ime):
    wait_for_state("IME の登録", ime, lambda end: adb("shell", "ime", "list", "-a", "-s", timeout=time_left(end)).splitlines(),
                   lambda registered: ime in registered)
    print(adb("shell", "ime", "enable", ime), end="")
    wait_for_state("IME の有効化", ime, lambda end: adb("shell", "ime", "list", "-s", timeout=time_left(end)).splitlines(),
                   lambda enabled: ime in enabled)
    print(adb("shell", "ime", "set", ime), end="")
    wait_for_ime_state(adb, ime, ime, True)


def wait_for_process_exit(adb, package):
    # pidof は該当プロセスがない場合に 1 を返します。通信・実行エラーは adb の例外として残します。
    command = f'pidof {shlex.quote(package)} || test "$?" -eq 1'
    wait_for_state("アプリの停止", f"{package} の PID が空",
                   lambda end: adb("shell", command, timeout=time_left(end)).strip(), lambda pid: not pid)
