from io import BytesIO
import json
from pathlib import Path
import tarfile
import tempfile
import unittest
from unittest.mock import patch

from .corpus import Document, text_digest
from . import fresh_holdout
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
        counts = {"web": 1, "chat": 1}
        audit = {}
        docs, chosen = select_sentences({"web": articles, "chat": dialogues}, previous, counts, audit)
        self.assertEqual(set(docs), {"web-livedoor-3", "chat-kokoro-4"})
        self.assertEqual({key: [row.body for row in rows] for key, rows in chosen.items()},
                         {"web": ["新しい話です。"], "chat": ["相談に来ました"]})
        self.assertEqual(audit["web_selection"]["excluded_prior_documents"], 1)
        self.assertEqual(audit["chat_selection"]["excluded_prior_speakers"], 1)
        _, reversed_selection = select_sentences(
            {"web": reversed(articles), "chat": reversed(dialogues)}, previous, counts, {},
        )
        self.assertEqual(manifest_text(chosen), manifest_text(reversed_selection))
        with self.assertRaisesRegex(ValueError, "chat の文数が一致しません"):
            select_sentences({"web": articles, "chat": dialogues[:-1]}, previous, counts, {})

    def test_direct_holdout_excludes_full_prior_documents_and_both_speakers(self):
        web_ids = sorted((f"web-livedoor-{n}" for n in range(3)), key=fresh_holdout.order)
        chat_ids = sorted((f"chat-kokoro-{n}" for n in range(5)), key=fresh_holdout.order)
        articles = [
            Document(web_ids[0], "news", ("前回の記事です。", "記事末尾の別の文")),
            Document(web_ids[1], "news", ("初めての記事です。",)),
        ]
        dialogues = [
            Document(chat_ids[0], "相談", ("前回の相談です。",), ("kokoro:1", "kokoro:2")),
            Document(chat_ids[1], "相談", ("初めての文です。",), ("kokoro:3", "kokoro:1")),
            Document(chat_ids[2], "相談", ("また別の文です。",), ("kokoro:2", "kokoro:4")),
            Document(chat_ids[3], "相談", ("記事末尾の別の文",), ("kokoro:5", "kokoro:6")),
            Document(chat_ids[4], "相談", ("初めての相談です。",), ("kokoro:7", "kokoro:8")),
        ]
        candidates = {"web": articles, "chat": dialogues}
        counts = {"web": 1, "chat": 1}
        prior_audit = {}
        _, selected = select_sentences(candidates, {}, counts, prior_audit)
        prior_manifest = manifest_text(selected)
        with (
            patch.object(fresh_holdout, "HOLDOUT_COUNT", 1),
            patch.object(fresh_holdout, "DIRECT_COUNTS", counts),
            patch.object(fresh_holdout, "PRIOR_BODY_KEYS_SHA256", prior_audit["prior_body_keys_sha256"]),
        ):
            audit = {}
            documents, _ = fresh_holdout.direct_holdout(candidates, {}, prior_manifest, audit)
            self.assertEqual(set(documents), {web_ids[1], chat_ids[4]})
            self.assertEqual(audit["excluded_prior_holdout_documents"], 2)
            self.assertEqual(audit["chat_selection"]["excluded_prior_speakers"], 2)
            self.assertEqual(audit["chat_selection"]["excluded_normalized_body"], 1)
            with self.assertRaisesRegex(ValueError, "前回の独立評価用の文が固定した分割表と一致しません"):
                fresh_holdout.direct_holdout(candidates, {}, prior_manifest.replace("\t1\t", "\t2\t"), {})
            # 追加で確保できる対話があれば、固定の件数で打ち切らずに失敗します。
            dialogues[3] = Document(chat_ids[3], "相談", ("初めての別の相談です。",), ("kokoro:5", "kokoro:6"))
            with self.assertRaisesRegex(ValueError, "chat の文数が一致しません"):
                fresh_holdout.direct_holdout(candidates, {}, prior_manifest, {})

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
