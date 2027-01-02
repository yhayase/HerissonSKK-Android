#!/usr/bin/env python3
"""訓練用の原文から、単語境界が一致するひらがな連語の出現頻度と直前文脈を集計します。"""

import argparse
from collections import Counter, defaultdict
import csv
import gzip
import hashlib
import io
import itertools
import json
import math
import os
from pathlib import Path
import re
import subprocess
import sys

if __package__ and "." in __package__:
    from . import corpus
    from .. import extend_phrase_asset as phrase
    from .. import extend_screen_asset as screen
else:
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
    from prediction import extend_phrase_asset as phrase
    from prediction import extend_screen_asset as screen
    from prediction.optimize import corpus


POOL_VERSION = 3
FIXED_POOL_VERSION = 4
MIN_PHRASE_COUNT = 5
MIN_PHRASE_PROBABILITY = 0.0005
PHRASE_COUNT = 3_512
HERE = Path(__file__).resolve().parent
FIT_MANIFEST = "corpus-fit.tsv"
EXCLUDED_MANIFESTS = (
    "corpus-splits.tsv", "corpus-holdout.tsv", "corpus-holdout-fresh.tsv", "corpus-holdout-direct.tsv",
)
CONTEXT_SUFFIXES = 3
SHA256 = re.compile(r"[0-9a-f]{64}")


def excluded_manifests():
    return {name: corpus.digest(HERE / name) for name in EXCLUDED_MANIFESTS}


def fit_books(kwdlc, chat):
    path = HERE / FIT_MANIFEST
    with path.open(encoding="ascii", newline="") as stream:
        header = stream.readline().rstrip("\n")
        hashes = stream.read().splitlines()
    if header != "doc_sha256" or not hashes or any(not SHA256.fullmatch(digest) for digest in hashes):
        raise ValueError("訓練用の文書ハッシュが不正です")
    fit = set(hashes)
    if len(fit) != len(hashes):
        raise ValueError("訓練用の文書ハッシュが重複しています")
    manifests = excluded_manifests()
    for name in manifests:
        with (HERE / name).open(encoding="utf-8", newline="") as stream:
            excluded = {row["doc_sha256"] for row in csv.DictReader(stream, delimiter="\t")}
        if fit & excluded:
            raise ValueError("訓練用文書が調整・評価用の分割と重複しています")

    web_ids = {f"web-{path.stem}" for path in (kwdlc / "org").glob("*/*.org")}
    chat_ids = {f"chat-{path.stem}" for path in (chat / "dialogues").glob("*.json")}
    books = {book for book in web_ids | chat_ids if corpus.text_digest(book) in fit}
    if len(books) != len(fit):
        raise ValueError(f"訓練用の原文が見つからない文書があります（{len(fit) - len(books)} 件）")
    return books, corpus.digest(path), manifests


def token_spans(lines):
    dictionary = os.environ.get("MECAB_IPADIC", "/var/lib/mecab/dic/ipadic-utf8")
    size = max(8192, max(len(line) for line in lines) + 2)
    process = subprocess.run(
        ["mecab", "-r", os.devnull, "-d", dictionary, "-b", str(size),
         "-F", "%ps\\t%pe\\t%m\\n", "-U", "%ps\\t%pe\\t%m\\n", "-E", "EOS\\n"],
        input=b"".join(line + b"\n" for line in lines), capture_output=True, check=True,
    )
    # MeCab の位置は UTF-8 のバイト単位です。原文と照合して文字位置に直します。
    rows = iter(process.stdout.split(b"\n"))
    for line in lines:
        spans = []
        byte_end = end = 0
        for row in rows:
            if row == b"EOS":
                if line[byte_end:].decode().strip():
                    raise ValueError("MeCab の結果に原文の末尾がありません")
                yield spans
                break
            if not row:
                raise ValueError("MeCab が返した行数が原文と一致しません")
            first, last, surface = row.split(b"\t", 2)
            byte_begin, next_byte_end = int(first), int(last)
            if not byte_end <= byte_begin < next_byte_end <= len(line) or line[byte_begin:next_byte_end] != surface:
                raise ValueError("MeCab の単語位置が原文と一致しません")
            gap = line[byte_end:byte_begin].decode()
            if gap.strip():
                raise ValueError("MeCab の結果に原文の一部がありません")
            surface = surface.decode()
            begin = end + len(gap)
            end = begin + len(surface)
            spans.append((begin, end, surface))
            byte_end = next_byte_end
        else:
            raise ValueError("MeCab が返した行数が原文と一致しません")
    if list(rows) != [b""]:
        raise ValueError("MeCab が返した行数が原文と一致しません")


def hiragana_runs(spans):
    run = []
    for begin, end, surface in spans:
        is_hiragana = phrase.HIRAGANA.fullmatch(surface)
        if run and (not is_hiragana or run[-1][1] != begin):
            yield run
            run = []
        if is_hiragana:
            run.append((begin, end))
    if run:
        yield run


def analyze_lines(lines):
    while batch := list(itertools.islice(lines, 2_048)):
        spans = token_spans([line.encode() for line in batch])
        for line, line_spans in zip(batch, spans, strict=True):
            yield line, hiragana_runs(line_spans)


def substring_runs(line):
    for match in phrase.HIRAGANA.finditer(line):
        yield [(index, index + 1) for index in range(match.start(), match.end())]


def count_runs(lines_with_runs, anchors, *, min_words):
    counts = Counter()
    initial_counts = Counter()
    successors = defaultdict(Counter)
    anchor_widths = defaultdict(set)
    for anchor in anchors:
        anchor_widths[anchor[-1]].add(len(anchor))
    anchor_widths = {last: sorted(widths) for last, widths in anchor_widths.items()}
    for line, runs in lines_with_runs:
        initial_counts.update(line)
        for run in runs:
            for index in range(len(run) - min_words + 1):
                start = run[index][0]
                previous = line[max(0, start - CONTEXT_SUFFIXES):start]
                contexts = [
                    "s:" + previous[-width:]
                    for width in range(1, len(previous) + 1)
                    if phrase.HIRAGANA.fullmatch(previous[-width:])
                ]
                if start:
                    for width in anchor_widths.get(line[start - 1], ()):
                        if width > start:
                            break
                        anchor = line[start - width:start]
                        if anchor in anchors:
                            contexts.append("a:" + anchor)
                for _, stop in run[index + min_words - 1:]:
                    surface = line[start:stop]
                    counts[surface] += 1
                    if contexts:
                        successors[surface].update(contexts)
    return counts, initial_counts, successors


def candidate_entries(counts, initials, successors, min_count, min_probability):
    return [
        {
            "surface": surface,
            "count": count,
            "association": count / initials[surface[0]],
            "successors": dict(sorted(successors.get(surface, {}).items())),
        }
        for surface, count in sorted(counts.items())
        if count >= min_count and count / initials[surface[0]] >= min_probability
    ]


def count_substrings(lines, anchors):
    counts, initials, successors = count_runs(
        ((line, substring_runs(line)) for line in lines), anchors, min_words=1,
    )
    return candidate_entries(counts, initials, successors, 1, 0)


def count_phrases(lines, anchors):
    counts, initials, successors = count_runs(analyze_lines(iter(lines)), anchors, min_words=2)
    candidates = candidate_entries(counts, initials, successors, MIN_PHRASE_COUNT, MIN_PHRASE_PROBABILITY)
    used_initials = sorted({entry["surface"][0] for entry in candidates})
    return candidates, {initial: initials[initial] for initial in used_initials}, len(counts)


def verify_candidate_count(candidates):
    if len(candidates) != PHRASE_COUNT:
        raise ValueError(f"連語候補数が一致しません（{len(candidates):,} 件、期待値 {PHRASE_COUNT:,} 件）")


def build_pool(base, kwdlc, chat, *, fixed_phrases=False):
    books, fit_sha256, manifests = fit_books(kwdlc, chat)
    documents = corpus.indexed(itertools.chain(
        corpus.read_kwdlc(kwdlc, books),
        corpus.read_chat(chat, {book for book in books if book.startswith("chat-")}),
    ), books)
    base_data = base.read_bytes()
    _, transitions = screen.read_base(io.BytesIO(base_data))
    anchors = {key[2:] for key in transitions if key.startswith("a:") and len(key) > 2}
    fit_corpus = hashlib.sha256()

    def fit_lines():
        for book, document in sorted(documents.items()):
            text = json.dumps((book, document.lines), ensure_ascii=False, separators=(",", ":"))
            fit_corpus.update((text + "\n").encode())
            yield from document.lines

    pool = {
        "version": FIXED_POOL_VERSION if fixed_phrases else POOL_VERSION,
        "base_sha256": hashlib.sha256(base_data).hexdigest(),
        "fit_sha256": fit_sha256,
        "fit_document_count": len(books),
        "fit_corpus_sha256": None,
        "excluded_manifests": manifests,
    }
    if fixed_phrases:
        candidates, initial_counts, extracted = count_phrases(fit_lines(), anchors)
        verify_candidate_count(candidates)
        pool.update(initial_counts=initial_counts, extracted_phrase_count=extracted)
    else:
        candidates = count_substrings(fit_lines(), anchors)
        if not candidates:
            raise ValueError("訓練用の原文にひらがながありません")
    pool.update(fit_corpus_sha256=fit_corpus.hexdigest(), candidates=candidates)
    return pool


def read_pool(path, version):
    pool = json.loads(path.read_text(encoding="utf-8"))
    if (pool.get("version"), pool.get("fit_sha256"), pool.get("excluded_manifests")) != (
        version, corpus.digest(HERE / FIT_MANIFEST), excluded_manifests(),
    ):
        raise ValueError("連語候補の訓練・評価用文書一覧または形式が一致しません")
    if (type(pool.get("fit_document_count")) is not int or pool["fit_document_count"] <= 0
            or any(not isinstance(pool.get(key), str) or not SHA256.fullmatch(pool[key])
                   for key in ("base_sha256", "fit_corpus_sha256"))):
        raise ValueError("連語候補の集計元が不正です")
    return pool


def load_pool(path):
    pool = read_pool(path, POOL_VERSION)
    counts = {}
    for entry in pool["candidates"]:
        surface, count = entry["surface"], entry["count"]
        if (not phrase.HIRAGANA.fullmatch(surface) or surface in counts or type(count) is not int or count <= 0
                or any(type(value) is not int or not 0 < value <= count
                       for value in entry["successors"].values())):
            raise ValueError("連語候補の出現頻度が不正です")
        counts[surface] = count
    if not counts or any(
        (denominator := counts.get(entry["surface"][0], 0)) < entry["count"]
        or entry["association"] != entry["count"] / denominator
        for entry in pool["candidates"]
    ):
        raise ValueError("連語候補の確率が不正です")
    return pool


def load_fixed_pool(path):
    pool = read_pool(path, FIXED_POOL_VERSION)
    candidates = pool["candidates"]
    verify_candidate_count(candidates)
    initials = pool["initial_counts"]
    if (any(len(initial) != 1 or not phrase.HIRAGANA.fullmatch(initial)
            or type(count) is not int or count < MIN_PHRASE_COUNT
            for initial, count in initials.items())
            or type(pool["extracted_phrase_count"]) is not int or pool["extracted_phrase_count"] < len(candidates)):
        raise ValueError("連語候補の集計元が不正です")
    previous = ""
    for entry in candidates:
        surface, count = entry["surface"], entry["count"]
        if (surface <= previous or len(surface) < 2 or not phrase.HIRAGANA.fullmatch(surface)
                or type(count) is not int or count < MIN_PHRASE_COUNT
                or any(type(value) is not int or not 0 < value <= count
                       for value in entry["successors"].values())):
            raise ValueError("連語候補の出現頻度が不正です")
        previous = surface
        denominator = initials.get(surface[0], 0)
        if (denominator < count or entry["association"] != count / denominator
                or entry["association"] < MIN_PHRASE_PROBABILITY):
            raise ValueError("連語候補の確率が不正です")
    return pool


def count_bounds(candidates):
    return (
        max((entry["count"] for entry in candidates), default=1),
        max((count for entry in candidates for count in entry["successors"].values()), default=1),
    )


def selected_candidates(candidates, min_count, min_probability):
    return (
        entry for entry in candidates
        if entry["count"] >= min_count and entry["association"] >= min_probability
    )


def enabled_phrases(candidates, config):
    for entry in candidates:
        enabled = config["phrase_" + entry["surface"]]
        if type(enabled) is not bool:
            raise ValueError("連語の収録可否が真偽値ではありません")
        if enabled:
            yield entry


class AssetFactory:
    def __init__(self, base_path, pool, *, prior_path=None):
        base = base_path.read_bytes()
        if hashlib.sha256(base).hexdigest() != pool["base_sha256"]:
            raise ValueError("基準 C と連語候補の SHA-256 が一致しません")
        c_words, _ = screen.read_base(io.BytesIO(base))
        self.c_chunks = {surface for (_, surface), entry in c_words.items() if entry[0] == "chunk"}
        if prior_path is None:
            raise ValueError("連語追加前の資産を --prior-asset で指定してください")
        self.prior_blob = prior = prior_path.read_bytes()
        if hashlib.sha256(prior).hexdigest() != phrase.BASE_SHA256:
            raise ValueError("連語追加前の資産が SHA-256 で一致しません")
        self.prior_words, self.prior_transitions = screen.read_base(io.BytesIO(prior))

        self.candidates = pool["candidates"]
        self.fixed_phrases = pool["version"] == FIXED_POOL_VERSION
        self.max_count, self.max_transition_count = count_bounds(self.candidates)

    def write(self, path, config):
        min_transition = config["inventoryTransitionMinCount"]
        transition_scale = config["inventoryTransitionScale"]
        if not 1 <= min_transition or not math.isfinite(transition_scale) or transition_scale < 0:
            raise ValueError("連語候補を選ぶ試行設定が範囲外です")

        words = self.prior_words.copy()
        transitions = self.prior_transitions.copy()
        chunks = set()
        additions = defaultdict(dict)
        if self.fixed_phrases:
            selected = enabled_phrases(self.candidates, config)
        else:
            min_count = config["inventoryMinCount"]
            min_probability = config["inventoryMinProbability"]
            if not 1 <= min_count or not 0 <= min_probability <= 1:
                raise ValueError("連語候補を選ぶ試行設定が範囲外です")
            selected = selected_candidates(self.candidates, min_count, min_probability)
        for entry in selected:
            surface = entry["surface"]
            chunks.add(surface)
            key = surface, surface
            original = words.get(key)
            words[key] = ("chunk", entry["count"], original[2] if original else 0)

            for context, count in entry["successors"].items():
                if count >= min_transition:
                    weight = round(count * transition_scale)
                    if weight:
                        additions[context][key] = weight

        for context, targets in additions.items():
            transitions[context] = {**transitions.get(context, {}), **targets}

        if chunks:
            data, contexts, rows = screen.model_text(words, transitions)
            blob = gzip.compress(data, compresslevel=9, mtime=0)
        else:
            blob = self.prior_blob
            contexts, rows = len(transitions), sum(map(len, transitions.values()))

        with path.open("xb") as stream:
            stream.write(blob)
        return {
            "chunks": sorted(chunks),
            "added_chunks": sorted(chunks - self.c_chunks),
            "removed_chunks": sorted(self.c_chunks - chunks),
            "words": len(words), "contexts": contexts, "transitions": rows,
            "bytes": len(blob), "sha256": hashlib.sha256(blob).hexdigest(),
        }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", type=Path, default=screen.ASSET, help="基準 C の配布資産")
    parser.add_argument("--kwdlc", type=Path, required=True, help="京都大学ウェブ文書リードコーパスの展開先")
    parser.add_argument("--chat", type=Path, required=True, help="RealPersonaChat の展開先")
    parser.add_argument("--output", type=Path, required=True, help="候補の集計 JSON の新規生成先")
    parser.add_argument("--fixed-phrases", action="store_true", help="単語境界と固定下限で連語候補を集計")
    args = parser.parse_args()
    try:
        if args.output.exists():
            raise ValueError(f"新規ファイルを指定してください [{args.output}]")
        result = build_pool(args.base, args.kwdlc, args.chat, fixed_phrases=args.fixed_phrases)
        with args.output.open("x", encoding="utf-8") as stream:
            json.dump(result, stream, ensure_ascii=False, separators=(",", ":"))
            stream.write("\n")
        print(json.dumps({"fit_documents": result["fit_document_count"], "surfaces": len(result["candidates"])}))
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
