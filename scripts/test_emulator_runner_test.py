"""接続試験のログ保存と合否・復元の判定を端末なしで検証します。"""
from contextlib import redirect_stdout, redirect_stderr
import importlib.util
from io import StringIO
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest import mock

import emulator_instrumentation
import emulator_state

spec = importlib.util.spec_from_file_location("emulator_runner", Path(__file__).with_name("test-emulator.py"))
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)


saf_spec = importlib.util.spec_from_file_location("saf_runner", Path(__file__).with_name("test-saf-dictionary-emulator.py"))
saf_runner = importlib.util.module_from_spec(saf_spec)
saf_spec.loader.exec_module(saf_runner)


class SafImeSetupTest(unittest.TestCase):
    def test_registration_enable_and_selection_can_be_published_late(self):
        ime = "se.haya.skk/.SkkInputMethodService"
        adb = mock.Mock(side_effect=["", ime, "", "", ime, "", "old", ime, ime, ime])
        with redirect_stdout(StringIO()), mock.patch.object(emulator_state.time, "sleep"):
            saf_runner.select_test_ime(adb, ime)
        self.assertEqual([call for call in adb.call_args_list if call.args[1] == "ime" and
                          call.args[2] in ("enable", "set")],
                         [mock.call("shell", "ime", "enable", ime), mock.call("shell", "ime", "set", ime)])
        self.assertEqual(adb.call_args_list[-2:], [
            mock.call("shell", "settings", "get", "secure", "default_input_method", timeout=mock.ANY),
            mock.call("shell", "ime", "list", "-s", timeout=mock.ANY),
        ])

    def test_missing_registration_reports_last_observation_and_does_not_select(self):
        adb = mock.Mock(return_value="other-ime")
        with mock.patch.object(emulator_state.time, "monotonic", side_effect=[0, 0, 16, 16]):
            with self.assertRaisesRegex(RuntimeError, "IME の登録.*期待=target.*other-ime"):
                saf_runner.select_test_ime(adb, "target")
        adb.assert_called_once_with("shell", "ime", "list", "-a", "-s", timeout=15)

    def test_slow_queries_share_the_deadline_even_if_the_expected_value_arrives(self):
        adb = mock.Mock(side_effect=["target", "target"])
        with mock.patch.object(emulator_state.time, "monotonic", side_effect=[0, 1, 13, 16, 16]):
            with self.assertRaisesRegex(RuntimeError, "IME の選択と有効化.*最終観測=.*target"):
                emulator_state.wait_for_ime_state(adb, "target", "target", True)
        self.assertEqual([call.kwargs["timeout"] for call in adb.call_args_list], [14, 2])

    def test_registration_failure_restores_original_settings_before_exit(self):
        ime = "se.haya.skk/.SkkInputMethodService"
        previous = "com.example/.DefaultIme"
        def run(command, **_):
            selected = command[3:] == ["shell", "settings", "get", "secure", "default_input_method"]
            return subprocess.CompletedProcess(command, 0, previous if selected else "")

        with mock.patch("sys.argv", ["test-saf-dictionary-emulator.py", "--serial", "emulator-5584"]), \
                mock.patch.object(saf_runner.subprocess, "run", side_effect=run) as adb, \
                mock.patch.object(saf_runner, "select_test_ime", side_effect=RuntimeError("登録待機失敗")), \
                mock.patch.object(saf_runner, "run_instrumentation") as instrument, redirect_stdout(StringIO()):
            with self.assertRaisesRegex(RuntimeError, "登録待機失敗"):
                saf_runner.main()
        instrument.assert_not_called()
        self.assertEqual([call.args[0][3:] for call in adb.call_args_list[-4:]], [
            ["shell", "ime", "set", previous], ["shell", "ime", "disable", ime],
            ["shell", "settings", "get", "secure", "default_input_method"], ["shell", "ime", "list", "-s"],
        ])


def report(codes, count, final=True):
    lines = [f"INSTRUMENTATION_STATUS_CODE: {code}" for code in codes]
    lines.append(f"OK ({count} tests)")
    if final:
        lines.append("INSTRUMENTATION_CODE: -1")
    return "\n".join(lines) + "\n"


class InstrumentationResultTest(unittest.TestCase):
    def test_all_completed_cases_pass(self):
        self.assertTrue(runner.instrumentation_succeeded(report([1, 0, 1, 0, 1, 0], 3)))

    def test_assumption_skip_is_not_success_despite_ok_summary(self):
        self.assertFalse(runner.instrumentation_succeeded(report([1, -4, 1, 0], 2)))

    def test_ignored_failed_or_error_case_is_not_success(self):
        for code in (-3, -2, -1):
            with self.subTest(code=code):
                self.assertFalse(runner.instrumentation_succeeded(report([1, code], 1)))

    def test_incomplete_run_is_not_success(self):
        self.assertFalse(runner.instrumentation_succeeded(report([1, 0, 1], 1)))
        self.assertFalse(runner.instrumentation_succeeded(report([1, 0], 1, final=False)))

    def test_empty_or_mismatched_summary_is_not_success(self):
        for value in ("", report([], 0), report([1, 0], 2)):
            with self.subTest(value=value):
                self.assertFalse(runner.instrumentation_succeeded(value))


class InstrumentationLogTest(unittest.TestCase):
    TARGET = "se.haya.skk.testeditor.RegistrationModalTest#testMethod"
    RUNNER = "se.haya.skk.testeditor.test/androidx.test.runner.AndroidJUnitRunner"

    def run_with_child(self, program, raw_log, *, timeout=10):
        run = subprocess.run

        def run_child(command, **kwargs):
            if command[3:] == ["exec-out", "screencap", "-p"]:
                return subprocess.CompletedProcess(command, 0, b"screenshot")
            if command[3:] == ["shell", "dumpsys", "window", "windows"]:
                return subprocess.CompletedProcess(command, 0, b"windows")
            self.assertEqual(["adb", "-s", "emulator-5584", "shell", "am", "instrument", "-w", "-r",
                              "-e", "class", self.TARGET, self.RUNNER], command)
            return run([sys.executable, "-c", program], **kwargs)

        with mock.patch.dict("os.environ", SKK_CI_INSTRUMENTATION_LOG=str(raw_log)), \
                mock.patch.object(subprocess, "run", side_effect=run_child):
            return emulator_instrumentation.run_instrumentation(
                "emulator-5584", self.TARGET, self.RUNNER, timeout=timeout,
            )

    def test_raw_log_keeps_bytes_and_report_uses_universal_newlines(self):
        result = report([1, 0], 1)
        raw_result = result.replace("\n", "\r\n").encode()
        with TemporaryDirectory() as directory, redirect_stdout(StringIO()):
            path = Path(directory) / "instrumentation.txt"
            self.assertEqual(result, self.run_with_child(f"import os; os.write(1, {raw_result!r})", path))
            self.assertEqual(raw_result, path.read_bytes())
            self.assertFalse(path.with_suffix(".failure.png").exists())

    def test_instrumentation_timeout_keeps_partial_output_written_while_running(self):
        partial = b"INSTRUMENTATION_STATUS: test=delayedTest\r\npartial from stderr"
        with TemporaryDirectory() as directory, redirect_stdout(StringIO()), redirect_stderr(StringIO()) as stderr:
            path = Path(directory) / "instrumentation.txt"
            program = (
                "import os, time\n"
                "from pathlib import Path\n"
                "os.write(1, b'INSTRUMENTATION_STATUS: test=delayedTest\\r\\n')\n"
                "os.write(2, b'partial from stderr')\n"
                f"assert Path(os.environ['SKK_CI_INSTRUMENTATION_LOG']).read_bytes() == {partial!r}\n"
                "time.sleep(10)\n"
            )
            with self.assertRaises(SystemExit) as error:
                self.run_with_child(program, path, timeout=1)
            self.assertEqual(124, error.exception.code)
            self.assertEqual(partial, path.read_bytes())
            self.assertEqual(b"screenshot", path.with_suffix(".failure.png").read_bytes())
            self.assertEqual(b"windows", path.with_suffix(".failure-windows.txt").read_bytes())
            self.assertIn("タイムアウト", stderr.getvalue())
            self.assertIn(self.TARGET, stderr.getvalue())
            self.assertIn("最後に報告された試験: delayedTest", stderr.getvalue())

    def test_adb_nonzero_exit_is_failure_even_with_passing_report(self):
        raw_result = report([1, 0], 1).encode()
        with TemporaryDirectory() as directory, redirect_stdout(StringIO()):
            path = Path(directory) / "instrumentation.txt"
            with self.assertRaises(subprocess.CalledProcessError) as error:
                self.run_with_child(f"import os; os.write(1, {raw_result!r}); raise SystemExit(7)", path)
            self.assertEqual(7, error.exception.returncode)
            self.assertEqual(raw_result, path.read_bytes())


class ReinstallLifecycleTest(unittest.TestCase):
    IME = "se.haya.skk/.SkkInputMethodService"
    FALLBACK = "com.example/.Keyboard"

    def run_until_failure(self, enabled, failure, previous=None):
        calls = []
        selected = self.IME if previous is None else previous
        enabled = set(enabled)

        def run(command, **_):
            nonlocal selected
            arguments = tuple(command[3:])
            calls.append(arguments)
            if arguments == ("shell", "settings", "get", "secure", "default_input_method"):
                output = selected
            elif arguments == ("shell", "ime", "list", "-s"):
                output = "\n".join(enabled)
            elif arguments == ("shell", "ime", "list", "-a", "-s"):
                output = "\n".join([self.IME, self.FALLBACK])
            elif arguments[:3] == ("shell", "ime", "enable"):
                enabled.add(arguments[3])
                output = ""
            elif arguments[:3] == ("shell", "ime", "disable"):
                enabled.discard(arguments[3])
                output = ""
            elif arguments[:3] == ("shell", "ime", "set"):
                selected = arguments[3]
                output = ""
            elif arguments[0] == failure or arguments[:3] == ("shell", "am", failure):
                raise subprocess.CalledProcessError(1, command)
            else:
                output = ""
            return subprocess.CompletedProcess(command, 0, output)

        with mock.patch("sys.argv", ["test-emulator.py", "--serial", "emulator-5584"]), \
                mock.patch.object(runner.subprocess, "run", side_effect=run), \
                mock.patch("builtins.print"):
            with self.assertRaises((subprocess.CalledProcessError, SystemExit)):
                runner.main()
        return calls

    def test_switches_before_install_and_restores_selection_when_install_fails(self):
        calls = self.run_until_failure([self.IME, self.FALLBACK], "install")
        switch = calls.index(("shell", "ime", "set", self.FALLBACK))
        install = next(index for index, value in enumerate(calls) if value[0] == "install")
        self.assertLess(switch, install)
        self.assertEqual(("shell", "ime", "set", self.IME), calls[-3])

    def test_instrumentation_failure_restores_previously_disabled_state(self):
        calls = self.run_until_failure([self.FALLBACK], "instrument", previous=self.FALLBACK)
        self.assertEqual(("shell", "ime", "set", self.FALLBACK), calls[-4])
        self.assertEqual(("shell", "ime", "disable", self.IME), calls[-3])

    def test_missing_original_selection_stops_before_mutation(self):
        for previous in ("", "null"):
            with self.subTest(previous=previous):
                calls = self.run_until_failure([self.IME, self.FALLBACK], "install", previous=previous)
                self.assertEqual([("shell", "settings", "get", "secure", "default_input_method")], calls)

    def test_missing_fallback_stops_before_mutation(self):
        calls = self.run_until_failure([self.IME], "install")
        self.assertEqual(2, len(calls))


if __name__ == "__main__":
    unittest.main()
