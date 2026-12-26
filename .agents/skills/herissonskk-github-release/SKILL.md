---
name: herissonskk-github-release
description: HerissonSKK-AndroidのGitHubリリースで、版番号更新、配布用release APKの署名と照合、注釈付きタグ、添付物の公開を行う。GitHubリリースの準備または公開を依頼されたときに使う。
---

# HerissonSKKのGitHubリリース

リポジトリの配布方針は [配布手順](../../../docs/distribution.md)、判定条件は [リリース受入条件](../../../docs/release-acceptance.md) を確認します。版固有の形式は `docs/releases/` の直近の公開記録と、対応するGitHub Releaseを参照します。この手順の配布先は `yhayase/HerissonSKK-Android` のGitHub Releasesです。Google Playへの操作は別の依頼として扱います。

## 準備と検証

1. `git status`、`git remote -v`、GitHubの最新リリース、ブランチ、タグを確認します。版が指定されていない通常の更新では次のパッチ版を使います。既存のタグやリリースに衝突する場合は、実際の状態を調べてから進めます。`git fetch origin main` で取得した `origin/main` から、無関係な変更や未追跡ファイルを含まない作業ツリーに準備用ブランチ `release/<version>` を作ります。直近タグからの差分を依頼範囲と照合し、`app/build.gradle.kts` の `versionName` と `versionCode` を更新してコミットします。
2. 対象ソースで `python3 scripts/verify-local.py --offline` を実行します。キャッシュが足りなければ、実行環境で許可された方法で解消します。APIごとのテストはこのスクリプトに任せます。各検証で生成された `result.json` で `success` が `true`、`dirty` が `false`、`commit` がビルド対象のコミットIDと一致することを確認し、試験件数と未実施範囲を記録します。条件を満たさない場合は原因を解消して再検証します。利用者の試用は最終署名APKの端末試験と区別して記録します。
3. Build Tools 35.0.0の `zipalign -P 16 -f 4` で `app/build/outputs/apk/release/app-release-unsigned.apk` を整列し、前版と同じ開発用鍵（通常は `~/.android/debug.keystore` の `androiddebugkey`）で `apksigner sign` します。出力は `build/releases/<version>/HerissonSKK-<version>.apk` に置きます。署名情報は公開証明書の指紋だけを記録します。鍵や認証情報の出力、版管理、添付は避けます。
4. 署名後に `apksigner verify --verbose --print-certs` でv2／v3と直近公開APKとの証明書一致、`zipalign -c -P 16 4` で整列を確認します。`aapt dump badging`、`aapt dump permissions`、`aapt dump xmltree ... AndroidManifest.xml` で `se.haya.skk`、版番号、SDK、INTERNET権限、debuggable／testOnly、デバッグ・試験専用コンポーネントを確認します。ZIP整合性と署名前後の同梱内容を照合し、署名済みAPKのSHA-256から `SHA256SUMS` を作って検証します。証明書が異なる場合は、従来版からの更新互換性を確認できるまで公開を保留します。
5. `docs/releases/<version>.md` に変更点、検証対象コミット、配布物の識別情報、検証済みの範囲と未実施の範囲を日本語で記録し、コミットします。準備だけの依頼では、検証済み候補と記録を渡して終了します。

## リリース準備のPR

公開依頼がある場合は、準備用ブランチだけをプッシュし、`main` 宛てにPRを作成します。`main` への直接プッシュは行いません。PRの最新コミットで必須チェック `Android CI` の成功を確認し、レビュー指摘を解消してから、マージの承認範囲に従ってマージします。承認待ちやCI失敗時はタグ作成・公開に進みません。

## タグと公開

- マージ後に `git fetch origin main` を実行し、`gh pr view <PR番号> --json state,mergeCommit` で `MERGED` とマージ先のコミットIDを確認します。`git merge-base --is-ancestor <マージ先のコミットID> origin/main` で履歴に含まれることを確認します。
- 検証対象コミットとマージ先のコミットを比較し、差分が当該版のリリース記録だけで、署名済みAPKのSHA-256が記録と一致する場合に既存の配布物を使います。それ以外は公開を保留し、直近の公開タグからの差分が依頼範囲に収まることを再確認してから、ビルド・署名・検証をやり直します。記録の訂正もPRを通し、マージ後に再度照合します。
- 照合済みのコミットIDを指定して `git tag -a v<version> <マージ先のコミットID> -m "HerissonSKK <version>"` で注釈付きタグを作り、`git push origin refs/tags/v<version>` でそのタグだけを送ります。リモートのタグが照合済みのコミットを指すことを確認します。既存タグの参照先が異なる場合は上書きせず公開を中止します。
- 日本語の変更点、Android対応範囲、署名・更新互換性、実施／未実施の試験、SHA-256、タグ上のリリース記録へのリンクを本文ファイルにまとめます。`gh release create --verify-tag --draft ... --notes-file <file>` で署名済みAPKと `SHA256SUMS` だけを添付します。GitHubから両方を取得してローカルと照合します。対象の版・変更内容・配布物について公開担当者の最終承認が得られている場合に限り、通常版は `gh release edit v<version> --draft=false --latest` で公開します。承認が未確定なら下書きのまま止めます。
- 公開URL、タグ、公開状態、添付物をGitHub上で再確認して報告します。途中で失敗した場合は、既存の準備用ブランチ・PR・タグ・下書き・添付物を照合して途中から再開します。
