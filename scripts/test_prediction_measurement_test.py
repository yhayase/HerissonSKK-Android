import unittest
import importlib.util
import hashlib
import argparse
import subprocess
import tarfile
from tempfile import TemporaryDirectory
from contextlib import redirect_stdout
from io import StringIO
from unittest import mock
import sys
from pathlib import Path
sys.path.insert(0, str(Path(__file__).parent / "prediction"))
from parse_measurement import parse
import emulator_state
spec = importlib.util.spec_from_file_location("measurement_runner", Path(__file__).parent / "prediction/run_measurement.py")
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)


class ParseMeasurementTest(unittest.TestCase):
    def fixture(self):
        trial = 'qwerty-extended-warm-80'
        def row(kind, t, fields):
            return f'I/SKKP    ( 123): {kind} trial={trial} pid=42 time_ms={t} {fields}'
        lines = [row('VOCAB', 9, 'start_ms=8 cpu_ns=100 completed=true'),
                 row('BEGIN', 10, 'start_ms=10 keys=75 vocabulary_ready=true outstanding_tasks=0')]
        lines += [row('KEY', 10+i, f'index={i+1} start_ms={10+i} main_cpu_ns=1 duration_ms=0') for i in range(75)]
        lines += [row('END', 86, 'end_ms=86 keys=75 main_cpu_ns=100 process_cpu_ms=2 active_workers=0 outstanding_tasks=0 text_ok=true'),
                  row('DRAIN', 90, 'main_cpu_ns=10 process_cpu_ms=1 outstanding_tasks=0')]
        return trial, '\n'.join(lines)

    def test_valid_warm_trial(self):
        trial, log = self.fixture()
        result = parse(log, trial)
        self.assertEqual(result['prelude']['vocabulary_cpu_ns'], 100)
        self.assertEqual(result['keys'], 75)
        self.assertEqual(len(result['key_gaps_ms']), 74)

    def test_key_timing_and_candidate_update_proxy(self):
        trial, log = self.fixture()
        def row(kind, time, fields):
            return f'I SKKP: {kind} trial={trial} pid=42 time_ms={time} {fields}'
        log = log.replace('duration_ms=0', 'duration_ms=2', 1)
        log = log.replace('I/SKKP    ( 123): END',
                          row('CANDIDATES', 11, 'count=2') + '\n' +
                          row('CANDIDATES', 12, 'count=0') + '\n' +
                          row('CANDIDATES', 85, 'count=1') + '\n' +
                          row('UI', 86, 'name=keyboard_draw count=4 cpu_ns=9') + '\n' +
                          'I/SKKP    ( 123): END')
        result = parse(log, trial)
        self.assertEqual(result['key_duration_ms'][:2], [2, 0])
        self.assertEqual(result['nonempty_candidate_update_proxy_ms'], [0, 1])
        self.assertEqual(result['ui_inclusive'], {'keyboard_draw': {'count': 4, 'cpu_ns': 9}})

    def test_candidate_order_uses_record_order_when_timestamps_match(self):
        trial, log = self.fixture()
        digest = 'a' * 64
        lines = []
        for line in log.splitlines():
            if ': KEY ' in line:
                prefix, fields = line.split(': KEY ')
                index = int(fields.split('index=')[1].split()[0])
                base = fields.split('index=')[0]
                lines.append(f'{prefix}: KEY_START {base}index={index}')
                if index in (1, 3):
                    count = 1 if index == 1 else 0
                    lines.append(f'{prefix}: CANDIDATES {base}count={count} digest={digest}')
            lines.append(line)
        order = parse('\n'.join(lines), trial)['key_candidate_order']
        self.assertEqual(order[:4], [
            {'count': 1, 'digest': digest}, {'count': 1, 'digest': digest},
            {'count': 0, 'digest': None}, {'count': 0, 'digest': None},
        ])
        self.assertEqual(len(order), 75)
        with self.assertRaisesRegex(ValueError, 'ダイジェスト'):
            parse('\n'.join(lines).replace(digest, 'invalid'), trial)

    def test_warm_requires_completed_prelude_vocabulary(self):
        trial, log = self.fixture()
        for altered in (log.split('\n', 1)[1], log.replace('completed=true', 'completed=false'),
                        log.replace('time_ms=9 start_ms=8', 'time_ms=11 start_ms=8')):
            with self.assertRaisesRegex(ValueError, '語彙初期化完了'):
                parse(altered, trial)

    def test_work_and_vocabulary_crossing_end_use_start_time(self):
        trial, log = self.fixture()
        events = (f'I/SKKP ( 123): WORK trial={trial} pid=42 time_ms=88 '
                  'start_ms=85 cpu_ns=30 prefixes=2 completed=true dictionary_calls=3 '
                  'repository_calls=4 history_calls=5 sql_reads=6\n'
                  f'I/SKKP ( 123): VOCAB trial={trial} pid=42 time_ms=89 '
                  'start_ms=85 cpu_ns=20 completed=true\n'
                  f'I/SKKP ( 123): WORK trial={trial} pid=42 time_ms=89 '
                  'start_ms=87 cpu_ns=40 prefixes=1 completed=false dictionary_calls=1 '
                  'repository_calls=0 history_calls=0 sql_reads=0\n')
        log = log.replace('I/SKKP    ( 123): DRAIN', events + 'I/SKKP    ( 123): DRAIN')
        result = parse(log, trial)
        self.assertEqual(result['measured']['worker_cpu_ns'], 30)
        self.assertEqual(result['measured']['vocabulary_cpu_ns'], 20)
        self.assertEqual(result['measured']['repository_calls'], 4)
        self.assertEqual(result['drain']['worker_cpu_ns'], 40)
        self.assertEqual(result['drain']['vocabulary_cpu_ns'], 0)

    def test_incomplete_and_bad_text_rejected(self):
        trial, log = self.fixture()
        with self.assertRaises(ValueError):
            parse(log.replace('DRAIN', 'OTHER'), trial)
        with self.assertRaises(ValueError):
            parse(log.replace('text_ok=true', 'text_ok=false'), trial)
        with self.assertRaises(ValueError):
            parse(log.replace('vocabulary_ready=true', 'vocabulary_ready=false'), trial)
        for count in (0, 1):
            with self.assertRaises(ValueError):
                parse(log + f'\nI SKKP: CANDIDATES trial={trial} pid=42 time_ms=91 count={count}', trial)

class PatchSnapshotTest(unittest.TestCase):
    def test_mutation_after_snapshot_does_not_change_application_or_hash(self):
        with TemporaryDirectory() as directory:
            patch = Path(directory) / 'probe.patch'
            patch.write_bytes(b'original')
            def apply(*args, **kwargs):
                patch.write_bytes(b'changed')
            with mock.patch.object(runner.subprocess, 'run', side_effect=apply) as run:
                result = runner.apply_patch(Path(directory), patch)
            self.assertEqual([call.kwargs['input'] for call in run.call_args_list], [b'original', b'original'])
            self.assertEqual(result, hashlib.sha256(b'original').hexdigest())


class MeasurementImeTest(unittest.TestCase):
    def test_late_registration(self):
        ime = 'se.haya.skk.benchmark/se.haya.skk.SkkInputMethodService'
        adb = mock.Mock(side_effect=['', ime, '', '', ime, '', 'old', ime, ime, ime])
        with redirect_stdout(StringIO()), mock.patch.object(emulator_state.time, 'sleep'):
            runner.select_test_ime(adb, ime)
        self.assertEqual([call.args[2] for call in adb.call_args_list
                          if call.args[1:3] in (('ime', 'enable'), ('ime', 'set'))], ['enable', 'set'])

    def test_hardware_keyboard_setting_is_observed(self):
        adb = mock.Mock(side_effect=["", "0", "1"])
        with mock.patch.object(emulator_state.time, "sleep"):
            runner.enable_ime_with_hardware_keyboard(adb)
        self.assertEqual(adb.call_count, 3)
        adb.assert_any_call("shell", "settings", "put", "secure", "show_ime_with_hard_keyboard", "1")

    def test_hardware_keyboard_is_confirmed_before_install_and_ime_selection(self):
        ime = 'se.haya.skk.benchmark/se.haya.skk.SkkInputMethodService'
        commands = []
        setting_reads = iter(['0', '1'])
        trial, log = ParseMeasurementTest().fixture()

        def run(command, **kwargs):
            if command[:2] == ['git', 'archive']:
                with tarfile.open(fileobj=kwargs['stdout'], mode='w'):
                    pass
                return subprocess.CompletedProcess(command, 0)
            if command[0] != 'adb':
                return subprocess.CompletedProcess(command, 0)
            args = command[1:]
            commands.append(args)
            output = ''
            if args == ['shell', 'settings', 'get', 'secure', 'show_ime_with_hard_keyboard']:
                output = next(setting_reads)
            elif args[:3] == ['shell', 'ime', 'list'] or args == ['shell', 'settings', 'get', 'secure', 'default_input_method']:
                output = ime
            elif args[:2] == ['logcat', '-d']:
                output = log
            return subprocess.CompletedProcess(command, 0, stdout=output)

        def emulator(sdk, report, port, manifest, *, callback):
            return callback(['adb'], {}, report)

        with TemporaryDirectory() as directory:
            root = Path(directory)
            args = argparse.Namespace(trial=trial, report=root / 'report', sdk=root, build_sdk=root, port=5556)
            with (mock.patch.object(runner.subprocess, 'check_output', return_value='commit'),
                  mock.patch.object(runner.subprocess, 'run', side_effect=run),
                  mock.patch.object(runner, 'apply_patch', return_value='patch'),
                  mock.patch.object(runner, 'digest', return_value='digest'),
                  mock.patch.object(runner.e2e, 'claim_report'),
                  mock.patch.object(runner.e2e, 'run', side_effect=emulator),
                  mock.patch.object(runner.time, 'sleep')):
                self.assertEqual(runner.execute(args), 0)
            self.assertTrue((args.report / 'measurement.json').exists())

        put = ['shell', 'settings', 'put', 'secure', 'show_ime_with_hard_keyboard', '1']
        get = ['shell', 'settings', 'get', 'secure', 'show_ime_with_hard_keyboard']
        self.assertEqual(commands[:3], [put, get, get])
        self.assertEqual(commands[3][:2], ['install', '-r'])
        self.assertEqual(commands[4][:2], ['install', '-r'])
        self.assertIn(['shell', 'ime', 'enable', ime], commands[5:])
        self.assertIn(['shell', 'ime', 'set', ime], commands[5:])
        self.assertEqual(commands.count(put), 1)

    def test_registration_timeout_does_not_select(self):
        adb = mock.Mock(return_value='other')
        with mock.patch.object(emulator_state.time, 'monotonic', side_effect=[0, 0, 16, 16]):
            with self.assertRaisesRegex(RuntimeError, 'IME の登録'):
                runner.select_test_ime(adb, 'target')
        adb.assert_called_once_with('shell', 'ime', 'list', '-a', '-s', timeout=15)

if __name__ == '__main__':
    unittest.main()
