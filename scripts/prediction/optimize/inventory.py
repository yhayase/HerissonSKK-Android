#!/usr/bin/env python3
"""訓練用の原文から、連続するひらがなの出現頻度と直前文脈を集計します。"""

import argparse
from collections import Counter, defaultdict
import csv
import gzip
import hashlib
import io
import itertools
import json
import math
from pathlib import Path
import re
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


def count_substrings(lines, anchors):
    counts = Counter()
    successors = defaultdict(Counter)
    widths_by_last = defaultdict(set)
    for anchor in anchors:
        widths_by_last[anchor[-1]].add(len(anchor))
    anchor_widths = {last: sorted(widths) for last, widths in widths_by_last.items()}
    for line in lines:
        for run in phrase.HIRAGANA.finditer(line):
            begin, end = run.span()
            for start in range(begin, end):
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
                for stop in range(start + 1, end + 1):
                    surface = line[start:stop]
                    counts[surface] += 1
                    if contexts:
                        successors[surface].update(contexts)
    return [
        {
            "surface": surface,
            "count": count,
            "association": count / counts[surface[0]],
            "successors": dict(sorted(successors.get(surface, {}).items())),
        }
        for surface, count in sorted(counts.items())
    ]


def build_pool(base, kwdlc, chat):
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

    candidates = count_substrings(fit_lines(), anchors)
    if not candidates:
        raise ValueError("訓練用の原文にひらがながありません")
    return {
        "version": POOL_VERSION,
        "base_sha256": hashlib.sha256(base_data).hexdigest(),
        "fit_sha256": fit_sha256,
        "fit_document_count": len(books),
        "fit_corpus_sha256": fit_corpus.hexdigest(),
        "excluded_manifests": manifests,
        "candidates": candidates,
    }


def load_pool(path):
    pool = json.loads(path.read_text(encoding="utf-8"))
    if (pool.get("version"), pool.get("fit_sha256"), pool.get("excluded_manifests")) != (
        POOL_VERSION, corpus.digest(HERE / FIT_MANIFEST), excluded_manifests(),
    ):
        raise ValueError("連語候補の訓練・評価用文書一覧または形式が一致しません")
    if (type(pool.get("fit_document_count")) is not int or pool["fit_document_count"] <= 0
            or any(not isinstance(pool.get(key), str) or not SHA256.fullmatch(pool[key])
                   for key in ("base_sha256", "fit_corpus_sha256"))):
        raise ValueError("連語候補の集計元が不正です")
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


class AssetFactory:
    def __init__(self, base_path, pool, *, prior_path=None):
        base = base_path.read_bytes()
        if hashlib.sha256(base).hexdigest() != pool["base_sha256"]:
            raise ValueError("基準 C と連語候補の SHA-256 が一致しません")
        c_words, _ = screen.read_base(io.BytesIO(base))
        self.c_chunks = {surface for (_, surface), entry in c_words.items() if entry[0] == "chunk"}
        self.prior_blob = prior = prior_path.read_bytes() if prior_path is not None else phrase.git_asset(phrase.BASE_COMMIT)
        if hashlib.sha256(prior).hexdigest() != phrase.BASE_SHA256:
            raise ValueError("連語追加前の資産が SHA-256 で一致しません")
        self.prior_words, self.prior_transitions = screen.read_base(io.BytesIO(prior))

        self.candidates = pool["candidates"]
        self.max_count, self.max_transition_count = count_bounds(self.candidates)

    def write(self, path, config):
        min_count = config["inventoryMinCount"]
        min_probability = config["inventoryMinProbability"]
        min_transition = config["inventoryTransitionMinCount"]
        transition_scale = config["inventoryTransitionScale"]
        if (not 1 <= min_count or not 0 <= min_probability <= 1 or not 1 <= min_transition
                or not math.isfinite(transition_scale) or transition_scale < 0):
            raise ValueError("連語候補を選ぶ試行設定が範囲外です")

        words = self.prior_words.copy()
        transitions = self.prior_transitions.copy()
        chunks = set()
        additions = defaultdict(dict)
        for entry in selected_candidates(self.candidates, min_count, min_probability):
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
    args = parser.parse_args()
    try:
        if args.output.exists():
            raise ValueError(f"新規ファイルを指定してください [{args.output}]")
        result = build_pool(args.base, args.kwdlc, args.chat)
        with args.output.open("x", encoding="utf-8") as stream:
            json.dump(result, stream, ensure_ascii=False, separators=(",", ":"))
            stream.write("\n")
        print(json.dumps({"fit_documents": result["fit_document_count"], "surfaces": len(result["candidates"])}))
    except (OSError, ValueError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
