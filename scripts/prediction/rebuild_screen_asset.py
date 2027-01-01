#!/usr/bin/env python3
"""固定した入力から画面予測データを再生成し、HEAD の同梱データと照合します。"""

import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import subprocess
import sys
import zlib

if __package__:
    from .build_screen_asset import ASSET, ROOT, SOURCE_DIR
    from .extend_screen_asset import check_hash
else:
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
    from prediction.build_screen_asset import ASSET, ROOT, SOURCE_DIR
    from prediction.extend_screen_asset import check_hash

BASE_COMMIT = "e7426a70e3bcb1680626de855ef687ab26abc564"
PHRASE_SHA256 = "8bf2fd9d9ae30e3ba8a5a92cf46e56ee1628f5107dca671f4fce91bfce231a19"
SUPPORT = SOURCE_DIR / "optimize" / "inventory-support.json"
SUPPORT_SHA256 = "7d86a01333920f2dce2b2bb16e079b4d348879482d0133e5bb22a80410c21520"
POOL_SHA256 = "2a68ed4f4ced46f1e67206a66dedaa2e36cc841dd9b43234466dc098b350940b"
SELECTED_SHA256 = "933436c1a54dcf1faf38ab49fec31ce4a3557792d4d1920e4c5622e9810b7344"

# 検証で選んだ tpe_052 の語彙設定です。
SELECTED_INVENTORY = {
    "inventoryMinCount": 66_292,
    "inventoryMinAssociation": 0.001,
    "inventoryMaxParts": 3,
    "inventoryMaxLength": 6,
    "inventoryRetainC": True,
    "inventoryMinDocuments": 0,
    "inventorySupportWeight": 0.25,
    "inventoryTransitionMinCount": 100_000,
    "inventoryTransitionScale": 1.0,
    "inventoryMaxChunks": 33,
}


def git_asset(revision):
    result = subprocess.run(
        ["git", "--no-replace-objects", "show", f"{revision}:{ASSET.relative_to(ROOT).as_posix()}"],
        cwd=ROOT, env={**os.environ, "GIT_NO_LAZY_FETCH": "1"}, capture_output=True,
    )
    if result.returncode:
        hint = "--base に基礎資産を指定してください" if revision == BASE_COMMIT else "配布データを含む版を取得してください"
        raise ValueError(f"Git の {revision} から資産を読み出せません。{hint}。")
    return result.stdout


def write_selected_asset(base, prior, pool_path, output):
    # 連語生成側も git_asset を使うため、この段階で読み込みます。
    if __package__:
        from .optimize.inventory import AssetFactory, load_pool
    else:
        from prediction.optimize.inventory import AssetFactory, load_pool

    check_hash(pool_path, POOL_SHA256)
    pool = load_pool(pool_path)
    result = AssetFactory(base, pool, prior_path=prior).write(output, SELECTED_INVENTORY)
    check_hash(output, SELECTED_SHA256)
    return result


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
        phrase = args.output_dir / "phrase.tsv.gz"
        output = args.output_dir / ASSET.name
        for script, source, destination in (
            ("extend_screen_asset.py", base, katakana),
            ("extend_phrase_asset.py", katakana, phrase),
        ):
            subprocess.run(
                [sys.executable, SOURCE_DIR / script, "--base", source, "--inputs", args.inputs,
                 "--ipadic", args.ipadic, "--output", destination],
                check=True,
            )
        check_hash(phrase, PHRASE_SHA256)
        check_hash(SUPPORT, SUPPORT_SHA256)
        pool = args.output_dir / "pool.json"
        subprocess.run(
            [sys.executable, SOURCE_DIR / "optimize" / "inventory.py", "--base", phrase,
             "--inputs", args.inputs, "--ipadic", args.ipadic, "--fit-support", SUPPORT,
             "--output", pool],
            check=True,
        )
        result = write_selected_asset(phrase, katakana, pool, output)
        print(json.dumps(result, ensure_ascii=False))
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
