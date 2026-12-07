# Issue #19 の Android 端末試験の調査

同じ APK と固定 API 30 でも、GitHub Actions の注釈試験とローカルの物理キー試験で成否が分かれました。個人辞書の旧版では、設定 Activity が再開した記録がある一方、試験は設定画面を確認できず、復元結果のバイト照合に進めませんでした。3事象の共通原因は特定できていません。 [Issue #19](https://github.com/yhayase/HerissonSKK-Android/issues/19)

PR #22 はマージ済みです。マージの必須チェック `Android CI` は APK・依存関係の準備とビルド・単体試験・Lint の成功を確認します。端末ジョブは引き続き実行され、失敗はワークフローと成果物に残ります。 [PR #22](https://github.com/yhayase/HerissonSKK-Android/pull/22) [マージ時のワークフロー](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47644788664)

## 同じ検証対象を反復した記録

| 検証対象と環境 | 実行回数 | 結果と未実行範囲 |
| --- | ---: | --- |
| PR #18 `4f53399`、Actions、同じ3 APK | 2 | 1回目は9スイート成功後、10番目の SAF で辞書保存後の「設定」検出がタイムアウト。残り6スイート未実行。2回目は16スイート・113件成功。 [実行結果](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47115784561) |
| PR #20 `a6d3bf0`、Actions、共通の準備済み APK | 3 | 1回目は9スイート成功後、SAF の辞書変換で `第12` を期待し `/nあ12 ` が入力されて失敗。2回目は `physical-unicode` 成功後、公開設定の `abc` 確認で失敗。3回目は4スイート成功後、10キー3件で失敗。2・3回目は SAF 未実行。「設定」検出タイムアウトの再発は観測していません。 [実行結果](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47536520363) |
| PR #22 `0ee3c27`、Actions、同じ4 APK、固定 API 30 | 2 | 1回目は17スイート・117件成功。2回目は4スイート成功後、10キーで候補長押し中の `IMEに「注釈」がありません` が1件発生。物理ポップアップと SAF を含む残り12スイート未実行。 [初回](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47621200227/attempts/1) [再実行](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47621200227/attempts/2) |
| PR #22 `0ee3c27`、ローカル、上記と同じ4 APK、固定 API 30 | 1 | 10キー24件を含む先行5スイート55件が成功。物理ポップアップ6件のうち、同じ入力欄で入力再開後に `単語登録：ごろぱず` を確認する1件が失敗。後続11スイート未実行。 [試験コード](https://github.com/yhayase/HerissonSKK-Android/blob/0ee3c278a2ae59fdb643ea2aa326e9955091cba3/test-editor/src/androidTest/java/se/haya/skk/testeditor/PhysicalPopupLifecycleTest.kt#L46-L56) |

PR #18 の失敗回では `SettingsActivity` が再開していたことが端末ログに残っています。PR #20 の `b8a2e10` はアクティブウィンドウを直接調べ、従来の一覧も併用するよう変更して、Actions で16スイート・113件通過しました。その後、再発時の案内を加えた版では、ローカル全16スイートと同一 APK での単独 SAF 3回が通過しました。PR #20 の3回には、辞書復元の確認に進む機会が少なかった点を考慮します。 [修正 PR](https://github.com/yhayase/HerissonSKK-Android/pull/20) [通過記録](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47528272109)

## PR #22 の別リビジョンと既知の対照

| Actions 実行 | PR の先端 | 結果 |
| --- | --- | --- |
| [47598504760](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47598504760) | `1fee3af` | Robolectric / Gradle 依存取得で失敗。端末ジョブ未実行。 |
| [47598807996](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47598807996) | `72f8938` | `PhysicalPopupLifecycleTest.backHidesPhysicalPopupUntilNextKeyWithoutLeavingEditor` が失敗。ローカル全スイート試行と同じテスト名・例外文言。 |
| [47605731739](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47605731739) | `7156dfb` | `CandidateDisplayE2eTest` の設定「破棄」が見つからず失敗。 |
| [47606912619](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47606912619) | `fc0dbf9` | `CandidateDisplayE2eTest` の物理候補ウィンドウの表示経路で失敗。 |
| [47607984359](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47607984359) | `300fe5b` | 全16スイート・113件通過。 |
| [47617843467](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47617843467) | `0f57486` | 全17スイートが通過。同じ試験実装のローカル `9ec2342` も117件通過。 |
| [47619155862](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47619155862) | `8ab7bdb` | 注釈テストで期待本文が入力された後、未確定範囲だけ不一致。その後の `77467bd` は長押し中の注釈検出で失敗。 |
| [47644788664](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47644788664) | `445956c` | 先端差分は CI と文書。端末では注釈検出の失敗が1回再発。2回目のワークフローに同じ端末ジョブの結果が引き継がれ、ビルド・単体試験・Lint を再実行後、必須の `Android CI` は通過。 |

再構成前の Issue #14 では、PR #13 の同じ検証対象で端末ジョブが3回失敗し、先に停止したスイートが実行間で異なりました。同じ SAF メソッドのローカル試行 `9742b0c` でも、同じ端末・APK で辞書置換後の変換結果が分かれました。この記録の停止箇所は PR #18 の復元後の設定画面検出より前です。 [Issue #14](https://github.com/yhayase/HerissonSKK-Android/issues/14) [当時の Actions 実行](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46826296905)

PR #15 の先端 `c942af0` は端末ジョブ4回すべて成功しました。実際に端末を起動したのは `46995357454` の3回と `47008941876` の1回です。後者の2回目に記載された端末ジョブは、同じランナー、開始終了時刻、初回成果物の使い回しです。4回の成果物はいずれもマージ検証 SHA `095d599ccf8dce9809c53a6b1200841312b83539` で16スイート・112件成功でした。 [3回の実行](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46995357454) [別実行](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47008941876)

PR #22 の固定 API 30 で実行した `0ee3c27` の3回では、`physical-unicode` 17件、`CustomizationE2eTest` 2件、`CandidateDisplayE2eTest` 4件、`TouchInputTest` 8件が3回とも通過しました。同じ4スイートは `445956c` の端末試験でも通過しました。最初の `physical-unicode` は SKK の登録を待ち、有効化と選択を行ってから物理入力を確認します。4回で通過しているため、起動時の既定値 `null` を試験中も SKK が未選択だった証拠にはできません。物理ポップアップと SAF は遅い順番のため、注釈で停止した実行を分母から外します。

## 実行条件と所要時間

PR #22 の初回成功、同じマージコミットの再実行失敗、同じ APK のローカル再実行、CI 必須条件を変更した後の CI 再発はいずれも Emulator 37.3.10.0 build 16970787、ADB 37.0.3-16887417、Command-line Tools 12.0、API 30 Google APIs x86_64 revision 16、fingerprint `google/sdk_gphone_x86_64/generic_x86_64_arm64:11/RSR1.240422.006/12134477:userdebug/dev-keys` でした。WebView は `com.google.android.webview` 83.0.4103.106、GPU は SwiftShader、入力デバイス14件の名前の集合は一致しました。起動コードは同じ Pixel 2 AVD、`hw.keyboard=yes`、KVM、`-wipe-data`、`-no-snapshot`、アニメーション無効を使います。ホストのランナーや CPU 負荷の同等性は未確認です。

| 実行 | 起動時の既定 IME | 10キー試験（クラス／該当メソッド） | 物理入力試験（クラス／該当メソッド） |
| --- | --- | --- | --- |
| CI 47621200227 初回、`0ee3c27` | LatinIME | 成功、166.82 秒／13.889 秒 | 成功、44.56 秒／9.801 秒 |
| CI 47621200227 再実行、`0ee3c27` | `null` | 注釈の取得で失敗、186.04 秒／12.998 秒 | 未実行 |
| CI 47644788664、`e8b4d8e` | `null` | 同じ注釈の取得で失敗、187.59 秒／12.774 秒 | 未実行 |
| 保存済みローカル試験、`0ee3c27` | LatinIME | 成功、133.43 秒／9.796 秒 | 再表示の取得で失敗、37.44 秒／15.447 秒 |

時刻はクラスの JSON の `seconds` とゲストの `TestRunner` の開始・終了（失敗時は失敗）ログの差です。クラス全体の時間には、該当メソッド以外の処理も含まれます。

`default-ime.txt` は起動直後に読み、試験ではその後に SKK を個別に選択します。固定版の CI 47617843467 とローカルの `final-local-9ec2342`、`local-full-dialog`、`local-full-retry` はいずれも `null` のまま記録し、3スイートが通過しました。PR #18 の SAF は失敗回・成功回とも `null` でした。起動スナップショットだけでは成否を説明できません。WindowManager の `Cannot find window which accessibility connection is added to` と `Failed looking up window session` も成功と失敗の両方に記録されています。

PR #18 の 47115784561 は固定 SDK の導入前であり、実行時の SDK Manager による導入でした。初回と再実行の Emulator はログ上いずれも 37.3.10.0、API は30、WebView と入力デバイスの名前の集合は上記と一致します。イメージのリビジョンと指紋の専用計測がありません。クラスは失敗回120.83秒・成功回112.21秒、該当メソッドは81.951秒・74.970秒でした。

## 既存の比較実験

- ローカルでは `0ee3c27` の同じ4 APK を使い、毎回クリーンな端末で `TenKeyInputTest` と `PhysicalPopupLifecycleTest` を連続実行し、順番を入れ替えながら2構成を各10回比較しました。旧構成 `30.7.4.0` / API 30 rev. 10 は10キー10/10、物理ポップアップ9/10。固定構成 `37.3.10.0` / API 30 rev. 16 は両方10/10でした。旧構成8回目はホーム画面に移動した後の `物理候補が再表示されました` という別のアサーションです。比較ではエミュレーター本体、システムイメージ、起動時の `-adb-path` 指定が異なり、先行する4スイートも実行していません。20回とも起動時の既定 IME は LatinIME でした。新構成の0/10から求める1回あたり失敗率の片側95%上限は、試行が独立で確率一定と仮定して25.9%です。 [Issue の記録](https://github.com/yhayase/HerissonSKK-Android/issues/19)
- 同じアプリ APK を使った先行比較 `47599610183` では、`physical-unicode` と `SettingsLayoutTest` が新旧とも2/2成功しました。SAF は新旧とも0/2で、4回の失敗には SKK 以外の IME が選択された記録があります。新旧で IME 登録条件をそろえた `47605785243` では、新旧とも2/2成功しました。この初期条件の差は先行の SAF 比較で確認したものです。PR #18 の復元後の画面検出や PR #22 の入力の失敗に同じ差があったかは未確認です。対象と手順が異なるため、両実験を一つの失敗率に集約できません。 [先行比較](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47599610183) [条件修正後](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47605785243)
- 全スイートの変更前後比較 `47612974026` は中止され、成果物が残った14組のうち13組は両側とも終了記録がありません。残る1組は変更前が端末起動で停止し、変更後が `physical-unicode` で失敗しました。全スイートを両側で実行した有効な組は0組です。成功した早期スイートの記録は部分観測として扱います。 [中止された比較](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47612974026)

## 今回のローカル再実行

PR #22 の `0ee3c27` の4 APKを展開し、固定版 API 30 のクリーンな端末で、Actions と同じ順序とタイムアウト設定で全スイートを再実行しました。17スイート・117件が通過し、集計 JSON は Actions 初回のものと一致しました。10キーは130.44秒、物理ポップアップは31.79秒、SAF は111.72秒でした。準備時の最初の試行では `physical-unicode` の17件が通過したものの、Git チェックアウトのない作業場所でホスト側のメタデータ出力が止まったため、検証 SHA を保持するチェックアウトを作成して最初から実行しました。

全体再実行のゲストログは11:10頃から11:21頃までを記録しています。同じホストで、別の専用端末を使った窓検出の対照試験（11:13–11:15頃）と旧 SAF 試験（11:18–11:20頃）が一部並行しました。端末と ADB は分離されています。ホスト負荷は分離・定量化していません。

この再実行を含めると、同じ4 APK の全体完走は Actions で1/2回、ローカルで1/2回です。Actions の失敗は注釈で、ローカルの失敗は物理入力の再開です。観測回数が少なく、ローカルの実行条件にも差があるため、同じ失敗の発生率や、CI 側で失敗が増える幅は推定できません。

PR #18 の失敗回と同じ `4f53399` の Android APK を使い、固定 API 30 のクリーンな端末で SAF を単独実行しました。2件が通過し、復元試験は57.160秒、スイート全体は85.83秒でした。当時の CI とは端末起動と前処理の条件が異なります。ホスト側は PR #18 の実マージ `f144406a87a137cb1a49ff6c1424ff45fb2f4e5c` の試験スクリプトと `0ee3c27` の固定端末ランナーを組み合わせました。APK を展開した作業ディレクトリにはホスト側の変更があるため、記録された `source_commit` は `f144406`、`source_dirty` は `true` です。この試行では設定画面の検出タイムアウトを観測しませんでした。

## 確認できた最初の差

### 個人辞書を復元した後の設定画面（PR #18）

試験対象は両方とも `4f5339908d83c394901bbb0bb53208879a27d28c` です。両試行の SAF ランナーの `metadata.json` で、アプリ、エディタ、エディタ試験の APK の SHA-256 が一致しました。PR 先端 `4196bb8` ではバックアップを選び、変更を保存してから「設定」を待ち、辞書管理を開き直して書き出しをバイト比較します（`SafDictionaryE2eTest.kt:289–334,605–608`）。

| 復元時の遷移 | 初回（失敗） | 再実行（成功） |
| --- | --- | --- |
| バックアップ選択後に辞書管理が最前面へ復帰 | 13:47:13.615 | 22:34:34.421 |
| 辞書管理が保存後に終了 | 13:47:14.356 | 22:34:35.135 |
| 設定が最前面で再開 | 13:47:14.454 | 22:34:35.215 |
| 試験が次に設定を起動 | 13:47:24.340（設定復元の別経路） | 22:34:35.486（再書き出しの経路） |
| バイト照合 | 画面待機で停止 | 書き出して成功 |

出典は `/tmp/skk-issue19-investigation.T5away/failed/build/reports/android-ci/logcat.txt:74985,75008,75019,75023–75024,75030,75224–75230`、`/tmp/skk-issue19-investigation.T5away/passed/build/reports/android-ci/logcat.txt:74080,74092,74096,74286,74488` と各試行の `saf-dictionary.instrumentation.txt` です。最初に裏付けられる差は再開の約0.27秒後に試験が次の処理へ進めたかどうかです。保存操作と Activity 再開はどちらにも記録があります。旧ヘルパーは `automation.windows` の各ルートで SKK パッケージの文言を探します（`4196bb8:SafDictionaryE2eTest.kt:847–851,901–916`）。失敗時の一覧には SystemUI のナビゲーションバーとステータスバーの2ルートと、ルートを取得できない窓1つがありました。設定の窓自体が一覧に含まれなかったか、一覧にあってルートが取得できなかったかは判別できません。設定が最前面に再開した約0.2秒後にアクセシビリティキャッシュのロック競合が229ms記録されました。再開から期限までの窓 ID・フォーカスの推移は採取されておらず、229ms の競合から約10秒の未検出までは説明できません。復元がディスクまで反映されたかは、失敗時に外部観測で確認できていません。 [当時の画面探索](https://github.com/yhayase/HerissonSKK-Android/blob/4196bb8/test-editor/src/androidTest/java/se/haya/skk/testeditor/SafDictionaryE2eTest.kt#L901-L916)

`b8a2e10`（PR #20）は保存ボタンのリソース ID と最前面のウィンドウのツールバーを判定する処理に変更し、再書き出しには検出した設定画面をそのまま使います。PR #22 の `0ee3c27` ではこれを保存前に登録したアクセシビリティイベントの待機へ変更し（`SafDictionaryE2eTest.kt:559–592`）、復元後のバイト比較を保持しています（同 `241–252`）。この実装は SKK のイベント処理中にタイトルが見えることを必要とし、その時点でタイトルを読めず、以後 SKK のイベントが来ない場合は最終状態を再確認せずタイムアウトします。これはコード上の残存経路です。元の PR #18 の現象を説明する証拠ではありません。PR #22 の注釈失敗ランでは SAF に到達していないため、SAF 通過として集計できません。 [保存後のイベント待機](https://github.com/yhayase/HerissonSKK-Android/blob/0ee3c27/test-editor/src/androidTest/java/se/haya/skk/testeditor/SafDictionaryE2eTest.kt#L559-L592)

### 10キーの注釈を開く操作（PR #22）

`0ee3c27` の Actions 初回と再実行で同じ SHA と3つの実行関連 APK の SHA-256 をメタデータで確認しました。エミュレーター 37.3.10.0、API 30 イメージ revision 16 と fingerprint、ADB 37.0.3、cmdline-tools 12.0 も一致しています。Actions 初回と同 APK のローカルでは対象試験が通過します。CI の必須条件だけを変更した PR 先端 `445956c` の実測対象は `e8b4d8e4eabc47216c63af7ad4f4b288cc0c5500` で、試験とアプリのソースには差分がなく、APK の SHA-256 は別です。

- Actions 初回では変換のクリック後、候補の検索、指を押したままの注釈検索、指を離した後の注釈検索とキャプチャまで進みました（`/tmp/skk-e2e-refactor/github-final-47621200227/build/reports/android-ci/logcat.txt:56895,56985–56990,57019,57497`、同 `TenKeyInputTest.instrumentation.txt:7–15,342`）。
- 同一検証対象の再実行では 10:13:27.556 に変換のクリック、27.714 に候補の検索、27.748 に注釈の検索を開始し、指を押したまま検索する行でタイムアウトしました。後でテストエディタ内の画面階層採取に進んでいます（`/tmp/skk-e2e-refactor/requested-e2e-reruns/attempt-2/build/reports/android-ci/logcat.txt:55127–55133,55157,55228`、同 `TenKeyInputTest.instrumentation.txt:13–22`）。別の APK の `445956c` でも同じ段階で停止しました（`/tmp/skk-e2e-refactor/nonblocking-47644788664-emulator/build/reports/android-ci/logcat.txt:54460,54490–54492,54584`）。
- 変換クリック後の `2 Disconnected nodes` は Actions の成功、失敗、再発の各試行に共通です。成功時には別々の入力欄で3回とも出現しています。この警告を直接の故障判定に使えません。同じ失敗試行内でも `candidateAnnotationPreservesKeyboardAndEditorGeometry` は、同等のタッチ投入と押下中の注釈探索で通過しました（再実行の `logcat.txt:57426,57639`、再発の同 `56735,56971`）。対照試験は入力先の `て` と `てすと` を本文と未確定範囲の両方で待ち、補完候補を確認し、変換の操作後に描画が落ち着いてから候補を取得します（`0ee3c27:TenKeyInputTest.kt:340–407`）。
- 失敗する試験は読み・候補表示モードを待たず、変換後に補完にも変換にも出る `候補1` の最初の一致ノードを取得します（同 `443–459`）。この取得では有効性・座標・ノード更新を表す `ready` が指定されず、該当候補が見つかったことから変換候補の表示や現行の座標を断定できません（同 `939–943,1086–1110`）。アプリ側は候補構成が変わると候補ビューを再構築し、長押し処理が呼ばれても注釈なしの候補では窓を開きません（`0ee3c27:CandidateStatusView.kt:630–644,680–704`）。先行する補完候補を触った、描画更新で押下対象が外れた、タッチが届かなかった、注釈窓が公開されたが探索が見落とした、の区別が残ります。 [候補の取得と長押し](https://github.com/yhayase/HerissonSKK-Android/blob/0ee3c27/test-editor/src/androidTest/java/se/haya/skk/testeditor/TenKeyInputTest.kt#L443-L459) [候補ビューの長押し処理](https://github.com/yhayase/HerissonSKK-Android/blob/0ee3c27/app/src/main/java/se/haya/skk/CandidateStatusView.kt#L680-L704)
- `77467bd` の静止 MOVE 追加は文字キーの `gesture()` に適用されます。今回の `候補1` への長押しは別の DOWN/UP 注入です。以前失敗した「注釈を閉じる最初の文字キー長押し後の未確定範囲」と今回失敗した「注釈を開く候補長押し」は別の段階です。候補長押しで待機が失敗すると `finally` の UP の後に、テスト側のスクリーンショットと画面階層が採取されます（同 `459,994–1008`）。押下中の状態は保存されていません。

### 物理キー入力による登録窓の再開（PR #22）

対象の同 APK を使う Actions 初回では `backHidesPhysicalPopupUntilNextKeyWithoutLeavingEditor` が通過し、ローカルの同スイートでは6件中この1件が失敗しました。初期の物理登録表示、Back 後の非表示、同じ入力欄の `restartInput`、再入力での登録表示まで通過した後、API 30–32 の `WindowInsetsController.hide(IME)` の枝で、非表示とフォーカスの確認を通過し、物理キー列を送った後の `単語登録：ごろぱず` を検出できませんでした（`0ee3c27:PhysicalPopupLifecycleTest.kt:34–56`、`/tmp/skk-local-e2e-retry.5FiadF/trial-1/PhysicalPopupLifecycleTest.instrumentation.txt:77–106`）。失敗により、接続が作り直されていないことの最終アサーションには到達していません。 [物理入力再開の検証](https://github.com/yhayase/HerissonSKK-Android/blob/0ee3c27/test-editor/src/androidTest/java/se/haya/skk/testeditor/PhysicalPopupLifecycleTest.kt#L34-L56)

ローカルでは 19:27:28.878 に最後の10秒の待機、19:27:38.885 にケース内の画面採取が失敗、19:27:38.890 に `ActivityScenario` 終了によるエディタの一時停止が記録されています（ローカル `logcat.txt:59139–59153,59192–59198`）。ホスト側の `.failure-windows.txt` はエディタ終了後のランチャーと IME を含むため、試験中の登録窓がなかった証拠にはできません。`requestCursorAnchorInfo on inactive InputConnection` の警告は同じ先行段階の成功試行にもあります（初回 CI `logcat.txt:64836` とローカル `59124`）。物理キーの投入が実際の入力接続や IME セッションに到達したか、登録状態が生成されたか、実ウィンドウとアクセシビリティ表現のどこで途切れたかは分かりません。

試験は非表示を「パッケージに属する可視のアクセシビリティルートがないこと」と「透明の物理候補ホストの窓がないこと」で待ちますが、再開時はパッケージ配下の表示名だけを待ちます（同 `143–155,255–264`）。その間の接続、キーの個別受理、読み、サービス側のホスト再表示経路の記録がありません。アプリには `onWindowHidden` とキー受信時に親窓を再開する経路があり（`0ee3c27:SkkInputMethodService.kt:433–459,780–785`）、ここでサービスの状態と画面の状態を分けて確認できます。入口の粒度は、既存の同じ試験で最初の登録に使う「読みの本文を待ってから Space」の実装（`PhysicalPopupLifecycleTest.kt:206–220`）が対照になります。登録欄内の読みは入力先本文に出ない場合があるため、再開時の読みをアサートするには先に正常時の観測先を確かめます。 [サービスのウィンドウ制御](https://github.com/yhayase/HerissonSKK-Android/blob/0ee3c27/app/src/main/java/se/haya/skk/SkkInputMethodService.kt#L433-L459)

## 隔離と失敗判定

- Python ランナーは反復ごとに API 30 の専用端末を使います。同じジョブ内のスイートは同じ端末で順番に走ります。設定と入力のスイートは、IME を別に切り替え、APK を再インストールし、SKK を停止して対象のファイルを退避し、辞書 DB を初期化してから試験を動かします。設定ファイルを初期化する対象は `CustomizationE2eTest` と `CandidateDisplayE2eTest` に限られ、10キー・物理ポップアップは、開始時点のファイルを保存してその後に戻します（`0ee3c27:scripts/test-customization-emulator.py:29–41,126–144,177–200`）。クラス内は同一 instrumentation で、Activity を作り直しても IME プロセスと設定すべての初期化は保証しません。ただし失敗した注釈試験はクラスの第1メソッドなので、10キー内の先行メソッドで汚染されたという仮説には合いません。クラス設定処理・先行スイート・アプリ／OS の初期状態の差は区別します。
- テストプロセスの `waitForIdleSync` はテストエディタ側の状態を待ちます。別プロセスの IME の描画や応答完了は、対象の状態を独立に読む必要があります。`awaitEditorState` は同じメインスレッドで本文とスパンを同時に読み、接続・描画・テキストの変更に反応するため、その範囲の状態判定に使えます（`0ee3c27:EditorEventWaits.kt:18–63,75–125`）。ウィンドウを待つ共通ヘルパーはこの接続通知と独立です。
- ホストの失敗キャプチャは `am instrument` 終了後です（`0ee3c27:scripts/emulator_instrumentation.py:24–36,39–61`）。ランナーの復元前でも、各テストの `finally` と `ActivityScenario.use` による破棄後です。物理キーの実例ではこの差が見えています。実際に物理試験のホスト PNG はランチャー、Actions 再実行の10キーのホスト PNG はクラス終了後の SKK 設定画面です。ホストの画面は補助証跡として残し、失敗判定と解放の間でケース内の状態を採ります。
- スイートは Python の最初の非ゼロ終了で中断します（`0ee3c27:scripts/test-ci-emulator.py:29–40,112–120`）。Actions の `445956c` は `required.needs` と成功条件から emulator を除くだけなので、CI の端末ジョブ内部で後続スイートが未実行になる挙動は同じです。失敗した箇所以降を問題なしと集計すると対照を失います。

## ウィンドウ検出器の対照試験

`0ee3c27` のアプリ APK は保存済み CI APK を使用しました。試験エディタは同じソースから再ビルドし、instrumentation に観測を追加しました。エディタと instrumentation は隔離環境で生成した同一のデバッグ証明書（SHA-256 `9b813368fe4baf055d15916f1a141cd28dd23720df840c3900f6580ab44bb785`）で署名しました。CI の両 APK の証明書は `c3416c7609fc9ffc3ad0589a318ee2124f51ffc5f2149782881768ee0988c52e` です。固定 SDK を使う独立した API 30 端末で対象メソッドを実行しました。元の APK の反復試行とは別に扱います。

実際の画面を作った後、Android の `FLAG_RETRIEVE_INTERACTIVE_WINDOWS` を有効、無効、再有効の順で切り替え、同じ状態を観測しました。切り替え中にアプリへの入力操作は加えていません。無効にすると全窓一覧が空になります。元の SAF 失敗時には SystemUI の2ルートが取得できており、PR #22 の2事象では失敗と同時点の窓一覧がありません。この切り替えで確認したのは、一覧取得に対する判定の依存性です。

| 試験の観測点 | 窓一覧の件数 | 一覧での対象の検出数 | アクティブウィンドウのアクセシビリティルートから対象を検出 |
| --- | --- | --- | --- |
| 10キーの注釈表示、指を離す前 | 6 → 0 → 6 | 1 → 0 → 1 | 3観測とも不可。エディタのルート |
| 物理入力再開後の「単語登録：ごろぱず」 | 4 → 0 → 4 | 1 → 0 → 1 | 3観測とも不可。エディタのルート |
| SAF の辞書保存後（置換後とバックアップ復元後の2回） | 3 → 0 → 3 | 1 → 0 → 1 | 3観測とも可。SKK 設定のルート |

一覧を取得できないと表示中の3画面がいずれも一覧ベースの判定から消えました。設定画面は `rootInActiveWindow` からも確認でき、バックアップのバイト照合まで通過しました。同じ取得方法では注釈と単語登録のポップアップのルートは得られず、エディタのルートが返りました。3メソッドの結果はいずれも `OK (1 test)` でした。エディタ専用領域からの画像の取り出しは Android 11 のアクセス制限で失敗し、保存済みの観測記録はログと window dump の抜粋です。元の CI 失敗が一覧の欠落によるものか、操作が届かなかったか、表示自体が作られなかったかは、上記の対照からは確定しません。

対照試験で実際に使った APK の SHA-256 を示します。アプリは Actions 初回の APK と一致します。

| APK | SHA-256 |
| --- | --- |
| `app-debug.apk` | `c6d8ec57ea161f833fd7fc005c06ef004492d08a58784391a5513808ae33e241` |
| `test-editor-debug.apk` | `f697fa46e611c890215e81418afcce6c796515e502d237b0c529654f57de10ba` |
| `test-editor-debug-androidTest.apk` | `37478a56b04c33c80a6b4c9f227987bd98f14d8404a132e1fe81d013d322f914` |

## 次の比較で分ける観測点

1. 同一 APK の成功・失敗の両方を対象に、操作前の状態、投入直後の到達、製品状態の遷移、公開表示の観測を同じ時刻基準で採ります。候補注釈では反復の番号、読みと未確定範囲、補完／変換の識別、候補と窓の ID・bounds、DOWN の座標・受理、長押し callback と注釈窓実表示を記録します。保護すべき本文と個人辞書は一致フラグ・長さ・範囲・ハッシュに絞ります。
2. 物理再開では editor のフォーカス・接続開始回数・WindowInsets の状態、各キーのアプリ側観測点、登録状態と実際のホスト窓、同じ時点のアクセシビリティ結果を採ります。SAF ではクリック前から保存完了、Activity 再開、処理中と期限時点のアクティブ窓・設定ツールバー、書き出したバイト照合まで追います。状態とイベントを両方記録すれば、描画済みなのにイベントを取りこぼす例と製品状態そのものが変わらない例を分けられます。
3. Actions とローカルで、同じ4 APK・固定 SDK・既定の全スイート順を使い、端末を毎回作り直して交互に反復します。ホストでは他の端末試験を同時に起動せず、CPU とメモリの負荷を記録します。同じ環境で、先行スイートを外す試行と単一メソッドの試行も行い、順序の影響を検証します。失敗回と同条件の成功回について、操作がアプリに届いたか、目的の表示が作られたか、その時点で対象ウィンドウやルートが読めたかを突き合わせます。APK に観測を追加する場合は、両環境で同じ観測用 APK を使用します。

3件のログには、操作直後のアプリ側の状態と試験側で取得した表示を同時に照合できる記録がありません。CI とローカルの実行結果はそれぞれのホスト条件での観測です。ホスト負荷や仮想化が失敗を引き起こしたか、3件に共通の直接原因があるかは未確定です。

## 記録の照合と再実行の手順

GitHub の PR 先端 SHA と実際にチェックアウトされたマージ検証 SHA は分けて記録します。`android-debug-apks-*` の検証 SHA を `android-ci-*` の `tested-sha.txt` と照合し、展開した各 APK の SHA-256 を計算します。試行の一覧はジョブ ID、ランナー、開始終了時刻、対応する成果物を照合します。GitHub Actions が失敗ジョブだけを再実行する場合には、別の試行番号の下にも前回の結果が表示されます。

観測単位は、全スイートを予定したクリーンな端末1回、対象スイートを実際に開始した1回、計測対象のテストメソッドが完了した1回です。成功・アサーション失敗・その他の実行エラー・先行失敗による未実行・中止をそれぞれ記録します。途中停止した試行は、その場まで実際に観測した結果だけを個別スイートの分母に含めます。全体通過率では端末を起動できなかった回と中止された回を別に記録します。全体、個別スイート、単一メソッドの比率は、同じ APK、対象、端末構成、順序の試行ごとに報告します。

GitHub CLI が認証済みで、対象成果物が保存期間内の場合は、次のコマンドで既存の結果を取得できます。APK の保管期間は7日です。同一バイナリでの実行には、その期間内に保存した成果物または SHA-256 を照合できるコピーを使います。この調査で保存したコピーは `/tmp/skk-local-e2e-retry.5FiadF/handoff/` にあります。

```sh
skk_repo=yhayase/HerissonSKK-Android
skk_run=47621200227
skk_record=$(mktemp -d /tmp/skk-issue19-record.XXXXXX)
for skk_attempt in 1 2; do
  gh api "repos/$skk_repo/actions/runs/$skk_run/attempts/$skk_attempt/jobs" \
    --jq '.jobs[] | [.id,.name,.conclusion,.started_at,.completed_at,.runner_name] | @tsv'
  gh run download "$skk_run" --repo "$skk_repo" \
    --name "android-ci-$skk_run-$skk_attempt" --dir "$skk_record/attempt-$skk_attempt"
done
gh run download "$skk_run" --repo "$skk_repo" \
  --name "android-debug-apks-$skk_run-1" --dir "$skk_record/apks"
for skk_attempt in 1 2; do
  skk_reports="$skk_record/attempt-$skk_attempt/build/reports/android-ci"
  cmp "$skk_record/apks/tested-sha.txt" "$skk_reports/tested-sha.txt" || exit
  rg --no-heading '^OK \(|^Tests run:|^Error in |^INSTRUMENTATION_STATUS: stack=' \
    "$skk_reports" -g '*.instrumentation.txt'
done
```

Linux x86_64 と JDK 17、利用ユーザーがアクセスできる `/dev/kvm`、未使用のエミュレーター用ポートを使用します。次のコマンドは専用の作業ツリーと出力先を作り、`0ee3c27` の APK を展開して全スイートを実行します。`skk_record` は上で作成した成果物の場所です。アプリのソースから再ビルドする場合には別の試行群として APK の SHA-256 を記録します。

```sh
skk_work=$(mktemp -d /tmp/skk-issue19-work.XXXXXX)
skk_tested=$(cat "$skk_record/apks/tested-sha.txt")
git cat-file -e "$skk_tested^{commit}" 2>/dev/null || \
  git fetch https://github.com/yhayase/HerissonSKK-Android.git "$skk_tested"
git worktree add --detach "$skk_work/source" "$skk_tested" || exit
(
  cd "$skk_work/source" || exit
  tar -xf "$skk_record/apks/debug-apks.tar" || exit
  tar tf "$skk_record/apks/debug-apks.tar" | while IFS= read -r skk_apk; do
    sha256sum "$skk_apk"
  done > "$skk_work/apks.sha256"
  python3 scripts/prepare-pinned-android-sdk.py --sdk-root "$skk_work/sdk" || exit
  GITHUB_ACTIONS=true python3 scripts/run-pinned-android-e2e.py \
    --sdk-root "$skk_work/sdk" --report-dir "$skk_work/full-01" --port 5554
)
```

同じ作業ツリーで出力先を変えて反復します。対象スイートだけを調べる場合は、`--suite TenKeyInputTest`、`--suite PhysicalPopupLifecycleTest`、または `--suite saf-dictionary` を指定します。112件・113件の基準や117件の全体実行と比較するときは、単独実行の結果を別に記録します。 [固定 SDK の設定](https://github.com/yhayase/HerissonSKK-Android/blob/0ee3c278a2ae59fdb643ea2aa326e9955091cba3/scripts/pinned-android-sdk.json) [端末ランナー](https://github.com/yhayase/HerissonSKK-Android/blob/0ee3c278a2ae59fdb643ea2aa326e9955091cba3/scripts/run-pinned-android-e2e.py)

対照試験の保存済み APK とランナーを使う場合は、次のように結果を再取得できます。`probe` は隔離した `0ee3c27` のソースに `make-probe.py` で観測を追加し、3メソッドを選ぶランナーとビルド済み APK をそろえた作業ツリーです。

```sh
skk_probe=/tmp/issue19-environment.Q4BQlV
skk_pinned_sdk=/tmp/skk-pin-android.C223nW/sdk
skk_probe_out=$(mktemp -d /tmp/skk-issue19-window-probe.XXXXXX)
sha256sum --check "$skk_probe/probe-apk-hashes.txt" && (
  cd "$skk_probe/probe" || exit
  GITHUB_ACTIONS=true python3 scripts/run-pinned-android-e2e.py \
    --sdk-root "$skk_pinned_sdk" --report-dir "$skk_probe_out/results" --port 5582
)
rg 'Issue19WindowProbe' "$skk_probe_out/results/logcat.txt"
```

今回と同じ検証 SHA を保持する準備済みチェックアウトと保存済み APK で全体再実行するコマンドです。`--suite` を省略し、`0ee3c27` のランナーの既定順を使います。

```sh
skk_replay=/tmp/issue19-environment.Q4BQlV
skk_replay_out=$(mktemp -d /tmp/skk-issue19-full.XXXXXX)
TMPDIR="$skk_replay" GITHUB_ACTIONS=true PYTHONDONTWRITEBYTECODE=1 \
  python3 "$skk_replay/baseline/scripts/run-pinned-android-e2e.py" \
  --sdk-root /tmp/skk-pin-android.C223nW/sdk --report-dir "$skk_replay_out/results" --port 5584
```

旧 SAF 試験を、当時の保存済み APK と今回のローカルランナーで再実行するコマンドです。

```sh
skk_replay=/tmp/issue19-environment.Q4BQlV
skk_saf_out=$(mktemp -d /tmp/skk-issue19-saf.XXXXXX)
TMPDIR="$skk_replay/saf-original-tmp" GITHUB_ACTIONS=true PYTHONDONTWRITEBYTECODE=1 \
  python3 "$skk_replay/saf-original/scripts/run-pinned-android-e2e.py" \
  --sdk-root /tmp/skk-pin-android.C223nW/sdk --report-dir "$skk_saf_out/results" --port 5582
```

## 保存済みの根拠ファイル

- `/tmp/skk-issue19-investigation.T5away/{failed,passed}.zip` と `apks/` に PR #18 の試験・APK 記録があります。
- `/tmp/skk-issue19-work.HYMcfy/github-ci-47536520363-{failed,retry,attempt3}/e2e.zip` に PR #20 の試験記録があります。
- `/tmp/skk-e2e-refactor/github-final-47621200227/`、`requested-e2e-reruns/attempt-2/`、`nonblocking-47644788664-emulator/` と `/tmp/skk-local-e2e-retry.5FiadF/trial-1/` に PR #22 の試験記録があります。
- `/tmp/skk-e2e-refactor/emulator-30-vs-37-10x.L35MlX/` の `conditions.json` と `results.jsonl` に実行ごとの比較条件と結果があります。同ディレクトリの `summary.json` では試行前後の4 APK のハッシュ一致を確認できます。
- `/tmp/issue19-pr15-evidence/` に PR #15 の端末成果物4回分があります。
- `/tmp/skk-e2e-refactor/stability-results-47612974026/` を同階層の `summarize-stability.py` で再集計しました。GitHub の試行別ジョブと成果物を参照して、再実行で引き継がれた端末結果を重複計上から除きました。
- `/tmp/issue19-environment.Q4BQlV/window-probe-replay/` に対照試験のレポートと `Issue19WindowProbe` の端末ログがあります。親ディレクトリに `make-probe.py`、`probe-apk-hashes.txt`、`probe-build.log` があります。
- `/tmp/issue19-environment.Q4BQlV/pr18-saf-replay/` に旧 SAF の単独再実行の結果があります。APK は `/tmp/skk-issue19-investigation.T5away/apks/debug-apks.tar` から展開しました。
- `/tmp/issue19-environment.Q4BQlV/ci-order-replay/` に同じ4 APK・既定順の全体再実行ログがあります。同じ親ディレクトリの `ci-order-suite-counts.json` を Actions 初回の `/tmp/skk-e2e-refactor/final-ci-suite-counts.json` と照合しました。
