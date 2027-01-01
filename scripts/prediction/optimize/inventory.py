#!/usr/bin/env python3
"""固定版コーパスから、試行ごとに短いひらがなの連語資産を組み立てます。"""

import argparse
from collections import Counter, defaultdict
import csv
from dataclasses import dataclass
import gzip
import hashlib
import io
import itertools
import json
import math
import os
from pathlib import Path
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


IPADIC_SHA256 = {
    **phrase.IPADIC_FILES,
    "Adj.csv": "5a654779dd6e5eb8e4c1309779bc4b344298a6418c982a357cf49ea7ae425f36",
}
POOL_VERSION = 2
SUPPORT_VERSION = 2
HERE = Path(__file__).resolve().parent
SUPPORT_MANIFESTS = ("corpus-splits.tsv", "corpus-holdout.tsv", "corpus-holdout-fresh.tsv")
MAX_CHUNKS = phrase.MAX_CHUNKS + 3
MIN_COUNT = 25_000
MAX_LENGTH = 6
# ScreenPredictionRanker の読み込み上限に合わせます。
MAX_WORDS = 13_032
HEAD_ROLES = frozenset({"verb", "adj", "aux", "te", "verbal_noun"})
ARCHAIC = ("文語", "上二", "下二", "四段")
CONFIG_KEYS = frozenset({
    "inventoryMinCount", "inventoryMinAssociation", "inventoryMaxParts",
    "inventoryMaxLength", "inventoryMaxChunks", "inventoryMinDocuments", "inventorySupportWeight",
    "inventoryTransitionMinCount", "inventoryTransitionScale", "inventoryRetainC",
})


@dataclass(frozen=True)
class Form:
    role: str
    conjugation: str
    inflection: str
    lemma: str


def dictionary(path):
    forms = defaultdict(set)
    for name in IPADIC_SHA256:
        with (path / name).open(encoding="euc_jp", newline="") as stream:
            for row in csv.reader(stream):
                surface, pos, subtype, conjugation, inflection, lemma = (
                    row[0], row[4], row[5], row[8], row[9], row[10]
                )
                form = classify(surface, pos, subtype, conjugation, inflection, lemma)
                if form:
                    forms[surface].add(form)
    return forms


def classify(surface, pos, subtype, conjugation, inflection, lemma):
    # 文語の活用と現代語の接続で使わない短縮形を候補に含めません。
    if conjugation.startswith(ARCHAIC) or inflection.startswith(("文語", "体言接続特殊")):
        return None
    if pos == "助動詞":
        role = "aux"
    elif pos == "動詞":
        role = {"自立": "verb", "非自立": "dependent", "接尾": "suffix"}.get(subtype)
        if role == "suffix" and not conjugation.startswith("一段"):
            return None
    elif pos == "形容詞":
        role = "adj" if subtype == "自立" else "adj_dependent"
    elif pos == "助詞" and subtype == "接続助詞" and surface in {"て", "で"}:
        role = "te"
    elif pos == "名詞" and subtype == "サ変接続":
        role = "verbal_noun"
    else:
        return None
    return Form(role, conjugation, inflection, lemma) if role else None


def can_follow(left, right):
    role, form, lemma = left.role, left.inflection, left.lemma
    next_lemma = right.lemma
    if role == "verbal_noun":
        return right.role == "verb" and next_lemma == "する"
    if role == "te":
        return right.role == "dependent"
    if lemma == "だ" and left.conjugation == "特殊・ダ" and form == "連用形":
        return (right.role, next_lemma) in {("dependent", "ある"), ("aux", "ない")}
    if right.role == "suffix":
        return role in {"verb", "dependent", "suffix"} and form in {"未然形", "未然レル接続"}
    if right.role == "te" or right.role == "aux" and right.conjugation == "特殊・タ":
        voiced = right.lemma == "で" if right.role == "te" else next_lemma == "だ"
        if form == "連用タ接続":
            return voiced == (
                left.conjugation.startswith(("五段・ナ", "五段・バ", "五段・マ", "五段・ガ"))
            )
        if role in {"adj", "adj_dependent"} or left.conjugation.startswith("形容詞"):
            return right.role == "te" and not voiced and form == "連用テ接続"
        return not voiced and form == "連用形" and not left.conjugation.startswith("五段")
    if right.role != "aux":
        return False
    if next_lemma in {"ます", "たい"}:
        return role in {"verb", "dependent", "suffix"} and form == "連用形"
    if next_lemma in {"ない", "ぬ", "ん"}:
        return form in {"未然形", "未然ヌ接続", "未然特殊"}
    if next_lemma == "う":
        return form == "未然ウ接続"
    if next_lemma == "です":
        return form in {"基本形", "現代基本形"} and (
            role in {"adj", "adj_dependent"} or lemma in {"ない", "たい", "ん"}
        )
    return next_lemma in {"らしい", "まい", "べし"} and (
        role in {"verb", "dependent", "suffix", "adj", "adj_dependent"} and form == "基本形"
    )


def advance(previous, following):
    return {right for right in following if any(can_follow(left, right) for left in previous)}


def terminal(forms):
    for form in forms:
        if form.role in {"te", "verbal_noun", "particle"}:
            continue
        if form.inflection in {"基本形", "現代基本形", "音便基本形"}:
            return True
        if (form.role == "aux" and form.conjugation in {"特殊・タ", "特殊・ダ", "特殊・ナイ", "特殊・タイ"}
                and form.inflection in {"仮定形", "仮定縮約１", "仮定縮約２"}):
            return True
        if form.role in {"verb", "dependent", "adj", "adj_dependent"} and form.inflection.startswith("命令"):
            return True
    return False


def extract(paths, forms, inherited_chunks):
    # 頻度は分割ごとに保持し、先頭形態素に対する相対頻度を求めます。
    unigrams = {
        token: count for (token,), count in screen.grams(paths[0], 1)
        if len(token) <= MAX_LENGTH and phrase.HIRAGANA.fullmatch(token)
    }
    heads = {
        token: {form for form in readings if form.role in HEAD_ROLES}
        for token, readings in forms.items()
        if token in unigrams
    }
    pair_forms, counts = {}, Counter()
    predecessors = defaultdict(Counter)
    pair_counts = {}
    for (first, second), count in screen.grams(paths[1], 2):
        if count < MIN_COUNT:
            continue
        first_forms = heads.get(first, ())
        second_forms = forms.get(second, ())
        if second not in unigrams:
            continue
        pair = first, second
        connected = advance(first_forms, second_forms) if first_forms else set()
        if connected and len(first) + len(second) <= MAX_LENGTH:
            pair_forms[pair] = connected
            pair_counts[pair] = count
            if terminal(connected):
                counts[pair] = count
        if count >= phrase.MIN_ANCHOR_COUNT and second in inherited_chunks:
            add_predecessor(predecessors[(second,)], first, second_forms, count, forms)

    # 3-gram の後続語には直前の形態素がないため、2-gram に対する比率で推定します。
    prefixes = defaultdict(Counter)
    suffix_prefixes = defaultdict(dict)
    for (first, second, third), count in screen.grams(paths[2], 3):
        if count < MIN_COUNT:
            continue
        pair = first, second
        following = pair_forms.get(pair)
        if following and third in unigrams and sum(map(len, (first, second, third))) <= MAX_LENGTH:
            if terminal(advance(following, forms.get(third, ()))):
                counts[first, second, third] = count
        target = second, third
        if count >= phrase.MIN_ANCHOR_COUNT:
            if target in pair_forms:
                add_predecessor(prefixes[target], first, heads[second], count, forms)
            if target in pair_counts and first in {"が", "を", "に", "は", "も"}:
                suffix_prefixes[third][first, second] = count

    entries = []
    for token in sorted(inherited_chunks):
        counts[(token,)] = unigrams.get(token, 0)
    for parts, count in sorted(counts.items()):
        if count < MIN_COUNT:
            continue
        successors = predecessors.get(parts, {})
        if len(parts) == 2:
            successors = prefixes.get(parts, {})
        elif len(parts) == 3:
            head = parts[:2]
            successors = {
                context: phrase.estimate_count(value, count, pair_counts[head])
                for context, value in prefixes.get(head, {}).items()
            }
        entries.append({
            "surface": "".join(parts), "parts": list(parts), "count": count,
            "association": min(1.0, count / unigrams[parts[0]]),
            "successors": {key: value for key, value in successors.items()
                           if value >= phrase.MIN_ANCHOR_COUNT},
        })

    # 「ができ」などの直前3文字からは、途中までの実測比で後続頻度を見積もります。
    for entry in entries:
        prefix = entry["parts"][0]
        for (particle, stem), value in suffix_prefixes[prefix].items():
            prior = ("s:", stem)
            if prior not in entry["successors"] or stem not in unigrams:
                continue
            estimate = phrase.estimate_count(value, entry["successors"][prior], pair_counts[stem, prefix])
            if estimate >= phrase.MIN_ANCHOR_COUNT:
                key = "s:", particle + stem
                entry["successors"][key] = max(estimate, entry["successors"].get(key, 0))
        serialized = Counter()
        for (kind, previous), count in entry["successors"].items():
            serialized[kind + (previous[-3:] if kind == "s:" else previous)] += count
        entry["successors"] = {
            context: value for context, value in sorted(serialized.items())
            if value >= phrase.MIN_ANCHOR_COUNT
        }
    return entries


def add_predecessor(observed, previous, following, count, forms):
    readings = forms.get(previous, ())
    if not advance(readings, following):
        return
    if phrase.HIRAGANA.fullmatch(previous):
        observed["s:", previous] += count
    elif screen.JAPANESE_CONTEXT.fullmatch(previous):
        observed["a:", previous] += count


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def support_manifests():
    return {name: sha256(HERE / name) for name in SUPPORT_MANIFESTS}


def fit_books(path):
    manifests = support_manifests()
    excluded = set()
    for name in manifests:
        with (HERE / name).open(encoding="utf-8", newline="") as stream:
            excluded.update(row["doc_sha256"] for row in csv.DictReader(stream, delimiter="\t"))
    books = corpus.split_books(path)["fit"]
    if not books or any(not book or corpus.text_digest(book) in excluded for book in books):
        raise ValueError("頻度集計用 fit 文書がないか、調整・評価用の分割と重複しています")
    return books, manifests


def observe_tokens(tokens, partitions):
    for start, (surface, _, _, form) in enumerate(tokens):
        if form is None or form.role not in HEAD_ROLES:
            continue
        if (surface,) in partitions and terminal((form,)):
            yield (surface,)
        previous = form
        for width in (2, 3):
            end = start + width - 1
            if end >= len(tokens):
                break
            _, begin, _, following = tokens[end]
            if begin != tokens[end - 1][2] or following is None or not can_follow(previous, following):
                break
            parts = tuple(token[0] for token in tokens[start:end + 1])
            if parts in partitions and terminal((following,)):
                yield parts
            previous = following


def observed_batch(lines, dictionary, partitions):
    size = max(8192, max(len(line.encode()) for _, line in lines) + 2)
    process = subprocess.run(
        ["mecab", "-r", os.devnull, "-d", str(dictionary), "-b", str(size),
         "-F", "%m\\t%ps\\t%pe\\t%f[0]\\t%f[1]\\t%f[4]\\t%f[5]\\t%f[6]\\n",
         "-U", "%m\\t%ps\\t%pe\\t*\\t*\\t*\\t*\\t*\\n", "-E", "EOS\\n"],
        input="".join(line + "\n" for _, line in lines), encoding="utf-8", capture_output=True, check=True,
    )
    book_index, tokens = 0, []
    for line in process.stdout.splitlines():
        if line == "EOS":
            if book_index >= len(lines):
                raise ValueError("MeCab が返した文の数が元の文の数を超えました")
            book = lines[book_index][0]
            for parts in observe_tokens(tokens, partitions):
                yield parts, book
            book_index += 1
            tokens = []
        else:
            surface, start, end, pos, subtype, conjugation, inflection, lemma = line.split("\t")
            tokens.append((surface, int(start), int(end), classify(surface, pos, subtype, conjugation, inflection, lemma)))
    if tokens or book_index != len(lines):
        raise ValueError("MeCab が返した文の数が元の文の数と一致しません")


def fit_document_support(path, candidates, kwdlc, chat, dictionary):
    books, manifests = fit_books(path)
    documents = corpus.indexed(itertools.chain(
        corpus.read_kwdlc(kwdlc, books),
        corpus.read_chat(chat, {book for book in books if book.startswith("chat-")}),
    ), books)
    digest = hashlib.sha256()
    for book in sorted(documents):
        text = json.dumps((book, documents[book].lines), ensure_ascii=False, separators=(",", ":"))
        digest.update((text + "\n").encode())
    lines = (
        (book, line) for book in sorted(documents) for line in documents[book].lines
        if not corpus.UNSAFE.search(line) and corpus.JAPANESE.search(line)
    )
    partitions = {tuple(entry["parts"]) for entry in candidates}
    occurrences = defaultdict(set)
    while batch := list(itertools.islice(lines, 512)):
        for parts, book in observed_batch(batch, dictionary, partitions):
            occurrences[parts].add(book)
    return {
        "version": SUPPORT_VERSION,
        "fit_sha256": sha256(path), "fit_document_count": len(books), "fit_corpus_sha256": digest.hexdigest(),
        "mecab_dictionary_sha256": {name: sha256(dictionary / name) for name in
                                    ("sys.dic", "unk.dic", "matrix.bin", "char.bin", "dicrc")},
        "excluded_manifests": manifests,
        "documents": {" ".join(parts): len(books) for parts, books in sorted(occurrences.items())},
    }


def validate_fit_support(support):
    if (support.get("version"), support.get("excluded_manifests")) != (SUPPORT_VERSION, support_manifests()):
        raise ValueError("文書頻度集計の形式または除外分割が一致しません")
    document_count = support.get("fit_document_count")
    if (not isinstance(document_count, int) or document_count <= 0
            or not isinstance(support.get("documents"), dict)
            or any(not isinstance(count, int) or not 0 < count <= document_count
                   for count in support["documents"].values())):
        raise ValueError("fit 文書頻度の件数が不正です")


def load_fit_support(path):
    support = json.loads(path.read_text(encoding="utf-8"))
    validate_fit_support(support)
    return support


def build_pool(base, inputs, ipadic, fit_units=None, fit_support=None, kwdlc=None, chat=None, mecab_dictionary=None):
    paths = [inputs / name for name in screen.NWC_SHA256]
    for path in paths:
        screen.check_hash(path, screen.NWC_SHA256[path.name])
    for name, digest in IPADIC_SHA256.items():
        screen.check_hash(ipadic / name, digest)
    base_data = base.read_bytes()
    base_words, _ = screen.read_base(io.BytesIO(base_data))
    inherited_chunks = {
        surface for (_, surface), (kind, _, _) in base_words.items()
        if kind == "chunk" and surface == "ます"
    }
    candidates = extract(paths, dictionary(ipadic), inherited_chunks)
    support = fit_document_support(fit_units, candidates, kwdlc, chat, mecab_dictionary) if fit_units else fit_support
    if not support:
        raise ValueError("連語候補には既存 fit 文書の形態素による裏付けが必要です")
    candidates = [dict(entry, documents=count) for entry in candidates
                  if (count := support["documents"].get(" ".join(entry["parts"]), 0)) > 0]
    return {
        "version": POOL_VERSION,
        "base_sha256": hashlib.sha256(base_data).hexdigest(),
        "nwc_sha256": screen.NWC_SHA256,
        "ipadic_sha256": IPADIC_SHA256,
        "candidates": candidates,
        "fit_support": support,
    }


def load_pool(path):
    pool = json.loads(path.read_text(encoding="utf-8"))
    if (pool.get("version"), pool.get("nwc_sha256"), pool.get("ipadic_sha256")) != (
        POOL_VERSION, screen.NWC_SHA256, IPADIC_SHA256
    ):
        raise ValueError("連語候補の入力資産または形式が一致しません")
    support = pool.get("fit_support") or {}
    validate_fit_support(support)
    for entry in pool["candidates"]:
        count = support["documents"].get(" ".join(entry["parts"]), 0)
        if not count or entry["documents"] != count:
            raise ValueError("連語候補の文書頻度が形態素の集計と一致しません")
    return pool


class AssetFactory:
    def __init__(self, base_path, pool, *, prior_path=None):
        base = base_path.read_bytes()
        if hashlib.sha256(base).hexdigest() != pool["base_sha256"]:
            raise ValueError("基準 C と連語候補の SHA-256 が一致しません")
        self.c_blob = base
        self.c_words, self.c_transitions = screen.read_base(io.BytesIO(base))
        self.c_chunks = {surface for (_, surface), (kind, _, _) in self.c_words.items() if kind == "chunk"}
        self.prior_blob = prior = prior_path.read_bytes() if prior_path is not None else phrase.git_asset(phrase.BASE_COMMIT)
        if hashlib.sha256(prior).hexdigest() != phrase.BASE_SHA256:
            raise ValueError("連語追加前の資産が SHA-256 で一致しません")
        self.prior_words, self.prior_transitions = screen.read_base(io.BytesIO(prior))
        self.candidates = pool["candidates"]

    def write(self, path, config):
        min_count = config["inventoryMinCount"]
        min_association = config["inventoryMinAssociation"]
        max_parts = config["inventoryMaxParts"]
        max_length = config["inventoryMaxLength"]
        max_chunks = config["inventoryMaxChunks"]
        min_documents = config.get("inventoryMinDocuments", 0)
        support_weight = config.get("inventorySupportWeight", 0.0)
        min_transition = config.get("inventoryTransitionMinCount", phrase.MIN_ANCHOR_COUNT)
        transition_scale = config.get("inventoryTransitionScale", 1.0)
        retain_c = config.get("inventoryRetainC", False)
        retained = self.c_chunks if retain_c else set()
        if (not MIN_COUNT <= min_count or not 0 <= min_association <= 1 or not 1 <= max_parts <= 3
                or not 2 <= max_length <= MAX_LENGTH or not len(retained) <= max_chunks <= MAX_CHUNKS
                or min_documents < 0 or not 0 <= support_weight <= 1
                or min_transition < phrase.MIN_ANCHOR_COUNT or not 0 <= transition_scale <= 2):
            raise ValueError("連語候補を選ぶ試行設定が範囲外です")
        base_words = self.c_words if retain_c else self.prior_words
        base_transitions = self.c_transitions if retain_c else self.prior_transitions
        available_words = MAX_WORDS - len(base_words)
        eligible = sorted(
            (entry for entry in self.candidates
             if entry["surface"] not in retained and entry["count"] >= min_count
             and entry["association"] >= min_association and entry["documents"] >= min_documents
             and len(entry["parts"]) <= max_parts and len(entry["surface"]) <= max_length),
            key=lambda entry: (
                -(math.log(entry["count"]) + support_weight * math.log1p(entry["documents"])),
                -entry["association"], entry["parts"],
            ),
        )
        selected, successors = {}, defaultdict(Counter)
        for entry in eligible:
            surface = entry["surface"]
            if surface not in selected:
                if len(selected) + len(retained) == max_chunks:
                    continue
                if (surface, surface) not in base_words:
                    if not available_words:
                        continue
                    available_words -= 1
                selected[surface] = entry["count"]
            for context, count in entry["successors"].items():
                if count >= min_transition:
                    key = surface, surface
                    successors[context][key] = max(successors[context][key], count)

        words = dict(base_words)
        for surface, count in selected.items():
            if not 2 <= len(surface) <= MAX_LENGTH or not phrase.HIRAGANA.fullmatch(surface):
                raise ValueError(f"連語候補の表記が不正です [{surface}]")
            key = surface, surface
            original = words.get(key)
            frequency, opening = original[1:] if original else (
                max(1, min(phrase.MAX_FREQUENCY, round(count / phrase.COUNT_SCALE))), 0,
            )
            words[key] = ("chunk", frequency, opening)
        if len(words) > MAX_WORDS:
            raise ValueError("語彙数が配布資産の上限を超えています")

        ranked = sorted(
            (-count, context, key)
            for context, row in successors.items() for key, count in row.items()
        )
        capacity = Counter({context: len(targets) for context, targets in base_transitions.items()}) if retain_c else Counter()
        contexts = set(base_transitions)
        updates = []
        for count, context, key in ranked:
            prior = base_transitions.get(context, {})
            weight = min(100, round(-count * transition_scale / phrase.COUNT_SCALE))
            if not weight or retain_c and key in prior or capacity[context] >= screen.MAX_NEXT:
                continue
            if context not in contexts and len(contexts) == screen.MAX_CONTEXTS:
                continue
            contexts.add(context)
            capacity[context] += 1
            updates.append((context, key, max(weight, prior.get(key, 0))))

        def compile_prefix(size):
            additions = defaultdict(dict)
            for context, key, weight in updates[:size]:
                additions[context][key] = weight
            transitions = dict(base_transitions)
            for context, targets in additions.items():
                prior = base_transitions.get(context, {})
                # 自由選択では追加遷移を優先し、空いた枠を元の重みが高い順に埋めます。
                remaining = sorted(prior.keys() - targets.keys(), key=lambda key: (-prior[key], key))
                targets.update((key, prior[key]) for key in remaining[:screen.MAX_NEXT - len(targets)])
                transitions[context] = targets
            data, contexts, rows = screen.model_text(words, transitions)
            return gzip.compress(data, compresslevel=9, mtime=0), contexts, rows

        if selected:
            blob, contexts, rows = compile_prefix(len(updates))
        else:
            blob = self.c_blob if retain_c else self.prior_blob
            contexts, rows = len(base_transitions), sum(map(len, base_transitions.values()))
        if len(blob) > phrase.MAX_COMPRESSED_BYTES:
            blob, contexts, rows = compile_prefix(0)
            if len(blob) > phrase.MAX_COMPRESSED_BYTES:
                raise ValueError("語彙と既存の遷移が圧縮資産の上限を超えています")
            left, right = 1, len(updates) - 1
            while left <= right:
                middle = (left + right) // 2
                candidate = compile_prefix(middle)
                if len(candidate[0]) <= phrase.MAX_COMPRESSED_BYTES:
                    blob, contexts, rows = candidate
                    left = middle + 1
                else:
                    right = middle - 1

        with path.open("xb") as stream:
            stream.write(blob)
        chunks = selected.keys() | retained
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
    parser.add_argument("--inputs", type=Path, required=True, help="NWC2010 の1.xz〜3.xzの保存先")
    parser.add_argument("--ipadic", type=Path, required=True, help="EUC-JP 版 IPADIC の CSV 保存先")
    parser.add_argument("--output", type=Path, required=True, help="候補の集計 JSON の新規生成先")
    fit = parser.add_mutually_exclusive_group()
    fit.add_argument("--fit-units", type=Path, help="文書頻度の既存 fit 入力 TSV")
    fit.add_argument("--fit-support", type=Path, help="既存の文書頻度集計 JSON")
    parser.add_argument("--kwdlc", type=Path, help="京都大学ウェブ文書リードコーパスの展開先")
    parser.add_argument("--chat", type=Path, help="RealPersonaChat の展開先")
    parser.add_argument("--mecab-dictionary", type=Path,
                        default=Path(os.environ.get("MECAB_IPADIC", "/var/lib/mecab/dic/ipadic-utf8")),
                        help="MeCab の UTF-8 版 IPADIC のコンパイル済み辞書")
    parser.add_argument("--write-fit-support", type=Path, help="文書頻度集計 JSON の新規生成先")
    args = parser.parse_args()
    if args.write_fit_support and not args.fit_units:
        parser.error("--write-fit-support には --fit-units が必要です")
    if args.fit_units and not (args.kwdlc and args.chat):
        parser.error("--fit-units には --kwdlc と --chat が必要です")
    if not (args.fit_units or args.fit_support):
        parser.error("--fit-units または --fit-support が必要です")
    try:
        if args.output.exists():
            raise ValueError(f"新規ファイルを指定してください [{args.output}]")
        if args.write_fit_support and args.write_fit_support.exists():
            raise ValueError(f"新規ファイルを指定してください [{args.write_fit_support}]")
        support = load_fit_support(args.fit_support) if args.fit_support else None
        result = build_pool(args.base, args.inputs, args.ipadic, args.fit_units, support,
                            args.kwdlc, args.chat, args.mecab_dictionary)
        if args.write_fit_support:
            with args.write_fit_support.open("x", encoding="utf-8") as stream:
                json.dump(result["fit_support"], stream, ensure_ascii=False, sort_keys=True, indent=2)
                stream.write("\n")
        with args.output.open("x", encoding="utf-8") as stream:
            json.dump(result, stream, ensure_ascii=False, sort_keys=True, indent=2)
            stream.write("\n")
        print(json.dumps({
            "partitions": len(result["candidates"]),
            "surfaces": len({entry["surface"] for entry in result["candidates"]}),
        }))
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
