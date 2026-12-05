"""固定版 Android SDK の検証と配置を確認します。"""
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import platform
import shutil
import stat
import tempfile
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET
from zipfile import ZipFile, ZipInfo


SPEC = importlib.util.spec_from_file_location(
    "prepare_pinned_android_sdk", Path(__file__).with_name("prepare-pinned-android-sdk.py"))
PREPARE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(PREPARE)


@unittest.skipUnless(
    platform.system() == "Linux" and platform.machine() == "x86_64" and shutil.which("unzip"),
    "固定版 SDK の展開には Linux x86_64 と unzip が必要です",
)
class PreparePinnedSdkTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name)
        self.sdk = self.directory / "sdk"
        self.downloads = self.directory / "downloads"
        self.downloads.mkdir()
        self.emulator = self.make_archive("emulator", "emulator")
        self.tools = self.make_archive("cmdline-tools", "cmdline-tools/12.0")
        self.manifest = self.directory / "manifest.json"
        self.manifest.write_text(json.dumps({
            "emulator_version": "37.3.10.0",
            "archives": [self.emulator, self.tools],
        }), encoding="utf-8")
        manifest_patch = patch.object(PREPARE, "MANIFEST", self.manifest)
        manifest_patch.start()
        self.addCleanup(manifest_patch.stop)

    def make_archive(self, archive_root, destination):
        path = self.downloads / f"{archive_root}.zip"
        with ZipFile(path, "w") as archive:
            archive.writestr(f"{archive_root}/source.properties", "Pkg.Revision=1\n")
            program = ZipInfo(f"{archive_root}/bin/program")
            program.create_system = 3
            program.external_attr = (stat.S_IFREG | 0o755) << 16
            archive.writestr(program, "#!/bin/sh\n")
        data = path.read_bytes()
        return {
            "url": f"https://dl.google.com/android/repository/{path.name}",
            "filename": path.name,
            "size": len(data),
            "sha256": hashlib.sha256(data).hexdigest(),
            "archive_root": archive_root,
            "destination": destination,
        }

    def prepare(self):
        PREPARE.prepare_sdk(self.sdk, self.downloads)

    def test_verified_archives_install_with_executable_permissions(self):
        self.sdk.mkdir()
        with patch.object(PREPARE.OPENER, "open") as request:
            self.prepare()
        request.assert_not_called()
        for package in (self.emulator, self.tools):
            program = self.sdk / package["destination"] / "bin/program"
            self.assertTrue(program.is_file())
            self.assertEqual(program.stat().st_mode & 0o755, 0o755)
        package = ET.parse(self.sdk / "emulator/package.xml").find("./localPackage[@path='emulator']")
        self.assertEqual([node.text for node in package.findall("./revision/*")], ["37", "3", "10"])
        with patch.object(PREPARE, "install_archive") as install:
            self.prepare()
        install.assert_not_called()

    def test_corrupt_cache_leaves_no_partial_sdk_and_can_retry(self):
        path = self.downloads / self.tools["filename"]
        data = path.read_bytes()
        path.write_bytes(bytes([data[0] ^ 1]) + data[1:])
        with self.assertRaisesRegex(ValueError, "SHA-256"):
            self.prepare()
        self.assertEqual(set(self.directory.iterdir()), {self.manifest, self.downloads})
        path.write_bytes(data)
        self.prepare()
        self.assertTrue((self.sdk / "emulator/bin/program").is_file())
        self.assertTrue((self.sdk / "cmdline-tools/12.0/bin/program").is_file())

    def test_invalid_download_leaves_no_cache_file_or_sdk(self):
        (self.downloads / self.tools["filename"]).unlink()
        with patch.object(PREPARE.OPENER, "open", return_value=io.BytesIO(b"bad zip")):
            with self.assertRaisesRegex(RuntimeError, "SHA-256"):
                self.prepare()
        self.assertEqual(list(self.downloads.iterdir()), [self.downloads / self.emulator["filename"]])
        self.assertFalse(self.sdk.exists())

    def test_verified_download_is_cached_and_installed(self):
        path = self.downloads / self.tools["filename"]
        data = path.read_bytes()
        path.unlink()
        with patch.object(PREPARE.OPENER, "open", return_value=io.BytesIO(data)) as request:
            self.prepare()
        request.assert_called_once_with(self.tools["url"], timeout=PREPARE.SOCKET_TIMEOUT_SECONDS)
        self.assertEqual(path.read_bytes(), data)
        self.assertTrue((self.sdk / "cmdline-tools/12.0/bin/program").is_file())

    def test_existing_sdk_is_preserved(self):
        self.sdk.mkdir()
        (self.sdk / "sdk-marker").touch()
        with self.assertRaisesRegex(ValueError, "SDK"):
            self.prepare()
        self.assertEqual(list(self.sdk.iterdir()), [self.sdk / "sdk-marker"])


if __name__ == "__main__":
    unittest.main()
