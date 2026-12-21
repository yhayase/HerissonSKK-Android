#!/usr/bin/env python3
"""準備済みの固定 Android SDK で使い捨てエミュレーターと端末試験を実行します。"""
import argparse
from contextlib import ExitStack
import errno
import json
import os
from pathlib import Path
import re
import signal
import socket
import subprocess
import sys
import tempfile
import time


ROOT = Path(__file__).resolve().parents[1]
MANIFEST = ROOT / "scripts/pinned-android-sdk.json"
REPORT = ROOT / "build/reports/android-ci"
BOOT_TIMEOUT = 480
SUITE_TIMEOUT = 50 * 60


def check_packages(sdk, report, manifest):
    marker = sdk / ".pinned-android-sdk.json"
    if not marker.is_file() or marker.read_bytes() != manifest:
        raise RuntimeError(f"準備済み SDK のマーカーが固定版マニフェストと一致しません: {marker}")
    pins = json.loads(manifest)
    cmdline = sdk / "cmdline-tools" / pins["cmdline_tools_version"]
    image = sdk.joinpath(*pins["system_image_package"].split(";"))
    for package, filename, expected in (
        (cmdline, "cmdline-tools-revision.txt", pins["cmdline_tools_version"]),
        (image, "system-image-revision.txt", pins["system_image_revision"]),
    ):
        properties = package / "source.properties"
        revisions = re.findall(r"^Pkg\.Revision[ \t]*=([^\r\n]*)",
                               properties.read_text(encoding="utf-8"), re.MULTILINE)
        values = [revision.strip() for revision in revisions]
        (report / filename).write_text("".join(value + "\n" for value in values), encoding="utf-8")
        if values != [expected]:
            raise RuntimeError(f"固定パッケージのリビジョンが一致しません（期待値 {expected}）: {properties}")
    return pins


def claim_report(report, port):
    report.mkdir(parents=True, exist_ok=True)
    if any((report / evidence).exists() for evidence in ("emulator-version.txt", "api.txt")):
        raise RuntimeError(f"以前の実行記録があります。別のレポート出力先を指定してください: {report}")
    try:
        with (report / "emulator-serial.txt").open("x", encoding="utf-8") as record:
            record.write(f"emulator-{port}\n")
    except FileExistsError as exc:
        raise RuntimeError(f"以前の実行記録があります。別のレポート出力先を指定してください: {report}") from exc


def check_versions(emulator, adb, pins, report, env):
    for command, filename, pattern, expected in (
        ([emulator, "-no-window", "-noaudio", "-version"], "emulator-version.txt",
         r"Android emulator version (\S+) \(build_id (\d+)\)",
         (pins["emulator_version"], str(pins["emulator_build_id"]))),
        ([adb, "version"], "adb-version.txt", r"^Version (\d+\.\d+\.\d+)(?:-\S+)?$",
         (pins["platform_tools_version"],)),
    ):
        with (report / filename).open("w+", encoding="utf-8") as log:
            subprocess.run(command, env=env, stdout=log, stderr=subprocess.STDOUT,
                           check=True, timeout=20)
            log.seek(0)
            version = re.search(pattern, log.read(), re.MULTILINE)
        if version is None or version.groups() != expected:
            raise RuntimeError(f"固定ツールのバージョンが一致しません（期待値 {expected}）。{report / filename} を確認してください")


def bind_port(family, address, port):
    with socket.socket(family, socket.SOCK_STREAM) as server:
        server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        server.bind((address, port))
        return server.getsockname()[1]


def require_free_port(port):
    for family, address in ((socket.AF_INET, "127.0.0.1"), (socket.AF_INET6, "::1")):
        try:
            bind_port(family, address, port)
        except OSError as exc:
            if family == socket.AF_INET6 and exc.errno in (errno.EAFNOSUPPORT, errno.EADDRNOTAVAIL):
                continue
            raise RuntimeError(f"エミュレーターのポート {port} を使用できません: {exc}") from exc


def stop_process(process):
    if process.poll() is not None:
        return
    try:
        os.killpg(process.pid, signal.SIGTERM)
    except ProcessLookupError:
        return
    try:
        process.wait(timeout=5)
    except subprocess.TimeoutExpired:
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        process.wait()


def start_process(cleanup, command, env, stdout, stderr=subprocess.STDOUT):
    process = subprocess.Popen(command, cwd=ROOT, env=env, stdin=subprocess.DEVNULL,
                               stdout=stdout, stderr=stderr, start_new_session=True)
    cleanup.callback(stop_process, process)
    return process


def wait_for_adb_server(server, port):
    deadline = time.monotonic() + 10
    last_error = None
    while time.monotonic() < deadline and server.poll() is None:
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=1):
                return
        except OSError as error:
            last_error = error
            time.sleep(0.1)
    raise RuntimeError(f"専用 adb サーバー接続失敗: port={port}, 終了={server.poll()}, 最終接続エラー={last_error}。adb-server.log を確認してください")


def wait_for_boot(emulator, adb, env):
    deadline = time.monotonic() + BOOT_TIMEOUT
    command = [*adb, "shell", "getprop", "sys.boot_completed"]
    last = "未取得"
    while time.monotonic() < deadline:
        if emulator.poll() is not None:
            raise RuntimeError(f"起動中にエミュレーターが終了しました（終了コード {emulator.returncode}）")
        try:
            boot = subprocess.run(command, env=env, text=True, stdout=subprocess.PIPE,
                                  stderr=subprocess.STDOUT, timeout=5)
        except subprocess.TimeoutExpired:
            last = "getprop が 5 秒以内に応答しません"
        else:
            last = f"終了={boot.returncode}, 応答={boot.stdout.strip()!r}"
            if boot.returncode == 0 and boot.stdout.strip() == "1":
                return
        time.sleep(2)
    print(f"Android の起動待機が終了しました（{BOOT_TIMEOUT} 秒、sys.boot_completed の期待=1、最終観測={last}）", file=sys.stderr)
    raise subprocess.TimeoutExpired(command, BOOT_TIMEOUT)


def capture_final_log(adb, env, report):
    try:
        state = subprocess.run([*adb, "get-state"], env=env, capture_output=True, text=True, timeout=3)
        if state.returncode == 0 and state.stdout.strip() == "device":
            with (report / "logcat-final.txt").open("wb") as log:
                subprocess.run([*adb, "logcat", "-d", "-b", "all", "-v", "threadtime"],
                               env=env, stdout=log, timeout=8, check=True)
    except (OSError, subprocess.SubprocessError) as exc:
        print(f"終了時の logcat を取得できませんでした: {exc}", file=sys.stderr)


def check_guest(adb, env, report, expected_fingerprint):
    for prop, filename, expected in (
        ("ro.build.version.sdk", "api.txt", "30"),
        ("ro.build.fingerprint", "system-image-fingerprint.txt", expected_fingerprint),
    ):
        value = subprocess.check_output([*adb, "shell", "getprop", prop], env=env,
                                        text=True, timeout=20).strip()
        (report / filename).write_text(value + "\n", encoding="utf-8")
        if value != expected:
            raise RuntimeError(f"端末の {prop} が一致しません（期待値 {expected}、実測 {value}）")


def run(sdk, report, port, manifest, suites=(), callback=None):
    pins = check_packages(sdk, report, manifest)
    emulator = sdk / "emulator/emulator"
    adb = sdk / "platform-tools/adb"
    avdmanager = sdk / "cmdline-tools" / pins["cmdline_tools_version"] / "bin/avdmanager"
    serial = f"emulator-{port}"
    with ExitStack() as cleanup:
        home = Path(cleanup.enter_context(tempfile.TemporaryDirectory(prefix="skk-android-e2e-")))
        user_home = home / ".android"
        avd_home = user_home / "avd"
        avd_home.mkdir(parents=True)
        env = dict(os.environ, HOME=str(home), ANDROID_HOME=str(sdk), ANDROID_SDK_ROOT=str(sdk),
                   ANDROID_USER_HOME=str(user_home), ANDROID_AVD_HOME=str(avd_home),
                   ANDROID_EMULATOR_HOME=str(user_home), ANDROID_SERIAL=serial,
                   PATH=os.pathsep.join((str(adb.parent), os.environ.get("PATH", os.defpath))))
        for key in ("ANDROID_SDK_HOME", "ANDROID_ADB_SERVER_ADDRESS", "ADB_VENDOR_KEYS", "ADB_SERVER_SOCKET"):
            env.pop(key, None)

        check_versions(emulator, adb, pins, report, env)
        avd_dir = avd_home / "pr-ci.avd"
        with (report / "avdmanager.log").open("wb") as log:
            subprocess.run([avdmanager, "create", "avd", "--name", "pr-ci", "--path", avd_dir,
                            "--package", pins["system_image_package"], "--device", "pixel_2"],
                           env=env, stdout=log, stderr=subprocess.STDOUT, input=b"no\n",
                           check=True, timeout=120)
        config = avd_dir / "config.ini"
        lines = config.read_text(encoding="utf-8").splitlines()
        config.write_text("\n".join(line for line in lines
                                    if line.split("=", 1)[0].strip() != "hw.keyboard")
                          + "\nhw.keyboard=yes\n", encoding="utf-8")

        require_free_port(port)
        require_free_port(port + 1)
        adb_port = bind_port(socket.AF_INET, "127.0.0.1", 0)
        # 専用サーバーはエミュレーターの起動通知だけを受け取り、周辺の端末を探索しません。
        env.update(ANDROID_ADB_SERVER_PORT=str(adb_port),
                   ADB_LOCAL_TRANSPORT_MAX_PORT="5554", ADB_USB="0", ADB_MDNS="0")
        with (report / "adb-server.log").open("wb") as log:
            server = start_process(cleanup, [adb, "-P", str(adb_port), "server", "nodaemon"], env, log)
        wait_for_adb_server(server, adb_port)
        env["ADB_SERVER_SOCKET"] = f"tcp:127.0.0.1:{adb_port}"
        device = [adb, "-s", serial]
        with (report / "emulator.log").open("wb") as log:
            instance = start_process(
                cleanup, [emulator, "-avd", "pr-ci", "-port", str(port), "-accel", "on",
                          "-no-window", "-noaudio", "-no-boot-anim", "-gpu", "swiftshader_indirect",
                          "-no-snapshot", "-wipe-data", "-adb-path", adb], env, log)
        cleanup.callback(capture_final_log, device, env, report)
        wait_for_boot(instance, device, env)
        with ((report / "logcat.txt").open("wb") as log,
              (report / "logcat-stderr.txt").open("wb") as error):
            start_process(cleanup, [*device, "logcat", "-b", "all", "-v", "threadtime"],
                          env, log, error)
        check_guest(device, env, report, pins["system_image_fingerprint"])
        for filename, command in (
            ("input-devices.txt", ["dumpsys", "input"]),
            ("webview.txt", ["dumpsys", "webviewupdate"]),
            ("default-ime.txt", ["settings", "get", "secure", "default_input_method"]),
        ):
            with (report / filename).open("wb") as log:
                subprocess.run([*device, "shell", *command], env=env, stdout=log,
                               timeout=30, check=True)
        for command in (
            ["input", "keyevent", "KEYCODE_WAKEUP"],
            ["wm", "dismiss-keyguard"],
            *(["settings", "put", "global", setting, "0"] for setting in
              ("window_animation_scale", "transition_animation_scale", "animator_duration_scale")),
        ):
            subprocess.run([*device, "shell", *command], env=env, timeout=30, check=True)
        if callback is not None:
            return callback(device, env, report)
        command = [sys.executable, ROOT / "scripts/test-ci-emulator.py",
                   "--serial", serial, "--report-dir", report]
        for name in suites:
            command.extend(("--suite", name))
        suite = start_process(cleanup, command, env, None, None)
        code = suite.wait(timeout=SUITE_TIMEOUT)
        return 128 - code if code < 0 else code


def terminate(signum, _frame):
    signal.signal(signal.SIGINT, signal.SIG_IGN)
    signal.signal(signal.SIGTERM, signal.SIG_IGN)
    raise SystemExit(128 + signum)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sdk-root", type=Path, required=True, help="準備済みの固定 Android SDK")
    parser.add_argument("--report-dir", type=Path, default=REPORT, help="試験レポートの出力先")
    parser.add_argument("--port", type=int, default=5554, help="エミュレーターのコンソールポート")
    parser.add_argument("--suite", action="append", default=[],
                        help="指定したスイートを実行します（複数指定可）")
    args = parser.parse_args()
    if args.port < 5554 or args.port > 5584 or args.port % 2:
        parser.error("--port に 5554 から 5584 までの偶数を指定してください")
    report = args.report_dir.resolve()
    signal.signal(signal.SIGINT, terminate)
    signal.signal(signal.SIGTERM, terminate)
    try:
        claim_report(report, args.port)
        return run(args.sdk_root.resolve(), report, args.port, MANIFEST.read_bytes(), args.suite)
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as exc:
        print(f"端末試験を実行できませんでした: {exc}\nログ出力先: {report}", file=sys.stderr)
        return 124 if isinstance(exc, subprocess.TimeoutExpired) else 1


if __name__ == "__main__":
    sys.exit(main())
