#!/usr/bin/env python3
"""固定した原文から採用済みの画面予測データを再生成し、同梱データと照合します。"""

import argparse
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

SELECTION = SOURCE_DIR / "optimize" / "selection.json"


def git_asset(revision):
    result = subprocess.run(
        ["git", "--no-replace-objects", "show", f"{revision}:{ASSET.relative_to(ROOT).as_posix()}"],
        cwd=ROOT, env={**os.environ, "GIT_NO_LAZY_FETCH": "1"}, capture_output=True,
    )
    if result.returncode:
        raise ValueError(f"Git の {revision} から資産を読み出せません。固定版を含む履歴を取得してください。")
    return result.stdout


def main():
    # 旧版の連語生成も git_asset を使うため、実行時に読み込みます。
    if __package__:
        from .optimize.inventory import AssetFactory, load_fixed_pool
    else:
        from prediction.optimize.inventory import AssetFactory, load_fixed_pool

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--c-asset", type=Path, required=True, help="集計時の基準 C の配布資産")
    parser.add_argument("--prior-asset", type=Path, required=True, help="連語追加前の基準 A の配布資産")
    inputs = parser.add_mutually_exclusive_group(required=True)
    inputs.add_argument("--pool", type=Path, help="集計済みの固定連語候補")
    inputs.add_argument("--kwdlc", type=Path, help="京都大学ウェブ文書リードコーパスの展開先")
    parser.add_argument("--chat", type=Path, help="RealPersonaChat の real_persona_chat ディレクトリー")
    parser.add_argument("--output-dir", type=Path, required=True, help="結果を保存する新規ディレクトリー")
    args = parser.parse_args()
    if (args.kwdlc is None) != (args.chat is None):
        parser.error("--kwdlc と --chat を一緒に指定してください")

    try:
        args.output_dir.mkdir(parents=True)
        print(f"Python {platform.python_version()} / zlib {zlib.ZLIB_RUNTIME_VERSION}", flush=True)
        selected = json.loads(SELECTION.read_text(encoding="utf-8"))
        check_hash(args.c_asset, selected["cAssetSha256"])
        check_hash(args.prior_asset, selected["priorAssetSha256"])
        pool_path = args.pool
        if pool_path is None:
            pool_path = args.output_dir / "pool.json"
            subprocess.run(
                [sys.executable, SOURCE_DIR / "optimize" / "inventory.py", "--fixed-phrases",
                 "--base", args.c_asset, "--kwdlc", args.kwdlc, "--chat", args.chat, "--output", pool_path],
                check=True,
            )
        check_hash(pool_path, selected["poolSha256"])
        pool = load_fixed_pool(pool_path)
        phrases = set(selected["selectedPhrases"])
        surfaces = {entry["surface"] for entry in pool["candidates"]}
        if len(phrases) != len(selected["selectedPhrases"]) or not phrases <= surfaces:
            raise ValueError("収録連語の一覧に重複または候補外の連語があります")
        config = {**selected["inventory"],
                  **{f"phrase_{surface}": surface in phrases for surface in surfaces}}
        output = args.output_dir / ASSET.name
        result = AssetFactory(args.c_asset, pool, prior_path=args.prior_asset).write(output, config)
        check_hash(output, selected["assetSha256"])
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
