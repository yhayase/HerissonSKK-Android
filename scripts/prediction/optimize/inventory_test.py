import gzip
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from . import inventory


def model(words, transitions):
    data, _, _ = inventory.screen.model_text(words, transitions)
    return gzip.compress(data, mtime=0)


class InventoryTest(unittest.TestCase):
    def test_counts_all_overlapping_hiragana_substrings_at_each_length(self):
        long = "あいうえおかきくけこ"
        lines = ["ああああ", long, "読んであ", "あ\tあ", "あ。あ"]
        pool = {entry["surface"]: entry for entry in inventory.count_substrings(lines, {"読んで"})}

        self.assertEqual({
            "surface": long, "count": 1, "association": 0.1, "successors": {},
        }, pool[long])
        self.assertEqual(10, pool["あ"]["count"])
        self.assertEqual(1.0, pool["あ"]["association"])
        self.assertEqual(3, pool["ああ"]["count"])
        self.assertEqual(0.3, pool["ああ"]["association"])
        self.assertEqual(2, pool["あああ"]["count"])
        self.assertEqual(1, pool["ああああ"]["count"])
        self.assertEqual({
            "a:読んで": 1, "s:あ": 3, "s:ああ": 2, "s:あああ": 1, "s:で": 1, "s:んで": 1,
        }, pool["あ"]["successors"])
        self.assertEqual({"s:あ": 2, "s:ああ": 1}, pool["ああ"]["successors"])
        self.assertEqual({"s:うえお": 1, "s:えお": 1, "s:お": 1}, pool["かきくけこ"]["successors"])
        self.assertNotIn("読んであ", pool)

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

            result = inventory.build_pool(base, kwdlc, chat)
            path = root / "pool.json"
            path.write_text(json.dumps(result), encoding="utf-8")
            self.assertEqual(result, inventory.load_pool(path))
            self.assertEqual(2, result["fit_document_count"])
            pool = {entry["surface"]: entry for entry in result["candidates"]}
            self.assertNotIn("はずれ", pool)
            self.assertEqual(7, pool["あ"]["count"])
            self.assertEqual(3, pool["ああ"]["count"])
            self.assertEqual(1, pool["ああ"]["successors"]["a:読んで"])
            self.assertEqual(1, pool["あああ"]["count"])
            self.assertNotIn("ああああ", pool)

            result["candidates"][0]["association"] = 0.2
            path.write_text(json.dumps(result), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "確率"):
                inventory.load_pool(path)

            (root / inventory.EXCLUDED_MANIFESTS[0]).write_text(
                f"doc_sha256\n{inventory.corpus.text_digest('chat-00001')}\n", encoding="ascii",
            )
            with self.assertRaisesRegex(ValueError, "重複"):
                inventory.build_pool(base, kwdlc, chat)


class AssetFactoryTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.context = "s:でき"
        self.short = "あ"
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
            "base_sha256": hashlib.sha256(self.base.read_bytes()).hexdigest(),
            "candidates": [
                {"surface": self.short, "count": 10, "association": 1.0, "successors": {}},
                {"surface": self.long, "count": 6, "association": 0.5, "successors": {self.context: 3}},
                {"surface": "でした", "count": 9, "association": 0.25, "successors": {self.context: 9}},
                {"surface": "ました", "count": 3, "association": 0.6, "successors": {self.context: 3}},
                {"surface": "ます", "count": 6, "association": 0.5, "successors": {self.context: 6}},
            ],
        }

    def factory(self):
        return inventory.AssetFactory(self.base, self.pool, prior_path=self.prior)

    def config(self, *, count=6, probability=0.5, transition=2, scale=0.5):
        return {
            "inventoryMinCount": count,
            "inventoryMinProbability": probability,
            "inventoryTransitionMinCount": transition,
            "inventoryTransitionScale": scale,
        }

    def test_only_frequency_and_probability_select_chunks_including_single_and_long(self):
        factory = self.factory()
        self.assertEqual((10, 9), (factory.max_count, factory.max_transition_count))
        path = self.root / "selected.gz"
        stats = factory.write(path, self.config())
        self.assertEqual([self.short, self.long, "ます"], stats["chunks"])
        self.assertEqual(["です", "ました"], stats["removed_chunks"])
        words, transitions = inventory.screen.read_base(path)
        self.assertEqual({
            **self.words,
            (self.short, self.short): ("chunk", 10, 0),
            (self.long, self.long): ("chunk", 6, 0),
            self.stock: ("chunk", 6, 7),
        }, words)
        self.assertEqual(
            {self.context: {self.stock: 3, ("に", "に"): 1, (self.long, self.long): 2}}, transitions,
        )

    def test_transition_threshold_and_scale_change_only_transitions(self):
        factory = self.factory()
        high = self.root / "high.gz"
        off = self.root / "off.gz"
        for path, config in (
            (high, self.config(transition=5, scale=2)),
            (off, self.config(transition=1, scale=0)),
        ):
            self.assertEqual([self.short, self.long, "ます"], factory.write(path, config)["chunks"])
        high_words, high_transitions = inventory.screen.read_base(high)
        off_words, off_transitions = inventory.screen.read_base(off)
        self.assertEqual(high_words, off_words)
        self.assertEqual({self.context: {self.stock: 12, ("に", "に"): 1}}, high_transitions)
        self.assertEqual(self.transitions, off_transitions)

    def test_empty_selection_restores_stock_asset(self):
        path = self.root / "empty.gz"
        stats = self.factory().write(path, self.config(count=11))
        self.assertEqual([], stats["chunks"])
        self.assertEqual(self.prior.read_bytes(), path.read_bytes())

    def test_candidates_are_tied_to_reference_asset_with_sha256(self):
        self.pool["base_sha256"] = "0" * 64
        with self.assertRaisesRegex(ValueError, "SHA-256"):
            self.factory()


if __name__ == "__main__":
    unittest.main()
