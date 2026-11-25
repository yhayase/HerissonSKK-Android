---
name: herissonskk-github-release
description: HerissonSKK-AndroidのGitHubリリースで、版番号更新、配布用release APKの署名と照合、注釈付きタグ、添付物の公開を行う。GitHubリリースの準備または公開を依頼されたときに使う。
---

# HerissonSKKのGitHubリリース

リポジトリの配布方針は [配布手順](../../../docs/distribution.md)、判定条件は [リリース受入条件](../../../docs/release-acceptance.md) を確認します。版固有の形式は `docs/releases/` の直近の公開記録と、対応するGitHub Releaseを参照します。この手順の配布先は `yhayase/HerissonSKK-Android` のGitHub Releasesです。Google Playへの操作は別の依頼として扱います。

## 準備と検証

1. `git status`、`git remote -v`、GitHubの最新リリース、ブランチ、タグを確認します。直近タグからの差分を依頼範囲と照合します。無関係な変更や未追跡ファイルは公開対象から外します。版が指定されていない通常の更新では次のパッチ版を使い、`app/build.gradle.kts` の `versionName` と `versionCode` を更新してコミットします。既存の公開タグやリリースに衝突する場合は、実際の状態を調べてから進めます。
2. 対象ソースで `python3 scripts/verify-local.py --offline` を実行します。キャッシュが足りなければ、実行環境で許可された方法で解消します。APIごとのテストはこのスクリプトに任せます。結果JSON、検証対象コミット、試験件数、未実施範囲を確認します。利用者の試用は最終署名APKの端末試験と区別して記録します。
3. Build Tools 35.0.0の `zipalign -P 16 -f 4` で `app/build/outputs/apk/release/app-release-unsigned.apk` を整列し、前版と同じ開発用鍵（通常は `~/.android/debug.keystore` の `androiddebugkey`）で `apksigner sign` します。出力は `build/releases/<version>/HerissonSKK-<version>.apk` に置きます。署名情報は公開証明書の指紋だけを記録します。鍵や認証情報の出力、版管理、添付は避けます。
4. 署名後に `apksigner verify --verbose --print-certs` でv2／v3と直近公開APKとの証明書一致、`zipalign -c -P 16 4` で整列を確認します。`aapt dump badging`、`aapt dump permissions`、`aapt dump xmltree ... AndroidManifest.xml` で `se.haya.skk`、版番号、SDK、INTERNET権限、debuggable／testOnly、デバッグ・試験専用コンポーネントを確認します。ZIP整合性と署名前後の同梱内容を照合し、署名済みAPKのSHA-256から `SHA256SUMS` を作って検証します。証明書が異なる場合は、従来版からの更新互換性を確認できるまで公開を保留します。
5. `docs/releases/<version>.md` に変更点、配布物の識別情報、検証済みの範囲と未実施の範囲を日本語で記録し、コミットします。タグと検証対象の差分が記録文書だけなら既存のビルドを使えます。実装、依存関係、版番号が変わった場合はビルド・検証をやり直します。

## タグと公開

- 公開依頼がある場合は、最終コミットに注釈付きタグ `v<version>` を作ります。通常は `main` と対象タグだけを、強制更新なしでGitHubへ送ります。例えば `git push --atomic origin HEAD:refs/heads/main refs/tags/v<version>` を使用し、リモートのタグが想定コミットを指すことを確認します。
- 日本語の変更点、Android対応範囲、署名・更新互換性、実施／未実施の試験、SHA-256、タグ上のリリース記録へのリンクを本文ファイルにまとめます。`gh release create --verify-tag --draft ... --notes-file <file>` で署名済みAPKと `SHA256SUMS` だけを添付します。GitHubから両方を取得してローカルと照合したうえで、通常版は `gh release edit v<version> --draft=false --latest` で公開します。
- 公開URL、タグ、公開状態、添付物をGitHub上で再確認して報告します。途中で失敗した場合は、既存のタグ・下書き・添付物を照合して途中から再開します。準備だけの依頼では、検証済み候補と記録を渡せる状態まで進めます。
