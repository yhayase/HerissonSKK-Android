#!/usr/bin/env python3
"""コミット済みの実装を使い、新旧の同梱資産の候補順位を比較します。"""

import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import tempfile

if __package__:
    from .summarize import report
else:
    from summarize import report

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
BASE = "e7426a70e3bcb1680626de855ef687ab26abc564"
ASSET = "core/src/main/resources/se/haya/skk/core/prediction/screen-v1.tsv.gz"
DICTIONARY_SHA256 = "d3ff9ed7f6b614cda8fff11faedb509fe8ce9892e8412eb04f1e0883743327ff"
TEST = "se.haya.skk.dictionary.PredictionQualityReplayTest"
HARNESS = HERE / "PredictionQualityReplayTest.kt"
INIT = HERE / "replay.init.gradle"
FIXTURES = (
    HERE.parent / "katakana-evaluation.tsv",
    HERE / "mandatory.tsv",
    HERE / "baseline.tsv",
    HERE.parent / "fixtures/personal.skk",
)


def sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def git(*args):
    return subprocess.check_output(["git", *args], cwd=ROOT)


def extract_revision(revision, directory):
    with subprocess.Popen(["git", "archive", revision], cwd=ROOT, stdout=subprocess.PIPE) as process:
        with tarfile.open(fileobj=process.stdout, mode="r|") as archive:
            archive.extractall(directory, filter="data")
        if process.wait():
            raise RuntimeError("コミットの展開に失敗しました")


def run(dictionary, output):
    revision = git("rev-parse", "HEAD").decode().strip()
    output.mkdir(parents=True)
    manifest = {
        "revision": revision,
        "base_asset_revision": BASE,
        "api_level": 30,
        "sha256": {
            str(file.relative_to(ROOT)): sha(file)
            for file in (*FIXTURES, HARNESS, INIT, Path(__file__).resolve(), HERE / "summarize.py")
        },
        "dictionary_sha256": sha(dictionary),
        "assets_sha256": {},
    }
    with tempfile.TemporaryDirectory(prefix="skk-prediction-quality-") as temp:
        source = Path(temp)
        extract_revision(revision, source)
        # SDK の指定を普段のビルドと共有し、Git のコミットには含めません。
        if (ROOT / "local.properties").is_file():
            shutil.copyfile(ROOT / "local.properties", source / "local.properties")
        shutil.copyfile(HARNESS, source / "app/src/test/java/se/haya/skk/dictionary" / HARNESS.name)
        asset_path = source / ASSET
        for asset, data in (("head", asset_path.read_bytes()), ("base", git("show", f"{BASE}:{ASSET}"))):
            destination = output / asset
            destination.mkdir()
            asset_path.write_bytes(data)
            manifest["assets_sha256"][asset] = sha(asset_path)
            config = source / "quality-config.txt"
            evaluation, mandatory, baseline, personal = FIXTURES
            config.write_text(
                "\n".join(map(str, (destination, evaluation, mandatory, baseline, dictionary, personal))) + "\n",
                encoding="utf-8",
            )
            command = [
                "./gradlew", "--offline", "--max-workers=2", "--console=plain", "-I", str(INIT),
                ":app:testDebugUnitTest", f"-PpredictionQualityConfig={config}", "--tests", TEST,
            ]
            print(f"{asset} の順位を測定します。ログは {destination / 'gradle.log'} に記録します。", flush=True)
            with (destination / "gradle.log").open("wb") as log:
                result = subprocess.run(command, cwd=source, stdout=log, stderr=subprocess.STDOUT, env=os.environ)
            xml = source / f"app/build/test-results/testDebugUnitTest/TEST-{TEST}.xml"
            if xml.exists():
                shutil.copyfile(xml, destination / "test-result.xml")
                xml.unlink()
            if result.returncode:
                raise RuntimeError(f"測定に失敗しました。{destination / 'gradle.log'} を確認してください")
    report(output)
    (output / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dictionary", type=Path, required=True, help="展開した SKK-JISYO.L")
    parser.add_argument("--output", type=Path, required=True, help="存在しない出力ディレクトリー")
    args = parser.parse_args(argv)
    try:
        dictionary = args.dictionary.resolve(strict=True)
        digest = sha(dictionary)
        if digest != DICTIONARY_SHA256:
            parser.error(f"SKK-JISYO.L の SHA-256 が一致しません。取得値は {digest} です")
        run(dictionary, args.output.resolve())
    except (OSError, RuntimeError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"{error}\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
