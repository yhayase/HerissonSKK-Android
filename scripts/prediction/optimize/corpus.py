"""既存の文書分割から文単位の EditorSession 再生用 TSV を作成します。"""

import argparse
from collections import Counter, defaultdict, deque
import csv
from dataclasses import dataclass
import hashlib
import itertools
import json
import os
from pathlib import Path
import re
import subprocess
import tarfile
import tempfile
import unicodedata

from ..build_screen_asset import KANA, KATAKANA, hiragana

SPLIT_MANIFEST = Path(__file__).with_name("corpus-splits.tsv")
HOLDOUT_MANIFEST = Path(__file__).with_name("corpus-holdout.tsv")
HOLDOUT_COUNT = 400
COLUMNS = ("split", "domain", "doc", "sentence", "surface", "reading")
PRIOR_COLUMNS = ("split", "book", "sentence", "unit", "context", "anchor", "target")
LIVEDOOR_SHA256 = "b17606ed8c670013a3809100a9e6104701baab62cc019abc262111bd2acf1063"
LIVEDOOR_MEMBER = re.compile(r"text/([^/]+)/\1-([0-9]+)\.txt")
TERMINALS = frozenset("。！？!?．")
BRACKETS = dict(zip("「『（【〈《〔［“‘", "」』）】〉》〕］”’"))
CLOSERS = frozenset(BRACKETS.values())
TERMINAL_OR_CLOSER = TERMINALS | CLOSERS
CHAT_ID = re.compile(r"chat-[0-9]{5}")
JAPANESE = re.compile(r"[ぁ-ゖァ-ヺ一-鿿々]")
UNSAFE = re.compile(r"[\x00-\x1f\x7f-\x9f\u2028\u2029]")
AUX = frozenset({"助動詞", "判定詞"})
INFLECTABLE = AUX | {"動詞", "形容詞"}


@dataclass(frozen=True)
class Document:
    identifier: str
    category: str
    lines: tuple[str, ...]
    speakers: tuple[str, ...] = ()


@dataclass(frozen=True)
class Sentence:
    doc: str
    ordinal: int
    body: str


@dataclass(frozen=True)
class Token:
    surface: str
    pos: str
    subpos: str
    reading: str


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def order(*parts):
    return hashlib.sha256(":".join(("opt77", *map(str, parts))).encode()).digest()


def split_books(path):
    books = defaultdict(set)
    with path.open(encoding="utf-8", newline="") as stream:
        reader = csv.DictReader(stream, delimiter="\t")
        if tuple(reader.fieldnames or ()) != PRIOR_COLUMNS:
            raise ValueError(f"既存 TSV の列が一致しません（{path}）")
        for row in reader:
            books[row["split"]].add(row["book"])
    return books


def read_kwdlc(root, wanted):
    files = {}
    for path in (root / "org").glob("*/*.org"):
        identifier = f"web-{path.stem}"
        if identifier in wanted:
            if identifier in files:
                raise ValueError(f"KWDLC の文書 ID が重複しています（{identifier}）")
            files[identifier] = path
    for identifier, path in files.items():
        lines = path.read_text(encoding="utf-8").removesuffix("\n").split("\n")
        if len(lines) % 2 or not all(line.startswith(f"# S-ID:{path.stem}-") for line in lines[::2]):
            raise ValueError(f"KWDLC の本文形式が不正です（{identifier}）")
        yield Document(identifier, "kwdlc", tuple(lines[1::2]))


def read_chat(root, wanted):
    for identifier in sorted(wanted):
        if not CHAT_ID.fullmatch(identifier):
            raise ValueError(f"RealPersonaChat の対話 ID が不正です（{identifier}）")
        name = identifier.removeprefix("chat-")
        path = root / "dialogues" / f"{name}.json"
        data = json.loads(path.read_text(encoding="utf-8"))
        speakers = tuple(data["interlocutors"])
        utterances = data["utterances"]
        if (f'{data["dialogue_id"]:05d}' != name or len(set(speakers)) != 2
                or len(speakers) != 2 or set(speakers) != {row["interlocutor_id"] for row in utterances}
                or [row["utterance_id"] for row in utterances] != list(range(len(utterances)))):
            raise ValueError(f"RealPersonaChat の対話形式が不正です（{identifier}）")
        lines = tuple(line for row in utterances for line in row["text"].split("\n"))
        yield Document(identifier, "rpc", lines, speakers)


def livedoor_ids(path):
    with tarfile.open(path, "r:gz") as archive:
        for member in archive:
            if match := LIVEDOOR_MEMBER.fullmatch(member.name):
                yield f"web-livedoor-{match[2]}"


def read_livedoor(path, wanted):
    with tarfile.open(path, "r:gz") as archive:
        for member in archive:
            match = LIVEDOOR_MEMBER.fullmatch(member.name)
            if not match:
                continue
            category, number = match.groups()
            identifier = f"web-livedoor-{number}"
            if identifier not in wanted:
                continue
            if not member.isfile():
                raise ValueError(f"livedoor の記事形式が不正です（{member.name}）")
            with archive.extractfile(member) as stream:
                url, _date, _title, *body = stream.read().decode("utf-8").rstrip("\n").split("\n")
            if not re.fullmatch(rf"https?://news\.livedoor\.com/article/detail/{number}/?", url):
                raise ValueError(f"livedoor の記事 ID が一致しません（{identifier}）")
            yield Document(identifier, category, tuple(body))


def indexed(documents, wanted):
    result = {}
    for document in documents:
        if document.identifier in result:
            raise ValueError(f"文書 ID が重複しています（{document.identifier}）")
        result[document.identifier] = document
    if result.keys() != wanted:
        raise ValueError(f"本文が見つからない、または出典が不正な文書 ID があります（{len(wanted - result.keys())} 件）")
    return result


def partition_sources(prior, fresh, kwdlc, chat, livedoor):
    previous = split_books(prior)
    heldout = split_books(fresh)
    domains = ("web-", "chat-")
    tune_ids = {book for book in previous["tune"] if book.startswith(domains)}
    prior_ids = {book for book in set().union(*previous.values()) if book.startswith(domains)}
    test_ids = heldout["test"]
    if (not tune_ids or not test_ids or set(heldout) != {"test"}
            or tune_ids & (previous["fit"] | previous["test"]) or test_ids & prior_ids):
        raise ValueError("既存 TSV の文書分割が重複しているか、必要な分割がありません")
    if any(not book.startswith(("web-livedoor-", "chat-")) for book in test_ids):
        raise ValueError("新規評価用 TSV に由来の異なる文書 ID があります")

    previous_chats = read_chat(chat, {book for book in prior_ids if book.startswith("chat-")})
    partitions = read_partitions(kwdlc, chat, livedoor, tune_ids, test_ids)
    validate_speaker_disjointness(previous_chats, partitions["test"].values())
    return partitions


def validate_speaker_disjointness(tune, test):
    if ({speaker for doc in tune for speaker in doc.speakers}
            & {speaker for doc in test for speaker in doc.speakers}):
        raise ValueError("調整用の文書または既存 TSV と新規評価用の文書に共通する話者がいます")


def read_partitions(kwdlc, chat, livedoor, tune_ids, test_ids):
    tune = indexed(itertools.chain(
        read_kwdlc(kwdlc, tune_ids), read_chat(chat, {book for book in tune_ids if book.startswith("chat-")})
    ), tune_ids)
    test = indexed(itertools.chain(
        read_livedoor(livedoor, test_ids), read_chat(chat, {book for book in test_ids if book.startswith("chat-")})
    ), test_ids)
    validate_speaker_disjointness(tune.values(), test.values())
    return {"tune": tune, "test": test}


def manifest_text(partitions):
    lines = ["split\tdoc_sha256"]
    for split, documents in sorted(partitions.items()):
        hashes = sorted(hashlib.sha256(identifier.encode()).hexdigest() for identifier in documents)
        lines.extend(f"{split}\t{key}" for key in hashes)
    return "\n".join(lines) + "\n"


def manifest_sources(manifest, kwdlc, chat, livedoor):
    """元の単位 TSV を使わず、公開コーパスから固定した文書 ID を照合します。"""
    splits = {}
    with manifest.open(encoding="utf-8", newline="") as stream:
        rows = csv.DictReader(stream, delimiter="\t")
        if rows.fieldnames != ["split", "doc_sha256"]:
            raise ValueError("文書分割表の列が一致しません")
        for row in rows:
            partition, key = row["split"], row["doc_sha256"]
            if partition not in ("tune", "test") or not re.fullmatch(r"[a-f0-9]{64}", key) or key in splits:
                raise ValueError("文書分割表に不正または重複した値があります")
            splits[key] = partition
    found = set()
    books = defaultdict(set)
    identifiers = itertools.chain(
        (f"web-{file.stem}" for file in (kwdlc / "org").glob("*/*.org")),
        (f"chat-{file.stem}" for file in (chat / "dialogues").glob("*.json")),
        livedoor_ids(livedoor),
    )
    for identifier in identifiers:
        key = hashlib.sha256(identifier.encode()).hexdigest()
        if key in splits:
            books[splits[key]].add(identifier)
            found.add(key)
    if found != splits.keys() or books.keys() != {"tune", "test"}:
        raise ValueError("公開コーパスの文書 ID が固定した分割表と一致しません")
    return read_partitions(kwdlc, chat, livedoor, books["tune"], books["test"])


def sentence_parts(line):
    """文末記号と対応する閉じ括弧を残し、文書の行内を分割します。"""
    start = index = 0
    stack = []
    while index < len(line):
        char = line[index]
        index += 1
        if char in BRACKETS:
            stack.append(BRACKETS[char])
        elif stack and char == stack[-1]:
            stack.pop()
        if char not in TERMINALS or stack:
            continue
        if char in "!?" and index < len(line) and not (
            line[index].isspace() or line[index] in TERMINAL_OR_CLOSER
        ):
            continue
        while index < len(line) and line[index] in TERMINAL_OR_CLOSER:
            index += 1
        if not line[index:].strip():
            index = len(line)
        yield line[start:index], True
        start = index
    if start < len(line):
        tail = line[start:]
        yield tail, tail.rstrip().rstrip("".join(CLOSERS))[-1:] in TERMINALS


def eligible_sentences(document, counts, tune_bodies=()):
    ordinal = 0
    chat = document.identifier.startswith("chat-")
    for line in document.lines:
        for body, terminal in sentence_parts(line):
            ordinal += 1
            counts["candidates"] += 1
            if UNSAFE.search(body):
                counts["excluded_control"] += 1
            elif not JAPANESE.search(body):
                counts["excluded_non_japanese"] += 1
            elif not terminal and not chat:
                counts["excluded_web_tail"] += 1
            elif body in tune_bodies:
                counts["excluded_tune_exact"] += 1
            else:
                counts["eligible"] += 1
                if not terminal:
                    counts["eligible_chat_turn_end"] += 1
                yield Sentence(document.identifier, ordinal, body)


def sentence_key(body):
    return unicodedata.normalize("NFKC", body).strip()


def text_digest(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def holdout_sentences(manifest, previous, chat, livedoor):
    """最終評価用の文書、文の位置、本文のハッシュを照合します。"""
    locations = {}
    with manifest.open(encoding="utf-8", newline="") as stream:
        rows = csv.reader(stream, delimiter="\t")
        if next(rows, None) != ["doc_sha256", "sentence", "body_sha256"]:
            raise ValueError("最終評価用分割表の列が一致しません")
        for row in rows:
            if len(row) != 3:
                raise ValueError("最終評価用分割表の列数が一致しません")
            key, ordinal, body_hash = row
            if (key in locations or not re.fullmatch(r"[1-9][0-9]*", ordinal)
                    or not all(re.fullmatch(r"[a-f0-9]{64}", value) for value in (key, body_hash))):
                raise ValueError("最終評価用分割表に不正または重複した値があります")
            locations[key] = (int(ordinal), body_hash)
    identifiers = itertools.chain(
        (f"chat-{file.stem}" for file in (chat / "dialogues").glob("*.json")),
        livedoor_ids(livedoor),
    )
    found = {key: identifier for identifier in identifiers if (key := text_digest(identifier)) in locations}
    if found.keys() != locations.keys():
        raise ValueError("公開コーパスの文書 ID が最終評価用分割表と一致しません")
    wanted = set(found.values())
    if wanted & previous.keys():
        raise ValueError("既存の分割と最終評価用の文書 ID が重複しています")
    documents = indexed(itertools.chain(
        read_livedoor(livedoor, wanted),
        read_chat(chat, {identifier for identifier in wanted if identifier.startswith("chat-")}),
    ), wanted)
    validate_speaker_disjointness(previous.values(), documents.values())
    seen_bodies = {
        sentence_key(body)
        for document in previous.values()
        for line in document.lines
        for body, _ in sentence_parts(line)
    }
    selected = {"web": [], "chat": []}
    for key, (ordinal, body_hash) in locations.items():
        document = documents[found[key]]
        domain = document.identifier.partition("-")[0]
        sentences = eligible_sentences(document, Counter())
        sentence = next((row for row in sentences if row.ordinal == ordinal), None)
        if sentence is None:
            raise ValueError("最終評価用分割表の位置に入力対象の文がありません")
        if text_digest(sentence.body) != body_hash:
            raise ValueError("最終評価用分割表の本文のハッシュが一致しません")
        body_key = sentence_key(sentence.body)
        if body_key in seen_bodies:
            raise ValueError("最終評価用の本文が既存の文書または最終評価内で重複しています")
        seen_bodies.add(body_key)
        selected[domain].append(sentence)
    if any(len(sentences) != HOLDOUT_COUNT for sentences in selected.values()):
        raise ValueError(f"最終評価用の文数が領域ごとに {HOLDOUT_COUNT} 件必要です")
    return documents, selected


def round_robin(groups):
    iterators = deque(map(iter, groups))
    while iterators:
        iterator = iterators.popleft()
        for item in iterator:
            yield item
            iterators.append(iterator)
            break


def sample(documents, limit, counts, tune_bodies=()):
    categories = defaultdict(list)
    for doc in sorted(documents, key=lambda doc: order(doc.identifier)):
        sentences = sorted(
            eligible_sentences(doc, counts, tune_bodies), key=lambda row: order(row.doc, row.ordinal)
        )
        if sentences:
            categories[doc.category].append(sentences)
        else:
            counts["documents_without_eligible_sentences"] += 1
    spread = round_robin(round_robin(categories[key]) for key in sorted(categories, key=order))
    selected = list(itertools.islice(spread, limit))
    if len(selected) < limit:
        raise ValueError(f"再生用の文が不足しています（必要 {limit} 件、確保 {len(selected)} 件）")
    counts["source_documents"] = len(documents)
    counts["sampled_documents"] = len({row.doc for row in selected})
    counts["sampled_sentences"] = len(selected)
    counts["unsampled_eligible"] = counts["eligible"] - len(selected)
    return selected


def load_candidates(path):
    """送り仮名なしの見出しにある通常の候補を読み込みます。"""
    entries = defaultdict(set)
    in_okuri_nasi = False
    for line in path.read_text(encoding="euc_jp").splitlines():
        if line.startswith(";;"):
            if line in (";; okuri-ari entries.", ";; okuri-nasi entries."):
                in_okuri_nasi = line == ";; okuri-nasi entries."
            continue
        if not in_okuri_nasi:
            continue
        key, _, values = line.partition(" ")
        if KANA.fullmatch(key):
            entries[key].update(
                value.split(";", 1)[0] for value in values.strip("/").split("/")
                if value and not value.startswith(("[", "(", '"')) and value != "]"
            )
    if not entries:
        raise ValueError("SKK-JISYO.L に送り仮名なしの見出しがありません")
    return entries


def analyze_sentences(sentences):
    dictionary = os.environ.get("MECAB_IPADIC", "/var/lib/mecab/dic/ipadic-utf8")
    size = max(8192, max(len(row.body.encode("utf-8")) for row in sentences) + 2)
    process = subprocess.run(
        ["mecab", "-r", os.devnull, "-d", dictionary, "-b", str(size),
         "-F", "%m\\t%f[0]\\t%f[1]\\t%f[7]\\n", "-U", "%m\\t%f[0]\\t%f[1]\\t\\n",
         "-E", "EOS\\n"],
        input="".join(row.body + "\n" for row in sentences),
        encoding="utf-8", capture_output=True, check=True,
    )
    batch = []
    tokens = []
    for line in process.stdout.split("\n"):
        if line == "EOS":
            batch.append(tokens)
            tokens = []
        elif line:
            tokens.append(Token(*line.split("\t")))
    if tokens or len(batch) != len(sentences):
        raise ValueError("MeCab が返した文の数が元の文の数と一致しません")
    return batch


def aligned_tokens(sentence, tokens):
    offset = 0
    for token in tokens:
        start = offset
        while not sentence.startswith(token.surface, start) and sentence[start:start + 1].isspace():
            start += 1
        if not sentence.startswith(token.surface, start):
            raise ValueError(f"形態素の位置が本文と一致しません（文字位置 {start}）")
        if start > offset:
            yield Token(sentence[offset:start], "", "", "")
        yield token
        offset = start + len(token.surface)
    if sentence[offset:].strip():
        raise ValueError(f"形態素解析の結果に本文の末尾がありません（文字位置 {offset}）")
    if offset < len(sentence):
        yield Token(sentence[offset:], "", "", "")


def is_direct_inflection(token):
    return KANA.fullmatch(token.surface) and token.pos in INFLECTABLE


def is_direct_aux(token):
    return KANA.fullmatch(token.surface) and (
        token.pos in AUX or token.pos in INFLECTABLE and token.subpos in {"非自立", "接尾"}
    )


def dictionary_stem(surface, reading, entries):
    # 確認できる送り仮名なしの候補だけを使い、表層と読みで共通の末尾を分けます。
    for length in range(1, min(len(surface), len(reading))):
        suffix = surface[-length:]
        if not KANA.fullmatch(suffix) or not reading.endswith(suffix):
            break
        stem, stem_reading = surface[:-length], reading[:-length]
        if stem in entries.get(stem_reading, ()):
            return stem, stem_reading, suffix
    return None


def with_direct_aux(surface, tokens, index):
    while index < len(tokens) and is_direct_aux(tokens[index]):
        surface += tokens[index].surface
        index += 1
    return surface, index


def intents(sentence, tokens, entries, counts):
    tokens = list(aligned_tokens(sentence, tokens))
    units = []
    index = 0
    while index < len(tokens):
        token = tokens[index]
        index += 1
        surface = token.surface
        reading = hiragana(token.reading)
        if KANA.fullmatch(surface):
            if is_direct_inflection(token):
                surface, index = with_direct_aux(surface, tokens, index)
            units.append((surface, surface))
            counts["direct_kana"] += 1
        elif KATAKANA.fullmatch(surface):
            units.append((surface, hiragana(surface)))
            counts["katakana"] += 1
        elif KANA.fullmatch(reading) and surface in entries.get(reading, ()):
            units.append((surface, reading))
            counts["dictionary"] += 1
        elif token.pos in INFLECTABLE and KANA.fullmatch(reading) and (
            match := dictionary_stem(surface, reading, entries)
        ):
            stem, stem_reading, suffix = match
            suffix, index = with_direct_aux(suffix, tokens, index)
            units.extend(((stem, stem_reading), (suffix, suffix)))
            counts["dictionary_stem"] += 1
            counts["direct_kana"] += 1
        elif all(" " <= char <= "~" or char in "、。？！「」" for char in surface) and surface != "-":
            units.append((surface, surface))
            counts["direct_other"] += 1
        else:
            units.append((surface, "-"))
            if token.pos in INFLECTABLE and KANA.fullmatch(reading):
                counts["unsupported_inflectable"] += 1
            elif KANA.fullmatch(reading):
                counts["unsupported_dictionary"] += 1
            else:
                counts["unsupported_reading_or_symbol"] += 1
    if "".join(surface for surface, _ in units) != sentence:
        raise ValueError("入力単位を連結した文字列が本文と一致しません")
    return units


def output_rows(split, documents, entries, limit, audit, selected_bodies):
    # 評価側では、文書が異なっても調整に使った本文と完全に一致する文を除外します。
    tune_bodies = selected_bodies["tune"] if split == "test" else ()
    for domain in ("web", "chat"):
        subset = [document for document in documents.values() if document.identifier.startswith(domain + "-")]
        counts = Counter()
        if split == "test":
            counts["excluded_tune_exact"] = 0
        sentences = sample(subset, limit, counts, tune_bodies)
        audit[domain] = counts
        selected_bodies[split].update(sentence.body for sentence in sentences)
        yield from sentence_rows(split, domain, documents, entries, sentences, counts, audit)


def sentence_rows(split, domain, documents, entries, sentences, counts, audit):
    categories = Counter()
    for sentence, tokens in zip(sentences, analyze_sentences(sentences), strict=True):
        categories[documents[sentence.doc].category] += 1
        units = intents(sentence.body, tokens, entries, counts)
        counts["units"] += len(units)
        unsupported = sum(reading == "-" for _, reading in units)
        counts["unsupported_units"] += unsupported
        counts["sentences_with_unsupported"] += unsupported > 0
        for surface, reading in units:
            yield split, domain, sentence.doc, sentence.ordinal, surface, reading
    audit[f"{domain}_categories"] = categories


def holdout_rows(documents, selected, entries, audit):
    for domain, sentences in selected.items():
        audit[domain] = Counter(
            sampled_sentences=len(sentences),
            sampled_documents=len(sentences),
            sampled_speakers=len({speaker for sentence in sentences for speaker in documents[sentence.doc].speakers}),
        )
        yield from sentence_rows("test", domain, documents, entries, sentences, audit[domain], audit)


def write_tsv(path, rows):
    with tempfile.NamedTemporaryFile(
        mode="w", encoding="utf-8", newline="", dir=path.parent, delete=False
    ) as stream:
        temporary = Path(stream.name)
        try:
            stream.write("\t".join(COLUMNS) + "\n")
            for row in rows:
                stream.write("\t".join(map(str, row)) + "\n")
            stream.close()
            temporary.replace(path)
        finally:
            temporary.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--kwdlc", type=Path, required=True)
    parser.add_argument("--chat", type=Path, required=True, help="dialogues を含むディレクトリー")
    parser.add_argument("--livedoor", type=Path, required=True)
    parser.add_argument("--split-manifest", type=Path, default=SPLIT_MANIFEST, help="固定した文書分割表")
    parser.add_argument("--prior", type=Path, help="文書分割表の検証に使う既存の expanded/units.tsv")
    parser.add_argument("--fresh", type=Path, help="文書分割表の検証に使う既存の fresh.tsv")
    parser.add_argument("--write-split-manifest", type=Path, help="既存 TSV から作成する文書分割表")
    parser.add_argument("--dictionary", type=Path, required=True, help="EUC-JP の SKK-JISYO.L")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--count", type=int, help="既存分割の領域ごとの文数（既定値は 200）")
    parser.add_argument("--holdout", action="store_true", help="最終評価用の holdout.tsv だけを作成します")
    args = parser.parse_args()
    if args.holdout and any(value is not None for value in (args.count, args.prior, args.fresh, args.write_split_manifest)):
        parser.error("--holdout は --count や既存分割表を作成するオプションと併用できません")
    if args.count is None:
        args.count = 200
    if args.count <= 0:
        parser.error("--count は正の整数で指定してください")
    if bool(args.prior) != bool(args.fresh) or args.write_split_manifest and not args.prior:
        parser.error("--prior と --fresh は同時に指定してください")
    try:
        hashes = {name: digest(getattr(args, name)) for name in ("livedoor", "dictionary")}
        if hashes["livedoor"] != LIVEDOOR_SHA256:
            raise ValueError("livedoor ニュースコーパスの SHA-256 が一致しません")
        if args.prior:
            hashes.update(prior=digest(args.prior), fresh=digest(args.fresh))
            partitions = partition_sources(args.prior, args.fresh, args.kwdlc, args.chat, args.livedoor)
            manifest = manifest_text(partitions)
            if args.write_split_manifest:
                args.write_split_manifest.write_text(manifest, encoding="utf-8")
            elif args.split_manifest.read_text(encoding="utf-8") != manifest:
                raise ValueError("既存 TSV の文書 ID が固定した分割表と一致しません")
            hashes["split_manifest"] = hashlib.sha256(manifest.encode()).hexdigest()
        else:
            partitions = manifest_sources(args.split_manifest, args.kwdlc, args.chat, args.livedoor)
            hashes["split_manifest"] = digest(args.split_manifest)
        entries = load_candidates(args.dictionary)
        args.output.mkdir(parents=True, exist_ok=True)
        if args.holdout:
            hashes["holdout_manifest"] = digest(HOLDOUT_MANIFEST)
            previous = partitions["tune"] | partitions["test"]
            documents, selected = holdout_sentences(HOLDOUT_MANIFEST, previous, args.chat, args.livedoor)
            path = args.output / "holdout.tsv"
            audit = {}
            write_tsv(path, holdout_rows(documents, selected, entries, audit))
            audit["sha256"] = digest(path)
            audit["input_sha256"] = hashes
            audit["count_per_domain"] = HOLDOUT_COUNT
            (args.output / "holdout-audit.json").write_text(
                json.dumps(audit, sort_keys=True, indent=2) + "\n", encoding="utf-8"
            )
            return
        audit = {"input_sha256": hashes, "count_per_split_domain": args.count}
        selected_bodies = defaultdict(set)
        for split, documents in partitions.items():
            audit[split] = {}
            path = args.output / f"{split}.tsv"
            write_tsv(path, output_rows(split, documents, entries, args.count, audit[split], selected_bodies))
            audit[split]["sha256"] = digest(path)
            audit[split]["distinct_sentences"] = len(selected_bodies[split])
        audit["shared_exact_sentences"] = len(selected_bodies["tune"] & selected_bodies["test"])
        (args.output / "corpus-audit.json").write_text(
            json.dumps(audit, sort_keys=True, indent=2) + "\n", encoding="utf-8"
        )
    except (OSError, ValueError, subprocess.CalledProcessError, tarfile.TarError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
