#!/usr/bin/env python3
"""固定した入力から画面予測データを再生成し、HEAD の同梱データと照合します。"""

import argparse
import hashlib
import os
from pathlib import Path
import platform
import subprocess
import sys
import zlib

if __package__:
    from .build_screen_asset import ASSET, ROOT, SOURCE_DIR
else:
    from build_screen_asset import ASSET, ROOT, SOURCE_DIR

BASE_COMMIT = "e7426a70e3bcb1680626de855ef687ab26abc564"


def git_asset(revision):
    result = subprocess.run(
        ["git", "--no-replace-objects", "show", f"{revision}:{ASSET.relative_to(ROOT).as_posix()}"],
        cwd=ROOT, env={**os.environ, "GIT_NO_LAZY_FETCH": "1"}, capture_output=True,
    )
    if result.returncode:
        hint = "--base に基礎資産を指定してください" if revision == BASE_COMMIT else "配布データを含む版を取得してください"
        raise ValueError(f"Git の {revision} から資産を読み出せません。{hint}。")
    return result.stdout


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--inputs", type=Path, required=True, help="NWC2010 の1.xz〜3.xzの保存先")
    parser.add_argument("--ipadic", type=Path, required=True, help="EUC-JP 版 IPADIC の CSV 保存先")
    parser.add_argument("--output-dir", type=Path, required=True, help="結果を保存する新規ディレクトリー")
    parser.add_argument("--base", type=Path, help="青空文庫の基礎資産。省略時は Git の固定版を使用")
    args = parser.parse_args()

    try:
        args.output_dir.mkdir(parents=True)
        print(f"Python {platform.python_version()} / zlib {zlib.ZLIB_RUNTIME_VERSION}", flush=True)
        expected = git_asset("HEAD")
        base = args.base
        if base is None:
            base = args.output_dir / "base.tsv.gz"
            base.write_bytes(git_asset(BASE_COMMIT))
        katakana = args.output_dir / "katakana.tsv.gz"
        output = args.output_dir / ASSET.name
        for script, source, destination in (
            ("extend_screen_asset.py", base, katakana),
            ("extend_phrase_asset.py", katakana, output),
        ):
            subprocess.run(
                [sys.executable, SOURCE_DIR / script, "--base", source, "--inputs", args.inputs,
                 "--ipadic", args.ipadic, "--output", destination],
                check=True,
            )
        print(f"IPADIC 2.7.0-20070801 (EUC-JP) / 基礎資産 {base}")
        print(f"HEAD SHA-256 {hashlib.sha256(expected).hexdigest()}")
        if output.read_bytes() != expected:
            raise ValueError(f"HEAD の同梱データとバイト単位で一致しません [{output}]")
        print(f"HEAD の同梱データとバイト単位で一致しました [{output}]")
    except FileExistsError:
        parser.exit(1, f"新規ディレクトリーを指定してください [{args.output_dir}]\n")
    except (OSError, ValueError) as error:
        parser.exit(1, f"{error}\n")
    except subprocess.CalledProcessError:
        parser.exit(1, "予測データの生成に失敗しました。\n")


if __name__ == "__main__":
    main()
