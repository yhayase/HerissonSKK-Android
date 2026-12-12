import importlib.util
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest import mock

spec = importlib.util.spec_from_file_location("display_runner", Path(__file__).with_name("test-display-emulator.py"))
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)


class DisplayRecoveryTest(unittest.TestCase):
    def test_child_timeout_is_returned_after_display_restoration(self):
        for physical_width in (240, 320):
            with self.subTest(physical_width=physical_width):
                self.check_child_timeout(physical_width)

    def check_child_timeout(self, physical_width):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "scripts" / "test-display-emulator.py"
            raw_log = root / "instrumentation.txt"
            size = f"Physical size: {physical_width}x640"
            applied = size if physical_width == 240 else size + "\nOverride size: 240x640"
            previous = {
                ("getprop", "ro.kernel.qemu"): "1",
                ("getprop", "ro.build.version.sdk"): "30",
                ("wm", "size"): size,
                ("wm", "density"): "Physical density: 160",
                ("settings", "get", "system", "font_scale"): "null",
            }
            observed = dict(previous)
            children = []

            def run(command, **kwargs):
                if command[0] == sys.executable:
                    children.append(command[5:])
                    self.assertEqual(applied, observed[("wm", "size")])
                    self.assertEqual("1.3", observed[("settings", "get", "system", "font_scale")])
                    log = raw_log.with_name("instrumentation.settings.txt") if len(children) == 1 else raw_log
                    self.assertEqual(str(log), kwargs["env"]["SKK_CI_INSTRUMENTATION_LOG"])
                    code = 0 if len(children) == 1 else 124
                    return subprocess.CompletedProcess(command, code, f"instrumentation exit={code}\n")
                arguments = tuple(command[4:])
                if arguments == ("wm", "size", "240x640"):
                    observed[("wm", "size")] = applied
                elif arguments == ("wm", "size", "reset"):
                    observed[("wm", "size")] = size
                elif arguments == ("settings", "put", "system", "font_scale", "1.3"):
                    observed[("settings", "get", "system", "font_scale")] = "1.3"
                elif arguments == ("settings", "delete", "system", "font_scale"):
                    observed[("settings", "get", "system", "font_scale")] = "null"
                return subprocess.CompletedProcess(command, 0, observed.get(arguments, ""))

            with mock.patch.object(sys, "argv", [str(source), "--serial", "emulator-5558", "--font-scale", "1.3"]), \
                    mock.patch.object(runner, "__file__", str(source)), \
                    mock.patch.dict("os.environ", SKK_CI_INSTRUMENTATION_LOG=str(raw_log)), \
                    mock.patch.object(subprocess, "run", side_effect=run), \
                    mock.patch.object(runner.time, "sleep"), \
                    mock.patch("builtins.print"):
                with self.assertRaises(SystemExit) as error:
                    runner.main()
            self.assertEqual(124, error.exception.code)
            self.assertEqual(previous, observed)
            self.assertEqual([
                ["se.haya.skk.CustomizationSettingsUiTest", "--test-method", "keyboardOnlyCandidateLabelsSaveDiscardAndReset"],
                ["se.haya.skk.testeditor.CandidateDisplayE2eTest"],
            ], children)

    def test_previous_values_may_appear_after_the_restore_commands_return(self):
        sizes = iter(["Physical size: 320x640\nOverride size: 240x640", "Physical size: 320x640"])
        fonts = iter(["1.3", "1.25", "1.25", "1.25"])
        def adb(*args, **_):
            if args == ("wm", "size"):
                return next(sizes)
            if args == ("settings", "get", "system", "font_scale"):
                return next(fonts)
            return ""

        with mock.patch.object(runner.time, "sleep"):
            self.assertEqual([], runner.restore_display(adb, None, "1.25"))

    def test_physical_and_override_values_are_distinct(self):
        self.assertEqual(((320, 640), None), runner.parse_size("Physical size: 320x640"))
        self.assertEqual(((320, 640), (240, 640)), runner.parse_size("Physical size: 320x640\nOverride size: 240x640"))
        self.assertEqual(160, runner.parse_density("Physical density: 160"))
        self.assertEqual(240, runner.parse_density("Physical density: 160\nOverride density: 240"))

    def test_unknown_or_zero_screen_values_fail_closed(self):
        for value in ("permission denied", "Physical size: 0x640"):
            with self.assertRaises(RuntimeError):
                runner.parse_size(value)
        with self.assertRaises(RuntimeError):
            runner.parse_density("Physical density: 0")

    def test_restore_failure_does_not_skip_font_restore(self):
        calls = []
        def adb(*args, **_):
            calls.append(args)
            if args == ("wm", "size", "reset"):
                raise RuntimeError("injected size failure")
            if args == ("wm", "size"):
                return "Physical size: 320x640\nOverride size: 240x640"
            if args == ("settings", "get", "system", "font_scale"):
                return "null"
            return ""
        failures = runner.restore_display(adb, None, "null")
        self.assertIn(("settings", "delete", "system", "font_scale"), calls)
        self.assertEqual(2, len(failures))

    def test_preexisting_override_is_restored_exactly(self):
        calls = []
        def adb(*args, **_):
            calls.append(args)
            if args == ("wm", "size"):
                return "Physical size: 320x640\nOverride size: 300x700"
            if args == ("settings", "get", "system", "font_scale"):
                return "1.25"
            return ""
        self.assertEqual([], runner.restore_display(adb, (300, 700), "1.25"))
        self.assertIn(("wm", "size", "300x700"), calls)
        self.assertIn(("settings", "put", "system", "font_scale", "1.25"), calls)

    def test_default_reinserted_during_configuration_change_is_removed(self):
        reads = iter(["1.0", "null", "null", "null"])
        deletes = []
        def adb(*args, **_):
            if args == ("wm", "size"):
                return "Physical size: 320x640"
            if args == ("settings", "get", "system", "font_scale"):
                return next(reads)
            if args == ("settings", "delete", "system", "font_scale"):
                deletes.append(args)
            return ""
        self.assertEqual([], runner.restore_display(adb, None, "null"))
        self.assertEqual(2, len(deletes))


if __name__ == "__main__":
    unittest.main()
