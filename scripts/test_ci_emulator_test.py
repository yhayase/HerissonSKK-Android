"""端末試験の終了状態と中断前の出力が記録されることを検証します。"""
from contextlib import redirect_stdout
import importlib.util
import io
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

    def test_saf_settings_timeout_notice(self):
        assertion = "java.lang.AssertionError: 辞書管理の保存後に設定画面へ戻りません"
        details = "\r\n端末から収集した設定画面の詳細\r\n"
        direct = f"INSTRUMENTATION_STATUS: stack={assertion}{details}"
        nested = (
            "INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: 辞書状態の復元に失敗しました。\r\n"
            f"Caused by: {assertion}{details}"
        )
        suppressed = (
            "INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: 辞書の変換に失敗しました。\r\n"
            "\tSuppressed: java.lang.AssertionError: 辞書状態の復元に失敗しました。\r\n"
            f"\tCaused by: {assertion}{details}"
        )
        pull_url = "https://github.com/yhayase/HerissonSKK-Android/pull/20"
        issue_url = "https://github.com/yhayase/HerissonSKK-Android/issues/19"
        for label, name, current_log, stale_log, code, notice in (
            ("direct timeout", "saf-dictionary", direct, None, 7, True),
            ("nested timeout", "saf-dictionary", nested, None, 7, True),
            ("suppressed restore failure", "saf-dictionary", suppressed, None, 7, True),
            ("different failure", "saf-dictionary", direct.replace("戻りません", "戻りました"), None, 7, False),
            ("longer message", "saf-dictionary", direct.replace("戻りません", "戻りませんでした"), None, 7, False),
            ("unexpected prefix", "saf-dictionary", f"端末出力 {assertion}{details}", None, 7, False),
            ("missing log", "saf-dictionary", None, None, 7, False),
            ("stale log", "saf-dictionary", None, direct, 7, False),
            ("different suite", "dictionary-settings", direct, None, 7, False),
            ("success", "saf-dictionary", direct, None, 0, False),
        ):
            with self.subTest(label=label), tempfile.TemporaryDirectory() as directory:
                report = Path(directory)
                instrumentation = report / f"{name}.instrumentation.txt"
                if stale_log is not None:
                    instrumentation.write_bytes(stale_log.encode("utf-8"))
                command = f"raise SystemExit({code})"
                if current_log is not None:
                    command = (
                        "import os; from pathlib import Path; "
                        "Path(os.environ['SKK_CI_INSTRUMENTATION_LOG']).write_bytes("
                        f"{current_log.encode('utf-8')!r}); {command}"
                    )
                with redirect_stdout(io.StringIO()) as console:
                    result = runner.run_suite(report, name, [sys.executable, "-c", command], timeout=5)
                self.assertEqual(result, code)
                output = console.getvalue()
                self.assertEqual("辞書管理の保存後、設定画面に戻るまでの待機がタイムアウトしました。" in output, notice)
                self.assertEqual(pull_url in output, notice)
                self.assertEqual(issue_url in output, notice)
                self.assertNotIn("端末から収集した設定画面の詳細", output)
                if current_log is not None:
                    self.assertEqual(instrumentation.read_bytes(), current_log.encode("utf-8"))
