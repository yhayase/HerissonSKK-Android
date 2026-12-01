"""端末試験の終了状態と中断前の出力が記録されることを検証します。"""
import importlib.util
import json
from pathlib import Path
import sys
import tempfile
import unittest


spec = importlib.util.spec_from_file_location("ci_emulator", Path(__file__).with_name("test-ci-emulator.py"))
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)


class CiSuiteTest(unittest.TestCase):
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
