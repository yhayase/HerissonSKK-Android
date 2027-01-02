import csv
from collections import Counter
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from .corpus import (
    COLUMNS, PRIOR_COLUMNS, Document, Token, eligible_sentences, holdout_sentences, intents, load_candidates,
    manifest_sources, manifest_text, partition_sources, sample, sentence_parts, text_digest, write_tsv,
)


class CorpusTest(unittest.TestCase):
    def test_sentence_preserves_quotes_whitespace_and_chat_tail(self):
        text = '「こんにちは！」と声をかけた。　今日は晴れ？ また明日  '
        self.assertEqual(list(sentence_parts(text)), [
            ('「こんにちは！」と声をかけた。', True),
            ('　今日は晴れ？', True),
            (' また明日  ', False),
        ])
        counts = Counter()
        for doc, expected in (("web-w001", 2), ("chat-00001", 3)):
            with self.subTest(doc=doc):
                sentences = list(eligible_sentences(Document(doc, "", (text,)), counts))
                self.assertEqual(len(sentences), expected)
        self.assertEqual(counts["excluded_web_tail"], 1)
        self.assertEqual(counts["eligible_chat_turn_end"], 1)

    def test_web_line_final_quote_and_url_question_mark(self):
        self.assertEqual(list(sentence_parts("https://example.test?a=1は「参照先です。」")), [
            ("https://example.test?a=1は「参照先です。」", True),
        ])

    def test_sample_prefers_distinct_documents_and_spreads_categories(self):
        docs = [Document(f"web-{i}", "a" if i < 6 else "b", (f"項目{i}。説明{i}。",)) for i in range(9)]
        counts = Counter()
        results = sample(docs, 6, counts)
        self.assertEqual(len({sentence.doc for sentence in results}), 6)
        self.assertEqual(sum(int(sentence.doc[4:]) >= 6 for sentence in results), 3)
        self.assertEqual(sample(list(reversed(docs)), 6, Counter()), results)
        self.assertEqual(counts["unsampled_eligible"], 12)

    def test_sample_excludes_exact_tune_bodies_before_selecting_test_sentences(self):
        docs = [
            Document("chat-00001", "rpc", ("こんにちは。",)),
            Document("chat-00002", "rpc", ("こんにちは。昨日の話。",)),
            Document("chat-00003", "rpc", (" こんにちは。明日の話。",)),
        ]
        counts = Counter()
        results = sample(docs, 3, counts, {"こんにちは。"})
        self.assertEqual({(row.doc, row.ordinal, row.body) for row in results}, {
            ("chat-00002", 2, "昨日の話。"),
            ("chat-00003", 1, " こんにちは。"),
            ("chat-00003", 2, "明日の話。"),
        })
        self.assertEqual(counts["excluded_tune_exact"], 2)
        self.assertEqual(counts["eligible"], 3)
        self.assertEqual(counts["documents_without_eligible_sentences"], 1)
        self.assertEqual(counts["unsampled_eligible"], 0)

    def test_exact_surface_and_group_only_direct_inflections(self):
        counts = Counter()
        tokens = [
            Token("映画", "名詞", "一般", "エイガ"),
            Token("を", "助詞", "格助詞", "ヲ"),
            Token("み", "動詞", "自立", "ミ"),
            Token("まし", "助動詞", "*", "マシ"),
            Token("た", "助動詞", "*", "タ"),
            Token("か", "助詞", "終助詞", "カ"),
            Token("カナ", "名詞", "一般", "カナ"),
            Token("見た", "動詞", "自立", "ミタ"),
            Token("？", "記号", "一般", ""),
        ]
        source = "映画をみましたか カナ見た？"
        self.assertEqual(intents(source, tokens, {"えいが": {"映画"}}, counts), [
            ("映画", "えいが"), ("を", "を"), ("みました", "みました"), ("か", "か"),
            (" ", " "), ("カナ", "かな"), ("見た", "-"), ("？", "？"),
        ])
        self.assertEqual(counts["unsupported_inflectable"], 1)
        with self.assertRaisesRegex(ValueError, "本文の末尾"):
            intents(source, tokens[:-1], {}, Counter())

    def test_euc_jp_dictionary_and_literal_tsv(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            dictionary = root / "SKK-JISYO.L"
            dictionary.write_bytes((
                ';; okuri-ari entries.\nみr /見/\n;; okuri-nasi entries.\n'
                'えいが /映画;注釈/映畫/\nきごう /(concat "x")/\n'
            ).encode("euc_jp"))
            entries = load_candidates(dictionary)
            self.assertEqual(entries["えいが"], {"映画", "映畫"})
            self.assertNotIn("みr", entries)
            self.assertEqual(entries["きごう"], set())
            path = root / "sample.tsv"
            write_tsv(path, [("tune", "web", "web-1", 1, '"', '"')])
            self.assertEqual(path.read_text(encoding="utf-8"),
                             "\t".join(COLUMNS) + '\ntune\tweb\tweb-1\t1\t"\t"\n')

    def test_partition_rejects_previous_test_ids_and_shared_chat_speakers(self):
        def write_ids(path, pairs):
            with path.open("w", encoding="utf-8", newline="") as stream:
                writer = csv.writer(stream, delimiter="\t")
                writer.writerow(PRIOR_COLUMNS)
                writer.writerows((*pair, 1, 1, "", "", "かな") for pair in pairs)

        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            prior, fresh = root / "prior.tsv", root / "fresh.tsv"
            write_ids(prior, [("tune", "web-w001"), ("test", "chat-00001")])
            write_ids(fresh, [("test", "chat-00001")])
            with self.assertRaisesRegex(ValueError, "分割が重複"):
                partition_sources(prior, fresh, root, root, root)
            write_ids(fresh, [("test", "chat-00002")])

            def chats(_root, identifiers):
                for identifier in identifiers:
                    yield Document(identifier, "rpc", (), ("shared", identifier))

            kwdlc = root / "org" / "w"
            kwdlc.mkdir(parents=True)
            (kwdlc / "w001.org").write_text("# S-ID:w001-1\n今日の話。\n", encoding="utf-8")
            with (
                patch("scripts.prediction.optimize.corpus.read_chat", chats),
                patch("scripts.prediction.optimize.corpus.read_livedoor", return_value=iter(())),
            ):
                with self.assertRaisesRegex(ValueError, "共通する話者"):
                    partition_sources(prior, fresh, root, root, root)

    def test_manifest_selects_public_ids_and_checks_that_sources_exist(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            kwdlc = root / "org" / "w"
            kwdlc.mkdir(parents=True)
            (kwdlc / "w001.org").write_text("# S-ID:w001-1\n今日の話。\n", encoding="utf-8")
            archive = root / "livedoor.tar.gz"
            manifest = root / "splits.tsv"
            manifest.write_text(manifest_text({"tune": {"web-w001"}, "test": {"web-livedoor-1"}}),
                                encoding="utf-8")
            with (
                patch("scripts.prediction.optimize.corpus.livedoor_ids", return_value=["web-livedoor-1"]),
                patch("scripts.prediction.optimize.corpus.read_livedoor", return_value=[
                    Document("web-livedoor-1", "news", ("明日の話。",)),
                ]),
            ):
                partitions = manifest_sources(manifest, root, root, archive)
                self.assertEqual(partitions["tune"]["web-w001"].lines, ("今日の話。",))
                self.assertEqual(partitions["test"]["web-livedoor-1"].lines, ("明日の話。",))
                (kwdlc / "w001.org").unlink()
                with self.assertRaisesRegex(ValueError, "分割表と一致"):
                    manifest_sources(manifest, root, root, archive)

    def test_holdout_resolves_frozen_sentences_and_rejects_leakage(self):
        web = Document("web-livedoor-1", "news", ("今日の話。明日の話。",))
        chat = Document("chat-00001", "rpc", ("話をしましょう",), ("a", "b"))
        previous_web = Document("web-w001", "kwdlc", ("今日の話。",))
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / "dialogues").mkdir()
            (root / "dialogues/00001.json").touch()
            archive = root / "livedoor.tar.gz"
            manifest = root / "holdout.tsv"

            def write_manifest(ordinal, web_body):
                manifest.write_text(
                    "doc_sha256\tsentence\tbody_sha256\n"
                    f"{text_digest(web.identifier)}\t{ordinal}\t{text_digest(web_body)}\n"
                    f"{text_digest(chat.identifier)}\t1\t{text_digest(chat.lines[0])}\n",
                    encoding="utf-8",
                )

            with (
                patch("scripts.prediction.optimize.corpus.HOLDOUT_COUNT", 1),
                patch("scripts.prediction.optimize.corpus.livedoor_ids", return_value=[web.identifier]),
                patch("scripts.prediction.optimize.corpus.read_livedoor", return_value=[web]),
                patch("scripts.prediction.optimize.corpus.read_chat", return_value=[chat]),
            ):
                write_manifest(2, "明日の話。")
                previous = {previous_web.identifier: previous_web}
                _, selected = holdout_sentences(manifest, previous, root, archive)
                self.assertEqual([row.body for row in selected["web"]], ["明日の話。"])
                self.assertEqual([row.body for row in selected["chat"]], ["話をしましょう"])
                with self.assertRaisesRegex(ValueError, "文書 ID が重複"):
                    holdout_sentences(manifest, {web.identifier: web}, root, archive)
                previous_chat = Document("chat-00002", "rpc", (), ("b", "c"))
                with self.assertRaisesRegex(ValueError, "共通する話者"):
                    holdout_sentences(manifest, {previous_chat.identifier: previous_chat}, root, archive)
                write_manifest(2, "今日の話。")
                with self.assertRaisesRegex(ValueError, "本文のハッシュ"):
                    holdout_sentences(manifest, previous, root, archive)
                write_manifest(1, "今日の話。")
                with self.assertRaisesRegex(ValueError, "本文が.*重複"):
                    holdout_sentences(manifest, previous, root, archive)

    def test_stem_is_a_real_dictionary_candidate_and_suffix_joins_auxiliaries(self):
        source = "努力しませんが"
        tokens = [
            Token("努力し", "動詞", "自立", "ドリョクシ"),
            Token("ませ", "助動詞", "*", "マセ"),
            Token("ん", "助動詞", "*", "ン"),
            Token("が", "助詞", "接続助詞", "ガ"),
        ]
        counts = Counter()
        self.assertEqual(intents(source, tokens, {"どりょく": {"努力"}}, counts), [
            ("努力", "どりょく"), ("しません", "しません"), ("が", "が"),
        ])
        self.assertEqual(counts["dictionary_stem"], 1)


if __name__ == "__main__":
    unittest.main()
