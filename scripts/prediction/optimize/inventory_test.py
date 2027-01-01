import csv
import gzip
import hashlib
import io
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

    def test_generation_retains_c_only_in_expansion_and_preserves_bounds(self):
        before = {("ます", "ます"): ("aux", 50, 7), ("できる", "できる"): ("hira", 10, 0)}
        context = "s:でき"
        original = {context: {("ます", "ます"): 1}}
        c_words = {
            **before,
            ("ます", "ます"): ("chunk", 50, 7),
            ("ました", "ました"): ("chunk", 20, 0),
        }
        c_transitions = {context: {**original[context], ("ました", "ました"): 3}}
        base = model(c_words, c_transitions)
        prior = model(before, original)
        candidates = [
            {"surface": "ました", "parts": ["まし", "た"], "count": 900_000,
             "association": 0.2, "documents": 4, "successors": {context: 200_000}},
            {"surface": "できそう", "parts": ["でき", "そう"], "count": 70_000,
             "association": 0.3, "documents": 0, "successors": {}},
            {"surface": "できた", "parts": ["でき", "た"], "count": 300_000,
             "association": 0.1, "documents": 20, "successors": {context: 150_000}},
        ]
        pool = {"base_sha256": hashlib.sha256(base).hexdigest(), "candidates": candidates}
        config = {
            "inventoryMinCount": 25_000, "inventoryMinAssociation": 0,
            "inventoryMaxParts": 3, "inventoryMaxLength": 6, "inventoryMaxChunks": 1,
        }
        with (
            tempfile.TemporaryDirectory() as directory,
            patch.object(inventory.phrase, "git_asset", return_value=prior),
            patch.object(inventory.phrase, "BASE_SHA256", hashlib.sha256(prior).hexdigest()),
            patch.object(inventory, "MAX_WORDS", 4),
        ):
            root = Path(directory)
            c_path = root / "C.gz"
            c_path.write_bytes(base)
            factory = inventory.AssetFactory(c_path, pool)
            shrink = factory.write(root / "shrink.gz", {**config, "inventoryMaxChunks": 0})
            self.assertEqual(["ました", "ます"], shrink["removed_chunks"])
            self.assertEqual((before, original), inventory.screen.read_base(root / "shrink.gz"))
            selected = factory.write(root / "selected.gz", {**config, "inventoryMinDocuments": 5})
            self.assertEqual(["できた"], selected["chunks"])
            weighted = factory.write(root / "weighted.gz", {**config, "inventorySupportWeight": 1})
            self.assertEqual(["できた"], weighted["chunks"])

            expansion = {**config, "inventoryRetainC": True, "inventoryMaxChunks": 4}
            first = factory.write(root / "expand.gz", expansion)
            second = factory.write(root / "repeat.gz", expansion)
            self.assertEqual(first, second)
            self.assertEqual(["できた"], first["added_chunks"])
            self.assertEqual([], first["removed_chunks"])
            self.assertEqual(4, first["words"])
            words, transitions = inventory.screen.read_base(root / "expand.gz")
            self.assertEqual(c_words, {key: words[key] for key in c_words})
            self.assertEqual(c_transitions[context], {key: transitions[context][key] for key in c_transitions[context]})
            self.assertGreater(transitions[context]["できた", "できた"], 0)

            no_edges = factory.write(root / "noedges.gz", {**expansion, "inventoryTransitionMinCount": 200_000})
            self.assertEqual(first["chunks"], no_edges["chunks"])
            self.assertEqual(c_transitions, inventory.screen.read_base(root / "noedges.gz")[1])
            self.assertEqual((c_words, c_transitions), inventory.screen.read_base(io.BytesIO(c_path.read_bytes())))

    def test_free_selection_can_replace_weak_full_row_and_zero_scale_keeps_base(self):
        context = "s:でき"
        prior_words = {
            ("ます", "ます"): ("aux", 50, 0),
            ("に", "に"): ("particle", 30, 0),
        }
        prior_row = {("ます", "ます"): 5, ("に", "に"): 1}
        prior = model(prior_words, {context: prior_row})
        pool = {
            "base_sha256": hashlib.sha256(prior).hexdigest(),
            "candidates": [{
                "surface": "ました", "parts": ["まし", "た"], "count": 500_000,
                "association": 0.1, "documents": 0, "successors": {context: 150_000},
            }],
        }
        config = {
            "inventoryMinCount": 25_000, "inventoryMinAssociation": 0,
            "inventoryMaxParts": 3, "inventoryMaxLength": 6, "inventoryMaxChunks": 1,
        }
        with (
            tempfile.TemporaryDirectory() as directory,
            patch.object(inventory.phrase, "git_asset", return_value=prior),
            patch.object(inventory.phrase, "BASE_SHA256", hashlib.sha256(prior).hexdigest()),
            patch.object(inventory.screen, "MAX_NEXT", 2),
        ):
            root = Path(directory)
            base = root / "C.gz"
            base.write_bytes(prior)
            factory = inventory.AssetFactory(base, pool)
            normal, retain, no_edges = root / "normal.gz", root / "retain.gz", root / "noedges.gz"
            factory.write(normal, config)
            factory.write(retain, {**config, "inventoryRetainC": True})
            factory.write(no_edges, {**config, "inventoryTransitionScale": 0})
            row = inventory.screen.read_base(normal)[1][context]
            self.assertEqual({("ました", "ました"), ("ます", "ます")}, set(row))
            self.assertEqual(prior_row, inventory.screen.read_base(retain)[1][context])
            self.assertEqual(prior_row, inventory.screen.read_base(no_edges)[1][context])


if __name__ == "__main__":
    unittest.main()
