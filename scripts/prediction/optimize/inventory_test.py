import csv
import gzip
import hashlib
import lzma
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from . import inventory


def form(role, inflection, lemma, conjugation="一段"):
    return inventory.Form(role, conjugation, inflection, lemma)


def model(words, transitions):
    data, _, _ = inventory.screen.model_text(words, transitions)
    return gzip.compress(data, mtime=0)


class InventoryTest(unittest.TestCase):
    def test_gram_counts_do_not_accept_incomplete_or_cross_bunsetsu_matches(self):
        forms = {
            "でき": {form("verb", "連用形", "できる")},
            "ます": {form("aux", "基本形", "ます", "特殊・マス")},
            "まし": {form("aux", "連用形", "ます", "特殊・マス"),
                     form("aux", "命令ｉ", "ます", "特殊・マス")},
            "た": {form("aux", "基本形", "た", "特殊・タ")},
            "いる": {form("verb", "基本形", "いる")},
            "が": {form("particle", "*", "が")},
        }
        with tempfile.TemporaryDirectory() as directory:
            paths = [Path(directory) / f"{order}.xz" for order in (1, 2, 3)]
            bodies = (
                "でき\t4000000\nます\t4000000\nまし\t6000000\nた\t6000000\nいる\t6000000\n",
                "でき ます\t2000000\nでき まし\t2000000\nまし た\t4000000\nいる ます\t4000000\n",
                "でき まし た\t1500000\nが でき まし\t400000\nいる まし た\t4000000\n",
            )
            for path, body in zip(paths, bodies):
                path.write_bytes(lzma.compress(body.encode()))
            pool = {entry["surface"]: entry for entry in inventory.extract(paths, forms, {"ます"})}

        self.assertEqual({"ます", "ました", "できます", "できました"}, set(pool))
        self.assertEqual(1_500_000, pool["できました"]["count"])
        self.assertEqual(0.375, pool["できました"]["association"])
        self.assertEqual(1_500_000, pool["ました"]["successors"]["s:でき"])
        self.assertEqual(300_000, pool["ました"]["successors"]["s:ができ"])
        self.assertEqual({"s:でき": 2_000_000}, pool["ます"]["successors"])

    def test_fit_documents_cannot_overlap_evaluation_partitions(self):
        header = ("split", "book", "sentence", "unit", "context", "anchor", "target")
        rows = [
            ("fit", "fit-1", "1", "1", "", "", "終わりました"),
            ("fit", "fit-1", "2", "1", "", "", "ました"),
            ("fit", "fit-2", "1", "1", "", "", "した"),
            ("tune", "tune-1", "1", "1", "", "", "ました"),
        ]
        with tempfile.TemporaryDirectory() as directory, patch.object(inventory, "HERE", Path(directory)):
            path = Path(directory) / "units.tsv"
            with path.open("w", encoding="utf-8", newline="") as stream:
                writer = csv.writer(stream, delimiter="\t")
                writer.writerow(header)
                writer.writerows(rows)

            def write_manifests(doc):
                digest = hashlib.sha256(doc.encode()).hexdigest()
                for name in inventory.SUPPORT_MANIFESTS:
                    (Path(directory) / name).write_text(f"doc_sha256\n{digest}\n", encoding="utf-8")

            write_manifests("tune-1")
            books, manifests = inventory.fit_books(path)
            self.assertEqual({"fit-1", "fit-2"}, books)
            self.assertEqual(set(inventory.SUPPORT_MANIFESTS), set(manifests))
            write_manifests("fit-2")
            with self.assertRaisesRegex(ValueError, "重複"):
                inventory.fit_books(path)

    def test_fit_matches_whole_contiguous_tokens_with_modern_readings(self):
        classify = inventory.classify
        self.assertIsNone(classify("れ", "助動詞", "*", "文語・ル", "連用形", "る"))
        self.assertIsNone(classify("せ", "動詞", "接尾", "五段・サ行", "命令ｅ", "す"))
        self.assertFalse(inventory.terminal((form("aux", "仮定形", "ぬ", "特殊・ヌ"),)))
        stem = form("verb", "連用形", "できる")
        polite = form("aux", "基本形", "ます", "特殊・マス")
        copula = form("aux", "基本形", "です", "特殊・デス")
        parts = {("でき", "ます"), ("に", "ます"), ("す", "か", "ね"), ("で", "き", "ます")}
        genuine = [("でき", 0, 6, stem), ("ます", 6, 12, polite)]
        spaced = [("でき", 0, 6, stem), ("ます", 7, 13, polite)]
        boundary = [("です", 0, 6, copula), ("か", 6, 9, None), ("ね", 9, 12, None)]
        particle = [("に", 0, 3, None), ("ます", 3, 9, polite)]
        self.assertEqual([("でき", "ます")], list(inventory.observe_tokens(genuine, parts)))
        for tokens in (spaced, boundary, particle):
            self.assertEqual([], list(inventory.observe_tokens(tokens, parts)))


class AssetFactoryTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.context = "s:でき"
        self.words = {("ます", "ます"): ("aux", 50, 7), ("に", "に"): ("particle", 30, 0)}
        self.transitions = {self.context: {("ます", "ます"): 5, ("に", "に"): 1}}
        self.prior = self.root / "prior.gz"
        self.prior.write_bytes(model(self.words, self.transitions))
        digest = hashlib.sha256(self.prior.read_bytes()).hexdigest()
        self.enterContext(patch.object(inventory.phrase, "BASE_SHA256", digest))
        self.base = self.root / "C.gz"
        self.base.write_bytes(model({
            **self.words,
            ("ます", "ます"): ("chunk", 50, 7),
            ("ました", "ました"): ("chunk", 20, 0),
            ("である", "である"): ("chunk", 3_000, 0),
        }, {
            self.context: {**self.transitions[self.context], ("ました", "ました"): 3},
        }))
        self.pool = {
            "base_sha256": hashlib.sha256(self.base.read_bytes()).hexdigest(),
            "candidates": [
                {"surface": "ました", "count": 500_000, "successors": {self.context: 150_000}},
                {"surface": "ます", "count": 100_000, "successors": {self.context: 100_000}},
                {"surface": "できそう", "count": 70_000, "successors": {}},
                {"surface": "ました", "count": 400_000, "successors": {
                    self.context: 200_000, "s:言い": 160_000,
                }},
                {"surface": "できた", "count": 300_000, "successors": {}},
            ],
        }

    def factory(self):
        return inventory.AssetFactory(self.base, self.pool, prior_path=self.prior)

    def config(self, *surfaces, minimum=100_000, scale=1.0):
        return {
            "inventoryTransitionMinCount": minimum,
            "inventoryTransitionScale": scale,
            **{f"phrase_{surface}": surface in surfaces for surface in self.factory().surfaces},
        }

    def test_empty_selection_is_original_asset_and_each_surface_can_be_selected(self):
        factory = self.factory()
        self.assertEqual(("である", "できそう", "できた", "ました", "ます"), factory.surfaces)
        empty = self.root / "empty.gz"
        stats = factory.write(empty, self.config())
        self.assertEqual(self.prior.read_bytes(), empty.read_bytes())
        self.assertEqual([], stats["chunks"])
        self.assertEqual(["である", "ました", "ます"], stats["removed_chunks"])

        for surface in factory.surfaces:
            with self.subTest(surface=surface):
                path = self.root / f"{surface}.gz"
                stats = factory.write(path, self.config(surface))
                self.assertEqual([surface], stats["chunks"])
                words, transitions = inventory.screen.read_base(path)
                key = surface, surface
                self.assertEqual({key}, {key for key, entry in words.items() if entry[0] == "chunk"})
                self.assertEqual(self.words.keys() - {key}, words.keys() - {key})
                if surface == "である":
                    self.assertEqual(("chunk", 3_000, 0), words[key])
                    self.assertEqual(self.transitions, transitions)
                if surface == "ます":
                    self.assertEqual(("chunk", 50, 7), words[key])

    def test_split_counts_use_maximum_without_replacing_rows(self):
        path = self.root / "merged.gz"
        config = self.config("ました")
        stats = self.factory().write(path, config)
        self.assertEqual(self.config("ました"), config)
        self.assertEqual(["ました"], stats["chunks"])
        self.assertEqual(3, stats["words"])
        self.assertEqual(4, stats["transitions"])
        words, transitions = inventory.screen.read_base(path)
        key = "ました", "ました"
        self.assertEqual(("chunk", 32, 0), words[key])
        self.assertEqual({
            self.context: {**self.transitions[self.context], key: 13},
            "s:言い": {key: 10},
        }, transitions)

    def test_only_explicit_transition_settings_are_applied(self):
        factory = self.factory()
        key = "ました", "ました"
        low = self.root / "low.gz"
        high = self.root / "high.gz"
        off = self.root / "off.gz"
        factory.write(low, self.config("ました", minimum=200_000, scale=0.5))
        factory.write(high, self.config("ました", scale=2))
        factory.write(off, self.config("ました", scale=0))
        self.assertEqual({
            self.context: {**self.transitions[self.context], key: 6},
        }, inventory.screen.read_base(low)[1])
        self.assertEqual({
            self.context: {**self.transitions[self.context], key: 25},
            "s:言い": {key: 20},
        }, inventory.screen.read_base(high)[1])
        self.assertEqual(self.transitions, inventory.screen.read_base(off)[1])

        missing = self.config("ました")
        del missing["inventoryTransitionMinCount"]
        with self.assertRaises(KeyError):
            factory.write(self.root / "missing.gz", missing)

    def test_all_surface_choices_and_transitions_are_emitted(self):
        extra = [chr(0x3041 + index) + "た" for index in range(45)]
        self.pool["candidates"].extend({
            "surface": surface, "count": 200_000,
            "successors": {self.context: 100_000, f"s:{surface}": 100_000},
        } for surface in extra)
        factory = self.factory()
        path = self.root / "all.gz"
        stats = factory.write(path, self.config(*factory.surfaces))
        words, transitions = inventory.screen.read_base(path)
        self.assertEqual(list(factory.surfaces), stats["chunks"])
        self.assertEqual(50, len(stats["chunks"]))
        self.assertEqual(51, len(words))
        keys = {(surface, surface) for surface in extra}
        self.assertEqual(keys | {("ました", "ました")} | self.transitions[self.context].keys(),
                         transitions[self.context].keys())
        for surface in extra:
            self.assertEqual({(surface, surface): 6}, transitions[f"s:{surface}"])

    def test_surface_choices_require_explicit_booleans(self):
        path = self.root / "invalid.gz"
        config = self.config()
        del config["phrase_である"]
        with self.assertRaises(KeyError):
            self.factory().write(path, config)
        with self.assertRaisesRegex(ValueError, "真偽値"):
            self.factory().write(path, {**config, "phrase_である": 1})
        self.assertFalse(path.exists())

if __name__ == "__main__":
    unittest.main()
