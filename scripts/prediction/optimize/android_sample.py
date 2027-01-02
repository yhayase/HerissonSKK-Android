"""調整用 TSV と任意のスモーク用 TSV から Android の同等性確認用の文を選びます。"""

import argparse
from collections import Counter
from itertools import groupby
from pathlib import Path

from .corpus import COLUMNS

# 手入力、変換、変換できない活用形の補完を確認する合成例です。
SMOKE = (
    "tune\tweb\tweb-smoke\t1\t東京\tとうきょう\n"
    "tune\tweb\tweb-smoke\t1\tに\tに\n"
    "tune\tweb\tweb-smoke\t1\t行きました\t-\n"
    "tune\tweb\tweb-smoke\t1\t。\t。\n"
    "tune\tweb\tweb-smoke\t2\tそれでは\tそれでは\n"
    "tune\tweb\tweb-smoke\t2\tまた\tまた\n"
    "tune\tweb\tweb-smoke\t2\t明日\tあした\n"
    "tune\tweb\tweb-smoke\t2\t。\t。\n"
    "tune\tchat\tchat-smoke\t1\tありがとう\tありがとう\n"
    "tune\tchat\tchat-smoke\t1\t！\t！\n"
    "tune\tchat\tchat-smoke\t2\t映画\tえいが\n"
    "tune\tchat\tchat-smoke\t2\tは\tは\n"
    "tune\tchat\tchat-smoke\t2\t好き\tすき\n"
    "tune\tchat\tchat-smoke\t2\tですか\tですか\n"
    "tune\tchat\tchat-smoke\t2\t？\t？\n"
    "tune\tchat\tchat-smoke\t3\t努力\tどりょく\n"
    "tune\tchat\tchat-smoke\t3\tしませんか\tしませんか\n"
    "tune\tchat\tchat-smoke\t3\t？\t？\n"
)


def input_lines(path):
    with path.open(encoding="utf-8") as stream:
        if stream.readline().rstrip("\n").split("\t") != list(COLUMNS):
            raise ValueError(f"TSV の見出しが不正です（{path}）")
        yield from stream


def write_parity(tune, output, smoke=None):
    counts = Counter()
    selected = []
    for key, batch in groupby(input_lines(tune), key=lambda row: tuple(row.split("\t", 4)[:4])):
        split, domain, _doc, _sentence = key
        rows = list(batch)
        if split != "tune" or domain not in {"chat", "web"}:
            raise ValueError(f"調整用 TSV の分割が不正です（{key}）")
        if counts[domain] == 6:
            continue
        # 手入力による変換がある文を各ドメインから選び、長い英数入力を避けます。
        intents = [row.rstrip("\n").split("\t")[4:] for row in rows]
        if any(reading == "-" or len(surface) > 9 for surface, reading in intents):
            continue
        if not any(surface != reading for surface, reading in intents):
            continue
        counts[domain] += 1
        selected.extend(rows)
    if counts != {"web": 6, "chat": 6}:
        raise ValueError("同等性確認用の文を各ドメインから 6 件ずつ選べません")
    extra = "".join(input_lines(smoke)) if smoke is not None else SMOKE
    output.write_text("\t".join(COLUMNS) + "\n" + "".join(selected) + extra, encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tune", type=Path, required=True)
    parser.add_argument("--smoke", type=Path, help="既定の合成例を置き換える TSV")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    try:
        write_parity(args.tune, args.output, args.smoke)
    except (OSError, ValueError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
