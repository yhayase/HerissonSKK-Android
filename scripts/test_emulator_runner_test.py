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

spec = importlib.util.spec_from_file_location("emulator_runner", Path(__file__).with_name("test-emulator.py"))
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)


saf_spec = importlib.util.spec_from_file_location("saf_runner", Path(__file__).with_name("test-saf-dictionary-emulator.py"))
saf_runner = importlib.util.module_from_spec(saf_spec)
saf_spec.loader.exec_module(saf_runner)


class SafImeSetupTest(unittest.TestCase):
    def test_install_broadcast_precedes_selecting_a_previously_unknown_ime(self):
        ime = "se.haya.skk/.SkkInputMethodService"
        adb = mock.Mock(side_effect=["", "All broadcast queues are idle!", ime + "\n", "", "", ime + "\n"])
        with redirect_stdout(StringIO()):
            saf_runner.select_test_ime(adb, ime)
        self.assertEqual(adb.call_args_list, [
            mock.call("shell", "ime", "list", "-a", "-s"),
            mock.call("shell", "am", "wait-for-broadcast-idle", timeout=30),
            mock.call("shell", "ime", "list", "-a", "-s"),
            mock.call("shell", "ime", "enable", ime),
            mock.call("shell", "ime", "set", ime),
            mock.call("shell", "settings", "get", "secure", "default_input_method"),
        ])

    def test_missing_or_unselected_ime_stops_setup(self):
        ime = "se.haya.skk/.SkkInputMethodService"
        for responses in (["", "", ""], [ime, "", "", "com.example/.DefaultIme"]):
            with self.subTest(responses=responses), redirect_stdout(StringIO()):
                with self.assertRaises(RuntimeError):
                    saf_runner.select_test_ime(mock.Mock(side_effect=responses), ime)

    def test_registration_timeout_uses_adb_deadline_and_restores_ime_without_instrumentation(self):
        ime = "se.haya.skk/.SkkInputMethodService"
        previous = "com.example/.DefaultIme"
        wait_command = ["adb", "-s", "emulator-5584", "shell", "am", "wait-for-broadcast-idle"]

        def run(command, *, timeout, **_):
            if command == wait_command:
                raise subprocess.TimeoutExpired(command, timeout)
            if command[3:] == ["shell", "settings", "get", "secure", "default_input_method"]:
                return subprocess.CompletedProcess(command, 0, previous + "\n")
            return subprocess.CompletedProcess(command, 0, "")

        with mock.patch("sys.argv", ["test-saf-dictionary-emulator.py", "--serial", "emulator-5584"]), \
                mock.patch.object(saf_runner.subprocess, "run", side_effect=run) as adb, \
                mock.patch.object(saf_runner, "run_instrumentation") as instrument, redirect_stdout(StringIO()):
            with self.assertRaises(subprocess.TimeoutExpired) as failure:
                saf_runner.main()

        self.assertEqual(wait_command, failure.exception.cmd)
        self.assertEqual(30, failure.exception.timeout)
        instrument.assert_not_called()
        self.assertEqual([call.args[0][3:] for call in adb.call_args_list[-2:]], [
            ["shell", "ime", "set", previous],
            ["shell", "ime", "disable", ime],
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
        partial = b"status from stdout\r\npartial from stderr"
        with TemporaryDirectory() as directory, redirect_stdout(StringIO()), redirect_stderr(StringIO()) as stderr:
            path = Path(directory) / "instrumentation.txt"
            program = (
                "import os, time\n"
                "from pathlib import Path\n"
                "os.write(1, b'status from stdout\\r\\n')\n"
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

        def run(command, **_):
            arguments = tuple(command[3:])
            calls.append(arguments)
            if arguments == ("shell", "settings", "get", "secure", "default_input_method"):
                output = self.IME if previous is None else previous
            elif arguments == ("shell", "ime", "list", "-s"):
                output = "\n".join(enabled)
            elif arguments == ("shell", "ime", "list", "-a", "-s"):
                output = "\n".join([self.IME, self.FALLBACK])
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
        self.assertEqual(("shell", "ime", "set", self.IME), calls[-1])

    def test_instrumentation_failure_restores_previously_disabled_state(self):
        calls = self.run_until_failure([self.FALLBACK], "instrument", previous=self.FALLBACK)
        self.assertEqual(("shell", "ime", "set", self.FALLBACK), calls[-2])
        self.assertEqual(("shell", "ime", "disable", self.IME), calls[-1])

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
