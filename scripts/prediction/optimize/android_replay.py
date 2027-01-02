"""固定版 Android 11 で文の再生を実行し、JVM の結果と比較します。"""

import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
CLASS = "se.haya.skk.dictionary.AndroidSentenceReplayTest"
PACKAGE = "se.haya.skk"
UNIT_FILE = "results.units.tsv"
FILES = ("results.tsv", "results.trace.tsv", "results.upper.tsv", UNIT_FILE)
DICTIONARY = "d3ff9ed7f6b614cda8fff11faedb509fe8ce9892e8412eb04f1e0883743327ff"


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def build(args, stage, report):
    shutil.copytree(ROOT, stage, ignore=shutil.ignore_patterns(".git", ".gradle", ".kotlin", "build", "__pycache__"))
    if args.config:
        with (HERE / "ranker.patch").open("rb") as patch:
            subprocess.run(["patch", "-s", "-p1"], cwd=stage, stdin=patch, check=True)
    instruments = stage / "app/src/androidTest/java/se/haya/skk/dictionary"
    instruments.mkdir(parents=True, exist_ok=True)
    for filename in ("SentenceReplay.kt", "androidReplay.kt"):
        shutil.copyfile(HERE / filename, instruments / filename)
    assets = stage / "app/src/androidTest/assets/prediction-optimize"
    assets.mkdir(parents=True)
    inputs = {"input.tsv": args.input, "SKK-JISYO.L": args.dictionary,
              "personal.skk": HERE.parent / "fixtures/personal.skk"}
    if args.config:
        inputs["settings.properties"] = args.config
    if args.asset:
        # gzip のデータを展開せず、そのまま APK に入れます。
        inputs["ranker.bin"] = args.asset
    for name, path in inputs.items():
        shutil.copyfile(path, assets / name)
    checksums = {name: sha256(source) for name, source in inputs.items()}
    if checksums["SKK-JISYO.L"] != DICTIONARY:
        raise ValueError("SKK-JISYO.L の SHA-256 が一致しません")
    env = dict(os.environ, ANDROID_HOME=str(args.build_sdk), ANDROID_SDK_ROOT=str(args.build_sdk))
    with (report / "gradle.log").open("w", encoding="utf-8") as log:
        subprocess.run([os.environ.get("SKK_REPLAY_GRADLE", "./gradlew"), "--offline", "--max-workers=2",
                        "--console=plain", ":app:assembleDebug", ":app:assembleDebugAndroidTest"],
                       cwd=stage, env=env, stdout=log, stderr=subprocess.STDOUT, check=True, timeout=480)
    app = stage / "app/build/outputs/apk/debug/app-debug.apk"
    instrument = stage / "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
    if args.asset:
        try:
            with zipfile.ZipFile(instrument) as apk:
                with apk.open("assets/prediction-optimize/ranker.bin") as bundled:
                    if hashlib.file_digest(bundled, "sha256").hexdigest() != checksums["ranker.bin"]:
                        raise ValueError("APK 内の予測資産が入力と一致しません")
        except zipfile.BadZipFile as error:
            raise ValueError(f"テスト APK が破損しているため予測資産を検証できません（{instrument}）") from error
        except KeyError as error:
            raise ValueError(f"テスト APK に予測資産 ranker.bin がありません（{instrument}）") from error
    (report / "provenance.json").write_text(json.dumps({
        "model": args.model, "scenario": args.scenario, "inputs_sha256": checksums,
        "app_sha256": sha256(app), "instrument_sha256": sha256(instrument),
    }, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    return app, instrument


def run_device(device, env, report, app, instrument, scenario, model, asset):
    def adb(*command, timeout=60):
        try:
            return subprocess.check_output([*device, *command], env=env, stderr=subprocess.STDOUT, timeout=timeout)
        except subprocess.CalledProcessError as error:
            (report / "adb-error.log").write_bytes(error.output)
            raise

    for path in (app, instrument):
        adb("install", "-r", "-t", path)
    log = adb("shell", "am", "instrument", "-w", "-r", "-e", "class", CLASS,
              "-e", "scenario", scenario, "-e", "model", model, "-e", "asset", str(bool(asset)).lower(),
              f"{PACKAGE}.test/androidx.test.runner.AndroidJUnitRunner", timeout=400)
    (report / "instrumentation.log").write_bytes(log)
    if not re.search(rb"^OK \(1 test\)\s*$", log, flags=re.MULTILINE):
        raise RuntimeError("Android の文再生試験が失敗しました。instrumentation.log を確認してください")
    for name in FILES:
        content = adb("exec-out", "run-as", PACKAGE, "cat", f"cache/prediction-optimize/{name}")
        # 文節の結果は、すべての文の再生に失敗するとヘッダーだけになります。
        if len(content.splitlines()) < (1 if name == UNIT_FILE else 2):
            raise RuntimeError(f"Android から取得した結果の行数が足りません（{name}）")
        (report / name).write_bytes(content)
    return 0


def compare(report, jvm):
    checks = {}
    for name in FILES:
        android = report / name
        target = jvm / name
        actual = sha256(android)
        expected = sha256(target)
        checks[name] = {"android_sha256": actual, "jvm_sha256": expected,
                        "identical": actual == expected,
                        "android_data_rows": len(android.read_bytes().splitlines()) - 1}
    (report / "comparison.json").write_text(json.dumps(checks, sort_keys=True, indent=2) + "\n", encoding="utf-8")
    mismatches = [name for name, check in checks.items() if not check["identical"]]
    if mismatches:
        raise RuntimeError(f"JVM と Android の出力が一致しません（{', '.join(mismatches)}）")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--input", type=Path, required=True)
    parser.add_argument("--dictionary", type=Path, required=True)
    parser.add_argument("--sdk", type=Path, required=True, help="固定版 Android SDK")
    parser.add_argument("--build-sdk", type=Path, required=True, help="APK のビルドに使う Android SDK")
    parser.add_argument("--report", type=Path, required=True)
    parser.add_argument("--jvm", type=Path, help="同じ入力・条件の JVM 出力ディレクトリー")
    parser.add_argument("--port", type=int, default=5576)
    parser.add_argument("--model", default="bundled")
    parser.add_argument("--config", type=Path, help="実験用の順位設定（Properties 形式）")
    parser.add_argument("--asset", type=Path, help="実験設定で参照する予測用の資産")
    parser.add_argument("--scenario", choices=("fresh", "seeded", "learning"), default="seeded")
    args = parser.parse_args()
    if not re.fullmatch(r"[A-Za-z0-9_-]+", args.model) or bool(args.config) != (args.model != "bundled"):
        parser.error("実験モデルには --model と --config を同時に指定してください")
    if args.asset and not args.config:
        parser.error("--asset は --config と同時に指定してください")
    if args.model == "C":
        if args.asset is None:
            parser.error("基準 C には --asset で #77 の同梱資産を指定してください")
        expected = json.loads((HERE / "selection.json").read_text(encoding="utf-8"))["cAssetSha256"]
        try:
            if sha256(args.asset) != expected:
                parser.error("基準 C の SHA-256 が一致しません")
        except OSError as error:
            parser.error(str(error))
    if args.port < 5554 or args.port > 5584 or args.port % 2:
        parser.error("--port に 5554 から 5584 までの偶数を指定してください")
    spec = importlib.util.spec_from_file_location("pinned_e2e", ROOT / "scripts/run-pinned-android-e2e.py")
    e2e = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(e2e)
    signal.signal(signal.SIGINT, e2e.terminate)
    signal.signal(signal.SIGTERM, e2e.terminate)
    report = args.report.resolve()
    try:
        e2e.claim_report(report, args.port)
        with tempfile.TemporaryDirectory(prefix="skk-android-replay-") as temporary:
            app, instrument = build(args, Path(temporary) / "source", report)

            def callback(device, env, output):
                return run_device(device, env, output, app, instrument, args.scenario, args.model, args.asset)

            code = e2e.run(args.sdk.resolve(), report, args.port, e2e.MANIFEST.read_bytes(), callback=callback)
        if code == 0 and args.jvm:
            compare(report, args.jvm)
        return code
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
        print(f"Android の再生を検証できませんでした。{error}\n出力先 {report}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
