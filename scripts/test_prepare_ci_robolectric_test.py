"""CI 用 Robolectric JAR のキャッシュ検証と失敗時の扱いを確認します。"""
import hashlib
import importlib.util
import io
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch


SPEC = importlib.util.spec_from_file_location(
    "prepare_ci_robolectric", Path(__file__).with_name("prepare-ci-robolectric.py"))
PREPARE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(PREPARE)


class PrepareJarTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name)
        self.version = "8.0.0_r4-robolectric-r1-i7"
        self.destination = self.directory / f"android-all-instrumented-{self.version}.jar"
        self.payload = b"expected jar"
        self.corrupted = b"corrupt data"
        self.digest = hashlib.sha256(self.payload).hexdigest()

    def prepare(self):
        PREPARE.prepare_jar(self.directory, self.version, len(self.payload), self.digest)

    def test_verified_cache_uses_no_network(self):
        self.destination.write_bytes(self.payload)
        with patch.object(PREPARE.OPENER, "open") as request:
            self.prepare()
        request.assert_not_called()
        self.assertEqual(self.destination.read_bytes(), self.payload)

    def test_same_size_corrupt_cache_is_replaced_after_validation(self):
        self.destination.write_bytes(self.corrupted)
        test = self

        class Download(io.BytesIO):
            def read1(self, size):
                test.assertEqual(test.destination.read_bytes(), test.corrupted)
                return super().read1(size)

        with patch.object(PREPARE.OPENER, "open", return_value=Download(self.payload)) as request:
            self.prepare()
        request.assert_called_once_with(
            "https://maven-central.storage-download.googleapis.com/maven2/"
            f"org/robolectric/android-all-instrumented/{self.version}/{self.destination.name}",
            timeout=PREPARE.SOCKET_TIMEOUT_SECONDS,
        )
        self.assertEqual(self.destination.read_bytes(), self.payload)
        self.assertEqual(list(self.directory.iterdir()), [self.destination])

    def test_invalid_download_is_never_published(self):
        for data in (self.payload[:-1], self.payload + b"!", self.corrupted):
            with self.subTest(data=data):
                with patch.object(PREPARE.OPENER, "open", return_value=io.BytesIO(data)):
                    with self.assertRaisesRegex(RuntimeError, self.destination.name):
                        self.prepare()
                self.assertEqual(list(self.directory.iterdir()), [])

    def test_network_failure_cleans_up_temporary_file(self):
        with patch.object(PREPARE.OPENER, "open", side_effect=TimeoutError("network timeout")):
            with self.assertRaisesRegex(RuntimeError, "network timeout"):
                self.prepare()
        self.assertEqual(list(self.directory.iterdir()), [])


if __name__ == "__main__":
    unittest.main()
