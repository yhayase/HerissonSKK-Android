import unittest
import sys
from pathlib import Path
sys.path.insert(0, str(Path(__file__).parent / "prediction"))
from parse_measurement import parse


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
        with self.assertRaises(ValueError):
            parse(log + '\nI SKKP: CANDIDATES trial=' + trial + ' pid=42 time_ms=91 count=1', trial)

if __name__ == '__main__':
    unittest.main()
