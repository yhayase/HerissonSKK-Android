"""固定ツールと端末の照合、および失敗時の後始末を検証します。"""
import importlib.util
import json
import os
from pathlib import Path
import tempfile
import time
import unittest
from unittest.mock import patch


spec = importlib.util.spec_from_file_location(
    "pinned_android_e2e", Path(__file__).with_name("run-pinned-android-e2e.py"))
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)

PINS = {
    "emulator_version": "37.3.10.0",
    "emulator_build_id": 16970787,
    "platform_tools_version": "37.0.3",
    "cmdline_tools_version": "12.0",
    "system_image_package": "system-images;android-30;google_apis;x86_64",
    "system_image_revision": "16",
    "system_image_fingerprint": "expected-fingerprint",
}
MANIFEST = json.dumps(PINS).encode()
EMULATOR_VERSION = "Android emulator version 37.3.10.0 (build_id 16970787) (CL:N/A)"


def executable(path, source):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("#!/bin/sh\nset -eu\n" + source + "\n", encoding="utf-8")
    path.chmod(0o755)


def prepared_sdk(sdk, cmdline_revision="12.0", image_revision="16"):
    for package, revision in (
        ("cmdline-tools/12.0", cmdline_revision),
        ("system-images/android-30/google_apis/x86_64", image_revision),
    ):
        directory = sdk / package
        directory.mkdir(parents=True)
        (directory / "source.properties").write_text(f"Pkg.Revision={revision}\n")
    (sdk / ".pinned-android-sdk.json").write_bytes(MANIFEST)


class PinnedAndroidE2eTest(unittest.TestCase):
    def test_rejects_wrong_package_revision_before_creating_avd(self):
        for cmdline, image, report_name, observed in (
            ("11.0", "16", "cmdline-tools-revision.txt", "11.0"),
            ("12.0", "15", "system-image-revision.txt", "15"),
        ):
            with self.subTest(report=report_name), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                sdk = root / "sdk"
                prepared_sdk(sdk, cmdline_revision=cmdline, image_revision=image)
                report = root / "report"
                report.mkdir()
                with self.assertRaisesRegex(RuntimeError, "source.properties"):
                    runner.run(sdk, report, 5554, MANIFEST)
                self.assertEqual((report / report_name).read_text(), observed + "\n")
                self.assertFalse((report / "avdmanager.log").exists())

    def test_rejects_mismatched_sdk_marker_before_reading_packages(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            sdk = root / "sdk"
            prepared_sdk(sdk)
            (sdk / ".pinned-android-sdk.json").write_bytes(b"{}")
            report = root / "report"
            report.mkdir()
            with self.assertRaisesRegex(RuntimeError, "\\.pinned-android-sdk\\.json"):
                runner.run(sdk, report, 5554, MANIFEST)
            self.assertEqual(list(report.iterdir()), [])

    def test_existing_ci_and_console_files_are_preserved_but_run_cannot_be_reused(self):
        with tempfile.TemporaryDirectory() as directory:
            report = Path(directory)
            outer_record = report / "tested-sha.txt"
            outer_record.write_text("commit\n")
            runner.claim_report(report, 5554)
            with self.assertRaises(RuntimeError):
                runner.claim_report(report, 5556)
            self.assertEqual((report / "emulator-serial.txt").read_text(), "emulator-5554\n")
            self.assertEqual(outer_record.read_text(), "commit\n")

    def test_rejects_reports_from_direct_suite_runner(self):
        with tempfile.TemporaryDirectory() as directory:
            report = Path(directory)
            (report / "api.txt").write_text("30\n")
            previous = report / "physical-unicode.json"
            previous.write_text('{"status": "passed"}\n')
            with self.assertRaisesRegex(RuntimeError, "以前の実行記録"):
                runner.claim_report(report, 5554)
            self.assertEqual(json.loads(previous.read_text())["status"], "passed")
            self.assertFalse((report / "emulator-serial.txt").exists())

    def test_rejects_sdk_adb_version_even_when_path_has_matching_version(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            sdk = root / "sdk"
            prepared_sdk(sdk)
            report = root / "report"
            report.mkdir()
            executable(sdk / "emulator/emulator", f"""
test "$#" -eq 3
test "$1" = "-no-window"
test "$2" = "-noaudio"
test "$3" = "-version"
echo '{EMULATOR_VERSION}'
""")
            executable(sdk / "platform-tools/adb", "echo 'Version 37.0.2-old'")
            fallback = root / "path"
            executable(fallback / "adb", "echo 'Version 37.0.3-correct'")

            with patch.dict(os.environ, PATH=str(fallback)):
                with self.assertRaisesRegex(RuntimeError, "adb-version.txt"):
                    runner.run(sdk, report, 5554, MANIFEST)
            self.assertEqual((report / "emulator-version.txt").read_text(), EMULATOR_VERSION + "\n")
            self.assertEqual((report / "adb-version.txt").read_text(), "Version 37.0.2-old\n")
            self.assertFalse((report / "avdmanager.log").exists())

    def test_fingerprint_mismatch_preserves_logs_and_removes_owned_processes(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            sdk = root / "sdk"
            prepared_sdk(sdk)
            report = root / "report"
            report.mkdir()
            executable(sdk / "emulator/emulator", f"""
if [ "$*" = "-no-window -noaudio -version" ]; then echo '{EMULATOR_VERSION}'; exit; fi
echo "$$"
echo "$ANDROID_AVD_HOME"
grep -Fx 'hw.keyboard=yes' "$ANDROID_AVD_HOME/pr-ci.avd/config.ini"
touch "$ANDROID_AVD_HOME/emulator-started"
exec sleep 300
""")
            executable(sdk / "cmdline-tools/12.0/bin/avdmanager", """
mkdir "$6"
printf 'hw.keyboard = no\nhw.ramSize=1024\n' > "$6/config.ini"
""")
            executable(sdk / "platform-tools/adb", """
case "$1" in
    version) echo 'Version 37.0.3-test'; exit ;;
    -P) test -z "${ADB_SERVER_SOCKET-}"; echo "$$"; exec sleep 300 ;;
esac
test "$ADB_SERVER_SOCKET" = 'tcp:127.0.0.1:43123'
test "$1 $2" = '-s emulator-5564'
case "$3 ${4-} ${5-}" in
    'shell getprop sys.boot_completed') test -e "$ANDROID_AVD_HOME/emulator-started"; echo 1 ;;
    'shell getprop ro.build.version.sdk') echo 30 ;;
    'shell getprop ro.build.fingerprint') echo 'actual-fingerprint' ;;
    'get-state  ') echo device ;;
    'logcat -d -b') echo 'final device log' ;;
    'logcat -b all') exec sleep 300 ;;
    *) exit 1 ;;
esac
""")

            def wait_for_server(*_args):
                deadline = time.monotonic() + 2
                while not (report / "adb-server.log").read_text():
                    if time.monotonic() >= deadline:
                        self.fail("専用 adb サーバーが起動しませんでした")
                    time.sleep(0.01)

            with (patch.object(runner, "require_free_port"),
                  patch.object(runner, "bind_port", return_value=43123),
                  patch.object(runner, "wait_for_adb_server", side_effect=wait_for_server)):
                with self.assertRaisesRegex(RuntimeError, "actual-fingerprint"):
                    runner.run(sdk, report, 5564, MANIFEST)

            self.assertEqual((report / "logcat-final.txt").read_text(), "final device log\n")
            self.assertEqual((report / "api.txt").read_text(), "30\n")
            self.assertEqual((report / "system-image-fingerprint.txt").read_text(), "actual-fingerprint\n")
            emulator_pid, avd_home, keyboard = (report / "emulator.log").read_text().splitlines()
            self.assertEqual(keyboard, "hw.keyboard=yes")
            self.assertFalse(Path(avd_home).exists())
            for pid in (emulator_pid, (report / "adb-server.log").read_text()):
                with self.assertRaises(ProcessLookupError):
                    os.kill(int(pid), 0)
