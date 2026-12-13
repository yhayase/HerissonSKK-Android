"""端末試験の終了状態と中断前の出力が記録されることを検証します。"""
from contextlib import redirect_stdout
import importlib.util
from io import StringIO
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch


spec = importlib.util.spec_from_file_location("ci_emulator", Path(__file__).with_name("test-ci-emulator.py"))
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)


class CiSuiteTest(unittest.TestCase):
    def test_customization_settings_runs_in_the_app_instrumentation_suite(self):
        suites = {name: (script, args) for name, script, args in runner.suites()}
        self.assertEqual(suites["CustomizationSettingsUiTest"], ("test-customization-emulator.py",
                         ["--test-class", "se.haya.skk.CustomizationSettingsUiTest"]))
        self.assertEqual(suites["CandidateDisplayE2eTest"], ("test-customization-emulator.py",
                         ["--test-class", "se.haya.skk.testeditor.CandidateDisplayE2eTest"]))
        self.assertEqual(suites["narrow-display"], ("test-display-emulator.py", ["--font-scale", "1.3"]))

    def test_report_dir_keeps_api_and_suite_records_together(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            script = root / "scripts" / "fake-suite.py"
            script.parent.mkdir()
            script.write_text("print('suite output')\n")
            report = root / "chosen-report"
            with (patch.object(runner, "ROOT", root),
                  patch.object(runner, "suites", return_value=[("fake", script.name, [])]),
                  patch.object(runner.signal, "signal"),
                  patch.object(runner.subprocess, "check_output", return_value="30\n") as adb,
                  patch.object(sys, "argv", ["test-ci-emulator.py", "--serial", "emulator-5564",
                                             "--report-dir", str(report)])):
                self.assertEqual(runner.main(), 0)
            self.assertEqual(adb.call_args.args[0],
                             ["adb", "-s", "emulator-5564", "shell", "getprop", "ro.build.version.sdk"])
            self.assertEqual((report / "api.txt").read_text(), "30\n")
            self.assertEqual((report / "fake.log").read_text(), "suite output\n")
            self.assertEqual(json.loads((report / "fake.json").read_text())["status"], "passed")

    def test_selected_suites_run_in_normal_order(self):
        available = [(name, f"{name}.py", []) for name in ("first", "skipped", "last")]
        with (
            tempfile.TemporaryDirectory() as directory,
            patch.object(runner, "suites", return_value=available),
            patch.object(runner.signal, "signal"),
            patch.object(runner.subprocess, "check_output", return_value="30\n"),
            patch.object(runner, "run_suite", return_value=0) as run_suite,
            patch.object(sys, "argv", ["test-ci-emulator.py", "--serial", "emulator-5554",
                                       "--report-dir", directory, "--suite", "last", "--suite", "first"]),
        ):
            self.assertEqual(runner.main(), 0)
        self.assertEqual([call.args[1] for call in run_suite.call_args_list], ["first", "last"])

    def test_dictionary_notice_requires_the_current_save_failure(self):
        saved_failure = "INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: 辞書管理の保存後に設定画面へ戻りません\n"
        unrelated_failure = "INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: 辞書の内容が異なります\n"
        observed_failure = "java.lang.AssertionError: 辞書管理の保存（期待=前面の設定一覧「設定」、最終観測=辞書管理）"
        for log, notice in ((saved_failure, True), (observed_failure, True), (unrelated_failure, False), (None, False)):
            with self.subTest(log=log), tempfile.TemporaryDirectory() as directory, redirect_stdout(StringIO()) as output:
                report = Path(directory)
                (report / "saf-dictionary.instrumentation.txt").write_text(saved_failure)
                command = "raise SystemExit(1)"
                if log is not None:
                    command = ("import os; from pathlib import Path; "
                               f"Path(os.environ['SKK_CI_INSTRUMENTATION_LOG']).write_text({log!r}); " + command)
                result = runner.run_suite(report, "saf-dictionary", [sys.executable, "-c", command], timeout=5)
                self.assertEqual(result, 1)
                self.assertEqual("/pull/20" in output.getvalue(), notice)
                self.assertEqual("/issues/19" in output.getvalue(), notice)

    def test_sigterm_stops_active_suite_and_preserves_record(self):
        child = ("import os, time; from pathlib import Path; print('runner output'); "
                 "record = Path(os.environ['SKK_CI_INSTRUMENTATION_LOG']); "
                 "pending = record.with_suffix('.tmp'); pending.write_text(str(os.getpid())); "
                 "pending.replace(record); "
                 "time.sleep(15)")
        parent = """
import runpy, signal, sys
from pathlib import Path

runner = runpy.run_path(sys.argv[1])
signal.signal(signal.SIGTERM, runner["terminate"])
runner["run_suite"](Path(sys.argv[2]), "active", [sys.executable, "-c", sys.argv[3]], 20)
"""
        with tempfile.TemporaryDirectory() as directory:
            report = Path(directory)
            pid_file = report / "active.instrumentation.txt"
            command = [sys.executable, "-c", parent, spec.origin, directory, child]
            with subprocess.Popen(command, stdout=subprocess.DEVNULL) as process:
                deadline = time.monotonic() + 5
                while not pid_file.exists() and time.monotonic() < deadline and process.poll() is None:
                    time.sleep(0.01)
                try:
                    self.assertTrue(pid_file.exists(), f"子スイートが PID を記録しませんでした: 終了={process.poll()}")
                finally:
                    process.terminate()
                self.assertEqual(process.wait(timeout=5), 143)
            self.assertEqual((report / "active.log").read_text(), "runner output\n")
            self.assertEqual(json.loads((report / "active.json").read_text())["status"], "interrupted")
            with self.assertRaises(ProcessLookupError):
                os.kill(int(pid_file.read_text()), 0)

    def test_status_and_partial_output(self):
        for label, command, timeout, expected_status, code in (
            ("success", "pass", 5, "passed", 0),
            ("error", "raise SystemExit(7)", 5, "failed", 7),
            ("inner-timeout", "raise SystemExit(124)", 5, "timed_out", 124),
            ("timeout", "import time; time.sleep(30)", 1, "timed_out", 124),
        ):
            with self.subTest(label=label), tempfile.TemporaryDirectory() as directory:
                report = Path(directory)
                start = ("import os; from pathlib import Path; print('runner output'); "
                         "Path(os.environ['SKK_CI_INSTRUMENTATION_LOG']).write_text('test started'); ")
                result = runner.run_suite(report, label, [sys.executable, "-c", start + command], timeout)
                self.assertEqual(result, code)
                self.assertEqual(json.loads((report / f"{label}.json").read_text())["status"], expected_status)
                self.assertEqual((report / f"{label}.log").read_text(), "runner output\n")
                self.assertEqual((report / f"{label}.instrumentation.txt").read_text(), "test started")
