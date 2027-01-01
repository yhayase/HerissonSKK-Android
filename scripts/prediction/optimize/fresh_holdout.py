"""livedoor と KokoroChat から固定済みの独立評価用 TSV を作成します。"""

import argparse
from collections import Counter, defaultdict
import itertools
import json
from pathlib import Path
import re
import subprocess
import tarfile

from .corpus import (
    HOLDOUT_COUNT, LIVEDOOR_SHA256, Document, digest, eligible_sentences, holdout_rows,
    indexed, livedoor_ids, load_candidates, read_chat, read_kwdlc, read_livedoor, round_robin,
    sentence_key, sentence_parts, text_digest, validate_speaker_disjointness, write_tsv,
)

EXCLUSIONS = Path(__file__).with_name("corpus-holdout-exclusions.tsv")
PRIOR_MANIFEST = Path(__file__).with_name("corpus-holdout-fresh.tsv")
MANIFEST = Path(__file__).with_name("corpus-holdout-direct.tsv")
DIRECT_COUNTS = {"web": HOLDOUT_COUNT, "chat": 149}
KOKORO_REVISION = "2e087b64bf21ac7779872e0c4371e10ad1e63f56"
KOKORO_SHA256 = "f645662c35293b6ae645a7d4f9b493227cc5f61b64524bab23340b04868310e5"
KOKORO_MEMBER = re.compile(rf"KokoroChat-{KOKORO_REVISION}/kokorochat_dialogues/([1-9][0-9]*)\.json")
SHA256 = re.compile(r"[a-f0-9]{64}")
SAMPLING_SEED = "opt79-fresh-holdout-v1"
PRIOR_BODY_KEYS_SHA256 = "5e36fdc6870aac74a86fd5833f2a4b7fe08397766df72f4f853ddbde85ef93f0"


def read_kokoro(path):
    seen = set()
    with tarfile.open(path, "r:gz") as archive:
        for member in archive:
            if not (match := KOKORO_MEMBER.fullmatch(member.name)):
                continue
            number = match[1]
            identifier = f"chat-kokoro-{number}"
            if not member.isfile() or identifier in seen:
                raise ValueError(f"KokoroChat の対話ファイルが不正または重複しています（{identifier}）")
            seen.add(identifier)
            with archive.extractfile(member) as stream:
                data = json.load(stream)
            try:
                review = data["review_by_client_en"]
                participants = (review["client_id"], review["counselor_id"])
                utterances = data["dialogue"]
                category = data["topic"]["main_jp"]
                if (
                    type(review["evaluation_id"]) is not int or str(review["evaluation_id"]) != number
                    or any(type(person) is not int or person <= 0 for person in participants)
                    or participants[0] == participants[1]
                    or not isinstance(category, str) or not category
                    or {row["role"] for row in utterances} != {"client", "counselor"}
                    or any(type(row["is_roleplay_utterance"]) is not bool
                           or not isinstance(row["utterance"], str) for row in utterances)
                ):
                    raise ValueError(f"KokoroChat の対話形式が不正です（{identifier}）")
                lines = tuple(line for row in utterances if row["is_roleplay_utterance"]
                              for line in row["utterance"].split("\n"))
                speakers = tuple(f"kokoro:{person}" for person in participants)
                yield Document(identifier, category, lines, speakers)
            except (KeyError, TypeError) as error:
                raise ValueError(f"KokoroChat の対話形式が不正です（{identifier}）") from error


def previous_documents(exclusions, kwdlc, chat, livedoor_documents):
    header, *hashes = exclusions.read_text(encoding="utf-8").splitlines()
    keys = set(hashes)
    if (header != "doc_sha256" or not keys or len(keys) != len(hashes)
            or any(not SHA256.fullmatch(key) for key in keys)):
        raise ValueError("除外する既存文書の表が不正です")
    identifiers = itertools.chain(
        (f"web-{path.stem}" for path in (kwdlc / "org").glob("*/*.org")),
        (f"chat-{path.stem}" for path in (chat / "dialogues").glob("*.json")),
        livedoor_documents,
    )
    found = {identifier for identifier in identifiers if text_digest(identifier) in keys}
    if len(found) != len(keys):
        raise ValueError("除外する既存文書が公開コーパスに見つかりません")
    return indexed(itertools.chain(
        read_kwdlc(kwdlc, found),
        read_chat(chat, {identifier for identifier in found if identifier.startswith("chat-")}),
        (document for identifier, document in livedoor_documents.items() if identifier in found),
    ), found)


def previous_sentence_keys(documents):
    return {
        key
        for document in documents
        for line in document.lines
        for body in itertools.chain((line,), (part for part, _ in sentence_parts(line)))
        if (key := sentence_key(body))
    }


def order(*parts):
    return text_digest(":".join((SAMPLING_SEED, *map(str, parts))))


def select_sentences(candidates, previous, counts_by_domain, audit, *, exhaust_chat=False):
    seen = previous_sentence_keys(previous.values())
    previous_speakers = {speaker for document in previous.values() for speaker in document.speakers}
    audit["excluded_documents"] = len(previous)
    audit["excluded_distinct_normalized_bodies"] = len(seen)
    audit["prior_body_keys_sha256"] = text_digest("\n".join(sorted(map(text_digest, seen))) + "\n")
    audit["excluded_speakers"] = len(previous_speakers)
    audit["selection_seed"] = SAMPLING_SEED
    selected = {}
    documents = {}
    for domain, pool in candidates.items():
        count = counts_by_domain[domain]
        counts = audit[f"{domain}_selection"] = Counter()
        grouped = defaultdict(list)
        for document in sorted(pool, key=lambda doc: order(doc.identifier)):
            if document.identifier in previous:
                counts["excluded_prior_documents"] += 1
            elif previous_speakers.intersection(document.speakers):
                counts["excluded_prior_speakers"] += 1
            else:
                # Web は記事の分類を均等に巡回し、チャットは対話の順だけを固定します。
                category = document.category if domain == "web" else ""
                grouped[category].append(document)
        selected[domain] = []
        for document in round_robin(grouped[key] for key in sorted(grouped, key=order)):
            options = sorted(
                eligible_sentences(document, counts), key=lambda row: order(row.doc, row.ordinal),
            )
            for sentence in options:
                key = sentence_key(sentence.body)
                if key in seen:
                    counts["excluded_normalized_body"] += 1
                    continue
                seen.add(key)
                selected[domain].append(sentence)
                documents[sentence.doc] = document
                break
            else:
                counts["documents_without_unused_sentence"] += 1
            if len(selected[domain]) == count and (domain != "chat" or not exhaust_chat):
                break
        if len(selected[domain]) != count:
            raise ValueError(f"独立評価用の {domain} の文数が一致しません（必要 {count} 件、確保 {len(selected[domain])} 件）")
    validate_speaker_disjointness(previous.values(), documents.values())
    return documents, selected


def manifest_text(selected):
    records = sorted(
        (text_digest(row.doc), row.ordinal, text_digest(row.body))
        for sentences in selected.values() for row in sentences
    )
    return "doc_sha256\tsentence\tbody_sha256\n" + "".join(
        f"{key}\t{ordinal}\t{body_hash}\n" for key, ordinal, body_hash in records
    )


def direct_holdout(candidates, historical, prior_manifest, audit):
    prior_audit = {}
    prior_documents, prior_selected = select_sentences(
        candidates, historical, {"web": HOLDOUT_COUNT, "chat": HOLDOUT_COUNT}, prior_audit,
    )
    if prior_audit["prior_body_keys_sha256"] != PRIOR_BODY_KEYS_SHA256:
        raise ValueError("除外する既存文書の正規化した本文が固定時と一致しません")
    if manifest_text(prior_selected) != prior_manifest:
        raise ValueError("前回の独立評価用の文が固定した分割表と一致しません")
    audit["historical_body_keys_sha256"] = prior_audit["prior_body_keys_sha256"]
    audit["excluded_prior_holdout_documents"] = len(prior_documents)
    audit["count_by_domain"] = DIRECT_COUNTS
    return select_sentences(
        candidates, historical | prior_documents, DIRECT_COUNTS, audit, exhaust_chat=True,
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--kwdlc", type=Path, required=True)
    parser.add_argument("--chat", type=Path, required=True, help="RealPersonaChat の dialogues を含むディレクトリー")
    parser.add_argument("--livedoor", type=Path, required=True)
    parser.add_argument("--kokorochat", type=Path, required=True, help="固定版の tar.gz")
    parser.add_argument("--dictionary", type=Path, required=True, help="EUC-JP の SKK-JISYO.L")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    try:
        hashes = {name: digest(getattr(args, name)) for name in ("kokorochat", "livedoor", "dictionary")}
        if hashes["livedoor"] != LIVEDOOR_SHA256 or hashes["kokorochat"] != KOKORO_SHA256:
            raise ValueError("livedoor または KokoroChat の SHA-256 が一致しません")
        hashes.update(exclusions=digest(EXCLUSIONS), prior_holdout_manifest=digest(PRIOR_MANIFEST),
                      holdout_manifest=digest(MANIFEST))
        article_ids = list(livedoor_ids(args.livedoor))
        if len(set(article_ids)) != len(article_ids):
            raise ValueError("livedoor の文書 ID が重複しています")
        web = indexed(read_livedoor(args.livedoor, set(article_ids)), set(article_ids))
        previous = previous_documents(EXCLUSIONS, args.kwdlc, args.chat, web)
        kokoro = tuple(read_kokoro(args.kokorochat))
        audit = {"input_sha256": hashes}
        documents, selected = direct_holdout(
            {"web": web.values(), "chat": kokoro}, previous, PRIOR_MANIFEST.read_text(encoding="utf-8"), audit,
        )
        if manifest_text(selected) != MANIFEST.read_text(encoding="utf-8"):
            raise ValueError("独立評価用の文が固定した分割表と一致しません")
        args.output.mkdir(parents=True, exist_ok=True)
        path = args.output / "holdout.tsv"
        write_tsv(path, holdout_rows(documents, selected, load_candidates(args.dictionary), audit))
        audit["sha256"] = digest(path)
        (args.output / "holdout-audit.json").write_text(
            json.dumps(audit, ensure_ascii=False, sort_keys=True, indent=2) + "\n", encoding="utf-8"
        )
    except (OSError, ValueError, subprocess.CalledProcessError, tarfile.TarError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
