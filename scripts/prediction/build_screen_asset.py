#!/usr/bin/env python3
"""固定した青空文庫の本文から画面キーボード用の予測データを生成します。"""

import argparse
from collections import Counter, defaultdict
import csv
from dataclasses import dataclass
import gzip
import hashlib
import os
from pathlib import Path
import re
import subprocess
import tempfile
import unicodedata
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
SOURCE_DIR = Path(__file__).resolve().parent
ASSET = ROOT / "core/src/main/resources/se/haya/skk/core/prediction/screen-v1.tsv.gz"
HEADER = "screen-prediction\t1"

KINDS = frozenset({"particle", "aux", "conjunction", "hira", "kata", "kanji", "punct"})
END = frozenset("。！？!?．")
CLOSERS = frozenset("」』）】〉》〕”’")
PUNCTUATION = frozenset("。、，．！？!?「」『』（）【】〈〉《》〔〕・…‥：；—―”’“‘")
KANA = re.compile(r"[ぁ-ゖゝゞー\u3099\u309a]+")
KATAKANA = re.compile(r"[ァ-ヺヽヾー\u3099\u309a]+")
ALL_KANA = re.compile(r"[ぁ-ゖゝゞァ-ヺヽヾー\u3099\u309a]+")
HAN = re.compile(r"[々〆〇㐀-䶿一-鿿豈-﫿\U00020000-\U0002ffff\U00030000-\U000323af]")
FUNCTION_WORDS = {"助詞": "particle", "助動詞": "aux", "判定詞": "aux", "接続詞": "conjunction"}
XHTML = "{http://www.w3.org/1999/xhtml}"
BLOCK_TAGS = frozenset({"br", "div", "h1", "h2", "h3", "h4", "h5", "h6", "hr", "p"})
MAX_WORDS = 8_000
MAX_NEXT = 12
MAX_SUFFIXES = 12_000
MAX_LENGTH = 32
MIN_COUNT = 3


@dataclass(frozen=True)
class Token:
    surface: str
    reading: str
    kind: str


def read_rows(path):
    with path.open(encoding="utf-8", newline="") as stream:
        yield from csv.DictReader(stream, delimiter="\t")


def body_parts(element):
    tag = element.tag.removeprefix(XHTML)
    classes = element.get("class", "").split()
    if tag in {"rp", "rt", "script", "style"} or "notes" in classes:
        return
    if tag == "img":
        if "gaiji" in classes:
            yield "〓"
        return
    if tag in BLOCK_TAGS:
        yield "\n"
    if element.text is not None:
        yield element.text
    for child in element:
        yield from body_parts(child)
        if child.tail is not None:
            yield child.tail
    if tag in BLOCK_TAGS:
        yield "\n"


def read_body(path, expected_sha256):
    content = path.read_bytes()
    if hashlib.sha256(content).hexdigest() != expected_sha256:
        raise ValueError(f"青空文庫の固定版と SHA-256 が一致しません [{path}]")
    root = ET.fromstring(content.decode("shift_jis").replace("&nbsp;", "&#160;"))
    bodies = [element for element in root.iter() if "main_text" in element.get("class", "").split()]
    if len(bodies) != 1:
        raise ValueError(f"青空文庫の本文を特定できません [{path}]")
    text = "".join(body_parts(bodies[0]))
    return "\n".join(line.strip() for line in text.splitlines() if line.strip()) + "\n"


def hiragana(text):
    kana = "".join(
        chr(ord(char) - 0x60) if "ァ" <= char <= "ヶ" or char in "ヽヾ" else char
        for char in unicodedata.normalize("NFKD", text)
    )
    return unicodedata.normalize("NFC", kana)


def classify(surface, pos, subpos, reading):
    normalized = unicodedata.normalize("NFKC", surface)
    if ALL_KANA.fullmatch(normalized):
        kind = FUNCTION_WORDS.get(pos)
        if kind is None:
            if pos in {"動詞", "形容詞"} and subpos in {"非自立", "接尾"}:
                kind = "aux"
            elif KANA.fullmatch(normalized) and normalized.strip("ー"):
                kind = "hira"
            elif KATAKANA.fullmatch(normalized):
                kind = "kata"
            else:
                kind = "other"
        return Token(surface, hiragana(normalized), kind)
    if HAN.search(normalized):
        reading = hiragana(reading)
        return Token(surface, reading if KANA.fullmatch(reading) else "", "kanji")
    if surface != "〓" and (
        pos in {"特殊", "記号"} or all(unicodedata.category(char)[0] == "P" for char in surface)
    ):
        return Token(surface, surface, "punct")
    return Token(surface, "", "other")


def analyze(text):
    dictionary = os.environ.get("MECAB_IPADIC", "/var/lib/mecab/dic/ipadic-utf8")
    # 長い段落でも UTF-8 の途中で分割されないようにします。
    buffer_size = max(8192, max(len(line.encode("utf-8")) for line in text.splitlines()) + 2)
    result = subprocess.run(
        ["mecab", "-r", os.devnull, "-d", dictionary, "-b", str(buffer_size),
         "-F", "%m\\t%f[0]\\t%f[1]\\t%f[7]\\n", "-U", "%m\\t%f[0]\\t%f[1]\\t\\n", "-E", ""],
        input=text, encoding="utf-8", capture_output=True, check=True,
    )
    for line in result.stdout.splitlines():
        surface, pos, subpos, reading = line.split("\t")
        if surface and not surface.isspace():
            yield classify(surface, pos, subpos, reading)


def corpus_books(books_dir):
    for entry in read_rows(SOURCE_DIR / "aozora-sources.tsv"):
        if entry["split"] == "lexicon":
            path = books_dir / f'{entry["id"]}.html'
            yield analyze(read_body(path, entry["sha256"]))


def field_is_safe(value):
    return 0 < len(value) <= MAX_LENGTH and all(
        not char.isspace() and unicodedata.category(char)[0] != "C" for char in value
    )


def token_key(reading, surface, kind):
    reading = unicodedata.normalize("NFC", reading)
    surface = unicodedata.normalize("NFC", surface)
    if kind not in KINDS or not field_is_safe(reading) or not field_is_safe(surface):
        return None
    if kind == "punct":
        if reading != surface or any(char not in PUNCTUATION for char in surface):
            return None
    elif not KANA.fullmatch(reading):
        return None
    return reading, surface


def collect(documents):
    unigrams = defaultdict(Counter)
    openings = Counter()
    following = defaultdict(Counter)
    for tokens in documents:
        opening = True
        previous_commit = None
        suffix = ""
        for token in tokens:
            key = token_key(token.reading, token.surface, token.kind)
            surface = unicodedata.normalize("NFC", token.surface)
            terminal = token.kind == "punct" and any(char in END for char in surface)
            closing = bool(surface) and all(char in CLOSERS for char in surface)
            if key:
                unigrams[key][token.kind] += 1
                if opening:
                    if not terminal and not closing:
                        openings[key] += 1
                else:
                    if previous_commit is not None:
                        following[f"a:{previous_commit}"][key] += 1
                    for length in range(1, len(suffix) + 1):
                        following[f"s:{suffix[-length:]}"][key] += 1
            # 文末直後と閉じ括弧の後の文頭に、前文の接尾辞を持ち越しません。
            if terminal or (opening and closing):
                opening = True
                previous_commit = None
                suffix = ""
            else:
                opening = False
                previous_commit = surface if key and token.kind in {"kanji", "kata", "punct"} else None
                suffix = (suffix + surface)[-3:] if field_is_safe(surface) else ""
    return unigrams, openings, following


def asset_text(documents, supplemental):
    unigrams, openings, following = collect(documents)
    totals = {key: kind_counts.total() for key, kind_counts in unigrams.items()}
    seed_kinds = {}
    for row in supplemental:
        reading, surface, kind = (row[name] for name in ("reading", "surface", "kind"))
        key = token_key(reading, surface, kind)
        if key != (reading, surface) or key in seed_kinds:
            raise ValueError(f"補足語彙が不正または重複しています [{reading}, {surface}, {kind}]")
        seed_kinds[key] = kind
    if len(seed_kinds) > MAX_WORDS:
        raise ValueError("補足語彙が語彙の上限を超えています")

    common = sorted(
        (key for key, total in totals.items() if total >= MIN_COUNT and key not in seed_kinds),
        key=lambda key: (-totals[key], key),
    )
    lexicon = seed_kinds.keys() | set(common[: MAX_WORDS - len(seed_kinds)])
    lines = [HEADER]
    for key in sorted(lexicon):
        kind = seed_kinds.get(key)
        if kind is None:
            counts = unigrams[key]
            kind = min(counts, key=lambda candidate: (-counts[candidate], candidate))
        lines.append("\t".join(("L", *key, kind, str(totals.get(key, 0)), str(openings[key]))))

    known_surfaces = {surface for _, surface in lexicon}
    transitions = {}
    for previous, counts in following.items():
        if previous.startswith("a:") and previous[2:] not in known_surfaces:
            continue
        eligible = (key for key, count in counts.items() if key in lexicon and count >= MIN_COUNT)
        best = sorted(eligible, key=lambda key: (-counts[key], key))[:MAX_NEXT]
        if best:
            transitions[previous] = [(key, counts[key]) for key in best]
    suffixes = sorted(
        (context for context in transitions if context.startswith("s:")),
        key=lambda context: (len(context[2:]) > 1, -sum(count for _, count in transitions[context]), context),
    )
    retained = {context for context in transitions if context.startswith("a:")}
    retained.update(suffixes[:MAX_SUFFIXES])
    for context in sorted(retained):
        for key, count in transitions[context]:
            lines.append("\t".join(("T", context, *key, str(count))))
    return "\n".join(lines) + "\n"


def write_gzip(path, contents):
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as stream:
        temporary_path = Path(stream.name)
        try:
            with gzip.GzipFile(filename="", mode="wb", fileobj=stream, mtime=0) as archive:
                archive.write(contents)
            stream.close()
            temporary_path.chmod(0o644)
            temporary_path.replace(path)
        finally:
            temporary_path.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--books", type=Path, required=True, help="固定版 XHTML の保存先")
    parser.add_argument("--output", type=Path, default=ASSET, help="生成先の gzip ファイル")
    args = parser.parse_args()
    contents = asset_text(corpus_books(args.books), read_rows(SOURCE_DIR / "supplemental.tsv")).encode("utf-8")
    write_gzip(args.output, contents)
    blob = args.output.read_bytes()
    print(f"{hashlib.sha256(blob).hexdigest()}  {args.output}  ({len(blob)} bytes)")


if __name__ == "__main__":
    main()
