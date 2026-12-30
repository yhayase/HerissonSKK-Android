"""リリース APK の照合が記録と配布物の不一致を検出することを確認します。"""

import importlib.util
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest import mock
import warnings
import zipfile


SPEC = importlib.util.spec_from_file_location("verify_release_apk", Path(__file__).with_name("verify-release-apk.py"))
VERIFY = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(VERIFY)


class SourceVerificationTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.git("init", "--quiet")
        self.git("config", "user.name", "Release Tests")
        self.git("config", "user.email", "release-tests@example.invalid")
        self.source = self.root / "source.txt"
        self.source.write_text("初回\n", encoding="utf-8")
        (self.root / ".gitignore").write_text("/build/\n", encoding="utf-8")
        gradle = self.root / "app/build.gradle.kts"
        gradle.parent.mkdir()
        gradle.write_text(
            'applicationId = "se.haya.skk"\nversionName = "1.0.0"\nversionCode = 2\nminSdk = 26\ntargetSdk = 36\n',
            encoding="utf-8",
        )
        self.commit = self.commit_all()
        self.record = "docs/releases/1.0.0.md"
        self.result = self.root / "build/reports/local-verification/test-run/result.json"
        self.result.parent.mkdir(parents=True)
        self.apk = self.root / "build/app-release-unsigned.apk"
        self.apk.write_bytes(b"APK")
        self.data = {"success": True, "dirty": False, "commit": self.commit, "artifacts": [
            {"variant": "release", "path": "build/app-release-unsigned.apk", "bytes": 3,
             "sha256": VERIFY.digest(self.apk)},
        ]}

    def git(self, *arguments):
        return VERIFY.git(self.root, *arguments).strip()

    def commit_all(self):
        self.git("add", "-A")
        self.git("-c", "commit.gpgsign=false", "commit", "--quiet", "-m", "検証用コミット")
        return self.git("rev-parse", "HEAD")

    def read_result(self):
        self.result.write_text(json.dumps(self.data), encoding="utf-8")
        return VERIFY.read_local_result(self.result)

    def test_accepts_release_record_as_only_source_change(self):
        record = self.root / self.record
        record.parent.mkdir(parents=True)
        record.write_text("# リリース記録\n", encoding="utf-8")
        target = self.commit_all()
        self.assertEqual(target, VERIFY.compare_target(self.root, self.commit, "HEAD", self.record, prepare=False))

    def test_requires_current_release_record_for_release_comparison(self):
        target = VERIFY.compare_target(self.root, self.commit, "HEAD", self.record, prepare=False)
        with self.assertRaisesRegex(ValueError, self.record):
            VERIFY.record_text(self.root, target, self.record)

    def test_final_verification_checks_recorded_build_commit(self):
        self.read_result()
        record = self.root / self.record
        record.parent.mkdir(parents=True)
        correct = f"| ビルド対象 | `{self.commit}`（未コミットの変更なし） |\n"
        record.write_text(correct, encoding="utf-8")
        target = self.commit_all()
        args = SimpleNamespace(result=self.result, target=target, prepare=False, build_tools=None)
        with mock.patch.object(VERIFY, "find_build_tools", side_effect=RuntimeError("Build Tools")) as find_tools:
            with self.assertRaisesRegex(RuntimeError, "Build Tools"):
                VERIFY.verify(args)
        find_tools.assert_called_once_with(self.root, None)

        for content in (
            "# リリース記録\n",
            correct * 2,
            correct + "| ビルド対象 | 未記入 |\n",
            f"| ビルド対象 | `{self.commit[:7]}` |\n",
            f"| ビルド対象 | `{'z' * 40}` |\n",
            f"| ビルド対象 | `{'0' * 40}` |\n",
            f"| ビルド対象 | `{target}` |\n",
        ):
            with self.subTest(content=content):
                record.write_text(content, encoding="utf-8")
                args.target = self.commit_all()
                with self.assertRaisesRegex(ValueError, "ビルド対象"):
                    VERIFY.verify(args)

    def test_prepare_skips_current_record_check(self):
        self.read_result()
        args = SimpleNamespace(result=self.result, target=self.commit, prepare=True, build_tools=None)
        with mock.patch.object(VERIFY, "find_build_tools", side_effect=RuntimeError("Build Tools")) as find_tools:
            with self.assertRaisesRegex(RuntimeError, "Build Tools"):
                VERIFY.verify(args)
        find_tools.assert_called_once_with(self.root, None)

    def test_prepare_requires_exact_verified_commit(self):
        record = self.root / self.record
        record.parent.mkdir(parents=True)
        record.write_text("# リリース記録\n", encoding="utf-8")
        self.commit_all()
        self.assertEqual(self.commit, VERIFY.compare_target(self.root, self.commit, self.commit,
                                                           self.record, prepare=True))
        with self.assertRaisesRegex(ValueError, "--prepare"):
            VERIFY.compare_target(self.root, self.commit, "HEAD", self.record, prepare=True)

    def test_rejects_unverified_changes_in_target(self):
        self.source.write_text("差し替え\n", encoding="utf-8")
        target = self.commit_all()
        with self.assertRaisesRegex(ValueError, "source.txt"):
            VERIFY.compare_target(self.root, self.commit, target, self.record, prepare=False)

    def test_resolves_relative_artifact_from_report_build_root(self):
        self.source.write_text("未コミットの変更\n", encoding="utf-8")
        root, commit, unsigned, _ = self.read_result()
        self.assertEqual((self.root, self.commit, self.apk), (root, commit, unsigned))

    def test_rejects_dirty_or_unsuccessful_report(self):
        for change in ({"dirty": True}, {"success": False}, {"dirty": 0}):
            with self.subTest(change=change):
                self.data.update({"dirty": False, "success": True})
                self.data.update(change)
                with self.assertRaisesRegex(ValueError, "未コミット"):
                    self.read_result()

    def test_rejects_modified_unsigned_apk_of_same_size(self):
        self.apk.write_bytes(b"ZIP")
        with self.assertRaisesRegex(ValueError, "署名前の APK"):
            self.read_result()

    def test_rejects_absolute_artifact_path(self):
        self.data["artifacts"][0]["path"] = str(self.apk)
        with self.assertRaisesRegex(ValueError, "相対パス"):
            self.read_result()


class PublicRecordTest(unittest.TestCase):
    def test_verifies_current_and_older_record_formats(self):
        for label, value in (("署名済み APK", f"3 bytes、SHA-256 `{'a' * 64}`"),
                             ("APK SHA-256", f"`{'a' * 64}`")):
            with self.subTest(label=label):
                record = (
                    "| versionName / versionCode | `1.2.3` / `9` |\n"
                    f"| {label} | {value} |\n"
                    f"| 開発署名の証明書 SHA-256 | `{'b' * 64}`（前版と一致） |\n"
                )
                VERIFY.check_record(record, "1.2.3", 9, "a" * 64, "b" * 64)
                with self.assertRaisesRegex(ValueError, "SHA-256"):
                    VERIFY.check_record(record, "1.2.3", 9, "c" * 64, "b" * 64)
                with self.assertRaisesRegex(ValueError, "署名証明書"):
                    VERIFY.check_record(record, "1.2.3", 9, "a" * 64, "c" * 64)
                with self.assertRaisesRegex(ValueError, "版番号"):
                    VERIFY.check_record(record, "1.2.3", 8, "a" * 64, "b" * 64)


class ManifestTest(unittest.TestCase):
    def setUp(self):
        self.manifest = (
            "  E: manifest\n"
            "    E: uses-permission\n"
            '      A: android:name(0x01010003)="android.permission.INTERNET"\n'
            "    E: application\n"
            "      E: service\n"
            '        A: android:name(0x01010003)=".InputService"\n'
        )
        self.permission_dump = "package: se.haya.skk\nuses-permission: name='android.permission.INTERNET'\n"
        self.source = ({("service", "se.haya.skk.InputService")}, {("service", "example.DebugService")},
                       {"android.permission.INTERNET"}, set())

    def test_accepts_manifest_with_release_service_and_internet(self):
        self.assertEqual({"permissions": ["android.permission.INTERNET"], "declared_permissions": [],
                          "components": [("service", "se.haya.skk.InputService")],
                          "merged_permissions": [], "merged_declared_permissions": [], "merged_components": []},
                         VERIFY.inspect_manifest(self.manifest, self.permission_dump, self.source))

    def test_lists_dependency_only_components_and_permissions(self):
        manifest = self.manifest + (
            "      E: receiver\n"
            '        A: android:name="example.DependencyReceiver"\n'
            "    E: uses-permission\n"
            '      A: android:name="android.permission.WAKE_LOCK"\n'
        )
        dump = self.permission_dump + "uses-permission: name='android.permission.WAKE_LOCK'\n"
        result = VERIFY.inspect_manifest(manifest, dump, self.source)
        self.assertEqual([("receiver", "example.DependencyReceiver")], result["merged_components"])
        self.assertEqual(["android.permission.WAKE_LOCK"], result["merged_permissions"])

    def test_rejects_debug_and_test_attributes(self):
        for attr in ("debuggable", "testOnly"):
            with self.subTest(attr=attr):
                bad = self.manifest.replace("    E: application\n", f"    E: application\n      A: android:{attr}(id)=true\n")
                with self.assertRaisesRegex(ValueError, attr):
                    VERIFY.inspect_manifest(bad, self.permission_dump, self.source)

    def test_rejects_test_only_components_and_instrumentation(self):
        for tag, name in (("service", "example.DebugService"), ("instrumentation", "example.TestRunner")):
            with self.subTest(tag=tag, name=name):
                bad = self.manifest + f'      E: {tag}\n        A: android:name="{name}"\n'
                with self.assertRaisesRegex(ValueError, name):
                    VERIFY.inspect_manifest(bad, self.permission_dump, self.source)

    def test_rejects_missing_permissions_and_inconsistent_permission_dump(self):
        bad = self.manifest.replace("android.permission.INTERNET", "android.permission.ACCESS_NETWORK_STATE")
        with self.assertRaisesRegex(ValueError, "INTERNET"):
            VERIFY.inspect_manifest(bad, self.permission_dump, self.source)
        with self.assertRaisesRegex(ValueError, "権限一覧"):
            VERIFY.inspect_manifest(self.manifest, "package: se.haya.skk\n", self.source)


class ApkContentsTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.unsigned = self.make_zip("unsigned.apk", [("classes.dex", b"dex")])

    def make_zip(self, filename, entries):
        path = self.root / filename
        with zipfile.ZipFile(path, "w") as apk:
            for name, data in entries:
                apk.writestr(name, data)
        return path

    def test_accepts_signature_entries_only(self):
        signed = self.make_zip("signed.apk", [("classes.dex", b"dex"), ("META-INF/ANDROID.RSA", b"signature")])
        self.assertEqual((1, 2, ["META-INF/ANDROID.RSA"]), VERIFY.compare_zip_contents(self.unsigned, signed))

    def test_rejects_changed_removed_or_added_non_signature_content(self):
        for entries in ([("classes.dex", b"new")], [], [("classes.dex", b"dex"), ("extra.dex", b"extra")]):
            with self.subTest(entries=entries):
                signed = self.make_zip("signed.apk", entries)
                with self.assertRaises(ValueError):
                    VERIFY.compare_zip_contents(self.unsigned, signed)

    def test_rejects_duplicate_zip_entries(self):
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", UserWarning)
            signed = self.make_zip("signed.apk", [("classes.dex", b"dex"), ("classes.dex", b"dex")])
        with self.assertRaisesRegex(ValueError, "重複"):
            VERIFY.compare_zip_contents(self.unsigned, signed)

    def test_rejects_conflicting_existing_checksum(self):
        checksum = self.unsigned.with_name("SHA256SUMS")
        checksum.write_text("既存の照合値\n", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "SHA256SUMS"):
            VERIFY.write_checksums(self.unsigned, VERIFY.digest(self.unsigned))
        self.assertEqual("既存の照合値\n", checksum.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
