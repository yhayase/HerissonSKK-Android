"""内蔵語彙または順位付けが異なる測定用 APK を、使い捨てソースで作ります。"""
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
RANKER = Path("core/src/main/kotlin/se/haya/skk/core/ScreenPredictionRanker.kt")
DICTIONARIES = {
    "personal": "01578850939215ea372e049a4e7b4ca93310eb06eb812db2c9de5c899df6c761",
    "standard": "d3ff9ed7f6b614cda8fff11faedb509fe8ce9892e8412eb04f1e0883743327ff",
}


def git_commit(revision):
    try:
        return subprocess.check_output(
            ["git", "rev-parse", "--verify", "--end-of-options", f"{revision}^{{commit}}"],
            cwd=ROOT, text=True, stderr=subprocess.DEVNULL,
        ).strip()
    except subprocess.CalledProcessError as error:
        raise ValueError(f"Git のコミットを特定できません: {revision}") from error


def git_file(commit, path):
    try:
        return subprocess.check_output(["git", "cat-file", "blob", f"{commit}:{path}"],
                                       cwd=ROOT, stderr=subprocess.DEVNULL)
    except subprocess.CalledProcessError as error:
        raise ValueError(f"{commit} からファイルを読み取れません: {path}") from error


def load_baseline_model(revision):
    commit = git_commit(revision)
    return commit, {path: git_file(commit, path) for path in (RANKER, RESOURCE)}


def prepare(source):
    revision = git_commit("HEAD")
    archive = source / "source.tar"
    with archive.open("wb") as output:
        subprocess.run(["git", "archive", revision], cwd=ROOT, stdout=output, check=True)
    provenance = {"commit": revision, "source_archive_sha256": digest(archive)}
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


def build(work, sdk, dictionary, report, baseline_model=None):
    compare_model = baseline_model is not None
    baseline, baseline_files = baseline_model if compare_model else (BASE, {RESOURCE: git_file(BASE, RESOURCE)})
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

    current = provenance["commit"]
    current_files = ({path: git_file(current, path) for path in baseline_files} if compare_model
                     else {RESOURCE: (source / RESOURCE).read_bytes()})
    variants = {
        "baseline": (baseline, baseline_files),
        "current": (current, current_files),
    }
    artifacts = {}
    env = dict(os.environ, ANDROID_HOME=str(sdk), ANDROID_SDK_ROOT=str(sdk))
    for name, (commit, files) in variants.items():
        print(f"測定用 APK を作成します: {name}", flush=True)
        for path, data in files.items():
            (source / path).write_bytes(data)
        data = files[RESOURCE]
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
        if compare_model:
            artifacts[name].update(asset_commit=commit, ranker_commit=commit,
                                   ranker_sha256=hashlib.sha256(files[RANKER]).hexdigest())
    editor = work / "editor.apk"
    shutil.copyfile(source / "test-editor/build/outputs/apk/debug/test-editor-debug.apk", editor)
    return {**provenance, "base": baseline, "comparison": "model" if compare_model else "vocabulary",
            "artifacts": artifacts, "dictionaries": DICTIONARIES, "editor_sha256": digest(editor)}
