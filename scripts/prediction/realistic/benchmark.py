"""同じコミットの使い捨てソースで、内蔵語彙だけが異なる測定用 APK を作ります。"""
import gzip
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import zipfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
sys.path.insert(0, str(HERE.parent))
from run_measurement import digest

BASE = "e7426a70e3bcb1680626de855ef687ab26abc564"
ASSET = "se/haya/skk/core/prediction/screen-v1.tsv.gz"
RESOURCE = Path("core/src/main/resources") / ASSET
DICTIONARIES = {
    "personal": "01578850939215ea372e049a4e7b4ca93310eb06eb812db2c9de5c899df6c761",
    "standard": "d3ff9ed7f6b614cda8fff11faedb509fe8ce9892e8412eb04f1e0883743327ff",
}


def prepare(source):
    revision = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    archive = source / "source.tar"
    with archive.open("wb") as output:
        subprocess.run(["git", "archive", revision], cwd=ROOT, stdout=output, check=True)
    provenance = {"commit": revision, "base": BASE, "source_archive_sha256": digest(archive)}
    with tarfile.open(archive) as tar:
        tar.extractall(source, filter="data")
    archive.unlink()
    # TMPDIR が作業ツリー内でも、親リポジトリーを見つけてパッチを無視しないようにします。
    env = dict(os.environ, GIT_CEILING_DIRECTORIES=str(source.parent))
    for patch in (HERE.parent / "extended-prediction-measurement.patch", HERE / "scenario.patch"):
        data = patch.read_bytes()
        subprocess.run(["git", "apply", "-"], cwd=source, env=env, input=data, check=True)
        provenance[patch.name] = hashlib.sha256(data).hexdigest()
    probe = source / "app/src/main/java/se/haya/skk/RealProbe.kt"
    shutil.copyfile(HERE / probe.name, probe)
    provenance[probe.name] = digest(probe)
    return provenance


def build(work, sdk, dictionary, report):
    source = work / "source"
    source.mkdir()
    provenance = prepare(source)
    assets = source / "app/src/main/assets"
    assets.mkdir(exist_ok=True)
    inputs = {"personal": HERE.parent / "fixtures/personal.skk", "standard": dictionary}
    for key, path in inputs.items():
        target = assets / f"{key}.skk"
        shutil.copyfile(path, target)
        if digest(target) != DICTIONARIES[key]:
            raise ValueError(f"辞書の SHA-256 が一致しません: {key}")

    variants = {
        "baseline": subprocess.check_output(["git", "show", f"{BASE}:{RESOURCE}"], cwd=ROOT),
        "current": (source / RESOURCE).read_bytes(),
    }
    artifacts = {}
    env = dict(os.environ, ANDROID_HOME=str(sdk), ANDROID_SDK_ROOT=str(sdk))
    for name, data in variants.items():
        print(f"測定用 APK を作成します: {name}", flush=True)
        (source / RESOURCE).write_bytes(data)
        with (report / f"{name}-gradle.log").open("w") as log:
            subprocess.run([source / "gradlew", ":app:assembleBenchmark", ":test-editor:assembleDebug", "--offline"],
                           cwd=source, env=env, stdout=log, stderr=subprocess.STDOUT, check=True)
        app = work / f"{name}.apk"
        shutil.copyfile(source / "app/build/outputs/apk/benchmark/app-benchmark.apk", app)
        with zipfile.ZipFile(app) as apk:
            if apk.read(ASSET) != data or any(hashlib.sha256(apk.read(f"assets/{key}.skk")).hexdigest() != sha
                                               for key, sha in DICTIONARIES.items()):
                raise ValueError(f"APK の語彙または辞書が一致しません: {name}")
        artifacts[name] = {
            "asset_sha256": hashlib.sha256(data).hexdigest(), "gzip_bytes": len(data),
            "words": sum(line.startswith(b"L\t") for line in gzip.decompress(data).splitlines()),
            "apk_sha256": digest(app), "apk_bytes": app.stat().st_size,
        }
    editor = work / "editor.apk"
    shutil.copyfile(source / "test-editor/build/outputs/apk/debug/test-editor-debug.apk", editor)
    return {**provenance, "artifacts": artifacts, "dictionaries": DICTIONARIES, "editor_sha256": digest(editor)}
