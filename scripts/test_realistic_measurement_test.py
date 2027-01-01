"""日常文測定の隔離、入力区間、候補更新、辞書の検証をテストします。"""
from contextlib import redirect_stderr
import gzip
import hashlib
from io import StringIO
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
from zipfile import ZipFile

sys.path.insert(0, str(Path(__file__).parent / "prediction/realistic"))
import benchmark
from benchmark import DICTIONARIES, HERE, ROOT, digest, prepare
from results import parse, summarize
from run import main, verify_final, verify_install


class RealisticMeasurementTest(unittest.TestCase):
    def test_patches_apply_to_archive_inside_work_tree(self):
        with TemporaryDirectory(dir=ROOT) as temp:
            source = Path(temp)
            prepare(source)
            app = source / "app/src/main"
            self.assertIn('android:permission="android.permission.DUMP"', (app / "AndroidManifest.xml").read_text())
            self.assertIn("immediate_repeat", (app / "java/se/haya/skk/SkkInputMethodService.kt").read_text())
            self.assertEqual(digest(HERE.parent / "fixtures/personal.skk"), DICTIONARIES["personal"])

    def test_build_compares_only_the_selected_input(self):
        head = benchmark.git_commit("HEAD")
        current_ranker = benchmark.git_file(head, benchmark.RANKER)
        current_asset = benchmark.git_file(head, benchmark.RESOURCE)
        old_ranker = "// 基準の実装です。\n".encode()
        old_asset = gzip.compress(b"L\tfixture\nL\tsecond\n")
        vocabulary_baseline = gzip.compress(b"L\tlegacy\n")
        old_commit = "1" * 40
        git_commit = benchmark.git_commit
        git_file = benchmark.git_file
        run = benchmark.subprocess.run

        def resolve(revision):
            return old_commit if revision == "old-model" else git_commit(revision)

        def read_file(commit, path):
            if (commit, path) == (old_commit, benchmark.RANKER):
                return old_ranker
            if (commit, path) == (old_commit, benchmark.RESOURCE):
                return old_asset
            if (commit, path) == (benchmark.BASE, benchmark.RESOURCE):
                return vocabulary_baseline
            return git_file(commit, path)

        for ref, expected_base, expected_inputs, stale_apk in (
            (None, benchmark.BASE, [(current_ranker, vocabulary_baseline), (current_ranker, current_asset)], False),
            ("old-model", old_commit, [(old_ranker, old_asset), (current_ranker, current_asset)], False),
            ("HEAD", head, [(current_ranker, current_asset)] * 2, False),
            ("old-model", old_commit, [(old_ranker, old_asset), (current_ranker, current_asset)], True),
        ):
            with self.subTest(ref=ref, stale_apk=stale_apk), TemporaryDirectory() as temp:
                work = Path(temp)
                dictionary = work / "standard"
                dictionary.write_bytes(b"standard")
                built = []

                def gradle(command, *, cwd, **kwargs):
                    if Path(command[0]).name != "gradlew":
                        return run(command, cwd=cwd, **kwargs)
                    built.append(((cwd / benchmark.RANKER).read_bytes(), (cwd / benchmark.RESOURCE).read_bytes()))
                    app = cwd / "app/build/outputs/apk/benchmark/app-benchmark.apk"
                    app.parent.mkdir(parents=True, exist_ok=True)
                    with ZipFile(app, "w") as apk:
                        asset = old_asset if stale_apk and len(built) == 2 else built[-1][1]
                        apk.writestr(benchmark.ASSET, asset)
                        for key in DICTIONARIES:
                            apk.write(cwd / "app/src/main/assets" / f"{key}.skk", f"assets/{key}.skk")
                    editor = cwd / "test-editor/build/outputs/apk/debug/test-editor-debug.apk"
                    editor.parent.mkdir(parents=True, exist_ok=True)
                    editor.write_bytes(b"editor")

                with patch.object(benchmark, "git_commit", side_effect=resolve), \
                        patch.object(benchmark, "git_file", side_effect=read_file), \
                        patch.object(benchmark.subprocess, "run", side_effect=gradle), \
                        patch.dict(DICTIONARIES, standard=digest(dictionary)), patch("builtins.print"):
                    baseline_model = benchmark.load_baseline_model(ref) if ref is not None else None
                    if stale_apk:
                        with self.assertRaisesRegex(ValueError, "APK の語彙または辞書が一致しません: current"):
                            benchmark.build(work, work / "sdk", dictionary, work, baseline_model=baseline_model)
                        self.assertEqual(built, expected_inputs)
                        continue
                    config = benchmark.build(work, work / "sdk", dictionary, work, baseline_model=baseline_model)
                self.assertEqual(built, expected_inputs)
                self.assertEqual(config["base"], expected_base)
                self.assertEqual(config["commit"], head)
                self.assertEqual(config["comparison"], "vocabulary" if ref is None else "model")
                self.assertEqual(list(config["artifacts"]), ["baseline", "current"])
                for name, (ranker, asset) in zip(config["artifacts"], expected_inputs, strict=True):
                    artifact = config["artifacts"][name]
                    apk_path = work / f"{name}.apk"
                    with ZipFile(apk_path) as apk:
                        self.assertEqual(apk.read(benchmark.ASSET), asset)
                        self.assertEqual(artifact["asset_sha256"], hashlib.sha256(asset).hexdigest())
                    self.assertEqual(artifact["apk_sha256"], digest(apk_path))
                    if ref is not None:
                        expected_commit = expected_base if name == "baseline" else head
                        self.assertEqual(artifact["asset_commit"], expected_commit)
                        self.assertEqual(artifact["ranker_sha256"], hashlib.sha256(ranker).hexdigest())
                        self.assertEqual(artifact["ranker_commit"], expected_commit)
                    else:
                        self.assertTrue({"asset_commit", "ranker_commit", "ranker_sha256"}.isdisjoint(artifact))

    def test_model_revision_must_identify_a_commit(self):
        for revision in ("--help", f"HEAD:{benchmark.RANKER}"):
            with self.subTest(revision=revision), self.assertRaises(ValueError):
                benchmark.git_commit(revision)

    def test_cli_rejects_invalid_baseline_before_creating_report(self):
        for ref, field, path, message in (
            ("HEAD:missing-ranker.kt", "RANKER", benchmark.RANKER, "コミットを特定できません"),
            ("HEAD", "RANKER", Path("missing-ranker.kt"), "ファイルを読み取れません: missing-ranker.kt"),
            ("HEAD", "RESOURCE", Path("missing-model.tsv.gz"), "ファイルを読み取れません: missing-model.tsv.gz"),
        ):
            with self.subTest(ref=ref, field=field), TemporaryDirectory() as temp:
                report = Path(temp) / "report"
                argv = ["run.py", "--sdk", "sdk", "--build-sdk", "sdk", "--dictionary", "dict",
                        "--report", str(report), "--baseline-model", ref]
                with patch.object(sys, "argv", argv), patch.object(benchmark, field, path), \
                        redirect_stderr(StringIO()) as stderr, self.assertRaises(SystemExit) as error:
                    main()
                self.assertEqual(error.exception.code, 2)
                self.assertIn(message, stderr.getvalue())
                self.assertFalse(report.exists())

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
