"""日常文測定の隔離、入力区間、候補更新、辞書の検証をテストします。"""
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
import unittest

sys.path.insert(0, str(Path(__file__).parent / "prediction/realistic"))
from benchmark import DICTIONARIES, HERE, ROOT, digest, prepare
from results import parse, summarize
from run import verify_final, verify_install


class RealisticMeasurementTest(unittest.TestCase):
    def test_patches_apply_to_archive_inside_work_tree(self):
        with TemporaryDirectory(dir=ROOT) as temp:
            source = Path(temp)
            prepare(source)
            app = source / "app/src/main"
            self.assertIn('android:permission="android.permission.DUMP"', (app / "AndroidManifest.xml").read_text())
            self.assertIn("immediate_repeat", (app / "java/se/haya/skk/SkkInputMethodService.kt").read_text())
            self.assertEqual(digest(HERE.parent / "fixtures/personal.skk"), DICTIONARIES["personal"])

    def fixture(self):
        name = "ten-extended-warm-80"
        lines = []

        def add(kind, time, phase, fields):
            lines.append(f"I/SKKP ( 42): {kind} trial={name} pid=42 time_ms={time} phase={phase} {fields}")

        add("VOCAB", 8, "setup", "start_ms=3 completed=true")
        add("WORK", 9, "setup", "start_ms=2 completed=true cpu_ns=100000000 sql_reads=500")
        add("BEGIN", 10, "setup", "start_ms=10 keys=87 vocabulary_ready=true outstanding_tasks=0 cache_id=5")
        index = 0
        for i, phase in enumerate(("first", "immediate_repeat", "different", "later_repeat", "short_first",
                                   "short_repeat", "personal", "kana_commit", "skk")):
            low = 20 + i * 1000
            size = 10 if i < 8 else 7
            add("PHASE", low, phase, f"state=begin start_ms={low} first_key={index + 1} keys={size} cache_id=5")
            for k in range(size):
                index += 1
                at = low + 80 * k
                add("KEY", at, phase, f"index={index} start_ms={at}")
                if index == 1:
                    add("WORK", 30, phase, "start_ms=20 cpu_ns=2000000 completed=false sql_reads=2")
                    add("WORK", 35, phase, "start_ms=30 cpu_ns=3000000 completed=true sql_reads=4")
                    add("CANDIDATES", 40, phase, "request_ms=30 count=4 origin=worker")
                    add("CANDIDATES", 45, phase, "request_ms=31 count=0 origin=worker")
                    add("CANDIDATES", 50, phase, "request_ms=32 count=2 origin=cache")
                    add("CANDIDATES", 80, phase, "request_ms=33 count=2 origin=skk")
            add("PHASE", low + 900, phase,
                f"state=end end_ms={low + 900} keys={size} last_key={index} cache_id=5 text_ok=true")
        add("END", 9000, "between", "end_ms=9000 keys=87 text_ok=true")
        add("DRAIN", 9100, "between", "outstanding_tasks=0")
        return "\n".join(lines), name

    def test_cancelled_work_costs_cpu_but_only_worker_updates_count_for_latency(self):
        result = parse(*self.fixture())
        self.assertEqual(result["vocabulary_load_ms"], 5)
        self.assertEqual(result["worker_selects"], 6)
        self.assertEqual(result["worker_cpu_ns"], 5000000)
        self.assertEqual(result["worker_cancelled"], 1)
        self.assertEqual(result["updates_ms"], [10])
        repeated = summarize([result["phases"]["immediate_repeat"]])
        self.assertEqual(repeated["worker_selects"], 0)
        self.assertEqual(repeated["worker_update_p95_ms"], "")

    def test_invalid_session_rejected(self):
        log, name = self.fixture()
        for old, new in (("vocabulary_ready=true", "vocabulary_ready=false"), ("DRAIN", "MISSING"),
                         ("phase=later_repeat", "phase=first"), ("index=12 ", "index=13 "),
                         ("request_ms=30 ", "request_ms=41 "), ("text_ok=true", "text_ok=false"),
                         ("cache_id=5", "cache_id=9"), ("pid=42", "pid=43")):
            with self.subTest(old=old), self.assertRaises(ValueError):
                parse(log.replace(old, new, 1), name)

    def test_worker_update_requires_completed_work_in_same_phase_and_time_window(self):
        log, name = self.fixture()
        for altered in (
            "\n".join(line for line in log.splitlines() if ": WORK " not in line),
            log.replace("completed=true sql_reads=4", "completed=false sql_reads=4"),
            log.replace("time_ms=35 phase=first", "time_ms=35 phase=different"),
            log.replace("time_ms=35 phase=first", "time_ms=41 phase=first"),
        ):
            with self.assertRaisesRegex(ValueError, "ワーカーの完了記録がありません: first"):
                parse(altered, name)

    def test_percentile_pools_updates_per_condition(self):
        row = parse(*self.fixture())
        rows = [{**row, "updates_ms": list(range(1, 20))}, {**row, "updates_ms": [100]}]
        self.assertEqual(summarize(rows)["worker_update_p95_ms"], 19)

    def test_dictionary_and_history_must_stay_unchanged(self):
        before = {
            "installed": True, "history_q_rows": 10, "db_bytes": 4096, "wal_bytes": 0,
            "db_sha256": "db", "asset_sha256": "model",
            "sources": [
                dict(id="personal", sha256=DICTIONARIES["personal"], encoding="UTF8", rows=1000, readings=1000),
                dict(id="standard", sha256=DICTIONARIES["standard"], encoding="EUC_JP", rows=240299, readings=175789),
            ],
        }
        verify_install(before, {"asset_sha256": "model"})
        with self.assertRaises(ValueError):
            verify_install(before, {"asset_sha256": "wrong"})
        after = {**before, "installed": False, "sources": [
            dict(id="personal", rows=1000, readings=1000), dict(id="standard", rows=240299, readings=175789),
        ]}
        verify_final(before, after)
        for key, changed in (("db_sha256", "other"), ("history_q_rows", 11), ("wal_bytes", 1)):
            with self.subTest(key=key), self.assertRaises(ValueError):
                verify_final(before, {**after, key: changed})


if __name__ == "__main__":
    unittest.main()
