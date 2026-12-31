#!/usr/bin/env python3
"""固定版 NWC2010 の 2・3-gram から短いかな連接を追加します。"""

import argparse
from collections import Counter, defaultdict
import csv
import gzip
import hashlib
import io
import json
import re
from pathlib import Path

if __package__:
    from .build_screen_asset import MAX_NEXT
    from .extend_screen_asset import (
        IPADIC_SHA256, MAX_CONTEXTS, NWC_SHA256, check_hash, grams, model_text, read_base,
    )
    from .rebuild_screen_asset import git_asset
else:
    from build_screen_asset import MAX_NEXT
    from extend_screen_asset import (
        IPADIC_SHA256, MAX_CONTEXTS, NWC_SHA256, check_hash, grams, model_text, read_base,
    )
    from rebuild_screen_asset import git_asset

BASE_COMMIT = "e62b93483fd8e72a9d31b3eee7a092f55cd7df9a"
BASE_SHA256 = "c9b078c19088ec3426831a5983ea070b2932f363ea94039d88fe0f2dff1e14c5"
IPADIC_FILES = {
    "Auxil.csv": "076f1efe2f1981a6172dba931e10b8d2e514a2d2814dd64c74e347a62dac462a",
    "Verb.csv": "c61a0174fa0081eff979eda28fc74ba4ff3563b723f435d77ea2b378bc1e494f",
    "Postp.csv": "09d6c1873321edd52421735302eb800f66ae2d5e5bbcb24d7d88fe4a4ffbbf2e",
    "Noun.verbal.csv": IPADIC_SHA256["Noun.verbal.csv"],
}
MAX_CHUNKS = 32
MAX_COMPRESSED_BYTES = 512 * 1024
MIN_CHUNK_COUNT = 2_000_000
MIN_ANCHOR_COUNT = 100_000
MAX_ANCHOR_ROWS = 160
MAX_SUFFIX_CONTEXTS = 40
COUNT_SCALE = 15_854.75
MAX_FREQUENCY = 3_000

# 助動詞の活用、補助動詞、および「する」の活用に収まる連接に絞ります。
POLITE = (("ます",), ("まし", "た"), ("ませ", "ん"))
COPULA = (("でし", "た"), ("だっ", "た"), ("で", "ある"), ("で", "ない"))
ASPECT = (("いる",), ("い", "ます"), ("い", "た"), ("い", "ない"))
SURU = (*POLITE, ("た",), ("ない",), ("なかっ", "た"), ("て", "いる"))
CHUNK_PATTERNS = (
    *POLITE[1:], *COPULA,
    *((particle, *ending) for particle in ("て", "で") for ending in ASPECT),
    *(("し", *ending) for ending in SURU),
)
AUXILIARY_LEMMAS = {
    "まし": "ます", "ませ": "ます", "ます": "ます", "た": "た", "ん": "ん",
    "でし": "です", "だっ": "だ", "ない": "ない", "なかっ": "ない",
}
HIRAGANA = re.compile(r"[ぁ-ゖ]+")


def dictionary_data(path):
    forms = set()
    stems = set()
    verbal_nouns = set()
    for name in IPADIC_FILES:
        with (path / name).open(encoding="euc_jp", newline="") as stream:
            for row in csv.reader(stream):
                surface, pos, subtype, inflection, lemma = row[0], row[4], row[5], row[9], row[10]
                if pos == "助動詞" and AUXILIARY_LEMMAS.get(surface) == lemma:
                    forms.add(surface)
                elif pos == "助詞" and (
                    subtype == "接続助詞" and surface in ("て", "で")
                    or subtype == "格助詞" and surface == "が"
                ):
                    forms.add(surface)
                elif pos == "動詞" and subtype == "自立" and inflection == "連用形":
                    if HIRAGANA.fullmatch(surface):
                        stems.add(surface)
                    if (surface, lemma) == ("し", "する"):
                        forms.add(surface)
                elif pos == "動詞" and subtype == "非自立" and (
                    (surface, lemma) in (("い", "いる"), ("いる", "いる"), ("ある", "ある"))
                ):
                    forms.add(surface)
                elif pos == "名詞" and subtype == "サ変接続":
                    verbal_nouns.add(surface)
    return forms, stems, verbal_nouns


def corpus_counts(paths, forms, stems, anchors):
    patterns = {pattern for pattern in CHUNK_PATTERNS if all(part in forms for part in pattern)}
    endings = [ending for ending in POLITE if all(part in forms for part in ending)]
    stem_patterns = {(stem, *ending) for stem in stems for ending in endings}
    # 4-gram が必要な連接は、先頭3形態素の頻度と後半の比率から推定します。
    anchor_patterns = {("し", *ending) for ending in endings if "し" in forms}
    anchor_heads = {pattern[:2] for pattern in anchor_patterns}
    suffix_patterns = {
        ("が", stem, ending[0]) for stem in stems if len(stem) == 2 and "が" in forms for ending in endings
    }
    tracked = patterns | stem_patterns | suffix_patterns
    tracked |= {pattern[:2] for pattern in tracked if len(pattern) == 3}
    gram_counts = Counter()
    anchor_prefixes = defaultdict(Counter)
    for order, path in enumerate(paths, start=2):
        for tokens, count in grams(path, order):
            parts = tuple(tokens)
            if parts in tracked:
                gram_counts[parts] += count
            if order == 3 and parts[0] in anchors and parts[1:] in anchor_heads:
                anchor_prefixes[parts[0]][parts[1:]] += count
    chunk_counts = Counter({"".join(pattern): gram_counts[pattern] for pattern in patterns})
    successors = defaultdict(Counter)
    for stem, *ending in stem_patterns:
        target = "".join(ending)
        exact = gram_counts[stem, *ending]
        if exact:
            successors["s:" + stem[-3:]][target] += exact
        prefix = gram_counts["が", stem, ending[0]]
        if prefix:
            successors["s:が" + stem][target] = estimate_count(prefix, exact, gram_counts[stem, ending[0]])
    for anchor, prefixes in anchor_prefixes.items():
        for pattern in anchor_patterns:
            prefix = prefixes[pattern[:2]]
            successors["a:" + anchor]["".join(pattern)] = (
                prefix if len(pattern) == 2 else estimate_count(prefix, gram_counts[pattern], gram_counts[pattern[:2]])
            )
    return chunk_counts, successors


def estimate_count(prefix, full, matching_prefix):
    return round(prefix * min(1, full / matching_prefix)) if matching_prefix else 0


def add_chunks(base_words, base_transitions, chunk_counts, successors):
    # 「ます」は基礎資産の頻度を保持し、同じ丁寧体の後続語として扱います。
    selected = [surface for surface, count in sorted(chunk_counts.items(), key=lambda item: (-item[1], item[0]))
                if count >= MIN_CHUNK_COUNT][:MAX_CHUNKS]
    if ("ます", "ます") in base_words:
        selected.append("ます")
    words = dict(base_words)
    for surface in selected:
        key = (surface, surface)
        if key in base_words:
            _, count, opening = base_words[key]
        else:
            count, opening = min(MAX_FREQUENCY, round(chunk_counts[surface] / COUNT_SCALE)), 0
        words[key] = ("chunk", count, opening)

    # 既存の末尾文脈のうち、後続する丁寧体の総出現回数が多いものを使います。
    suffixes = sorted(
        (-sum(counts.values()), context) for context, counts in successors.items()
        if context.startswith("s:") and context in base_transitions
    )
    selected_suffixes = {context for _, context in suffixes[:MAX_SUFFIX_CONTEXTS]}
    ranked = sorted(
        (-count, context, (surface, surface))
        for context, counts in successors.items() for surface, count in counts.items()
        if surface in selected and count >= MIN_ANCHOR_COUNT
        and (context.startswith("a:") or context in selected_suffixes)
    )
    transitions = {context: dict(targets) for context, targets in base_transitions.items()}
    added = defaultdict(dict)
    anchor_rows = 0
    for negative_count, context, key in ranked:
        old = transitions.get(context, {})
        if context.startswith("a:"):
            new = len(added.get(context, {}).keys() - old.keys())
            if anchor_rows == MAX_ANCHOR_ROWS or key not in old and len(old) + new >= MAX_NEXT:
                continue
            anchor_rows += 1
        weight = min(100, round(-negative_count / COUNT_SCALE))
        added[context][key] = max(old.get(key, 0), weight)
    for context, additions in added.items():
        # 各文脈に収まる範囲で既存の遷移を保持します。
        merged = dict(additions)
        old = transitions.get(context, {})
        for key in sorted(old.keys() - additions.keys(), key=lambda key: (-old[key], key)):
            if len(merged) == MAX_NEXT:
                break
            merged[key] = old[key]
        transitions[context] = merged
    return words, transitions


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", type=Path, help="省略時は Git の固定版の配布資産を使用します")
    parser.add_argument("--inputs", type=Path, required=True, help="NWC2010 の 2.xz と 3.xz の保存先")
    parser.add_argument("--ipadic", type=Path, required=True, help="EUC-JP 版 IPADIC の CSV の保存先")
    parser.add_argument("--output", type=Path, required=True, help="圧縮資産の新規生成先")
    args = parser.parse_args()

    try:
        if args.output.exists():
            raise ValueError(f"新規ファイルを指定してください [{args.output}]")
        base = args.base.read_bytes() if args.base else git_asset(BASE_COMMIT)
        if hashlib.sha256(base).hexdigest() != BASE_SHA256:
            raise ValueError("基礎資産が固定版と SHA-256 で一致しません")
        paths = [args.inputs / name for name in ("2.xz", "3.xz")]
        for path in paths:
            check_hash(path, NWC_SHA256[path.name])
        for name, digest in IPADIC_FILES.items():
            check_hash(args.ipadic / name, digest)

        base_words, transitions = read_base(io.BytesIO(base))
        forms, stems, verbal_nouns = dictionary_data(args.ipadic)
        counts, successors = corpus_counts(paths, forms, stems, verbal_nouns)
        words, transitions = add_chunks(base_words, transitions, counts, successors)
        content, contexts, rows = model_text(words, transitions)
        blob = gzip.compress(content, compresslevel=9, mtime=0)
        if len(blob) > MAX_COMPRESSED_BYTES or contexts > MAX_CONTEXTS:
            raise ValueError("画面予測の資産の上限を超えています")
        with args.output.open("xb") as stream:
            stream.write(blob)
        print(json.dumps({
            "words": len(words), "added_words": len(words) - len(base_words),
            "contexts": contexts, "transitions": rows, "bytes": len(blob),
            "sha256": hashlib.sha256(blob).hexdigest(),
            "chunk_counts": dict(sorted(counts.items())),
        }, ensure_ascii=False))
    except (OSError, ValueError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
