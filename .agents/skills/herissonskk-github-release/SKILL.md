---
name: herissonskk-github-release
description: HerissonSKK-Android の GitHub リリースについて、版の相談、本文・記録の更新、配布用 APK の準備と検証、PR、タグ、公開や途中再開を依頼されたときに使います。Google Play への配信は対象外です。
---

# HerissonSKK の GitHub リリース

配布先は `yhayase/HerissonSKK-Android` の GitHub Releases です。[配布手順](../../../docs/distribution.md)と[リリース受入条件](../../../docs/release-acceptance.md)を参照します。対象の版、変更範囲、許可された操作を会話と実際の状態から確認します。

## 依頼範囲と再開位置

- **版の相談**では、直近の公開タグと対象ブランチの差分を確認し、版を提案して終了します。版指定のない通常の更新は従来どおり次のパッチ版を使います。
- **本文の作成・修正・レビュー**では、下記の「本文と記録」だけを扱います。レビューだけならファイルを変更しません。版番号更新、ビルド、プッシュは行いません。
- **リリース準備**では、ローカルで検証済み APK、チェックサム、本文、記録を用意し、作業ツリー、ブランチ、検証対象、成果物の場所、未確認事項を伝えて終了します。
- **公開**では、既存の準備結果を照合し、不足する工程から PR、マージ、タグ、下書き、公開の順に進めます。PR 作成まで、下書きまでなどの指定と既存の承認範囲を守ります。

準備・公開を始めるときや失敗した操作を再試行するときは、`git status`、`git remote -v`、`git worktree list`、`git fetch origin main`、ローカルとリモートのブランチ・タグ、最新公開版、同じ版の PR（閉じたものも含む）と Release（下書きも含む）を確認します。通信失敗を未作成と判断しません。

- 公開済みならタグ、本文、添付物を照合し、一致すれば URL を報告して終了します。不一致は報告し、公開物の置換やタグの付け直しは行いません。
- 下書きやタグがあれば、マージ先と配布物の照合から再開します。既存の下書きは作り直さず、「PR と公開」の手順 4 以降で本文を照合し、不足する添付物だけを追加します。別の版や異なる内容の添付物に衝突した場合は公開を止めます。
- 既存 PR では状態・対象ブランチ・最新コミットを確認し、開いていれば CI とレビュー、マージ済みならマージ先の検証に進みます。未マージのまま閉じた理由を確認せず同じ PR を作り直しません。
- 作業ツリーや成果物が残っていれば、対象ソース、検証記録、署名済み APK、本文の編集状況を確認して使います。版番号の二重更新や別の作業ツリーへの取り違えを避けます。

## 本文と記録

- **利用者向け本文**は `release-note-writing`（`~/.codex/skills/release-note-writing/SKILL.md`）に従い、主要機能は予備知識のない読者による独立レビューを行います。個人スキルがない環境でも、前版との違い、利用場面、操作例、利用時の注意を実装と照合し、可能なら新しい読者役に本文だけで伝わる内容を確認します。Android 対応範囲、署名と更新互換性、タグ上の記録へのリンクを添えます。利用判断に影響する制約を明記し、試験件数やハッシュの詳細は記録と添付物にまとめます。
- **技術記録**は `docs/releases/<version>.md` に日本語で残します。直近の記録を参考に、変更点、ビルド環境・「ビルド対象」行の完全なコミット ID・作業ツリーの状態、版と SDK、配布物のサイズ・SHA-256、証明書の指紋、試験結果・未実施範囲と判断を記載します。利用者の試用、CI の端末試験、最終署名 APK での試験を区別します。
- 本文の標準パスは `build/releases/<version>/github-release.md` です。本文を更新するときは、ユーザーが編集した原稿が GitHub の下書きでも別の作業ツリーでも、その編集を優先します。双方に編集があれば差分を突き合わせ、両立しない編集の優先順位が判断できない場合だけ確認します。公開直前に本文を再生成しません。
- 技術記録の更新先は対象版の準備ブランチがある作業ツリーです。本文と共通の事実だけを反映し、作業用の写しがあれば差分を確認してそろえます。別の開発ブランチには記録を追加しません。

## ローカル準備

1. 新規なら取得した `origin/main` から、無関係な変更や未追跡ファイルを含まない作業ツリーに `release/<version>` を作ります。直近タグからの差分と依頼範囲を照合し、`app/build.gradle.kts` の `versionName` と `versionCode` を更新してコミットします。
2. `python3 scripts/verify-local.py --offline` を実行します。API 別試験はこのスクリプトに任せます。キャッシュ不足は許可された方法で解消します。対象の `result.json` で成功、未コミット変更なし、対象コミットの一致を確認します。失敗の原因を解消して再検証します。
3. Build Tools 35.0.0 の `zipalign -P 16 -f 4` で `app/build/outputs/apk/release/app-release-unsigned.apk` を整列し、前版と同じ開発用鍵（通常は `~/.android/debug.keystore` の `androiddebugkey`）で `apksigner sign` します。出力は `build/releases/<version>/HerissonSKK-<version>.apk` です。署名情報は公開証明書の指紋だけを記録し、鍵や認証情報を出力・版管理・添付しません。
4. 下記の準備時の検査をビルド対象コミットで実行します。成功後に本文と技術記録を用意し、記録だけを別途コミットします。

### 署名済み APK の検査

Python 3.9 以降で実行します。`RESULT` は当該ビルドの `build/reports/local-verification/<run>/result.json`、`PREVIOUS_APK` は直近の GitHub 公開版の APK です。`BUILD_COMMIT` は検証したコミット ID、`MERGE_COMMIT` は PR のマージ先 ID です。`OUT` は署名済み APK を置いたディレクトリです（通常は `build/releases/<version>`）。再ビルド時は既存の APK やチェックサムと混ぜず、新しいディレクトリで検査します。

```sh
# 準備時のみ、今回の技術記録を作成・訂正する前に実行します。
python3 scripts/verify-release-apk.py --prepare \
  --result "$RESULT" --previous-apk "$PREVIOUS_APK" \
  --target "$BUILD_COMMIT" --output-dir "$OUT"

# マージ後は技術記録を含めて照合します。
python3 scripts/verify-release-apk.py \
  --result "$RESULT" --previous-apk "$PREVIOUS_APK" \
  --target "$MERGE_COMMIT" --output-dir "$OUT"
```

検査対象はビルドとの対応、前版との更新互換性、v2／v3 署名、16 KiB 整列、マニフェスト、権限、デバッグ・試験用要素の除外、ZIP 整合性と署名前後の内容です。`verification.json` と `SHA256SUMS` を確認します。依存ライブラリなどから追加される権限・コンポーネントは自動判定の対象外もあるため、`merged_permissions`、`merged_declared_permissions`、`merged_components` をマニフェストのマージレポートと照合します。マージ後は今回の実行が成功し、`release_target_commit` がマージ先の ID と一致し、`release_record_checked` が `true` であることを確認します。失敗時に以前の成功記録を流用しません。証明書の不一致や説明できない権限・コンポーネントの変更があれば公開を保留します。

## PR と公開

1. 準備ブランチだけをプッシュし、`pr-writing` に従って `main` 宛てに PR を作成します。直接プッシュはしません。最新コミットで必須チェック `Android CI` の成功を確認し、レビュー指摘を解消して承認範囲内でマージします。承認待ちや CI 失敗時はタグ作成・公開に進みません。
2. `git fetch origin main` 後に `gh pr view <PR番号> --json state,mergeCommit` で `MERGED` とマージ先の ID を確認し、`git merge-base --is-ancestor <マージ先のID> origin/main` で履歴を確認します。マージ先を `MERGE_COMMIT` にして `--prepare` なしで再検査します。ビルド対象との差分が当該版の技術記録だけで、署名済み APK の SHA-256 がその記録と一致するときだけ流用します。それ以外は変更範囲を確認してビルド・署名・検証をやり直し、記録の訂正も PR 経由で行います。訂正した場合は再開時も訂正 PR のマージ先を照合とタグ作成の対象にします。
3. `git tag -a v<version> <マージ先のID> -m "HerissonSKK <version>"` で注釈付きタグを作り、`git push origin refs/tags/v<version>` でそのタグだけを送ります。リモートのタグが照合済みのコミットを指すことを確認します。異なるタグは上書きしません。
4. 下書きがなければ `gh release create v<version> --verify-tag --draft --title "HerissonSKK <version>" --notes-file <本文ファイル> <署名済みAPK> <SHA256SUMS>` で作成します。既存の下書きでは `gh release view v<version> --json isDraft,tagName,body` で対象の版と下書き状態を確認します。対象版の下書きであると確認できない場合は更新せずに止めます。「本文と記録」に従って GitHub 側だけの編集も原稿に反映します。確定した原稿と下書きが異なる場合は `gh release edit v<version> --notes-file <本文ファイル>` で本文を更新します。
5. 添付物が指定の 2 点だけであることを確認します。両方を新しいディレクトリにダウンロードし、ローカルとバイト単位で照合して `sha256sum -c SHA256SUMS` を実行します。
6. 新規作成時も再開時も、公開直前に GitHub から版・下書き状態・本文を再取得し、最新の原稿と照合します。取得失敗や不一致があれば公開を止めます。本文に差分があれば、手順 4 に戻って編集内容を確認します。
7. 対象の版・変更内容・配布物について公開担当者の最終承認が得られている場合に限り、通常版は `gh release edit v<version> --draft=false --latest` で公開します。確認済みの版と成果物に対する明示的な公開依頼は承認として扱い、再開時に同じ承認を取り直しません。承認対象が不明な場合は下書きで止めます。公開 URL、タグ、公開状態、添付物を GitHub 上で再確認し、残る未確認事項とともに報告します。
