#!/usr/bin/env python3
"""固定した原文から採用済みの画面予測データを再生成し、同梱データと照合します。"""

import argparse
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

BASE_COMMIT = "19e9322dd0bbab3a289d0926c67d55be895399c7"
BASE_SHA256 = "8bf2fd9d9ae30e3ba8a5a92cf46e56ee1628f5107dca671f4fce91bfce231a19"
POOL_SHA256 = "078e61f16f18e53d6043174fd3a1066785d5f07a6a7fd9a17119bf7ab04d8c87"
SELECTED_SHA256 = "05f9cde02caa79854239b78fc2cd9e1504369cd47050244d9aa0b3d82ee59b87"

# 主探索の最良試行 tpe_027 が記録した収録設定です。
SELECTED_INVENTORY = {
    "inventoryMinCount": 3,
    "inventoryMinProbability": 0.0028944164407784224,
    "inventoryTransitionMinCount": 1,
    "inventoryTransitionScale": 0.5,
}


def git_asset(revision):
    result = subprocess.run(
        ["git", "--no-replace-objects", "show", f"{revision}:{ASSET.relative_to(ROOT).as_posix()}"],
        cwd=ROOT, env={**os.environ, "GIT_NO_LAZY_FETCH": "1"}, capture_output=True,
    )
    if result.returncode:
        raise ValueError(f"Git の {revision} から資産を読み出せません。固定版を含む履歴を取得してください。")
    return result.stdout


def main():
    # 連語の生成側も git_asset を使うため、実行時に読み込みます。
    if __package__:
        from .optimize.inventory import AssetFactory, load_pool
    else:
        from prediction.optimize.inventory import AssetFactory, load_pool

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--kwdlc", type=Path, required=True, help="京都大学ウェブ文書リードコーパスの展開先")
    parser.add_argument("--chat", type=Path, required=True, help="RealPersonaChat の real_persona_chat ディレクトリー")
    parser.add_argument("--output-dir", type=Path, required=True, help="結果を保存する新規ディレクトリー")
    args = parser.parse_args()

    try:
        args.output_dir.mkdir(parents=True)
        print(f"Python {platform.python_version()} / zlib {zlib.ZLIB_RUNTIME_VERSION}", flush=True)
        base = args.output_dir / "baseline-c.tsv.gz"
        base.write_bytes(git_asset(BASE_COMMIT))
        check_hash(base, BASE_SHA256)
        pool_path = args.output_dir / "pool.json"
        subprocess.run(
            [sys.executable, SOURCE_DIR / "optimize" / "inventory.py", "--base", base,
             "--kwdlc", args.kwdlc, "--chat", args.chat, "--output", pool_path],
            check=True,
        )
        check_hash(pool_path, POOL_SHA256)
        output = args.output_dir / ASSET.name
        result = AssetFactory(base, load_pool(pool_path)).write(output, SELECTED_INVENTORY)
        check_hash(output, SELECTED_SHA256)
        if output.read_bytes() != ASSET.read_bytes():
            raise ValueError(f"同梱データとバイト単位で一致しません [{output}]")
        print(f"ひらがな列 {len(result['chunks'])} 件、語彙 {result['words']} 件、"
              f"文脈 {result['contexts']} 件、遷移 {result['transitions']} 件、{result['bytes']} バイト")
        print(f"同梱データとバイト単位で一致しました（SHA-256 {result['sha256']}） [{output}]")
    except FileExistsError:
        parser.exit(1, f"新規ディレクトリーを指定してください [{args.output_dir}]\n")
    except (OSError, ValueError) as error:
        parser.exit(1, f"{error}\n")
    except subprocess.CalledProcessError:
        parser.exit(1, "予測データの生成に失敗しました。\n")


if __name__ == "__main__":
    main()
