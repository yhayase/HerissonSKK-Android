#!/usr/bin/env python3
"""NWC2010 の単語 n-gram 集計から配布用の画面予測データを生成します。"""

import argparse
from collections import Counter, defaultdict
import csv
from dataclasses import dataclass
import gzip
import hashlib
import json
import lzma
import os
from math import sqrt
from pathlib import Path
import re
from statistics import median
import tempfile
import unicodedata

if __package__:
    from .build_screen_asset import ASSET, HEADER, MAX_NEXT, MAX_WORDS, hiragana, token_key
else:
    from build_screen_asset import ASSET, HEADER, MAX_NEXT, MAX_WORDS, hiragana, token_key

KATAKANA = re.compile(r"[ァ-ヶ][ァ-ヶー]{1,23}")
REPEATED = re.compile(r"(.)\1\1")
ADDITIONS = 5_000
MAX_CONTEXTS = 20_000
MAX_COMPRESSED_BYTES = 508 * 1024
JAPANESE_CONTEXT = re.compile(r"[ぁ-ゖゝゞァ-ヶヽヾー々〆〇㐀-䶿一-鿿]+")
KATA_OR_HAN = re.compile(r"[ァ-ヶ々〆〇㐀-䶿一-鿿]")
BASE_SHA256 = "4964571f256601b464e3646a611dc20c8c9c949534d17dc701651c879df7d2d5"
NWC_SHA256 = {
    "1.xz": "64ceb4c2494fb3bb292bcf1270c5ae0c407bae47ab758a49f4c102f02719ce5c",
    "2.xz": "3f7899c3d7c28385423a5284f41c9a562be025015ce845df38caf9f9734e1187",
    "3.xz": "8dec643d02d5925567426c2468625c7b572cc3e45975c77b025660934ea682f6",
}
IPADIC_SHA256 = {
    "Noun.csv": "2b3079bc7e30bbd0072d30b0ca859477cc9ca63ab2306f153491ffb97ea13c6e",
    "Noun.adjv.csv": "e1be88858408754f45f4f322b15c20c4030e8f60e76af4ad98567bd374a70b4b",
    "Noun.verbal.csv": "8cef570bf12a83b8adf569d55921cfd3fa27c769b4e3ed7a3c52d60af28cc2d0",
}

# 短い読みから意図せず提示しやすい語と、ウェブサイトの表示・ナビゲーションに偏る語を除きます。
BLOCKED_PARTS = (
    "アダルト", "ポルノ", "セックス", "オナニ", "フェラチオ",
    "マスターベーション", "ペニス", "バイブレーター", "アナル", "セフレ", "ソープランド",
    "ロリコン", "ロリータ", "レイプ", "スカトロ", "チンポ", "マンコ",
    "パイパン", "パイズリ", "オッパイ", "エッチ", "デリヘル", "テレクラ", "ヘルス嬢",
    "トラックバック", "アフィリエイト", "プライバシーポリシー",
    "サイトマップ", "ページトップ", "トップページ", "ブログランキング", "ケータイサイト",
    "ブログロール", "ソーシャルブックマーク", "メルマガ", "セクハラ",
)
BLOCKED_PREFIXES = ("エロ", "レープ", "チンコ")
BLOCKED_TERMS = frozenset({
    "コチラ", "ココカラ", "コンニチハ", "ゴザイマス", "ヨロシク", "オメデトウ",
    "アリガトウ", "バカ", "アホ", "クソ", "キチガイ", "メクラ",
    "カタワ", "ガイジ", "ブス", "デブ", "シネ", "ウザイ", "キモイ", "イジメ", "ホモ", "グロ",
    "トラバ", "スマソ", "リンクフリー", "リンクバナー", "バナーリンク", "フェラ",
})
WEB_TRANSITION_TARGETS = frozenset({
    "ページ", "サイト", "ブログ", "カテゴリ", "カテゴリー", "リンク", "クリック", "バナー",
    "コンテンツ", "ランキング", "ウェブサイト", "ホームページ", "プライバシー", "ポリシー",
})
WEB_TRANSITIONS = {("メール", "マガジン")}


@dataclass(frozen=True)
class Candidate:
    surface: str
    frequency: int
    dictionary: bool

    @property
    def key(self):
        return hiragana(self.surface), self.surface


def grams(path, order):
    with lzma.open(path, "rt", encoding="utf-8", newline="\n") as stream:
        for line in stream:
            text, raw = line.rstrip("\n").split("\t")
            tokens = text.split(" ")
            if len(tokens) != order or any(not token for token in tokens):
                raise ValueError(f"{order}-gram の列数が不正です [{line!r}]")
            yield tokens, int(raw)


def normalized(surface):
    return unicodedata.normalize("NFKC", surface)


def katakana(surface):
    return (
        KATAKANA.fullmatch(surface)
        and surface[0] not in "ァィゥェォッャュョヮヵヶ"
        and not REPEATED.search(surface)
        and len(set(surface)) > 1
        and token_key(hiragana(surface), surface, "kata") is not None
    )


def ipadic_nouns(path):
    common = set()
    for name in IPADIC_SHA256:
        with (path / name).open(encoding="euc_jp", newline="") as stream:
            for row in csv.reader(stream):
                surface = normalized(row[0])
                if katakana(surface) and hiragana(row[11]) == hiragana(surface):
                    common.add(surface)
    return common


def read_base(path):
    words, transitions = {}, defaultdict(dict)
    with gzip.open(path, "rt", encoding="utf-8") as stream:
        if stream.readline().rstrip("\n") != HEADER:
            raise ValueError("基礎資産の形式が不正です")
        for line in stream:
            kind, first, second, *rest = line.rstrip("\n").split("\t")
            if kind == "L":
                words[first, second] = (rest[0], int(rest[1]), int(rest[2]))
            elif kind == "T":
                transitions[first][second, rest[0]] = int(rest[1])
            else:
                raise ValueError(f"基礎資産の行が不正です [{line!r}]")
    return words, transitions


def blocked_surface(surface):
    return (
        surface in BLOCKED_TERMS
        or surface.startswith(BLOCKED_PREFIXES)
        or any(part in surface for part in BLOCKED_PARTS)
    )


def eligible(surface, count, nouns):
    if not katakana(surface) or blocked_surface(surface):
        return False
    if surface in nouns:
        return True
    return len(surface) >= 4 or (len(surface) == 3 and count >= 10_000)


def compounds(path, raw_words, nouns):
    for (left, right), count in grams(path, 2):
        if count < 2_500 or len(left) < 2 or len(right) < 2:
            continue
        if not all(KATAKANA.fullmatch(normalized(part)) for part in (left, right)):
            continue
        left, right = normalized(left), normalized(right)
        joined = left + right
        if not katakana(joined) or blocked_surface(joined):
            continue
        if not (eligible(left, raw_words[left], nouns) and eligible(right, raw_words[right], nouns)):
            continue
        # 両側の語で一定割合を占める連接を使い、単に頻出する隣接語を抑えます。
        if joined not in nouns and count * 100 < max(raw_words[left], raw_words[right]):
            continue
        yield left, right, count


def choose_words(paths, base_words, nouns):
    raw_words = Counter()
    for (surface,), count in grams(paths[0], 1):
        raw_words[normalized(surface)] += count
    pairs = defaultdict(Counter)
    for left, right, count in compounds(paths[1], raw_words, nouns):
        pairs[left + right][left, right] += count
    # 同じ表記の分割あり・なしの集計は大きい方を使います。
    candidates = []
    existing_surfaces = {surface for _, surface in base_words}
    for surface in raw_words.keys() | pairs.keys():
        if surface in existing_surfaces:
            continue
        count = max(raw_words[surface], sum(pairs[surface].values()) if surface in pairs else 0)
        if surface in pairs or eligible(surface, count, nouns):
            candidates.append(Candidate(surface, count, surface in nouns))
    candidates.sort(key=lambda word: (-word.frequency * (2 if word.dictionary else 1), word.surface))
    chosen = candidates[:ADDITIONS]
    if len(chosen) < ADDITIONS:
        raise ValueError(f"追加語の候補が不足しています [{len(chosen)}]")
    return raw_words, chosen, {pair: word.surface for word in chosen for pair in pairs.get(word.surface, {})}


def frequency_scale(raw_words, base_words, nouns):
    overlap = [
        (frequency, raw_words[surface])
        for (_, surface), (kind, frequency, _) in base_words.items()
        if kind == "kata" and frequency > 0 and raw_words[surface] and surface in nouns
    ]
    old = median(item[0] for item in overlap)
    new = median(item[1] for item in overlap)
    cap = max(item[0] for item in overlap)
    return old, new, cap, len(overlap)


def calibrated_frequency(count, scale):
    old, new, cap, _ = scale
    return min(cap, max(1, round(old * sqrt(count / new))))


def context_data(paths, base_words, base_transitions, chosen, pairs):
    # 表記だけで読みが一意に決まる語を使います。
    known = defaultdict(list)
    for key in base_words:
        known[key[1]].append(key)
    known = {surface: keys[0] for surface, keys in known.items() if len(keys) == 1}
    known.update((word.surface, word.key) for word in chosen)
    added_surfaces = {word.surface for word in chosen}
    anchors = {
        surface for surface in known
        if JAPANESE_CONTEXT.fullmatch(surface) and KATA_OR_HAN.search(surface)
    }

    def add(rows, previous, target, count):
        if previous not in anchors or target not in known:
            return
        if previous not in added_surfaces and target not in added_surfaces:
            return
        if target in WEB_TRANSITION_TARGETS or (previous, target) in WEB_TRANSITIONS:
            return
        if any(blocked_surface(surface) for surface in (previous, target, previous + target)):
            return
        # 一語になる連接は語彙として扱い、構成語の間の遷移は足しません。
        if (previous, target) in pairs:
            return
        rows["a:" + previous][known[target]] += count

    calibration = []
    bigrams = defaultdict(Counter)
    for tokens, count in grams(paths[1], 2):
        left, right = map(normalized, tokens)
        old = base_transitions.get("a:" + left, {}).get(known.get(right))
        if old:
            calibration.append(count / old)
        add(bigrams, left, right, count)

    trigrams = defaultdict(Counter)
    for tokens, count in grams(paths[2], 3):
        left, center, right = map(normalized, tokens)
        compound_left = pairs.get((left, center))
        compound_right = pairs.get((center, right))
        if compound_left:
            add(trigrams, compound_left, right, count)
        if compound_right:
            add(trigrams, left, compound_right, count)
    # 同じ連接の2種類の集計が重なるため、大きい方を使います。
    for context, counts in trigrams.items():
        for key, count in counts.items():
            bigrams[context][key] = max(bigrams[context][key], count)
    return bigrams, median(calibration), len(calibration)


def model_text(words, transitions):
    lines = [HEADER]
    for (reading, surface), (kind, count, opening) in sorted(words.items()):
        lines.append(f"L\t{reading}\t{surface}\t{kind}\t{count}\t{opening}")
    for context, counts in sorted(transitions.items()):
        for (reading, surface), count in sorted(counts.items(), key=lambda row: (-row[1], row[0])):
            lines.append(f"T\t{context}\t{reading}\t{surface}\t{count}")
    return ("\n".join(lines) + "\n").encode(), len(transitions), sum(map(len, transitions.values()))


def ranked_transitions(words, base_transitions, contexts, raw_words, divisor):
    ranked = []
    for context, counts in contexts.items():
        retained = base_transitions.get(context, {})
        previous = context[2:]
        for key, count in counts.items():
            if key not in words or key in retained:
                continue
            weight = min(100, round(count / divisor))
            if weight < 2:
                continue
            # 片方の語の頻度だけで過大に評価しないようにします。
            marginals = max(raw_words.get(previous, 0), raw_words.get(key[1], 0), count)
            affinity = min(1, sqrt(20 * count / marginals))
            ranked.append((-(weight * affinity), -count, context, key, weight))
    return sorted(ranked)


def compact_text(words, transitions, ranked):
    available = Counter({context: len(row) for context, row in transitions.items()})
    eligible = []
    for _, _, context, key, count in ranked:
        if context not in available and len(available) == MAX_CONTEXTS:
            continue
        if available[context] < MAX_NEXT:
            available[context] += 1
            eligible.append((context, key, count))

    def compile_prefix(size):
        rows = {context: dict(targets) for context, targets in transitions.items()}
        for context, key, count in eligible[:size]:
            rows.setdefault(context, {})[key] = count
        content, keys, count = model_text(words, rows)
        return gzip.compress(content, compresslevel=9, mtime=0), keys, count

    # 実際に圧縮して上限を照合するため、gzip の変動で超過しません。
    best = compile_prefix(0)
    if len(best[0]) > MAX_COMPRESSED_BYTES:
        raise ValueError("語彙と既存遷移だけで圧縮サイズの上限を超えています")
    left, right = 1, len(eligible)
    while left <= right:
        middle = (left + right) // 2
        candidate = compile_prefix(middle)
        if len(candidate[0]) <= MAX_COMPRESSED_BYTES:
            left = middle + 1
            best = candidate
        else:
            right = middle - 1
    return best


def check_hash(path, expected):
    with path.open("rb") as stream:
        actual = hashlib.file_digest(stream, "sha256").hexdigest()
    if actual != expected:
        raise ValueError(f"固定版と SHA-256 が一致しません [{path}]")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", type=Path, required=True, help="青空文庫の基礎資産")
    parser.add_argument("--inputs", type=Path, required=True, help="NWC2010 の1.xz〜3.xzの保存先")
    parser.add_argument("--ipadic", type=Path, required=True, help="EUC-JP 版 IPADIC の CSV 保存先")
    parser.add_argument("--output", type=Path, default=ASSET, help="配布用 gzip の生成先")
    args = parser.parse_args()

    check_hash(args.base, BASE_SHA256)
    for name, expected in NWC_SHA256.items():
        check_hash(args.inputs / name, expected)
    for name, expected in IPADIC_SHA256.items():
        check_hash(args.ipadic / name, expected)
    paths = [args.inputs / name for name in NWC_SHA256]
    base_words, transitions = read_base(args.base)
    if len(base_words) != MAX_WORDS or sum(map(len, transitions.values())) != 66_859:
        raise ValueError("基礎資産の件数が不正です")
    nouns = ipadic_nouns(args.ipadic)
    raw_words, chosen, pairs = choose_words(paths, base_words, nouns)
    scale = frequency_scale(raw_words, base_words, nouns)
    words = dict(base_words)
    words.update((word.key, ("kata", calibrated_frequency(word.frequency, scale), 0)) for word in chosen)
    contexts, divisor, matched = context_data(paths, base_words, transitions, chosen, pairs)
    ranked = ranked_transitions(words, transitions, contexts, raw_words, divisor)
    blob, keys, rows = compact_text(words, transitions, ranked)
    with tempfile.NamedTemporaryFile(dir=args.output.parent, delete=False) as stream:
        temporary_path = Path(stream.name)
        try:
            stream.write(blob)
            stream.close()
            temporary_path.chmod(0o644)
            os.replace(temporary_path, args.output)
        finally:
            temporary_path.unlink(missing_ok=True)
    print(json.dumps({
        "words": len(words), "contexts": keys, "transitions": rows, "bytes": len(blob),
        "sha256": hashlib.sha256(blob).hexdigest(), "frequency_scale": scale,
        "context_scale": divisor, "context_overlap": matched,
    }, ensure_ascii=False))


if __name__ == "__main__":
    main()
