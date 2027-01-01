from io import BytesIO
import json
from pathlib import Path
import tarfile
import tempfile
import unittest

from .corpus import Document, text_digest
from .fresh_holdout import KOKORO_REVISION, manifest_text, previous_documents, read_kokoro, select_sentences


class FreshHoldoutTest(unittest.TestCase):
    def test_kokoro_reads_original_role_play_only_and_namespaces_speakers(self):
        data = {
            "review_by_client_en": {"evaluation_id": 11, "client_id": 1, "counselor_id": 2},
            "topic": {"main_jp": "家族"},
            "dialogue": [
                {"role": "client", "utterance": "接続の確認です。", "is_roleplay_utterance": False},
                {"role": "client", "utterance": "ちょっと相談です。", "is_roleplay_utterance": True},
                {"role": "counselor", "utterance": "こんにちは。\nどうしましたか", "is_roleplay_utterance": True},
            ],
        }
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "kokoro.tar.gz"
            name = f"KokoroChat-{KOKORO_REVISION}/kokorochat_dialogues/11.json"

            def write_dialogue():
                with tarfile.open(path, "w:gz") as archive:
                    body = json.dumps(data).encode("utf-8")
                    member = tarfile.TarInfo(name)
                    member.size = len(body)
                    archive.addfile(member, BytesIO(body))

            write_dialogue()
            self.assertEqual(list(read_kokoro(path)), [
                Document("chat-kokoro-11", "家族", ("ちょっと相談です。", "こんにちは。", "どうしましたか"),
                         ("kokoro:1", "kokoro:2")),
            ])
            data["dialogue"][0]["is_roleplay_utterance"] = "false"
            write_dialogue()
            with self.assertRaisesRegex(ValueError, "対話形式が不正"):
                list(read_kokoro(path))

    def test_fresh_selection_excludes_previous_documents_speakers_and_normalized_bodies(self):
        prior_article = Document("web-livedoor-1", "news", ("既出Ａです。余談です。",))
        prior_chat = Document("chat-00001", "rpc", ("以前の話題でした。",), ("rpc:a",))
        previous = {doc.identifier: doc for doc in (prior_article, prior_chat)}
        articles = [
            prior_article,
            Document("web-livedoor-2", "news", ("既出Aです。",)),
            Document("web-livedoor-3", "news", ("新しい話です。",)),
        ]
        dialogues = [
            Document("chat-kokoro-1", "相談", ("新しい話です。",), ("kokoro:1",)),
            Document("chat-kokoro-2", "相談", ("別の話です。",), ("rpc:a",)),
            Document("chat-kokoro-3", "相談", ("以前の話題でした。",), ("kokoro:2",)),
            Document("chat-kokoro-4", "相談", ("相談に来ました",), ("kokoro:3",)),
        ]
        audit = {}
        docs, chosen = select_sentences({"web": articles, "chat": dialogues}, previous, 1, audit)
        self.assertEqual(set(docs), {"web-livedoor-3", "chat-kokoro-4"})
        self.assertEqual({key: [row.body for row in rows] for key, rows in chosen.items()},
                         {"web": ["新しい話です。"], "chat": ["相談に来ました"]})
        self.assertEqual(audit["web_selection"]["excluded_prior_documents"], 1)
        self.assertEqual(audit["chat_selection"]["excluded_prior_speakers"], 1)
        _, reversed_selection = select_sentences(
            {"web": reversed(articles), "chat": reversed(dialogues)}, previous, 1, {},
        )
        self.assertEqual(manifest_text(chosen), manifest_text(reversed_selection))
        with self.assertRaisesRegex(ValueError, "chat の文が不足"):
            select_sentences({"web": articles, "chat": dialogues[:-1]}, previous, 1, {})

    def test_exclusions_fail_if_historical_document_is_missing(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            path = root / "exclusions.tsv"
            known = Document("web-livedoor-1", "news", ("既出の記事です。",))
            path.write_text(f"doc_sha256\n{text_digest(known.identifier)}\n", encoding="utf-8")
            self.assertEqual(previous_documents(path, root, root, {known.identifier: known}),
                             {known.identifier: known})
            with self.assertRaisesRegex(ValueError, "公開コーパスに見つかりません"):
                previous_documents(path, root, root, {})


if __name__ == "__main__":
    unittest.main()
