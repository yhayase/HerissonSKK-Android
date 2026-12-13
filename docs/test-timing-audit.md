# テストのタイミング依存と CI の失敗履歴

## GitHub Actions の調査対象

2026年12月12日に、Android 検証 `android-ci.yml` の全56実行（12月1〜12日、再実行を含む80試行）のジョブとステップを確認しました。実装や設定の変更をまたぐ調査なので、この件数から現行版の失敗率は求められません。個別ケースは、ジョブログ、取得できる端末試験の instrumentation ログ、または当時の Issue／PR の記録から特定しました。保管期限を過ぎた成果物はジョブログで確認できるスイートまで記録しました。端末ランナーは当時、最初の失敗で後続スイートを中断しました。 [Android 検証の履歴](https://github.com/yhayase/HerissonSKK-Android/actions/workflows/android-ci.yml)

初期の単一ジョブ `verify` を含め、主な検証ジョブは成功29、失敗39、取消8、スキップ4と表示されました。分割後の「エミュレーター端末試験」は成功28、失敗32、取消5、スキップ4です。このうち `47644788664` の2回目は端末ジョブのログが1回目とバイト単位で一致し、1回目の成果物を参照しています。「Android CI」が成功しても端末試験が失敗している例は `46855267143` とこの `47644788664` の2回目です。直近の #25 と #28 は、それぞれ端末試験ジョブも成功しました。 [#13 の任意ジョブ](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46855267143/attempts/1) · [#22 の任意ジョブ](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47644788664/attempts/2) · [#25 の端末試験](https://github.com/yhayase/HerissonSKK-Android/actions/runs/48881191580/job/150324965717) · [#28 の端末試験](https://github.com/yhayase/HerissonSKK-Android/actions/runs/48933250868/job/150501411319)

## 個別ケースを特定できた失敗

| ケース | 観測した失敗と対応状況 | 記録 |
| --- | --- | --- |
| `AsyncPredictionDictionaryTest` の「実行中の古い検索を中止して同じワーカーで最新検索を完了する」 | API 26 のホスト試験で、2回目の `predict` が `PENDING` を返す想定に対し、新しい検索の正しい候補がすでに `Ready` でした。実ワーカーの完了と途中状態のアサーションの順序が競合します。同じ実行のホスト再試行は成功しました。 | [47644788664 の1回目のホストジョブ](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47644788664/job/146068044569) · [ホスト報告書](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47644788664/artifacts/15986320306) |
| `CandidateDisplayE2eTest.menuPageShowsFirstAndLastLabelsWithoutScrolling` | 物理候補窓を移動した後、「候補10」は読み上げツリーにあっても不可視でした。Android 11 で実窓とアクセシビリティ座標がずれるアプリの問題を #15 で修正しました。 | [46826296905 の1・2回目](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46826296905) · [#15](https://github.com/yhayase/HerissonSKK-Android/pull/15) |
| `CandidateDisplayE2eTest.keyboardOnlyCustomizationNavigationSaveDiscardAndReset` | 標準値への復帰ダイアログが見つからない、破棄後に次のページを開けない、または「変更を保存しますか？」の「破棄」を検出できない事象がありました。#15 が現在の画面・フォーカスで判定するよう変更し、再発後の #22 で設定部分を Espresso に移しました。ラベルの実入力は E2E に残っています。 | [46826296905 の2回目](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46826296905/job/143277971554) · [46887485689 の1回目](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46887485689/job/143485523978) · [47605731739 の1回目](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47605731739/job/145944519367) |
| `CandidateDisplayE2eTest.physicalPopupReservesNoBottomSpaceAndTapCommitsOnce` | 狭幅では設定初期化の確認ダイアログで止まり、#15 が初期化経路を修正しました。後の #22 作業中の失敗では、本文の確定・追加入力の後、フォーカス喪失待ちを起動する `device.pressBack()` が `false` を返しました。これは Back の準備・送信段階の失敗です。 | [46887485689 の2回目](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46887485689/job/143492500627) · [47606912619 の1回目](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47606912619/artifacts/15969379881) |
| `PhysicalInputTest.consecutiveConversionAndCommitKeysStayOrdered` | 最終本文と同じ見た目の変換プレビューで本文待ちが終わり、未確定範囲の開始が期待 `-1` に対し `4` でした。#15 で本文、確定状態、Enter 配送回数を同時に読むようにしました。 | [46826296905 の3回目](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46826296905/job/143343064579) · [#14](https://github.com/yhayase/HerissonSKK-Android/issues/14) |
| `PhysicalInputTest.cancelRegistrationRestoresLastMenuAndItsLabel` | 比較ワークフローで、2回目の変換操作後に次候補も登録窓も検出できませんでした。#25 の CPU 制限比較では、登録表示と取消後の復元までの成功が0/12回から12/12回に改善しました。 | [比較試験](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47612974026/job/145967491523) · [#25](https://github.com/yhayase/HerissonSKK-Android/pull/25) |
| `PhysicalPopupLifecycleTest.backHidesPhysicalPopupUntilNextKeyWithoutLeavingEditor` | CI の失敗はシナリオ開始前の `withPhysicalRegistration` で、入力欄または登録窓の準備を待つ段階です。#19 の同一 APK によるローカルの失敗は、IME を隠して再開した後の「単語登録：ごろぱず」待ちでした。#24 は遅いキーの二重処理と古い選択通知による実際の本文崩れを確認し、#25 で修正しました。以前の各失敗との同一性は未確認です。 | [47598807996 の1回目](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47598807996/artifacts/15966268413) · [#19](https://github.com/yhayase/HerissonSKK-Android/issues/19) · [#24](https://github.com/yhayase/HerissonSKK-Android/issues/24) |
| `CustomizationE2eTest.emacsModeAndAppOverrideSelectTheWholeEditingScope`、`publicCustomizationSaveAppliesToNewEditorAndResetRestoresDefaults` | 設定項目や「カスタム」が検出できない問題に #15 で現画面・スクロール後の座標を確認する処理を加え、#22 でアプリ内設定操作の一部を Espresso に移しました。別の失敗ではネイティブ欄の Emacs 行末削除が期待の `abc\\nde` に対し `abc\\ndef`、カーソルはいずれも [6,6] でした。後者の原因は未確認です。 | [46782577953](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46782577953) · [46950269368 の1回目](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46950269368/job/143712819830) · [47536520363 の2回目の記録](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47536520363/artifacts/15941050583) |
| `KeyboardVisibilityTest.backHideSurvivesRestartNotificationDrawerAndHome` | SystemUI では通知ドロワーが開いていましたが、アクセシビリティのフォーカス判定では見つかりませんでした。#15 で Android 11 の実ウィンドウと入力欄のフォーカスを参照するようにしました。 | [46986887009 の1回目](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46986887009/job/143845074701) · [#15](https://github.com/yhayase/HerissonSKK-Android/pull/15) |
| `TenKeyInputTest.heldBackspaceRepeatsAndStopsOnRelease`（旧名 `heldBackspaceWaitsThenRepeatsAndStopsOnRelease`） | 解放前に受け付けた削除が解放後に反映され、解放時点の文字数と一致しませんでした。#15 で次の実入力が届いた後に変化を監視し、発火間隔と解放後の発行停止は仮想時刻で検証するようにしました。 | [46770859653 の3回目](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46770859653/job/143094371231) · [46892507690 の1回目](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46892507690/job/143501995367) |
| `TenKeyInputTest.candidateAnnotationPreservesKeyboardAndEditorGeometry` | 「てすと」の補完候補「候補1」を検出できない失敗に対し #15 は先に未確定状態を待つようにしました。後の #20 の実行では長押し後の本文とカーソルは一致しましたが、未確定範囲が期待 `[0,1)` に対し `[-1,-1)` でした。同じ原因かは未確認です。 | [46976869435 の2回目](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46976869435/job/143812493293) · [47536520363 の3回目の記録](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47536520363/artifacts/15941063356) |
| `TenKeyInputTest.holdTimeSliderControlsMinimumAndMaximumDelay`、`recognizedHoldSurvivesJitterAndCancelsOnCharacterOrKeySizeMovement` | 前者は設定操作の準備、後者は未確定範囲の確認で失敗しました。#22 で保存・再読込を Espresso に、時間境界と接触の揺れを仮想時刻の View テストに移し、保存値の実キーへの反映を E2E に残しました。 | [47536520363 の3回目の記録](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47536520363/artifacts/15941063356) · [対応する現行試験](test-coverage.md) |
| `TenKeyInputTest.outsideAnnotationTouchPassesTheFirstTapHoldAndFlick` | #22 では、注釈を閉じる最初の長押しの後、期待した本文があっても未確定範囲が一致しませんでした。接触サンプルを戻した後は、同一 APK で初回が成功し、2回目は指を離す前に注釈を検出できませんでした。後続コミットでも後者が再発しました。指を離す前に検出できなかった理由は未確認です。 | [47619155862 の1回目](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47619155862/artifacts/15975128529) · [47621200227 の1回目](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47621200227/attempts/1) · [2回目](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47621200227/artifacts/15981979750) · [47644788664 の1回目](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47644788664/artifacts/15986207071) |
| `SafDictionaryE2eTest.replacePersonalThroughSafPublishesToImeAndExportsThenRestoresBackup` | #18 では後片付けの保存後、Activity の復帰記録があっても「設定」の検出が10秒で切れ、再出力・比較へ進めませんでした。同一 APK の2回目は成功しました。#22 は保存前から遷移を監視する方式、別ブランチの #20 はアクティブな窓を直接探す方式です。#20 の後続実行には辞書置換後の変換で `第12` に対し `/nあ12 ` が確定した別の失敗がありました。この変換失敗の原因は未確認です。 | [47115784561 の1回目](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47115784561/job/144288622644) · [2回目](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47115784561/attempts/2) · [47536520363 の1回目の記録](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47536520363/artifacts/15940491795) · [#20](https://github.com/yhayase/HerissonSKK-Android/pull/20) |
| `SafDictionaryE2eTest.touchCandidatesFillTheViewportAndPagePastTheFirstPredictionBatch`、`replacePersonalThroughSafPublishesToImeAndExportsThenRestoresBackup` | 新旧比較では既定の LatinIME が残り、SKK を使う入力準備まで進めない実行がありました。別の回では変換に進み「日本」の確認で失敗しました。#22 作業中に IME の登録・選択の確認、有限の期限、開始前の後始末を修正しました。 | [比較ジョブ](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47599610183/job/145924542077) · [比較の成果物](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47599610183/artifacts/15966633240) · [#22](https://github.com/yhayase/HerissonSKK-Android/pull/22) |

#23 の最初の「送信」取得失敗、および #26 の初回 `UiAutomation` 接続失敗と後続ケースへの連鎖は、負荷をかけたローカル試行で確認されています。#23 では描画後に窓一覧の更新が遅れ、#28 で最初の探索と診断を変更しました。#26 では同じ接続の初期化がエラーから0.29〜1.30秒遅れて完了しました。調査した標準 CI の履歴では、これらのローカル事象と同一と断定できる失敗は確認できませんでした。#27 の物理キーリピートは、#25 前後の実 APK で再現したアプリの動作不良として報告されています。 [#23](https://github.com/yhayase/HerissonSKK-Android/issues/23) · [#26](https://github.com/yhayase/HerissonSKK-Android/issues/26) · [#27](https://github.com/yhayase/HerissonSKK-Android/issues/27) · [#28](https://github.com/yhayase/HerissonSKK-Android/pull/28)

## ログでスイートまで確認できた失敗

| 対象 | 失敗した試行、ジョブ出力のスイート |
| --- | --- |
| #11 | [46574764311](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46574764311/job/142394371834) の1回目で `CustomizationE2eTest`、[46579683679](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46579683679/job/142414655754) の3回目で `TenKeyInputTest`。 |
| #13 | [46641505725](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46641505725) の1回目で `CandidateDisplayE2eTest`、2回目で `TenKeyInputTest`。[46770859653](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46770859653) の1・2回目と [46782577953](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46782577953/job/143128205001) の2回目、および [46855267143](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46855267143/job/143372247768) の1回目で `CandidateDisplayE2eTest`。 |
| #15 | [46899032529](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46899032529/job/143525407891)、[46919376381](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46919376381/job/143598501381) の1回目、[46924755096](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46924755096/job/143627661700) の2回目で `CustomizationE2eTest`。 |

## ビルド・実行基盤

- #11 の初期実行には `sdkmanager` が見つからない、AVD の `config.ini` が存在しない、Maven の依存を取得できない失敗がありました。`46579683679` の2回目は Robolectric の `MavenArtifactFetcher` で失敗し、`AppEmacsSettingsActivityTest` などに連鎖しました。#13 で依存取得を先行ジョブに集約し、`46822968755` の親 POM の検証失敗は検証情報を追加しました。 [SDK](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46558188452/job/142338491831) · [AVD](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46570746924/job/142380993877) · [Robolectric](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46579683679/job/142412310658) · [親 POM](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46822968755/job/143260974056) · [#13](https://github.com/yhayase/HerissonSKK-Android/pull/13)
- `46924755096` と `46976869435` の初回は、開始前の梱包中に `tar` が Gradle キャッシュの変更を検出しました。どちらも2回目は端末試験を開始できました。`47008941876` の初回はホスト Lint が `OutOfMemoryError` で止まり、再試行が成功しました。#17 でホスト Gradle のヒープ上限を4 GiBに変更しました。 [梱包 1](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46924755096/job/143616194720) · [梱包 2](https://github.com/yhayase/HerissonSKK-Android/actions/runs/46976869435/job/143806710691) · [Lint](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47008941876/job/143923138271) · [#17](https://github.com/yhayase/HerissonSKK-Android/pull/17)
- 固定 SDK の初回は試験開始前に `emulator -version` が終了値127を返し、ヘッドレスでバージョンを確認する修正後に通りました。#22 の Espresso 導入直後は `accessibility-test-framework:3.1.2` を解決できず、Google Maven を対象に追加しました。 [固定 SDK の失敗](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47580058080/job/145863176077) · [固定 SDK の成功](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47580768774/attempts/1) · [依存取得](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47598504760/job/145921088266)
- 補足調査した新旧比較は5実行で、チェックアウトの参照、依存のビルド、比較ランナー起動、SAF の試験で1実行ずつ失敗し、最後は成功しました。安定性比較の2実行は途中取消で、一方で物理入力の登録取消の失敗を回収できました。取消から全スイートの比較結果は得られません。 [チェックアウト](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47598503452/job/145921084254) · [依存](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47598640563/job/145921483592) · [比較ランナー](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47598862864/job/145922200146) · [SAF](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47599610183/job/145924542077) · [比較成功](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47605785243/job/145943937814) · [安定性比較 1](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47612974026) · [安定性比較 2](https://github.com/yhayase/HerissonSKK-Android/actions/runs/47613575310)

## 現行テストで待つ結果と失敗の読み方

調査の基点は #28 の `c6765ed` です。上の履歴には、アプリ側で修正した誤入力、すでに別の層へ移したテスト、依存取得や端末起動の失敗も含まれます。次の表は、現在のコードで操作とアサーションの間にある非同期処理を対象にしています。

### JVM・ホスト・端末ランナー

| 対象 | 確認する結果 |
| --- | --- |
| `AsyncPredictionDictionaryTest` | 実ワーカーの古い検索開始を確認してから中止し、新しい検索の結果公開をラッチで制御して `PENDING` を観測します。その後でワーカーを解放し、通知・検索順・キャッシュを確認します。段階が止まると検索・通知履歴が残ります。 |
| `PredictionSqlReadTest` | SQL カーソルの開始、取り消した検索の例外、同じワーカーの次の検索、ワーカー終了をそれぞれ待ちます。期限切れにはどの検索を待ったかを表示します。 |
| `CompleteBackupIoActivityTest`、その他の Robolectric 試験 | 出力ストリームへの書き込みには実ワーカーがあるため、既存の待機がメインルーパーを進めて最終ステータスを確認します。注入した direct executor、手動キュー、仮想ルーパーの試験は、それぞれ実行の復帰・キュー消化・仮想時間の進行後に確認します。途中の未保存・未確定状態も試験対象です。 |
| `core/src/test`、ブラウザー版との比較プローブ | コアの入力・辞書処理は同期呼び出しの戻り値や状態を照合します。`scripts/review/browser-core-probes.test.ts` は各編集操作の Promise を await します。この比較プローブには比較元の外部プロジェクトが必要です。 |
| 端末ランナーの IME 設定 | インストール後の登録一覧、有効化後の有効一覧、切替後の既定 IME を順に照合します。設定保存・更新試験では停止対象のプロセスが終了してからファイルを退避・復元します。操作は繰り返さず、状態だけを再照会します。期限切れには期待する選択と最後に端末から得た値を出します。 |
| 狭幅・大文字の試験 | サイズと文字倍率の反映を確認してからスイートを起動します。復元時は以前のサイズと文字倍率を照合し、設定変更の直後に以前の値が読める場合も扱います。ホスト試験に遅れて反映される条件があります。 |
| エミュレーター・instrumentation・ランナー自身の試験 | adb 接続と Android の起動完了を別に確認します。起動失敗には最後の接続エラーまたは `sys.boot_completed` の応答を、instrumentation の時間切れには最後に報告されたケースを出します。ホストの中断試験は子プロセスが PID を公開したことを確認してからシグナルを送ります。 |
| 同期処理と「変化しないこと」の確認 | APK インストール、ファイルの読み書き、JUnit の完了・件数・失敗コードは各処理の完了時に照合します。計測対象の長押し時間や、キー列を連続配送した後の順序を検証する試験では、操作の途中に結果待機を挟むと別の動作を測るため、シナリオの終端で結果を確認します。 |

### アプリ内の設定・辞書・バックアップ試験

| 対象 | 先行操作と次の確認 |
| --- | --- |
| SettingsLayoutTest | ActivityScenario は起動、Espresso は操作と主スレッド同期を受け持ちます。設定ページの非同期読み込みでは保存ボタンの有効化を初回確認または描画コールバックで待ちます。ホールド判定は一度のアクセシビリティ入力で表示値を確認し、保存による Activity の DESTROYED の後に別インスタンスで値を確認します。本文のスワイプは一度だけ行い、スクロール前後の位置と固定操作部を比較します。 |
| CustomizationSettingsUiTest | 設定・移行・検証の executor とメインへのコールバックは CountingIdlingResource で追跡し、戻る・保存・破棄の後は対象 Activity の DESTROYED を待ち、設定一覧の見出しを確認して次へ進みます。保存値の確認では別インスタンスで実ファイルを読み、負荷時の失敗箇所を特定できるよう保存経路とフォーカスに期待値・観測値を出します。 |
| DictionarySettingsUiTest | 辞書管理器の読み込み・メイン通知は idling resource で追跡し、ドラッグは一度だけ送り、その終了による PreferenceScreen 再生成の後に画面・下書き・正本の順序を検証します。回転は ActivityScenario の recreate に同期し、保存後は対象 Activity の終了と DB 値を確認します。後始末は辞書管理器の DB close を受け持つワーカーの終了を待ってから DB を削除します。 |
| CompleteBackupSafE2eTest | DocumentsUI のウィンドウ、保存名、一覧、ファイルの選択結果を UI Automator／アクセシビリティで確認し、picker を閉じた後はアプリが検証結果を公開するまで待ちます。外部ファイルへのストリーム書き込みは正確な結果表示まで待ってから読みます。辞書管理器のリスト・読み込みはコールバック待機と結果型の検証を行い、picker の失敗には最後のウィンドウ情報を出します。 |
| CompleteBackupProviderFailureTest / CompleteBackupFaultProvider / AndroidManifest | provider は別プロセスで正常データを pipe に書き、その終端に障害を付けます。辞書管理器のコールバックを追跡し、Activity の失敗表示と一回の provider open を観測してから、復元確認なし・状態不変・一時ファイル清掃を検証します。 |
| DictionaryCrashRecoveryTest | bind 成功後に接続通知、操作送信後に指定した SQLite 停止点、プロセス終了後に Binder death と作業プロセス PID の消滅を観測します。各段階の観測値を記録します。OS のプロセス一覧は間隔付きの条件待機で確認してから再オープンします。 |
| DictionaryPerformanceAndroidTest | 初回読み込みと学習反映はコールバックまで、キャッシュ未命中は readBlocking の戻りまでが測定条件です。キャッシュ命中は従来どおり StrictMode でディスクアクセスを禁止し、計測内に追加の待機を入れていません。後始末は executor の終了を検証してから DB を削除し、PSS を記録します。 |
| CandidateStatusAndroidTest | ウィンドウへ未接続の View を runOnMainSync で直接更新し、measure・layout・draw を明示的に実行します。クリック、長押し、行移動の処理も同じ主スレッド同期内で実行するため、フレームやウィンドウの待機を追加する境界はありません。 |
| CompleteDictionaryBackupAndroidTest / SQLiteDictionaryAndroidTest | ZIP 等の外部処理を挟まず、同期 API の戻り・throw・close の後に DB の再接続、バージョン、巻き戻し、永続値を確認します。 |
| UpgradePersistenceTest | 実機の旧版セットアップ用のシードと新版の読み戻しは別の instrumentation 実行です。各試験の SQLite 操作、ファイル読み書き、direct executor を使う設定読み込みは同期完了を待ちます。 |
| LargeDictionaryImportAndroidTest / NetworkDictionaryLiveTest | ディスク上の公式大辞書、または引数で明示した実 HTTPS から同期で取得してから解析し、DB 書き込みの戻りと再オープンで結果を確認します。ネットワークの接続・読取タイムアウトは取得器が管理します。 |
| SettingsDrawing / SettingsWork / SettingsGesture | 描画待ちは初回の値か実際の pre-draw で成立し、失敗時に段階と最後の観測値を出します。executor の追跡は実行先へ受け渡した後に元の処理を完了します。ジェスチャーは一度の入力結果を検証し、後続の UI 確認で表示への反映を確認します。 |

過去の Issue #19 の辞書保存後の「設定」復帰失敗は `test-editor` の `SafDictionaryE2eTest` で、現在の app 試験とは別経路です。app 試験側も保存後に戻る対象を Activity の終了で区別し、戻り先の画面を次の条件として検証します。

### SAF・入力カスタマイズ・Web 編集・Firefox のタイミング確認

| 対象・段階 | 待つ状態と確認内容 |
| --- | --- |
| SAF の設定・編集中の辞書 | 画面起動では前面の設定一覧、遷移後は辞書管理の読み込み表示が消え、保存ボタンが有効になるまで待ちます。動的補完の変更はスイッチ状態、保存後は前面の一覧で確認します。辞書設定の保存は、公開成功で画面を閉じた後の前面ツールバーを観測します。#19 のように、窓一覧とアクセシビリティ通知の更新順が入れ替わっても、次の通知の発生を必要としません。 |
| SAF の出入力と復元 | picker のルート、Downloads、ファイル名更新、開く操作の要否、適用確認、未保存状態、追加した固有名称を段階ごとに確認します。書き出しでは成功表示と対象ファイルの存在が揃った後で内容を読みます。復元は削除の確定表示、辞書一覧から固有行が消えたこと、保存終了、再出力のバイト一致を確認します。シェルの書き込みと削除は終了コードと対象ファイルを検証済みです。 |
| SAF の物理入力・単語登録・候補非表示 | 現在の欄の入力接続が有効になってから、一回ずつ入力します。補完の読み、補完を採用した読み、候補、確定を別々に確認します。英字見出しは変換前の未確定範囲を確認するため、#20 に記録がある直接入力の混入は確定前の段階で判別できます。登録は固有見出しと登録欄本文、削除の取消は確認表示の消失と候補維持、削除確定は読みへの復帰と登録窓なしを観測します。非表示解除は固有の由来・読み・候補を照合して結果を待ちます。 |
| SAF のタッチ候補 | 入力接続とキーボードを確認し、読みの未確定範囲、同一ページに収まる候補の座標と垂直順、次ページで予測取得範囲をまたぐ順位、前ページ復帰と確定を順に観測します。完全一致への変換では次ページ操作の無効化と全候補を確認します。 |
| Customization の設定操作 | 一覧のタイトルを前面のアプリ窓で確認し、スクロール後は可視行の実範囲を操作します。設定値の変更は選択ダイアログの終了と対象行の新しい要約、編集した規則の新しい行名、切替後のスイッチの値で確認します。アプリ別設定は検索したパッケージの行と、選択後の行要約および保存メッセージが揃ってから次へ進みます。試験が失敗した場合もアプリ別設定と全体設定を復元します。 |
| Customization の実入力 | 初回の実入力は現在の欄・窓のフォーカスと入力接続の有効化に加え、同じ接続へ SKK が座標監視を要求するまで待ちます。固定試験イメージは物理キーボードを持ち、ランナーで標準の画面キーボード表示設定に戻します。読み・変換・確定は本文だけでなく未確定範囲を確認します。外部 Emacs 編集は本文と選択・確定を同時に確認し、#20 の C-k 失敗では本文が変わらないまま通りません。末尾の C-k は IME の完了通知を待ち、C-y の結果で削除連結を検証します。末尾の C-f には直後の C-b の到達位置、内部 C-b には直後の文字の挿入位置を使います。リピートや Shift/Alt を押したままの選択範囲、Enter/C-m と引用キーの配送は各操作の開始前に記録位置を取り、対象操作のキーだけを確認します。入力結果の失敗では、操作前の接続状態、その操作から入力先へ届いたキー、最後の窓表示を残します。 |
| WebEditorAssertions | ページ読込通知、タップ回数と対象 DOM フォーカス、IME の有効化、選択描画通知、新しい接続の座標監視を順に確認します。選択や本文の更新は DOM イベントで観測し、通知なしに変わる入力接続も期限内の実状態を読み取ります。失敗には最後の DOM・フォーカス・接続番号を出します。新しい接続で C-b/C-f、削除、改行、送信の抑止を確認する意味は維持します。 |
| FirefoxTenKeyDeletionTest | 対象ブラウザーがインストールされ、明示指定された端末だけで実行します。Firefox の実際のアドレス欄にフォーカスした後、設定した URL と選択全体の両端を確認して、10キーの一回の操作を送ります。空欄とカーソル位置を同時に待ち、戻る操作後はキーが閉じたことを確認します。アクセシビリティが逆方向の選択を正規化する場合も、指定した両方向で URL 全体を選択したことを確認します。 |

固定 Android 11 の専用エミュレーターで SAF の全3件が成功しました。専用イメージに Firefox はインストールされていませんでした。

座標監視を現在の入力接続で確認する最終構成で、固定 Android 11 の Customization 全2件が成功しました。実 WebView の両入力欄を含みます。条件を強化する前には、引用開始キーの一部配送および新規欄で C-k 後に本文が変わらない失敗を観測しました。最終実行では再発していません。SKK 本体の実装は今回の4ファイルの変更対象外です。

#### 物理入力の追加確認

独立実行で、送信欄に最初の `N` が直接届き、変換前の本文が `Nいほん ` になる事象を観測しました。通常欄の初回入力は、現在の接続に対する SKK の座標監視要求を確認してから送ります。パスワード欄では接続と状態表示の消失を待ちます。同じアプリ内で二つ目の通常欄へ切り替える試験は、Android 側の接続に続けて、IME がその欄を現在の入力先として報告することを確認してから打鍵します。連続キー試験には入力の間に待機を追加していません。Enter の二つの試験では、本文「日本」の未確定範囲を確認してから、確定と入力先への配送を検証します。タイムアウトには初回操作前の接続状態と入力先が実際に受け取ったキーも残します。

固定 Android 11 の新規専用エミュレーターで `physical-unicode` を2回実行し、両方で全21件が成功しました。

### 入力確認アプリの試験

#### 共通の準備

- `UiAutomationStartup` は Android 11 の接続タイムアウト後に同じ接続が応答するケース（#26）だけを初期化時に待ち直します。設定操作、キー、タップは送信し直しません。復帰時は回数・経過・初回例外をログに残し、期限切れは初回例外を原因にして後続の例外を併記します。疑似時計の4試験で遅延復帰、継続失敗、期限後に成功、不関連例外を検証しました。
- #23 の初回「送信」キー待機には既存の20秒、IME 窓の検査、時刻付きの失敗記録があります。QWERTY の `q`、配列切替、登録試験の `⌫` についても、表示要求の後に SKK が所有する入力窓の操作可能な対象キーを最長20秒観測します。候補のみの表示や非表示試験はこの待機を使いません。
- `EditorEventWaits` は本文・範囲・フォーカス・接続の変化をメインスレッドで読みます。Insets や接続有効化にイベントが伴わない場合は同じ期限内で再観測します。Android 11 の実測で同じアプリ内の欄 B と初期欄 A で座標監視要求が届かなくても有効な接続が成立したため、通常入力の共通条件は接続作成番号、欄と窓のフォーカス、現在の欄で Android が入力を受け付けていることです。再接続を試す箇所では新しい作成番号を待ちます。
- `SettingsTestUi` は設定項目と有効な切替、下書きのチェック値、保存後のアクティブな設定画面を順に確認します。保存は1回送信し、遷移を示す特定イベントと画面の完成が同時に起こることを条件にしません。

#### シナリオ単位の確認

| 試験 | 順番と判定 |
| --- | --- |
| `TouchInputTest.candidateTransitionsPreserveHostTouchAndKeyboardGeometry` | 配列の文字行と Insets の境界が揃ってから境界直上をタップし、ホストが受けた座標を確認します。本文、候補、変換取消での項目入替、確定、候補消失を次の操作前に待ちます。プレビューは保護フラグと実ウィンドウ座標を観測します。 |
| `TouchInputTest.touchOnlyConversionCandidateAndRecursiveRegistration` | 通常変換後の候補座標から押下します。指離し前の注釈、指離し後に未確定が保たれること、Back での注釈消失、候補確定、各階層の登録見出しを確認してから進みます。 |
| `TouchInputTest.protectedTouchInputCanTypeCorrectAndSubmitWithoutSkk`、`idleTouchEditingFallsBackOnlyAfterSkkDeclinesIt` | 機能キーで文字面を変えた後は目的のキーを待ち、空白、削除、記号入力、小文字、送信を本文・回数で確認します。保護入力に候補が出ない条件は維持します。 |
| `TouchInputTest.prefixPredictionAndConfirmedEmptyReadingCanBeCommittedWithoutConversion` | 予測候補、未確定範囲、次の入力モード、入力先アクション0回で、読みの確定と入力の継続を確認します。 |
| `TouchInputTest.quickFlickTypesUppercaseAndFirstPageSymbolsWithoutGuideDelay`、`heldFlickGuideTracksCenterUpAndDownWithoutChangingFocus` | モード変更の表示を待ち、短いスワイプと二指操作を維持します。長押し、移動、取消のガイドは画素の強調を観測します。 |
| `TouchInputTest.imePickerRemainsTouchableAndDoesNotChangeImeUntilSelection` | OS の選択済み行の操作可能な座標、選択前後の IME ID、ダイアログ全体の消失、入力接続、配列切替キーの復帰を確認します。 |
| `TenKeyInputTest.savedHoldTimeAppliesToTouchInputInTheNextEditor`、`selectedTextDeletesExactlyAndRepeatContinuesFromCollapsedCursor`、`passwordSelectionDeletesThroughTheStandardEditorKey`、`confirmCommitsReadingWithoutChoosingPrediction` | 設定保存先と値、選択した入力欄、本文と未確定範囲を段階ごとに確認します。連続削除は解放前の削除が反映されてから判定します。 |
| `TenKeyInputTest.extendedRightFlickOpensSettingsFromBothLayouts`、`layoutKeysPreserveReadingOkuriCandidatesAndRegistration`、`fieldTypesChooseHalfWidthFacesAndRestoreTheOrdinaryFace`、`longShiftPressRemembersEachFaceWithoutStartingAnEmptyReading` | 配列・文字面の操作可能な切替先、候補窓の公開と表記、登録見出し、シフトの説明や選択状態を確かめます。API 30 の配列変更で候補ノードの座標が古い間は候補窓を確認し、10キーに戻った後のタップはキー位置との差から求めて確定結果を検証します。 |
| `TenKeyInputTest.candidateAnnotationPreservesKeyboardAndEditorGeometry`、`outsideAnnotationTouchPassesTheFirstTapHoldAndFlick` | #19 の注釈前後を、確定前の本文と未確定範囲、予測ノードと通常変換ノードの入替、押下中の注釈、最初のタップ・ホールド・フリックの編集結果で確認します。押下を再送しません。 |
| `TenKeyInputTest.backspaceWorksImmediatelyAfterPostInputKanaModifiers`、`sparseCrossingsApplyModifiersWithAndWithoutPassingThroughCenter`、`cancellingOkuriRegistrationKeepsAllTextAsPlainReading`、`cancellingHeldOutboundFlickLeavesTheEditorReadyForTheNextTap`、`movingToAnOutboundDirectionRestartsTheHoldTimer` | すぐに押すこと、中心を通らない移動、ホールド設定の境界時間など、その間隔が試験対象のジェスチャーは維持します。判定には各結果の本文、範囲、または登録見出しを使います。 |
| `TenKeyInputTest.geometrySlidersCanBeHiddenWithoutCommittingReading`、`paletteInsertsEmojiSequencesIntoTheSameReading`、`flickGuideIsCenteredOnItsSourceIncludingEdgeKeys`、`keyboardAndPaletteFollowSystemNightMode` | スライダーの実値とキーの位置、タブの表示、絵文字と読み、選択セルの画素、実際に描画した昼夜の配色を観測します。 |
| `TenKeyInputTest.heldBackspaceRepeatsAndStopsOnRelease`、`heldReadingSurvivesFaceChangesAndConvertsWithoutSubmitting`、`fullWidthAlphaSpaceUsesIdeographicSpaceAndKeepsConversion`、`alphabetCharactersRemainLiteralEvenDuringCandidates`、`kindFlickConfirmsKanaAndPreservesEnglish` | 押下前後の本文と未確定、変更後の文字面、変換候補、送信回数を読みます。長押し削除の停止を観測する500msとジェスチャーの時間指定は維持します。 |
| `PhysicalInputTest.consecutiveConversionAndCommitKeysStayOrdered`、`terminalRomajiEnterReachesEditorAndPreservesKanaModes`、`okuriAbbrevAndPrefixSuffixCommitExactlyOnce`、`uppercaseVowelStartsPendingConsonantOkuri` | 連続配送自体が検証対象の列の中間に描画待ちを追加せず、期待本文、未確定範囲、配送回数で観測します。同じ本文で確定だけが変わる箇所では範囲まで確認します。 |
| `PhysicalInputTest.manualCompletionStaysInCompositionAndCancelRestoresPrefix`、`internalReadingEditPreservesCommittedPrefix`、`candidateEnterConfirmsAndReachesEditorExactlyOnce`、`candidateEnterAddsOneNewlineToMultilineEditor`、`externalCursorMovementDoesNotReplaceOldCandidate` | 補完・編集後の本文と範囲、Enter の本文・配送回数、外部カーソル移動と未確定解除を待ってから次を送ります。 |
| `PhysicalInputTest.passwordEditorBypassesSkkAndKeepsLiteralText`、`switchingCandidateToPasswordPreservesNormalTextWithoutLeakingComposition`、`changingEditorPreservesOldTextAndStartsFreshInput` | 保護欄へ接続した後の候補状態消失、切替後の本文、元の欄の内容の保持を確認します。 |
| `PhysicalInputTest.cancelEmptyLookupRegistrationRestoresEditableReading`、`cancelRegistrationRestoresLastSingleCandidate`、`cancelRegistrationRestoresLastMenuAndItsLabel`、`fourthMenuLabelCommitsCandidateWithoutAnnotationOrLiteralKey` | #24/#25 の候補送りでは最初の候補表示とメニューを区別します。Space ごとに変化した本文または登録見出しを待ち、メニュー復帰後に a を一度送ります。4番目の候補では最後に観測した候補行と注釈を記録します。 |
| `PhysicalPopupLifecycleTest.backHidesPhysicalPopupUntilNextKeyWithoutLeavingEditor`、`physicalPopupDoesNotRemainOnHomeOrFullscreenNonEditor` | 物理登録の準備では各キーを一度送り、読みと未確定範囲の一致を確認して次へ進みます。Back 後の再接続は新規番号を待ち、元の本文を保持したまま次の読みを入力します。Home のフォーカス移動、全画面 TYPE_NULL 接続、物理窓・透明ホストの非表示を検証します。非表示を観測する期間は維持します。 |
| `PhysicalPopupLifecycleTest.delayedSelectionKeepsPhysicalReadingAndActualCursorMoveEndsIt` | スナップショット要求と未確定解除の実通知、実カーソル、組み立てた本文を待ちます。遅延を作る選択通知の順番は変更しません。 |
| `PhysicalPopupLifecycleTest.nestedRegistrationKeepsInlineCandidateInPhysicalPopupAndConfirmsIntoBody`、`registrationEditsAndConvertsAtOneInlineCursor`、`recursiveRegistrationSurvivesSameEditorRotation`、`configurationDoesNotMoveRegistrationToAnotherEditor` | 登録先と本文、候補確定と非表示、回転後の方向とフォーカス、同じ編集欄と別の編集欄の実接続を観測します。 |
| `CandidateDisplayE2eTest` 全4件 | 現在の接続で SKK の座標監視要求を確認します。読み「てすと」、異なるインライン候補2件、一覧の先頭を未確定範囲とともに順に確認します。物理候補の可視座標・入力先の Insets・確定範囲、注釈を閉じた後の確定、ページ境界とラベル、保存後の設定を確認します。設定の復元は途中の失敗時にも行います。 |
| `RegistrationModalTest` 全5件 | 登録前に外側の読みを待ち、階層ごとの見出し・本文・有効な操作・座標を観測します。取消後はモーダル消失とアプリ本文／選択の復元を別々に待ちます。新規入力欄へのフォーカスと再回転、削除確認の読みと表記、成功時と失敗時の後始末を確認します。 |
| `KeyboardVisibilityTest` 全3件 | 正の表示は IME 窓で文字キー操作が可能になるまで待ち、Back 直後、再接続、通知、Home、TYPE_NULL の編集可否変更では別々の条件を検証します。非表示を観測する750msは維持します。 |
| `PerformanceTest.measure` | 待避 IME の bind と対象プロセスの終了を計測前に確認します。ベンチマーク用キーボードの表示条件を一時設定し、終了時に復旧します。起動時間の終点は表示要求後に測定用 IME の操作可能なかなモードキーを見た時点です。打鍵の終点は期待した本文と一致した `OnDraw` の開始時刻です。 |
| `CoreUnicodeTest.clustersAreDeletedAsUnitsOnAndroid` | Android 上で Unicode データと純粋な編集計算を同期的に呼び出します。IME・画面・非同期処理の待機がありません。 |

### 待機条件を検証した方法

- 固定版 Android 11 上で、`TouchInputTest.candidateTransitionsPreserveHostTouchAndKeyboardGeometry` にだけ試験用の観測フックを入れ、IME の窓を初回キー探索から12秒間隠しました。3回とも操作を再送せずにケース全体が成功しました。最後の試行では実際の `q` は305 msで操作可能となり、待機処理は12,060 ms後の119回目の観測で窓を取得しました。これはテストから窓の公開が遅れて見える条件の確認です。
- `UiAutomationStartupTest` は仮想時計を使い、接続復帰、期限までの継続失敗、期限後の成功、無関係な例外を検証します。通常の `physical-unicode` スイートでも毎回この4件を実行します。
- 物理ポップアップでは、最初の M が直接入力された例と、未確定の m の後に「み」の代わりに「mい」になった例を別々に観測しました。設定済みのポップアップを試すシナリオでは、欄の接続・フォーカス・レイアウトの安定を待ち、準備用の各打鍵に対応する読み・未確定範囲・入力接続からの読み取りを確認します。修正後、専用エミュレーターの7件が成功しました。
- 計測試験は Android 11 で冷間起動2回、温間起動2回、準備入力後の打鍵8回を実行しました。起動の終点を操作可能なかなモードキーの初回観測に変更したため、以前の起動サンプルとは計測境界が異なります。 [計測条件](performance.md)

### PR #29 で再現した候補一覧の準備失敗

`51315cb` の端末ジョブを5回再実行すると、通常幅・狭幅を合わせて4回で候補一覧の表示待ちが失敗しました。内訳は長押し3件、選択キーの変更1件、タップ確定1件です。いずれも候補を操作する前に失敗しました。従来のログにはキー配送時の本文が残っていないため、各試行の配送状況は特定できません。 [Actions の実行](https://github.com/yhayase/HerissonSKK-Android/actions/runs/48944976508)

Android が入力先の接続を有効にした後も、SKK は設定の読み込みなどでセッション開始を待つ場合があります。API 30 の検証専用ビルドで新規接続のセッション開始を1秒遅らせ、入力確認アプリが受け取ったキーを記録しました。修正前の3ケースではセッション開始前に英字と空白3個が直接届き、終了時の本文は `Tesuto   ` でした。セッションが始まってから候補窓を待ち続けても、このキー列は再処理されません。修正後は同じ遅延条件でページ送りを含む4件が成功しました。

セッション開始を遅らせず、エミュレーターを CPU 2個に制限した場合も、選択キー変更の試験で同じ表示待ち失敗を再現しました。最初の T を SKK が受けた時点では入力先が `TYPE_NULL` で、54 ms 後に本文欄の `onStartInput` が届きました。終了時の本文は `Tえすと   ` でした。

物理入力の準備では、フォーカスと選択中の IME を確認し、入力接続を一度作り直します。初回のフォーカス移動中に旧接続へ届いた通知と区別するため、新しい接続で SKK のカーソル座標監視要求を確認してから打鍵します。読み、未確定範囲、各変換結果を順に検証するため、途中で入力が崩れた場合はその段階で本文と期待値が残ります。

接続の確認だけを追加した中間版では、CPU 2個の条件で、SKK が全打鍵を受け取っても本文が「てsてすと」になった例と、2回目の空白で「候補1 」になった例がありました。後者では最初の T を入力画面の初回表示完了より前に送り、空白の間に SKK の世代が変わっていました。最終版では物理登録試験と同様に入力欄の配置が安定してから接続を作り直し、`Tesuto` の各打鍵ごとに「t」「て」「てs」「てす」「てすt」「てすと」と未確定範囲を確認します。入力の再送やタイムアウトの延長は行いません。

追加のログで、入力画面の初回表示が終わる前に読みを送ると、入力途中に `onFinishInputView(false)` が届くことを確認しました。タップ確定の再現例では、入力先が「てs」で `finishComposingText()` を受け、未確定範囲が `0:2` から `-1:-1` に変わりました。そのため続く「てす」が追記されて「てsてす」となり、SKK は選択変更を受けて変換状態を破棄しました。接続の確認だけではこの競合を防げません。

[中間版の辞書試験](https://github.com/yhayase/HerissonSKK-Android/actions/runs/48961940459/job/150593860129) でも、物理入力の最初の「Ni」が「Nい」になりました。辞書の物理入力にも同じ準備を適用し、最初の「n」が未確定になったことを確認してから「i」を送ります。

タップ確定後の戻る操作でも、後続の「x」の選択通知が SKK に届く前に戻るキーを送った試行では、押下中にセッションの世代が変わり、入力画面にフォーカスが残りました。候補を確定して「x」を続けて入力する操作は維持し、戻るキーの直前に表示の安定と「x」だけが未確定であることを検証します。
