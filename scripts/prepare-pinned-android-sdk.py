#!/usr/bin/env python3
"""Linux x86_64 用の固定版 Android エミュレーター SDK を専用ディレクトリに配置します。"""
import argparse
import hashlib
from http.client import HTTPException
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
from tempfile import NamedTemporaryFile, TemporaryDirectory
from time import monotonic
from urllib.request import HTTPRedirectHandler, build_opener


MANIFEST = Path(__file__).with_name("pinned-android-sdk.json")
INSTALLED_MANIFEST = ".pinned-android-sdk.json"
CHUNK_BYTES = 1024 * 1024
SOCKET_TIMEOUT_SECONDS = 30
DOWNLOAD_TIMEOUT_SECONDS = 900


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


OPENER = build_opener(NoRedirect)


def download_archive(path, archive):
    url = archive["url"]
    if not url.startswith("https://dl.google.com/android/repository/"):
        raise ValueError(f"Android SDK の取得先が不正です ({url})")
    print(f"{path.name} を Google から取得します", flush=True)
    temporary_path = None
    digest = hashlib.sha256()
    size = 0
    deadline = monotonic() + DOWNLOAD_TIMEOUT_SECONDS
    try:
        with NamedTemporaryFile(dir=path.parent, prefix=f".{path.name}.", delete=False) as temporary:
            temporary_path = Path(temporary.name)
            with OPENER.open(url, timeout=SOCKET_TIMEOUT_SECONDS) as response:
                while True:
                    chunk = response.read1(CHUNK_BYTES)
                    if monotonic() > deadline:
                        raise TimeoutError("ダウンロードの制限時間を超えました")
                    if not chunk:
                        break
                    size += len(chunk)
                    if size > archive["size"]:
                        raise ValueError("ダウンロードした ZIP が想定サイズを超えました")
                    digest.update(chunk)
                    temporary.write(chunk)
        if size != archive["size"] or digest.hexdigest() != archive["sha256"]:
            raise ValueError("ダウンロードした ZIP のサイズまたは SHA-256 が一致しません")
        temporary_path.replace(path)
    except (OSError, HTTPException, ValueError) as error:
        raise RuntimeError(f"{path.name} の取得に失敗しました ({url})\n{error}") from error
    finally:
        if temporary_path is not None:
            temporary_path.unlink(missing_ok=True)


def install_archive(download_dir, staging, sdk_stage, archive):
    path = download_dir / archive["filename"]
    if not path.exists() and not path.is_symlink():
        download_archive(path, archive)
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"ZIP を通常のファイルとして開けません ({path})")
    with path.open("rb") as source:
        if os.fstat(source.fileno()).st_size != archive["size"]:
            raise ValueError(f"キャッシュの ZIP のサイズが一致しません ({path})")
        digest = hashlib.sha256()
        while chunk := source.read(CHUNK_BYTES):
            digest.update(chunk)
        if digest.hexdigest() != archive["sha256"]:
            raise ValueError(f"キャッシュの ZIP の SHA-256 が一致しません ({path})")
        print(f"検証済みの {path.name} を展開します", flush=True)
        # 検証に使ったファイルを開いたまま unzip に渡し、ZIP 内の実行権限を維持します。
        fd = source.fileno()
        subprocess.run(["unzip", "-q", f"/proc/self/fd/{fd}", "-d", str(staging)],
                       check=True, pass_fds=(fd,))
    target = sdk_stage / archive["destination"]
    target.parent.mkdir(parents=True, exist_ok=True)
    (staging / archive["archive_root"]).rename(target)
    if not (target / "source.properties").is_file():
        raise ValueError(f"展開したパッケージに source.properties がありません ({path.name})")


def register_emulator(sdk_stage, emulator_version):
    major, minor, micro = map(int, emulator_version.split(".")[:3])
    # avdmanager が ZIP から配置したエミュレーターを検出するために必要です。
    (sdk_stage / "emulator/package.xml").write_text(f"""<?xml version="1.0" encoding="UTF-8"?>
<common:repository xmlns:common="http://schemas.android.com/repository/android/common/01"
                   xmlns:generic="http://schemas.android.com/repository/android/generic/01"
                   xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
  <localPackage path="emulator">
    <type-details xsi:type="generic:genericDetailsType"/>
    <revision><major>{major}</major><minor>{minor}</minor><micro>{micro}</micro></revision>
    <display-name>Android Emulator</display-name>
  </localPackage>
</common:repository>
""", encoding="utf-8")


def is_prepared(sdk_root, manifest, archives):
    marker = sdk_root / INSTALLED_MANIFEST
    return (
        not sdk_root.is_symlink()
        and marker.is_file()
        and marker.read_bytes() == manifest
        and (sdk_root / "emulator/package.xml").is_file()
        and all((sdk_root / archive["destination"] / "source.properties").is_file()
                for archive in archives)
    )


def prepare_sdk(sdk_root, download_dir):
    manifest = MANIFEST.read_bytes()
    pins = json.loads(manifest)
    archives = pins["archives"]
    if is_prepared(sdk_root, manifest, archives):
        print(f"配置済みの固定版 Android SDK を使います ({sdk_root})", flush=True)
        return
    if sdk_root.is_symlink() or (sdk_root.exists() and (not sdk_root.is_dir() or any(sdk_root.iterdir()))):
        raise ValueError(f"空のディレクトリか未作成のパスを SDK の配置先に指定してください ({sdk_root})")
    if download_dir.resolve().is_relative_to(sdk_root.resolve()):
        raise ValueError("ダウンロードキャッシュは SDK の配置先の外に指定してください")
    if shutil.which("unzip") is None:
        raise ValueError("ZIP の展開には unzip が必要です")
    download_dir.mkdir(parents=True, exist_ok=True)
    sdk_root.parent.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(prefix=f".{sdk_root.name}.", dir=sdk_root.parent) as temporary:
        staging = Path(temporary)
        sdk_stage = staging / "sdk"
        sdk_stage.mkdir()
        for archive in archives:
            install_archive(download_dir, staging, sdk_stage, archive)
        register_emulator(sdk_stage, pins["emulator_version"])
        (sdk_stage / INSTALLED_MANIFEST).write_bytes(manifest)
        # すべてのパッケージの展開が済んでから同じファイルシステム上で一括配置します。
        try:
            sdk_stage.rename(sdk_root)
        except OSError:
            if not is_prepared(sdk_root, manifest, archives):
                raise
    print(f"固定版 Android SDK を配置しました ({sdk_root})", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sdk-root", required=True, type=Path, help="固定版 SDK 専用の配置先")
    parser.add_argument("--download-dir", type=Path,
                        help="ZIP のキャッシュ先。既定は SDK の配置先に -downloads を付けた隣のディレクトリ")
    args = parser.parse_args()
    if platform.system() != "Linux" or platform.machine() != "x86_64":
        parser.exit(1, "固定版 Android SDK の配置は Linux x86_64 に対応しています\n")
    sdk_root = args.sdk_root.absolute()
    download_dir = args.download_dir or sdk_root.with_name(f"{sdk_root.name}-downloads")
    try:
        prepare_sdk(sdk_root, download_dir)
    except (OSError, RuntimeError, ValueError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
