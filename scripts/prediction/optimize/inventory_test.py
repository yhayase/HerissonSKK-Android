import gzip
import hashlib
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from . import inventory


def model(words, transitions):
    data, _, _ = inventory.screen.model_text(words, transitions)
    return gzip.compress(data, mtime=0)


def segment(words_by_line):
    def token_spans(lines):
        for raw in lines:
            line = raw.decode()
            end = 0
            spans = []
            for word in words_by_line[line]:
                start = line.index(word, end)
                end = start + len(word)
                spans.append((start, end, word))
            yield spans
    return token_spans


class InventoryTest(unittest.TestCase):
    def test_formats_utf8_offsets_with_skipped_whitespace_and_empty_lines(self):
        output = "0\t3\tあ\n5\t11\tござ\nEOS\nEOS\n".encode()
        with patch.object(inventory.subprocess, "run", return_value=SimpleNamespace(stdout=output)) as run:
            spans = list(inventory.token_spans(["あ \tござ".encode(), b""]))
        self.assertEqual([[(0, 1, "あ"), (3, 5, "ござ")], []], spans)
        self.assertEqual("あ \tござ\n\n".encode(), run.call_args.kwargs["input"])

    def test_counts_overlaps_at_word_boundaries_and_raw_initials(self):
        full = "こちらこそありがとうございました"
        words = {
            full: ("こちら", "こそ", "ありがとう", "ござい", "まし", "た"),
            "たたたた": ("た", "た", "た", "た"),
            "読んでたた": ("読ん", "で", "た", "た"),
            "た漢た": ("た", "漢", "た"),
            "た。た": ("た", "。", "た"),
            "た \tた": ("た", "た"),
            "た": ("た",),
        }
        with (patch.object(inventory, "token_spans", side_effect=segment(words)),
              patch.object(inventory, "MIN_PHRASE_COUNT", 1)):
            rows, initials, extracted = inventory.count_phrases([*words, "た"], {"読んで"})
        pool = {entry["surface"]: entry for entry in rows}
        self.assertIn(full, pool)
        self.assertIn("こちらこそありがとうございまし", pool)
        for missing in ("こちら", "ちらこそありがとうございました", "こちらこ", "た", "たたたたた"):
            self.assertNotIn(missing, pool)
        self.assertEqual(15, initials["た"])
        self.assertEqual(4, pool["たた"]["count"])
        self.assertEqual(4 / 15, pool["たた"]["association"])
        self.assertEqual(2, pool["たたた"]["count"])
        self.assertEqual(1, pool["たたたた"]["count"])
        self.assertEqual({
            "a:読んで": 1, "s:た": 2, "s:たた": 1, "s:で": 1, "s:んで": 1,
        }, pool["たた"]["successors"])
        self.assertEqual(extracted, len(pool))

    def test_applies_count_and_probability_thresholds_to_fixed_pool(self):
        words = {
            "あし": ("あ", "し"),
            "あ": ("あ",),
            "いし": ("い", "し"),
            "い": ("い",),
            "うし": ("う", "し"),
        }
        lines = ["あし"] * 5 + ["あ"] * 9_995 + ["いし"] * 5 + ["い"] * 9_996 + ["うし"] * 4
        with patch.object(inventory, "token_spans", side_effect=segment(words)):
            rows, initials, extracted = inventory.count_phrases(lines, set())
        self.assertEqual([{"surface": "あし", "count": 5, "association": 0.0005, "successors": {}}], rows)
        self.assertEqual({"あ": 10_000}, initials)
        self.assertEqual(3, extracted)

    def test_fit_manifest_identifies_raw_documents_in_both_sources(self):
        with tempfile.TemporaryDirectory() as directory, patch.object(inventory, "HERE", Path(directory)):
            root = Path(directory)
            kwdlc = root / "kwdlc"
            chat = root / "chat"
            (kwdlc / "org" / "dir").mkdir(parents=True)
            (chat / "dialogues").mkdir(parents=True)
            (kwdlc / "org" / "dir" / "doc.org").write_text("# S-ID:doc-1\n読んでああ。\n", encoding="utf-8")
            (kwdlc / "org" / "dir" / "ignored.org").write_text("# S-ID:ignored-1\nはずれ。\n", encoding="utf-8")
            (chat / "dialogues" / "00001.json").write_text(json.dumps({
                "dialogue_id": 1, "interlocutors": [1, 2],
                "utterances": [
                    {"interlocutor_id": 1, "utterance_id": 0, "text": "あああ\nあ"},
                    {"interlocutor_id": 2, "utterance_id": 1, "text": "あ"},
                ],
            }), encoding="utf-8")
            fit = {inventory.corpus.text_digest(doc) for doc in ("web-doc", "chat-00001")}
            manifest = root / inventory.FIT_MANIFEST
            manifest.write_text("doc_sha256\n" + "\n".join(sorted(fit)) + "\n", encoding="ascii")
            for name in inventory.EXCLUDED_MANIFESTS:
                (root / name).write_text("doc_sha256\n", encoding="ascii")
            base = root / "C.gz"
            stock = ("あい", "あい")
            base.write_bytes(model({stock: ("hira", 1, 0)}, {"a:読んで": {stock: 1}}))

            words = {
                "読んでああ。": ("読ん", "で", "あ", "あ", "。"),
                "あああ": ("あ", "あ", "あ"),
                "あ": ("あ",),
            }
            self.enterContext(patch.object(inventory, "token_spans", side_effect=segment(words)))
            self.enterContext(patch.object(inventory, "MIN_PHRASE_COUNT", 1))
            self.enterContext(patch.object(inventory, "PHRASE_COUNT", 4))
            result = inventory.build_pool(base, kwdlc, chat, fixed_phrases=True)
            path = root / "pool.json"
            path.write_text(json.dumps(result), encoding="utf-8")
            self.assertEqual(result, inventory.load_fixed_pool(path))
            self.assertEqual(2, result["fit_document_count"])
            pool = {entry["surface"]: entry for entry in result["candidates"]}
            self.assertNotIn("はずれ", pool)
            self.assertEqual({"あ": 7, "で": 1}, result["initial_counts"])
            self.assertNotIn("あ", pool)
            self.assertEqual(3, pool["ああ"]["count"])
            self.assertEqual(1, pool["ああ"]["successors"]["a:読んで"])
            self.assertEqual(1, pool["あああ"]["count"])
            self.assertNotIn("ああああ", pool)

            result["candidates"][0]["association"] = 0.2
            path.write_text(json.dumps(result), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "確率"):
                inventory.load_fixed_pool(path)

            legacy = inventory.build_pool(base, kwdlc, chat)
            path.write_text(json.dumps(legacy), encoding="utf-8")
            self.assertEqual(legacy, inventory.load_pool(path))
            with self.assertRaisesRegex(ValueError, "形式"):
                inventory.load_fixed_pool(path)
            legacy_counts = {entry["surface"]: entry["count"] for entry in legacy["candidates"]}
            self.assertEqual(7, legacy_counts["あ"])

            (root / inventory.EXCLUDED_MANIFESTS[0]).write_text(
                f"doc_sha256\n{inventory.corpus.text_digest('chat-00001')}\n", encoding="ascii",
            )
            with self.assertRaisesRegex(ValueError, "重複"):
                inventory.build_pool(base, kwdlc, chat, fixed_phrases=True)


class AssetFactoryTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.context = "s:でき"
        self.long = "できるかもしれません"
        self.stock = "ます", "ます"
        self.words = {self.stock: ("aux", 50, 7), ("に", "に"): ("particle", 30, 0)}
        self.transitions = {self.context: {self.stock: 5, ("に", "に"): 1}}
        self.prior = self.root / "prior.gz"
        self.prior.write_bytes(model(self.words, self.transitions))
        digest = hashlib.sha256(self.prior.read_bytes()).hexdigest()
        self.enterContext(patch.object(inventory.phrase, "BASE_SHA256", digest))
        self.base = self.root / "C.gz"
        self.base.write_bytes(model({
            **self.words,
            ("です", "です"): ("chunk", 3_000, 0),
            ("ました", "ました"): ("chunk", 3_000, 0),
        }, self.transitions))
        self.pool = {
            "version": inventory.FIXED_POOL_VERSION,
            "base_sha256": hashlib.sha256(self.base.read_bytes()).hexdigest(),
            "candidates": [
                {"surface": self.long, "count": 6, "association": 0.5, "successors": {self.context: 3}},
                {"surface": "ました", "count": 6, "association": 0.5, "successors": {self.context: 3}},
                {"surface": "ます", "count": 6, "association": 0.5, "successors": {self.context: 6}},
            ],
        }

    def factory(self):
        return inventory.AssetFactory(self.base, self.pool, prior_path=self.prior)

    def config(self, *included, transition=2, scale=0.5):
        return {
            "inventoryTransitionMinCount": transition,
            "inventoryTransitionScale": scale,
            **{"phrase_" + entry["surface"]: entry["surface"] in included for entry in self.pool["candidates"]},
        }

    def test_equal_frequency_and_probability_allow_independent_selection(self):
        factory = self.factory()
        path = self.root / "selected.gz"
        stats = factory.write(path, self.config(self.long, "ます"))
        self.assertEqual([self.long, "ます"], stats["chunks"])
        self.assertEqual(["です", "ました"], stats["removed_chunks"])
        words, transitions = inventory.screen.read_base(path)
        self.assertEqual({
            **self.words,
            (self.long, self.long): ("chunk", 6, 0),
            self.stock: ("chunk", 6, 7),
        }, words)
        self.assertEqual(
            {self.context: {self.stock: 3, ("に", "に"): 1, (self.long, self.long): 2}}, transitions,
        )

    def test_false_preserves_existing_word_and_transition_when_another_phrase_is_true(self):
        path = self.root / "selected.gz"
        self.factory().write(path, self.config(self.long))
        words, transitions = inventory.screen.read_base(path)
        self.assertEqual(self.words[self.stock], words[self.stock])
        self.assertEqual(self.transitions[self.context][self.stock], transitions[self.context][self.stock])

    def test_transition_threshold_and_scale_change_only_transitions(self):
        factory = self.factory()
        high = self.root / "high.gz"
        off = self.root / "off.gz"
        for path, config in (
            (high, self.config(self.long, "ます", transition=5, scale=2)),
            (off, self.config(self.long, "ます", transition=1, scale=0)),
        ):
            self.assertEqual([self.long, "ます"], factory.write(path, config)["chunks"])
        high_words, high_transitions = inventory.screen.read_base(high)
        off_words, off_transitions = inventory.screen.read_base(off)
        self.assertEqual(high_words, off_words)
        self.assertEqual({self.context: {self.stock: 12, ("に", "に"): 1}}, high_transitions)
        self.assertEqual(self.transitions, off_transitions)

    def test_empty_selection_restores_stock_asset(self):
        path = self.root / "empty.gz"
        stats = self.factory().write(path, self.config())
        self.assertEqual([], stats["chunks"])
        self.assertEqual(self.prior.read_bytes(), path.read_bytes())

    def test_requires_explicit_boolean_for_each_phrase(self):
        path = self.root / "invalid.gz"
        config = self.config()
        config.pop("phrase_" + self.long)
        with self.assertRaises(KeyError):
            self.factory().write(path, config)
        config["phrase_" + self.long] = 1
        with self.assertRaisesRegex(ValueError, "真偽値"):
            self.factory().write(path, config)
        self.assertFalse(path.exists())

    def test_legacy_pool_retains_shared_thresholds(self):
        self.pool["version"] = inventory.POOL_VERSION
        self.pool["candidates"][1]["count"] = 5
        factory = self.factory()
        self.assertEqual((6, 6), (factory.max_count, factory.max_transition_count))
        path = self.root / "legacy.gz"
        stats = factory.write(path, {
            "inventoryMinCount": 6, "inventoryMinProbability": 0.5,
            "inventoryTransitionMinCount": 1, "inventoryTransitionScale": 0,
        })
        self.assertEqual([self.long, "ます"], stats["chunks"])

    def test_missing_prior_requires_an_explicit_asset(self):
        with self.assertRaisesRegex(ValueError, "--prior-asset"):
            inventory.AssetFactory(self.base, self.pool)

    def test_candidates_are_tied_to_reference_asset_with_sha256(self):
        self.pool["base_sha256"] = "0" * 64
        with self.assertRaisesRegex(ValueError, "SHA-256"):
            self.factory()


if __name__ == "__main__":
    unittest.main()
