#!/usr/bin/env python3
"""固定 SDK と使い捨てエミュレーターで画面予測を測定します。"""
import argparse
import hashlib
import importlib.util
import json
import os
import signal
from pathlib import Path
import subprocess
import tarfile
import tempfile
import time

from parse_measurement import parse, TRIAL

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location('pinned_e2e', ROOT / 'scripts/run-pinned-android-e2e.py')
e2e = importlib.util.module_from_spec(spec)
spec.loader.exec_module(e2e)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def execute(args):
    if not TRIAL.fullmatch(args.trial):
        raise ValueError('試行名が不正です')
    report = args.report.resolve()
    report.mkdir(parents=True, exist_ok=False)
    patch = ROOT / 'scripts/prediction/extended-prediction-measurement.patch'
    commit = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip()
    with tempfile.TemporaryDirectory(prefix='skk-measure-src-') as temp:
        source = Path(temp)
        archive = source / 'source.tar'
        with archive.open('wb') as output:
            subprocess.run(['git', 'archive', commit], cwd=ROOT, stdout=output, check=True)
        source_sha256 = digest(archive)
        with tarfile.open(archive) as tar:
            tar.extractall(source, filter='data')
        archive.unlink()
        for extra in (['--check'], []):
            subprocess.run(['git', 'apply', *extra, str(patch)], cwd=source, check=True)
        env = dict(os.environ, ANDROID_HOME=str(args.build_sdk), ANDROID_SDK_ROOT=str(args.build_sdk))
        subprocess.run([str(source / 'gradlew'), ':app:assembleBenchmark', ':test-editor:assembleDebug', '--offline'], cwd=source, env=env, check=True)
        app = source / 'app/build/outputs/apk/benchmark/app-benchmark.apk'
        editor = source / 'test-editor/build/outputs/apk/debug/test-editor-debug.apk'
        (report / 'provenance.json').write_text(json.dumps({'commit': commit, 'source_archive_sha256': source_sha256, 'patch_sha256': digest(patch), 'app_sha256': digest(app), 'editor_sha256': digest(editor)}, indent=2) + '\n')
        def measure(device, device_env, output):
            def adb(*command):
                return subprocess.run([*map(str, device), *map(str, command)], env=device_env, check=True, capture_output=True, text=True, timeout=60).stdout
            adb('install', '-r', app)
            adb('install', '-r', editor)
            adb('shell', 'setprop', 'debug.skk.trial', args.trial)
            adb('shell', 'am', 'force-stop', 'se.haya.skk.benchmark')
            adb('shell', 'am', 'force-stop', 'se.haya.skk.testeditor')
            adb('shell', 'ime', 'enable', 'se.haya.skk.benchmark/se.haya.skk.SkkInputMethodService')
            ime = 'se.haya.skk.benchmark/se.haya.skk.SkkInputMethodService'
            adb('shell', 'ime', 'set', ime)
            if adb('shell', 'settings', 'get', 'secure', 'default_input_method').strip() != ime:
                raise RuntimeError('測定用 IME の選択に失敗しました')
            adb('logcat', '-c')
            adb('shell', 'am', 'start', '-n', 'se.haya.skk.testeditor/.InputTestActivity', '--ez', 'prediction_measurement', 'true', '--ez', 'se.haya.skk.testeditor.SUPPRESS_LEARNING', 'true')
            deadline = time.monotonic() + 120
            while time.monotonic() < deadline:
                log = adb('logcat', '-d', '-v', 'brief', '-s', 'SKKP:I', '*:S')
                if ' DRAIN ' in log or ' ERROR ' in log:
                    time.sleep(2)
                    log = adb('logcat', '-d', '-v', 'brief', '-s', 'SKKP:I', '*:S')
                    result = parse(log, args.trial)
                    (output / 'skkp.log').write_text(log)
                    (output / 'measurement.json').write_text(json.dumps(result, indent=2) + '\n')
                    return 0
                time.sleep(1)
            raise RuntimeError('測定がタイムアウトしました')
        e2e.claim_report(report, args.port)
        return e2e.run(args.sdk, report, args.port, e2e.MANIFEST.read_bytes(), callback=measure)


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--sdk', type=Path, required=True)
    parser.add_argument('--build-sdk', type=Path, required=True)
    parser.add_argument('--report', type=Path, required=True)
    parser.add_argument('--port', type=int, default=5556)
    parser.add_argument('trial')
    args = parser.parse_args()
    args.sdk = args.sdk.resolve()
    args.build_sdk = args.build_sdk.resolve()
    if args.port < 5554 or args.port > 5584 or args.port % 2:
        parser.error('ポートは 5554 から 5584 の偶数を指定してください')
    signal.signal(signal.SIGINT, e2e.terminate)
    signal.signal(signal.SIGTERM, e2e.terminate)
    raise SystemExit(execute(args))
