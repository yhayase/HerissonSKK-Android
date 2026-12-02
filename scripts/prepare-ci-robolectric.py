#!/usr/bin/env python3
"""CI の Robolectric 単体試験に使う JAR を検証して配置します。"""
import argparse
import hashlib
from http.client import HTTPException
from pathlib import Path
from tempfile import NamedTemporaryFile
from time import monotonic
from urllib.request import HTTPRedirectHandler, build_opener


MAVEN_MIRROR_URL = "https://maven-central.storage-download.googleapis.com/maven2/"
ARTIFACT = "android-all-instrumented"
CHUNK_BYTES = 1024 * 1024
SOCKET_TIMEOUT_SECONDS = 30
DOWNLOAD_TIMEOUT_SECONDS = 300

# Robolectric 4.14.1 の試験対象 API 26、30、35 に対応します。
# API 35 の JAR は下位 API の試験でもコンパイル時のシステムリソースとして使います。
# 既存の試験で使った JAR の SHA-512 を取得済みのチェックサムと照合し、SHA-256 を固定しました。
JARS = (
    ("8.0.0_r4-robolectric-r1-i7", 94_512_384,
     "712196356bf61fbcb186f41135c33e6d3416be31543d7be120a33bc898cc1208"),
    ("11-robolectric-6757853-i7", 126_899_852,
     "7f4accae465a47e75e7591877b98e71fb982a908cffc4ba4b3ca0319cb6a0a10"),
    ("15-robolectric-12650502-i7", 199_527_464,
     "33c2d7cc4186d4605269d5d411fa1818972c5b30a9f70bfbbd3d430b076af52f"),
)


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


OPENER = build_opener(NoRedirect)


def matches_cache(path, expected_size, expected_hash):
    if path.is_symlink() or not path.is_file() or path.stat().st_size != expected_size:
        return False
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        while chunk := stream.read(CHUNK_BYTES):
            digest.update(chunk)
    return digest.hexdigest() == expected_hash


def prepare_jar(directory, version, expected_size, expected_hash):
    name = f"{ARTIFACT}-{version}.jar"
    destination = directory / name
    if matches_cache(destination, expected_size, expected_hash):
        print(f"検証済みキャッシュを使用します: {name}", flush=True)
        return

    url = f"{MAVEN_MIRROR_URL}org/robolectric/{ARTIFACT}/{version}/{name}"
    print(f"ミラーから取得します: {name}", flush=True)
    digest = hashlib.sha256()
    size = 0
    deadline = monotonic() + DOWNLOAD_TIMEOUT_SECONDS
    temporary_path = None
    try:
        with NamedTemporaryFile(dir=directory, prefix=f".{name}.", suffix=".tmp", delete=False) as temporary:
            temporary_path = Path(temporary.name)
            with OPENER.open(url, timeout=SOCKET_TIMEOUT_SECONDS) as response:
                while True:
                    chunk = response.read1(CHUNK_BYTES)
                    if monotonic() > deadline:
                        raise TimeoutError("ダウンロードの制限時間を超えました")
                    if not chunk:
                        break
                    size += len(chunk)
                    if size > expected_size:
                        raise ValueError("ダウンロードした JAR が想定サイズを超えました")
                    digest.update(chunk)
                    temporary.write(chunk)
        if size != expected_size or digest.hexdigest() != expected_hash:
            raise ValueError("ダウンロードした JAR のサイズまたは SHA-256 が一致しません")
        temporary_path.replace(destination)
    except (OSError, HTTPException, ValueError) as error:
        raise RuntimeError(f"{name} の取得に失敗しました ({url}): {error}") from error
    finally:
        if temporary_path is not None:
            temporary_path.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--directory", required=True, type=Path, help="検証済み JAR を配置するディレクトリ")
    args = parser.parse_args()
    try:
        args.directory.mkdir(parents=True, exist_ok=True)
        for version, size, sha256 in JARS:
            prepare_jar(args.directory, version, size, sha256)
    except (OSError, RuntimeError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
