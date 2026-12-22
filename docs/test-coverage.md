# 要件と試験の対応

本書は要件と試験クラス・ランナーの対応、試験が示す範囲を示します。対応する試験があることは、任意の APK で合格したことや実機で受け入れたことを意味しません。対象版の実行結果は PR・CI・リリース成果物に記録します。試験の選択と受入条件は[検証手順](validation-plan.md)を参照します。

| 証拠の層 | 主な試験・記録 | 示せる範囲 |
| --- | --- | --- |
| コア JVM | `BasicSkkEngineTest`、登録・補完・数値・書記素・辞書形式・複合辞書の試験 | Android と独立した入力状態、候補・注釈・順序、境界・不変条件 |
| Android 単体 | `EditorSessionTest`、`EditorEditPortTest`、`DictionaryManagerTest`、`CustomizationStoreTest`、各 Activity 試験 | 入力接続の状態と失敗、保存・世代・競合・公開、設定の適用 |
| Android SQLite | `SQLiteDictionaryAndroidTest`、`DictionaryCrashRecoveryTest`、`CompleteDictionaryBackupAndroidTest`、`CandidateStatusAndroidTest` | 実 SQLite の容量不足、未コミット終了、v1/v2 移行、復元・台帳、長文表示用状態 |
| 専用エミュレーター | `PhysicalInputTest`、`SafDictionaryE2eTest`、`CustomizationE2eTest`、`CompleteBackupSafE2eTest`、`CandidateDisplayE2eTest` | 別アプリの代表入力欄、物理キー、SAF、狭幅・倍率表示 |
| 更新・障害境界 | `UpgradePersistenceSeedTest`／`UpgradePersistenceTest`、`CompleteBackupProviderFailureTest`、各専用ランナー | 同署名APK更新の独立fixtureと別プロセスの実provider読取障害を検証。実利用データや任意 provider の保証ではない |
| ホスト・成果物 | Python ランナー試験、`verify-local.py`、`distribution.md` | 失敗・スキップ判定、APK・通知・権限などの検査。対象成果物のハッシュを記録します |

過去の CI で失敗したケースと、現行コードが各操作の後に待つ条件をまとめました。 [テストのタイミング依存と CI の失敗履歴](test-timing-audit.md)

## Android CI の端末試験

基準はコミット `7ae76bd` です。当時の CI ランナーの 16 必須スイートを API 30 で実行した記録を、基準コミットの `@Test` と照合しました。記録では全スイートが合格し、実行数は 113 件、固有のテストメソッドは 18 クラスの 109 件でした。`CandidateDisplayE2eTest` の同じ 4 メソッドを通常表示と狭幅表示で各 1 回実行するため、両方を数えます。基準実行のクラス・メソッドはランナー出力の `<スイート>.instrumentation.txt` に、成否は `<スイート>.json` に記録しています。

| 必須スイート | 基準のテストクラス | 基準実行数 |
| --- | --- | ---: |
| `physical-unicode` | `PhysicalInputTest` 16、`CoreUnicodeTest` 1 | 17 |
| `CustomizationE2eTest` | `CustomizationE2eTest` | 2 |
| `CandidateDisplayE2eTest` | `CandidateDisplayE2eTest`（通常表示） | 4 |
| `TouchInputTest` | `TouchInputTest` | 8 |
| `TenKeyInputTest` | `TenKeyInputTest` | 26 |
| `PhysicalPopupLifecycleTest` | `PhysicalPopupLifecycleTest` | 6 |
| `SettingsLayoutTest` | `SettingsLayoutTest`（基準版では `test-editor`） | 4 |
| `KeyboardVisibilityTest` | `KeyboardVisibilityTest` | 3 |
| `RegistrationModalTest` | `RegistrationModalTest` | 5 |
| `saf-dictionary` | `SafDictionaryE2eTest` | 2 |
| `narrow-display` | `CandidateDisplayE2eTest`（240 dp 幅・文字倍率 1.3） | 4 |
| `candidate-view` | `CandidateStatusAndroidTest` | 6 |
| `dictionary` | `SQLiteDictionaryAndroidTest` 8、`DictionaryCrashRecoveryTest` 3、`CompleteDictionaryBackupAndroidTest` 11 | 22 |
| `dictionary-settings` | `DictionarySettingsUiTest` | 2 |
| `complete-backup` | `CompleteBackupSafE2eTest` | 1 |
| `provider-failure` | `CompleteBackupProviderFailureTest` | 1 |
| **合計** | | **113** |

現行の CI ランナーは通常表示の `CustomizationSettingsUiTest` スイートを追加し、必須 17 スイートを実行します。既存の `narrow-display` は候補表示の 4 件に加え、240 dp 幅・文字倍率 1.3 のまま候補ラベル設定の Espresso 試験 1 件を実行します。現行の `physical-unicode` は、UiAutomation 接続の遅延・期限・例外の扱いも検証します。上表の 16 スイート・113 実行は基準の集計です。 [現行の CI ランナー](../scripts/test-ci-emulator.py)

以降の表は基準版のメソッド名で引けます。**維持**は同じ層で実行する項目、**移行済み**は新しい担当試験を実装した項目です。継続して既存の E2E で扱う検証には、下位試験が確認する範囲も併記します。対象版の合否はその版の実行結果で判断します。

- **Espresso** はアプリ内の設定、行やボタンの操作、画面への結果反映を担当します。非同期処理は画面に結果を反映する完了通知で同期します。
- **E2E** は実 IME と別アプリの入力欄、システムウィンドウ、実際のファイル選択、キーやタッチの配送を担当します。UI Automator のイベント・要素待機や入力先の Android 通知で同期します。
- **下位試験**は JUnit／Robolectric で入力規則、設定、仮想時刻によるジェスチャーを、端末上のコンポーネント・統合試験で実 View、SQLite、プロセスや文書プロバイダーの境界を担当します。試験の固定待機と自前の再検索ループは同期方法の移行対象です。

別アプリの実 WebView を使う `WebEditorAssertions` は `CustomizationE2eTest` の内訳に入ります。基準環境の WebView は `com.google.android.webview` 83.0.4103.106 です。独立した Firefox、性能、ネットワーク、更新試験はそれぞれのランナーで扱います。

### 物理キーと編集

`PhysicalInputTest` の 16 件は E2E を維持します。キー列と Android が受け取る本文、未確定範囲、選択、キーやアクションの回数を照合します。

| 基準メソッド | 検出する回帰 |
| --- | --- |
| `candidateEnterConfirmsAndReachesEditorExactlyOnce` | 単行欄で候補を一度だけ確定し、最初と次の Enter が各 1 回ずつ入力先に届くこと |
| `candidateEnterAddsOneNewlineToMultilineEditor` | 複数行欄では同じ操作で改行が 1 個入り、未確定範囲が消えること |
| `consecutiveConversionAndCommitKeysStayOrdered` | 辞書検索の完了を待たずに送った変換・Enter・送り変換・候補ラベルが順に確定し、「日本書く候補…」の未確定範囲が消え、Enter は合計 2 回だけ届くこと |
| `externalCursorMovementDoesNotReplaceOldCandidate` | 入力先が選択位置を変えても既存候補を上書きせず、新しい位置に入力すること |
| `changingEditorPreservesOldTextAndStartsFreshInput` | 別欄に移ると前の欄の本文を保ち、新しい欄で入力状態を開始すること |
| `okuriAbbrevAndPrefixSuffixCommitExactlyOnce` | 送り「書く」、abbrev、接頭辞、接尾辞を重複せず確定し、入力先アクションを送らないこと |
| `terminalRomajiEnterReachesEditorAndPreservesKanaModes` | 残余の n と片仮名・平仮名の切替、促音の出力が続き、Enter アクションが 2 回だけ届くこと |
| `uppercaseVowelStartsPendingConsonantOkuri` | 保留中の子音に続く大文字母音で送りを開始して「書く」を確定し、入力先アクションを送らないこと |
| `internalReadingEditPreservesCommittedPrefix` | 未確定読みの内部編集・再変換で確定済みの接頭文字「あ」を保つこと |
| `manualCompletionStaysInCompositionAndCancelRestoresPrefix` | 補完した「にほん」全体が未確定のまま残り、取消で「に」へ戻り、変換確定で入力先アクションを送らないこと |
| `cancelEmptyLookupRegistrationRestoresEditableReading` | 空検索から入った登録を取り消すと読み全体が未確定で戻り、末尾を編集できること |
| `cancelRegistrationRestoresLastSingleCandidate` | 登録取消で末尾の単独候補「二本」に戻り、入力先を送信しないこと |
| `cancelRegistrationRestoresLastMenuAndItsLabel` | 候補を使い切った登録から直前のメニューとラベルに戻り、ラベル確定後の Enter だけが届くこと |
| `fourthMenuLabelCommitsCandidateWithoutAnnotationOrLiteralKey` | 十分な高さで第 4 候補と注釈を表示し、f で本文だけを確定して f や注釈を入力しないこと |
| `passwordEditorBypassesSkkAndKeepsLiteralText` | パスワード欄に `Nihon ` がそのまま入り、候補窓と未確定範囲が出ないこと |
| `switchingCandidateToPasswordPreservesNormalTextWithoutLeakingComposition` | 通常欄で変換中にパスワード欄へ移っても通常欄の「日本」を保ち、保護欄へ未確定状態を渡さないこと |

`CoreUnicodeTest.clustersAreDeletedAsUnitsOnAndroid` は端末上のコンポーネント試験として維持し、APK 内の ICU データを Android で読み込み、結合濁点付きのかな、肌色修飾付きの ZWJ 絵文字、国旗、デーヴァナーガリーの結合文字を 1 単位で削除できることを確認します。物理入力の下位試験では、`EditorSessionTest` の「物理Enterは通常候補を確定して入力欄の改行またはアクションも実行する」が接続に送るアクションを、`candidateMenuShowsLabelsAndAnnotationsButCommitsOnlyText` が候補本文だけの確定を確認しています。`ServiceConfigurationTest.passwordVariantsAreProtected` は保護欄の入力種別判定を確認します。

### 入力設定と候補表示

| 基準クラス・メソッド | 検出する回帰 | 担当する層と配置 |
| --- | --- | --- |
| `CustomizationE2eTest.publicCustomizationSaveAppliesToNewEditorAndResetRestoresDefaults` | UI で標準規則を複製し `ka` と全角句点を変更すると新しい欄で「か゚．」、初期化後は「か。」になること。標準記号・小書きかな、▽／▼の変換と取消、引用キーの押下・反復・解放、カスタム物理キーと AZIK の出力も確認します | ローマ字編集の設定操作は `CustomizationSettingsUiTest.romajiRuleEditValidationCancelSaveAndReset` へ移行済み。句読点などの公開設定を通した実入力への反映と物理キー配送は E2E を維持 |
| 同上の検索・送信とネイティブ欄編集 | 検索欄・送信欄の Enter／C-m がそれぞれ 1 回通知され、C-m から修飾なしの Enter が届くこと。本文・選択・カーソルを照合し、行末削除と連続 kill／yank、Undo、候補中の Backspace／C-h、保留子音、絵文字の書記素、CRLF と列保持、最終行、キーリピート、文頭・文末を確認します。接続条件は `no_snapshot`、`extracted_only`、`unknown_offset`、`filtered_newline` を含みます | Android の編集通知と接続制約は E2E を維持。下位試験 `EditorSessionTest` の「Cmは通常Enterと同じ確定設定と入力先アクションを使う」は接続コマンドを確認 |
| 同上が呼ぶ `WebEditorAssertions.run` | 実 WebView の `textarea` と `contenteditable` で C-b／C-f の移動、C-h／C-d の削除、C-m の改行、改行前後の移動または削除とフォーム送信 0 回を確認します | 実 WebView との接続を E2E で維持 |
| `CustomizationE2eTest.emacsModeAndAppOverrideSelectTheWholeEditingScope` | 全体の「IME とアプリ」を継承する欄では変換読み中の C-b と確定済み本文の C-a が有効で、アプリ別「無効」にすると範囲全体が無効になり、C-a が Android 標準の全選択になること | 設定の変更を含む実欄への継承・上書きは E2E を維持 |
| `CandidateDisplayE2eTest.keyboardOnlyCustomizationNavigationSaveDiscardAndReset` | フォーカス移動と Enter だけで操作し、標準 `asdfjkl` から `1234567` への保存・再読込、未保存変更の破棄、標準値への初期化と、各ラベルで実際に候補を選択できることを確認します | 設定は `CustomizationSettingsUiTest.keyboardOnlyCandidateLabelsSaveDiscardAndReset` へ移行済み。ラベルの実入力は `CandidateDisplayE2eTest.savedCandidateLabelsSelectCandidatesAndResetRestoresDefaultSelection` で維持 |
| `CandidateDisplayE2eTest.physicalPopupReservesNoBottomSpaceAndTapCommitsOnce` | 候補窓が画面内に収まり、入力先のビューポートも下側 Insets も変えず、文字キーや全文ボタンを表示しないこと。タップで 1 回だけ確定し、同じ欄に後続文字が届くこと。API 30〜32 では IME が非表示になっても後続文字が未確定のままで Back が入力先へ届くこと | E2E を維持 |
| `CandidateDisplayE2eTest.menuPageShowsFirstAndLastLabelsWithoutScrolling` | 単独候補 2 件から一覧に進み、残る 8 件が重複せず、最大 7 行・ラベル順・注釈付きでスクロールなしに収まること。前ページで候補境界が復元され、末尾の次は登録になり、取消で同じページに戻りラベルで未確定範囲を消せること | E2E を維持 |
| `CandidateDisplayE2eTest.physicalCandidateLongPressShowsAnnotationWithoutCommittingOrStealingFocus` | 注釈付き候補を長押ししても確定せず、本文・未確定範囲と入力先フォーカスを保つこと。注釈を閉じて確定でき、保護欄へ候補窓と本文を持ち越さないこと | E2E を維持 |

通常表示と `narrow-display` の両方で、候補表示の 4 メソッドと `keyboardOnlyCandidateLabelsSaveDiscardAndReset` を実行します。狭幅ランナーは端末の幅を 240 dp、文字倍率を 1.3 に設定して読戻しを確認し、終了時に元の表示設定を復元します。ローカル API 30 の狭幅実行では候補表示 4 件とキーボード設定 1 件が通過しました。現行ランナーは狭幅の設定試験を `narrow-display.instrumentation.settings.txt` に記録します。

### タッチ入力・10 キー

| `TouchInputTest` の基準メソッド | 検出する回帰 | 担当する層と配置 |
| --- | --- | --- |
| `touchOnlyConversionCandidateAndRecursiveRegistration` | QWERTY のタッチだけで変換、一覧、候補タップ、再帰登録を操作できること。注釈は長押しと指離しで候補を確定せず、Back で閉じます。確定は入力先アクションを送らず、子の変換は親の登録本文に入ります | E2E 維持 |
| `protectedTouchInputCanTypeCorrectAndSubmitWithoutSkk` | パスワード欄で英数字・記号の入力と訂正ができ、候補を出さず入力先アクションが 1 回届くこと | E2E 維持 |
| `idleTouchEditingFallsBackOnlyAfterSkkDeclinesIt` | 削除・空白・改行は未確定中に SKK が処理し、待機中に処理しない操作だけが入力先に届くこと | E2E 維持 |
| `prefixPredictionAndConfirmedEmptyReadingCanBeCommittedWithoutConversion` | 接頭予測のタップで「日本」を確定し、該当候補なしの読みも確定できること。未確定範囲と入力先アクションが残らず、その後もかな・直接入力ができること | E2E 維持 |
| `quickFlickTypesUppercaseAndFirstPageSymbolsWithoutGuideDelay` | 長押しせず大文字と最初の面の記号 `Q!?/-` を入力し、通常操作へ戻れること | 代表的な実タッチは E2E 維持 |
| `heldFlickGuideTracksCenterUpAndDownWithoutChangingFocus` | ガイドは中央・上下の選択を描画し、端のキーでもフォーカスを保つこと。指離しで初めて入力され、取消では入力されないこと | フォーカスと実タッチの E2E を維持 |
| `imePickerRemainsTouchableAndDoesNotChangeImeUntilSelection` | 配列キーから地球儀へフリックしてシステムの IME 選択を開き、選択前は既定 IME が変わらず、同じ IME をタップすると閉じて操作を再開できること | E2E 維持 |
| `candidateTransitionsPreserveHostTouchAndKeyboardGeometry` | QWERTY／10 キーの文字キー境界直上の空候補領域をタップすると入力先へ届くこと。予測から変換、候補確定と次の入力までキー座標、入力欄表示領域、Insets、アクション 0 回を維持し、アンカーなし・重なり時は読みを別表示すること | E2E 維持 |

| `TenKeyInputTest` の基準メソッド | 検出する回帰 | 担当する層と配置 |
| --- | --- | --- |
| `holdTimeSliderControlsMinimumAndMaximumDelay` | 公開設定の 100／1,000 ms が実キーに適用され、150／450／1,100 ms の接触で境界指定の有無が変わること。試験後は 350 ms へ戻します | 設定の保存・再読込は `SettingsLayoutTest.holdTimeSliderSavesAndReloadsBothEndpoints`、閾値は `TenKeyKeyboardViewTest` の「ホールド設定の両端で指定した時刻から境界を送る」へ移行済み。100 ms の保存値が次の入力欄の実キーに反映されることは `TenKeyInputTest.savedHoldTimeAppliesToTouchInputInTheNextEditor` で維持 |
| `sharedDistancesRejectJitterAndReleaseOnlyFlicks` | QWERTY と 10 キーで小さな揺れや離した座標だけのフリックを採らず、中央復帰、逆側での解放、横フリック、長距離取消、閾値付近での方向保持を区別すること | QWERTY と 10 キーの View の入力イベント試験へ移行済み。対応するメソッドは下表に記載。実タッチ配送は各配列の E2E で維持 |
| `recognizedHoldSurvivesJitterAndCancelsOnCharacterOrKeySizeMovement` | 認識済みホールドは微小な揺れで保たれ、文字変更やキー高を超す移動で解除されること | `TenKeyKeyboardViewTest` の「認識済みホールドは同じ文字の揺れで残り文字変更とキー高を超す移動で解除される」へ移行済み。仮想時刻でガイド、出力コマンド、読み状態を照合 |
| `movingToAnOutboundDirectionRestartsTheHoldTimer` | 外向き方向へ動いた後はタイマーが再計時され、方向を変える前の経過時間で境界を指定しないこと | 実タッチと境界指定の E2E を維持 |
| `sparseCrossingsApplyModifiersWithAndWithoutPassingThroughCenter` | 疎な移動点でも中央を通る／通らない往復で修飾が正しく適用され「げ」「ぐ」になること | 実タッチと修飾結果の E2E を維持 |
| `cancellingHeldOutboundFlickLeavesTheEditorReadyForTheNextTap` | 外向きホールドを取り消すと文字も読みも残らず、次のタップは有効なこと | 取消から次の実タップまでの E2E を維持 |
| `heldBackspaceRepeatsAndStopsOnRelease` | 実キーを押して削除が繰り返され、解放後に入力した「あ」が消えないこと | E2E の実入力を維持。400 ms で開始・60 ms 間隔・解放停止は既存の仮想時刻試験で確認 |
| `selectedTextDeletesExactlyAndRepeatContinuesFromCollapsedCursor` | URL 全体の正順・逆順選択を誤削除せず、接頭部を残す部分選択を削除してから折り畳まれた位置で反復すること | 入力先の選択通知と実削除を E2E で維持 |
| `passwordSelectionDeletesThroughTheStandardEditorKey` | パスワード欄は標準キーを表示し、逆向きの選択範囲を ⌫ で削除して未確定を残さないこと | E2E 維持 |
| `backspaceWorksImmediatelyAfterPostInputKanaModifiers` | 入力後に濁点・半濁点・小書きに変更した文字を直ちに消せ、次のタップも届くこと | 修飾後の実欄編集の E2E を維持 |
| `confirmCommitsReadingWithoutChoosingPrediction` | 「書く」の予測が出ても確定キーで元の読み「か」を確定し、次の入力を続けて送信しないこと | E2E 維持 |
| `cancellingOkuriRegistrationKeepsAllTextAsPlainReading` | 送り付きの登録取消後は送り境界を外した「りよあ」に戻し、確定しても送信しないこと | E2E 維持。内部の登録規則は下位試験の担当 |
| `layoutKeysPreserveReadingOkuriCandidatesAndRegistration` | QWERTY／10 キーを往復しても読み、送り、候補、登録を失わず、候補タップと IME 選択の後に同じ入力を続けられること | E2E 維持 |
| `extendedRightFlickOpensSettingsFromBothLayouts` | 両配列の右への拡張フリックで SKK の設定画面が開き、直前の入力欄が空のままであること | IME から設定を開く経路は E2E 維持 |
| `fieldTypesChooseHalfWidthFacesAndRestoreTheOrdinaryFace` | 欄の入力種別で半角面を選び、保護欄では Shift を無効化し、通常欄に戻ると元の面を復元すること | Android の欄切替は E2E 維持 |
| `longShiftPressRemembersEachFaceWithoutStartingAnEmptyReading` | 面ごとの Shift 長押し状態が独立し、選択状態と読み上げに反映され、空の読みを作らず、再度選んだ面で読み・送りを開始できること | 実キーと入力欄への反映の E2E を維持 |
| `heldReadingSurvivesFaceChangesAndConvertsWithoutSubmitting` | ホールドで開始した読みが面変更で確定されず、更新・変換まで続き送信しないこと | E2E 維持 |
| `fullWidthAlphaSpaceUsesIdeographicSpaceAndKeepsConversion` | 全角英字面では全角空白、半角面では ASCII 空白が入り、その後のかな変換を妨げず送信しないこと | 出力規則は下位試験で確認済み。実欄での切替・変換は E2E 維持 |
| `alphabetCharactersRemainLiteralEvenDuringCandidates` | 候補表示中に英字面を選んでも q や x、大文字・記号を文字どおり入力し、SKK コマンドや送信にしないこと | E2E 維持 |
| `kindFlickConfirmsKanaAndPreservesEnglish` | 文字種フリックで未確定のかなを指定した文字種で確定し、先行する英字 `API` を変えず送信しないこと | E2E 維持。確定コマンドは下位試験の担当 |
| `paletteInsertsEmojiSequencesIntoTheSameReading` | 😀 と 🤔 を同じ読みへ続けて挿入し、かなの文字種だけを変えて一緒に確定できること | E2E 維持 |
| `candidateAnnotationPreservesKeyboardAndEditorGeometry` | 候補注釈の表示と閉じる操作で IME、入力欄、文字キーの位置を変えず、未確定の「てすと」を維持すること | E2E 維持 |
| `outsideAnnotationTouchPassesTheFirstTapHoldAndFlick` | 注釈窓外の初回のタップ、ホールド、フリックを吸収せず文字キーに送り、操作とともに注釈を閉じること | E2E 維持 |
| `geometrySlidersCanBeHiddenWithoutCommittingReading` | 幅・右寄せ・高さ・下余白が実キーに適用され、調整開始・閉じる操作で不要な下端移動や読み確定が起きず、その後の入力が続くこと | キーボード内の調整と入力先・キー座標の関係は E2E 維持 |
| `flickGuideIsCenteredOnItsSourceIncludingEdgeKeys` | 幅設定を変えても中央と端のキー（か・ア・わ）のガイドが発生元キーを中心に描画され、取消が文字を残さないこと | 実画面描画の E2E を維持。端キーの位置は下位試験でも確認 |
| `keyboardAndPaletteFollowSystemNightMode` | OS の明暗切替が文字キー、機能キー、絵文字パレットの実描画に反映されること | システムモードから実 IME への反映は E2E 維持 |

`sharedDistancesRejectJitterAndReleaseOnlyFlicks` の移行先は次のとおりです。

| 移行先 | 検証 |
| --- | --- |
| `TouchKeyboardViewTest` の「固定距離の小さな揺れはキー寸法を変えてもタップになる」と「離す位置だけの上移動と横移動と距離上限からの復帰は文字を送らない」 | QWERTY の揺れ、離し際だけの移動、横フリック、移動距離上限による取消 |
| `TouchKeyboardViewTest` の「確定した上方向は反対側で離しても大文字を送り下方向は数字を送る」と「離すイベントの接触履歴で確定した方向は最後の揺れで変わらない」 | 上方向の確定後に反対側で離しても大文字になること、下方向の数字、最後の揺れに優先する接触履歴 |
| `TenKeyKeyboardViewTest` の「十キーは揺れをタップにし開始距離の内側への戻りでは方向を保つ」と「取消表示は上限から戻っても離すまで残り文字を送らない」 | 10 キーの揺れ、解放位置だけの移動、閾値付近の方向保持、長距離移動からの復帰で入力しないこと |

ホールド時間の下位試験は仮想時刻で 100 ms と 1,000 ms の直前と到達時を確認します。タッチ入力の関連 JVM 試験は 172 件が通過しました。ローカル API 30 の対象スイートでは `TenKeyInputTest` 24 件、`SettingsLayoutTest` 5 件が通過しました。全必須スイートの実行結果は PR の検証記録を参照します。 [検証記録 #22](https://github.com/yhayase/HerissonSKK-Android/pull/22)

下位試験では、`FlickGestureTest` が開始・中央復帰・取消の距離、解放座標だけでは方向を変えない規則を確認しています。`TenKeyKeyboardViewTest` の「削除は即時一回と四百ミリ秒後から六十ミリ秒間隔で離すと停止する」は仮想時刻で削除の初回・反復・解放を、「小さな離し際の揺れはホールドを保ち接触履歴の文字変更は取り消す」はその接触規則を確認します。同クラスの「空白コマンドは全角英字面だけ全角空白を指定する」と「左端の文字種と最下段わのガイド中心は元キーの画面中心を保つ」は、発行する空白コマンドと端キーのガイド位置を扱います。いずれも実入力欄との照合は上表の E2E で行います。

### ウィンドウと登録

以下の 14 件は OS のウィンドウ、実 IME、別アプリの入力接続やタッチ配送をまたぐため E2E を維持します。画面が閉じたままになる検証には、閉じる操作以後の再表示イベントの監視も含めます。

| 基準クラス・メソッド | 検出する回帰 |
| --- | --- |
| `PhysicalPopupLifecycleTest.backHidesPhysicalPopupUntilNextKeyWithoutLeavingEditor` | Back で入力先に残ったまま物理ポップアップを閉じ、同じ欄で選択更新・`restartInput` をしても開かず、次の物理キーで再開すること。反復 Back 後の遅延再表示と透明ホスト残留も検出します。API 30〜32 では入力先から IME を隠しても入力接続を作り直さず、次のキーで再開することを確認します |
| `PhysicalPopupLifecycleTest.physicalPopupDoesNotRemainOnHomeOrFullscreenNonEditor` | Home または全画面の `TYPE_NULL` 入力先へ切り替えると物理候補も透明ホストも残らず、`TYPE_NULL` へキーを送っても再表示しないこと |
| `PhysicalPopupLifecycleTest.nestedRegistrationKeepsInlineCandidateInPhysicalPopupAndConfirmsIntoBody` | 子の登録の「▼日本」は編集本文にだけ表示し、物理候補一覧や内部状態の説明を出さず、確定は子の登録本文へ入ること |
| `PhysicalPopupLifecycleTest.registrationEditsAndConvertsAtOneInlineCursor` | 登録本文の途中で読みを挿入して変換・取消・再確定し、前後の本文を維持すること。複数バッチの長文入力でも同じカーソルで挿入を続けます |
| `PhysicalPopupLifecycleTest.recursiveRegistrationSurvivesSameEditorRotation` | 同じ入力欄を保持した横・縦回転で、入れ子の登録と入力先本文を保持すること |
| `PhysicalPopupLifecycleTest.configurationDoesNotMoveRegistrationToAnotherEditor` | 回転と同時に同じ属性を持つ別 View に替えても登録を移さず、接続した新しい欄で「あ」から入力できること |
| `KeyboardVisibilityTest.backHideSurvivesRestartNotificationDrawerAndHome` | Back で閉じた画面キーボードは `restartInput` や通知ドロワー復帰で再表示せず、再び開いて Home へ移ると消えること |
| `KeyboardVisibilityTest.tappingEditableEditorReopensKeyboardAndPasswordEditorRemainsUsable` | Back 後に通常欄をタップするとキーボードが再表示され、保護欄へ移ってもキーボードから文字を入力できること |
| `KeyboardVisibilityTest.fullscreenTypeNullRequestAndEditableRestartPreserveKeyboardVisibility` | 全画面の `TYPE_NULL` 接続を確認し、明示表示要求、通常のテキスト接続への再開、Back での非表示保持と再要求を区別すること |
| `RegistrationModalTest.modalKeepsGeometryAndRoutesKeyboardTouchesUntilCancel` | 登録中は背後の別欄への実タップがフォーカス・選択を変えず、文字キーが登録本文だけを変更すること。フッターはキーより上にあり、取消で元の読み、位置、アクション 0 回を保ちます |
| `RegistrationModalTest.backCancelsOneFrameAndChangingEditorRemovesModal` | 空の登録枠でも Back 1 回で元の読みへ戻り、別欄へ移ると登録だけが消え新しい欄のキーボードは残ること |
| `RegistrationModalTest.backCancelsExactlyOneNestedRegistrationFrame` | 子と親の登録を Back 2 回で 1 階層ずつ閉じ、最初の Back で親まで閉じず、アプリ本文や表示領域を変更しないこと |
| `RegistrationModalTest.registerButtonSavesChildAndOuterCancelDiscardsOuterDraft` | 子の保存は結果を親の登録本文へ追加し、親を取り消しても子だけが辞書に残り、アプリ本文へは入らないこと。新規登録された子を確認し個別に後片付けします |
| `RegistrationModalTest.landscapeLongBodyKeepsFooterReachableAndRotationRemovesModal` | 横画面の長い登録本文でもフッターと本文の行が表示され操作できること。縦回転で別欄を作り直すと登録 UI や本文を持ち越さず、通常の入力を開始できること |

`KeyboardVisibilityServiceTest` の「閉じた物理ホストは受動更新では許可されず実入力だけが再開できる」と「同じ入力欄の再開始は閉じた物理ホストを再許可しない」は、サービスの再表示判断を Robolectric で確認します。

### アプリ内設定と辞書設定

`SettingsLayoutTest` の 4 件は `test-editor` から `app/src/androidTest` の `se.haya.skk.SettingsLayoutTest` へ移行済みです。一般設定と長い設定ページの実レイアウトを Espresso で操作します。`DictionarySettingsUiTest` の 2 件は Espresso で操作し、実 SQLite への保存結果まで照合します。

| 基準クラス・メソッド | 検出する回帰 |
| --- | --- |
| `SettingsLayoutTest.romajiAndPunctuationPagesUseNativeRowsWithoutCategorySpinner` | ローマ字と句読点の各ページがネイティブ設定行を持ち、カテゴリスピナーがなく、見出しと固定操作の位置が維持されること |
| `SettingsLayoutTest.longKeyBindingsPageActuallyScrollsWhileChromeAndContentColumnStayFixed` | キー割り当ての長いリストを実際にスクロールでき、内容列の幅と上・下の固定領域が変わらないこと |
| `SettingsLayoutTest.basicPagesUseNativePreferenceRowsAndKeepFixedActions` | Enter、画面キーボード／表示、学習／補完の 3 ページで設定行と説明が見え、固定操作を使えること |
| `SettingsLayoutTest.systemAndToolbarBackPreserveUnsavedSettingsUntilDiscard` | 変更後のシステム Back で保存確認が出て、キャンセルすると編集画面に戻り、ツールバーの Back でも同じ確認が出て、破棄で設定一覧に戻ること |
| `DictionarySettingsUiTest.multirowDragKeepsPreferenceAdapterAndDraftOrderInSync` | 3 行をまたぐ上下の実ドラッグで、設定行、Preference 内の順序、下書きが同じ順序になり、保存前の辞書順は変わらないこと |
| `DictionarySettingsUiTest.dragRotationAccessibleMoveDeleteAndAddKeepDraftContract` | ドラッグ結果は回転で維持され、アクセシビリティの移動操作でも表示に反映されること。削除と追加のダイアログでの取消は下書きに波及せず、削除を確定して保存すると、初めて辞書の順序と件数に反映されること |

| 追加した Espresso 試験 | 検証 |
| --- | --- |
| `CustomizationSettingsUiTest.keyboardOnlyCandidateLabelsSaveDiscardAndReset` | フォーカス移動と Enter で候補ラベルを選び、保存まで永続値を変えず、破棄で保存値を保ち、標準へ戻して保存・再読込できること。通常表示と狭幅の両方で実行します |
| `CustomizationSettingsUiTest.romajiRuleEditValidationCancelSaveAndReset` | 標準規則から `ka → か` を複製し、空の入力を拒否し、取消で編集前の値を維持すること。入力の変更、戻る操作の取消、保存、初期化と初期化の取消を画面と永続値で照合します |
| `SettingsLayoutTest.holdTimeSliderSavesAndReloadsBothEndpoints` | ホールド判定スライダーを 100 ms と 1,000 ms に設定し、保存後に画面を開き直して説明とスライダーの位置を照合します |

### SAF と完全バックアップ

| 基準クラス・メソッド | 検出する回帰 | 担当する層と配置 |
| --- | --- | --- |
| `SafDictionaryE2eTest.replacePersonalThroughSafPublishesToImeAndExportsThenRestoresBackup` の個人辞書・補完 | 実 DocumentsUI で個人辞書を退避・置換し、システム辞書を追加・反映すると新しい入力欄で変換できること。補完表示「に【ほん】」は未受諾なら「二」、右キーで受諾後は「日本」に変換されること | 同名メソッドで実 DocumentsUI、置換・追加の IME 反映、右キーで受諾した補完を維持。未受諾と受諾の分岐は `CompletionSessionTest`、公開世代の切替は `DictionaryManagerTest` でも検証 |
| 同上の学習・登録と削除 | 「二本」を選んだ直後と新規欄で優先し、学習禁止時に「日本」を再選択しても順位・注釈を壊さないこと。物理キーの登録を保存し、候補削除の n は取消、y は非表示指定だけを保存し登録を開かないこと。設定で非表示を解除すると候補を再選択できること | 学習順位・注釈と学習禁止は `CandidateLearningPersistenceServiceTest` へ移行済み。物理登録、候補削除の取消・適用・解除は `SafDictionaryE2eTest.physicalInputRegistersPersonalWordAndRestoresSuppressedSystemCandidate` で維持し、個人辞書に持ち込まない条件は実 SQLite でも検証 |
| 同上の数値・書出しと復元 | 数値の「第12」と再検索の「地域:北区」は未確定範囲を消して確定されること。SAF 出力に取り込んだ見出し、登録語、学習順、注釈、数値テンプレートと外側注釈を残し、展開済みの数値や抑止したシステム候補を個人辞書へ保存しないこと。開始時の個人辞書を戻し再書出ししたバイト列は一致します | 数値確定、未確定範囲と選択、元テンプレート・注釈の書出しは `CandidateLearningPersistenceServiceTest` へ移行済み。実 SAF の書出し、設定画面への復帰、個人辞書復元後のバイト照合は同じ E2E 経路で維持 |
| `SafDictionaryE2eTest.touchCandidatesFillTheViewportAndPagePastTheFirstPredictionBatch` | 実 DocumentsUI で加えた辞書で、完全一致の 9 候補と予測候補を区別し、8 番目のタップで確定できること。予測の最初のページは 9〜15 件で幅を使い、次の 1 操作で取得境界を越えて順位を維持し、前のページは元の境界に戻ること。長い候補は 2 件と 1 件に分かれ、変換空白から送って選択できます | 辞書取り込みと表示・タッチを E2E 維持。SQL の取得規則は下位試験 |
| `CompleteBackupSafE2eTest.completeBackupRoundTripCancelAndMalformedInputKeepAtomicState` | 実 DocumentsUI で保存先と復元ファイルを選択し、変更後の個人候補を元に戻し、辞書の順位・抑止・無効状態も復元すること。ファイル選択取消、復元確認取消、不正な内容を区別して表示し、辞書の revision と候補を保つこと | 確認と状態表示は Espresso に移行済み。実ファイル選択は E2E、復元結果は実 SQLite と照合 |
| `CompleteBackupProviderFailureTest.providerReadErrorCannotPrepareOrApplyRestore` | 別プロセスの実文書プロバイダーが本文の途中で失敗を返す URI を 1 回だけ開き、読取エラーを表示すること。確認・検証済みハンドルを作成せず、一時 DB、辞書の revision、候補と注釈を旧状態に保ちます | エラー表示は Espresso に移行済み。提供元の障害、URI の読取回数、保存先保全は端末統合を維持。このケースの URI は試験から渡し、実ファイル選択は他の SAF ケースで扱います |

以下の試験が基準版の SAF 往復に含まれていた規則や状態を確認します。

| 下位試験 | 検証 |
| --- | --- |
| `CompletionSessionTest` の「未受諾補完は入力先へ渡さずSpaceは元の読みを変換する」と「明示受諾だけが補完全体を入力先compositionへ取り込む」 | 未受諾と明示受諾で入力先へ渡す読みと確定結果が変わること |
| `DictionaryManagerTest` の「補完は公開済み世代だけを使い再公開で新しい見出しへ切り替わる」と「公開済みスナップショットの数値キーを同じ世代で展開する」 | 補完の公開世代切替と、公開世代が一貫した数値検索 |
| `CandidateLearningPersistenceServiceTest` の「二本を確定すると同じ入力欄と辞書再起動後の入力欄で先頭になり書出しに注釈を残す」と「入力先の学習禁止フラグがある場合は確定しても順位と永続辞書を変更しない」 | 学習直後と辞書再接続後の順位、学習禁止中の順位維持、個人辞書のエクスポートに注釈を保持 |
| `CandidateLearningPersistenceServiceTest` の「数値候補を確定しても元の見出しと再検索テンプレートと注釈を書き出す」 | 2 つの数値候補の確定はカーソルが末尾で未確定範囲が空になり、再接続後の出力は元のテンプレート・注釈と一致すること |
| `SQLiteDictionaryAndroidTest.systemCandidateSuppressionAndRestoreLeavePersonalExportUnchanged` | システム候補の抑止・解除を実 SQLite で行い、個人辞書の書出しをバイト単位で保つこと |

SAF 関連の単独検証ではホスト試験 48 件、ローカル API 30 で `saf-dictionary` 3 件と `dictionary` 23 件が通過しました。復旧処理を含む統合版の実行結果は PR の検証記録を参照します。 [検証記録 #22](https://github.com/yhayase/HerissonSKK-Android/pull/22)

#19 では端末ログ上で再開した設定画面を試験が検出できず、復元後のバイト照合に到達しませんでした。画面を検出できなかった原因は未確定です。 [発生時の記録 #19](https://github.com/yhayase/HerissonSKK-Android/issues/19)

### 端末上の候補 View

`CandidateStatusAndroidTest` の 6 件は実 View を計測・操作する端末コンポーネント試験として維持します。`CandidateStatusViewTest` の「全文ページは通常書記素を保ち巨大書記素だけ明示してコードポイント境界で分割する」と「物理ページは実際に収まる最大行まで使い登録見出し分を先に空ける」は、分割規則とページ件数の計算を Robolectric で確認します。

| 基準メソッド | 検出する回帰 |
| --- | --- |
| `物理候補は大文字設定でも実際に収まる最大行数を表示する` | 文字倍率別に見積もったページ件数が実 View の行高から決まる最大行数と一致すること |
| `一MiBの候補と注釈は狭幅大文字でも有界にページ表示する` | 1 MiB の本文・注釈のプレビュー、ページ長、UTF-16、横はみ出しを検証し、次ページへ進めること |
| `巨大な結合書記素は描画を有界にしコードポイント境界で全文を進める` | 単一の極端に長い結合書記素で上限を越えないようコードポイント境界に分割し、分割案内の表示と UTF-16 の妥当性を保ち、次ページへ進めること |
| `横長画面の大きい文字では件数を減らし本文を折り返す` | 横長・大文字時は 1 件に絞り、本文は省略せず複数行へ、注釈は小さい字で 1 行に表示し全高を抑えること |
| `長押しで注釈を開き本文を省略せず全文ボタンを出さない` | 注釈を長押しで開閉でき、本文が省略されず、全文ボタンを出さないこと |
| `巨大本文の最後までスクロールして参照できる` | 巨大本文のリストで最終位置までスクロールし、末尾の文字まで表示できること |

### SQLite とプロセス障害

`dictionary` は基準の 22 件を端末上の統合試験として維持し、`systemCandidateSuppressionAndRestoreLeavePersonalExportUnchanged` を加えて現行は 23 件です。実 SQLite、再接続、失敗後の再公開、別プロセスの終了を観測します。子プロセス終了の同期は Binder の終了通知を利用し、基準のプロセス存在確認に残る固定間隔の再検索は未移行です。辞書形式の規則はコア JVM の `SkkDictionaryCodecTest` でも検証します。端末での EUC-JP／UTF-8 の復号経路は基準の `codecStrictEucJpAndUtf8RoundTrip` を維持します。

| 基準クラス・メソッド | 検出する回帰 |
| --- | --- |
| `SQLiteDictionaryAndroidTest.settingsBatchCommitsTogetherAndRollsBackEarlierOperationsOnConflict` | 設定の一括変更を適用し、後続操作が競合した場合は先行の追加を巻き戻し、個人学習・辞書順・有効状態を保つこと |
| `SQLiteDictionaryAndroidTest.codecStrictEucJpAndUtf8RoundTrip` | EUC-JP を厳密に読み取り BOM なし・末尾改行ありの UTF-8 へ戻し、候補を維持し、不正バイト列を復号エラーにすること |
| `SQLiteDictionaryAndroidTest.repositoryReopenMergeOrderDisableIndexedLookupAndFullSnapshot` | 個人辞書のマージとシステム辞書の順序・無効化が索引検索と全 snapshot で一致し、再接続後も辞書 ID・世代・順位を保つこと |
| `SQLiteDictionaryAndroidTest.versionOneMigrationPreservesCandidatesOrderAndGenerations` | v1 からの移行で候補順・注釈・送り条件、辞書順・有効状態・世代を維持し、新規 DB と同じ版になること |
| `SQLiteDictionaryAndroidTest.realSQLiteFullRollsBackAndReopenKeepsPublishedGeneration` | ページ上限を実測して SQLiteFull を起こし、失敗後も再接続後も旧候補と公開世代を保つこと |
| `SQLiteDictionaryAndroidTest.candidateSuppressionSurvivesReopenAndRestoreDoesNotRecreatePersonalRows` | 抑止状態と世代を再接続でも維持し、指定の解除は元のシステム候補だけを再表示し、個人候補や送り条件を再作成しないこと |
| `SQLiteDictionaryAndroidTest.injectedPublicationFailureIsDistinctAndRollsBack` | 注入した公開失敗を識別でき、エラーに非公開本文を含めず、再接続でも旧個人候補と旧世代を保つこと |
| `SQLiteDictionaryAndroidTest.corruptedFixtureIsPreservedAndNotSilentlyRecreated` | DB 破損を専用エラーとして通知し、非公開本文を漏らさず、元の破損データをバイト単位で維持すること |
| `DictionaryCrashRecoveryTest.別プロセスを行更新後の未完了トランザクションで終了しても旧世代だけが再公開される` | 行更新済み・コミット前の子を実際に終了し、再接続で旧候補・旧世代だけが再公開されること |
| `DictionaryCrashRecoveryTest.完全復元のコミット直前のプロセス終了で全旧状態が残る` | 完全復元のコミット直前に子を終了し、復元前の全データと revision を保つこと |
| `DictionaryCrashRecoveryTest.完全復元のコミット後のプロセス終了で未公開でも全復元状態が残る` | コミット後・公開前に子を終了し、再接続で復元全体と進んだ revision が得られ、旧形式の入力を現行形式で再出力できること |
| `CompleteDictionaryBackupAndroidTest.全件復元は無効辞書と台帳を保持し世代を進め組み込み補完を止める` | 全件復元で無効辞書、削除済みを含む台帳と辞書順を保ち、revision・世代を進め、古い世代での書込と組み込み補完を抑止すること |
| `CompleteDictionaryBackupAndroidTest.無効な保存IDは検索キーに行がなくても組み込みを復活させない` | 無効辞書に検索キーの行がない場合も組み込み候補を検索や書出しで復活させないこと |
| `CompleteDictionaryBackupAndroidTest.全書込操作でrevisionが進み古い確認から復元できない` | 個別の書込で revision が進み、古い確認からの復元を拒んでバイト列を保つこと |
| `CompleteDictionaryBackupAndroidTest.行変更中と公開直前の例外は再接続後も全件を巻き戻す` | 行変更中と公開直前のどちらの失敗でも、再接続後の書出し、revision、補完可否が元に戻ること |
| `CompleteDictionaryBackupAndroidTest.候補同一性重複と入力close失敗では検証済みハンドルを作らない` | 重複または入力ストリームを閉じる際の例外で準備を失敗させ、検証済みハンドルを発行しないこと |
| `CompleteDictionaryBackupAndroidTest.最大世代は復元全体を拒否して既存データを保持する` | 世代を進めるとオーバーフローする復元を全体で拒否し、既存の書出し結果を保つこと |
| `CompleteDictionaryBackupAndroidTest.削除済みソースの孤立抑止をそのまま復元する` | 削除されたソース自体を復活させず、孤立した抑止情報と台帳の版を戻すこと |
| `CompleteDictionaryBackupAndroidTest.検証後のステージング変更を本番書込前に拒否する` | 検証後に変更されたステージングを本番書込前に拒否して既存データを保つこと |
| `CompleteDictionaryBackupAndroidTest.実SQLite容量不足は全置換を再接続後も巻き戻す` | 実 SQLiteFull が置換全体を巻き戻し、再接続した DB から元のバイト列を出力できること |
| `CompleteDictionaryBackupAndroidTest.v2移行は候補抑止台帳と無効順序を再接続後も保持する` | v2 の抑止、辞書順・無効状態、削除済みの台帳を保って移行し、再取込時の世代更新と再接続後の整合を確認すること |
| `CompleteDictionaryBackupAndroidTest.v1移行で作られた世代台帳を完全バックアップに出力する` | v1 の既存候補・世代を維持し、移行で作った世代台帳を完全バックアップへ含めること |

## 機能要件 F01〜F15

| ID | 対応する試験・範囲 | 範囲外・追加判定 |
| --- | --- | --- |
| F01・F02 | 基本エンジン、ローマ字・文字種・未消化状態の JVM 試験、`PhysicalInputTest` の代表キー列 | 実機の配列・対象アプリと表示を受入確認します |
| F03 | 送り、abbrev、接辞と送り条件のコア・複合辞書試験、入力 E2E の代表列 | 実辞書分布と対象アプリで送り・注釈を確認します |
| F04 | 候補往復・一覧選択・注釈・取消のコア試験、入力 E2E、長文・狭幅・倍率の表示試験を扱う | 対象アプリの実入力と実機の読取りは別の判定です |
| F05 | 内部カーソル、途中挿入・削除、読み直しのコア・`EditorSession` 試験と入力 E2E | 対象実機・アプリでの物理キー配送は別の判定です |
| F06 | 再帰登録、本文分離、内側完了、失敗・遅延完了と登録内編集のコア・接続試験、SAF E2E の代表登録 | 複数アプリの接続切断・切替は代表 E2E の外です |
| F07 | SQLite 個人候補、学習順位、削除・抑止・解除、故障時 rollback、SAF E2E の再読込、同署名旧 APK からの独立 fixture 更新を扱う | 独立 fixture は実利用データの更新を保証しません |
| F08 | `DictionarySettingsActivityTest` と repository の追加・更新・削除・有効状態・順序、完全バックアップ E2E | 合成辞書は実辞書の分布と容量を代表しません |
| F09 | `SkkDictionaryCodecTest` の UTF-8／EUC-JP／EUC-JIS-2004・注釈・送り・順序、SAF E2E、別プロセスの実 provider が正常本文後に返す読取障害を扱う | 出力先 close 障害の実 provider 経路と機種別 SAF を確認します。出力 close は単体の障害注入のみです |
| F10 | 保護欄の SKK 迂回、学習禁止欄の変換継続、保存許可の受付時・書込直前検査をコア・接続・入力 E2E で確認 | 実アプリの入力種別・OS 診断経路は単体試験の外です |
| F11 | 通常／動的補完の受諾・取消・未受諾分離、数値八形式のコア・接続・SAF E2E | 実辞書の負荷と対象アプリの挙動は別に評価します |
| F12 | `CustomizationStoreTest`、`CustomizationActivityTest`、キー衝突と AZIK のコア試験、入力設定 E2E、表示境界の端末試験 | 対象実機・物理配列は単体試験の外です |
| F13 | 内部と入力先の任意 Emacs 編集、無効時の引渡し、Unicode と連続編集を `EditorEditPortTest` と入力設定 E2E で確認 | 周辺文字や選択範囲を返さない入力先では編集能力が制限されます |
| F14 | `HardwareKeyMapperTest`、`KeyPressLedgerTest`、入力欄・選択通知の接続試験 | 合成キーは US／JIS 実機配送、AltGr・デッドキー、Bluetooth 接続変更を代替しません |
| F15 | `CandidateStatusViewTest`、`CandidateStatusServiceTest`、入力 E2E と長文・倍率・狭幅の専用表示試験 | 実機での読取り・操作感は自動試験の外です |

## 追加機能

| 要件 | 対応する試験と境界 |
| --- | --- |
| F16 画面 QWERTY | `TouchInputTest`、`TouchKeyboardControllerTest`、候補・登録表示試験。配列、Shift、フリック、候補選択・取消、物理接続時の表示を扱います。実際の押しやすさは自動試験の対象外です |
| F20 ネットワーク辞書 | `NetworkDictionaryDownloaderTest`、`NetworkDictionaryLiveTest`、辞書設定 UI 試験。HTTPS 制約、明示取得・取消、再取得、旧辞書保持と実 URL の経路を分けます。SAF 試験だけを通信の証拠にしません |
| F21 初期 S 辞書 | `InitialDictionaryInstallerTest` と初期設定 UI 試験。取得失敗時の再試行、S／L の選択競合、debug fixture と release の取得経路を区別します |
| F22 アプリ別 Emacs | `AppEmacsEditingStoreTest`、`AppEmacsSettingsActivityTest`、`CustomizationE2eTest`。継承、保存失敗、セッション固定と入力先の切替を扱います |
| F23 IME 切替 | `ImeSwitchServiceTest` と入力 E2E。タッチ・物理の双方を扱います |
| F27 10キー | `TouchReadingTest`、`TenKeyControllerTest`、`TenKeyKeyboardViewTest`、`TenKeySessionTest`、画面キーボード設定試験、SQLite混在読みの試験。`TenKeyInputTest` は公開設定から配列を選び、実IMEのホールド・往復・取消・面切替・変換・英字直接入力・カナ確定を扱います。実機の操作感と振動、任意の入力先での直前かな修正は自動試験の保証外です |
| 設定 UI・候補表示 | 設定 Activity の単体試験、`SettingsLayoutTest`、`CandidateDisplayE2eTest`。狭幅・文字倍率と入力欄の可視性を扱い、利用者の読取り・操作感は別に判断します |

数値変換・日付、回転後の変換状態保持、再変換、端末間同期の優先順位は[ロードマップ](roadmap.md)を参照します。

## 設定要件 S01〜S08

| ID | 対応する試験・範囲 | 範囲外・追加判定 |
| --- | --- | --- |
| S01 | 新しい通常欄のひらがなと保護欄の直接通過は入力 E2E。物理キーボード接続時の文字キー非表示は `KeyboardVisibilityTest`・`KeyboardVisibilityServiceTest`。物理配列設定への案内は設定画面の単体試験 | 案内先と接続・切断時の端末表示を確認します。初回必須の文字キー画面は上表で別に管理します |
| S02 | 標準／変更キー、衝突拒否と初期化、Emacs オン／オフ・入力先編集の設定試験と E2E | OS 配列・対象アプリのショートカット、設定画面のキーボードのみの操作を確認します。アプリ別オン／オフは初回追加要件、アプリ別個別キー割り当ては中優先度です |
| S03 | 標準・CUSTOM・AZIK 規則、保存時検証と復旧、入力設定 E2E | 対象実機で規則の入力と復旧を確認します。規則ファイル入出力はその他の後続、入力試行は初回UI設計で必要性を判断します |
| S04 | 句読点・括弧の選択とセッション固定をコア・画面・E2E で確認 | 全記号・モードの適用範囲を要件の未決部分と照合します。記号別上書きは提案です |
| S05 | `asdfjkl`／`1234567`、固定／AUTO ページのコア・設定試験。`RedesignedCandidateViewTest` は長い候補本文の折返しと無省略、注釈の長押し詳細、指離しで確定しないことを扱います。`CandidateDisplayE2eTest` は代表候補の狭幅・文字倍率での可視性と長押し中の未確定維持を扱います | 実機の操作感は自動試験の外です。一覧開始位置は実装済みです。任意ラベル列の編集は低優先度です |
| S06 | `DictionarySettingsActivityTest`、repository と SAF E2E の追加・マージ／置換・更新・削除・有効化・順序、保存抑止。各ソースの状態表示を単体試験で扱う | 実ファイルと provider 失敗、状態表示とキーボード操作の端末確認が残ります。出典・件数・日時表示と個人辞書消去は提案です |
| S07 | 動的補完の初期値オフと設定切替、通常補完と受諾の分離、数値変換のコア・接続試験 | 設定変更を通した実機の操作感は自動試験の外です。数値のオン／オフ、日付・再変換・ネットワーク設定は確定済み必須ではありません |
| S08 | AtomicFile 設定の検証、世代競合、保存失敗・再読込・初期化、個人辞書と分離した復旧を単体・設定 E2E で確認。一般設定 3 項目にも非同期 commit と失敗表示・再試行を追加 | 一般設定の障害・回転・再試行、キーボードだけの移動・保存・取消を分けて検証します。設定ファイル入出力とカテゴリ初期化は提案です |

一般設定の保存中は対象スイッチを保留表示にし、成功を `commit()` が true を返した後だけ表示します。保存失敗時は変更前のキーの有無と値へ戻し、再試行を示します。個人データ保存をオフにする操作は待機中の書込許可を直ちに失効させ、失敗しても同じプロセス内で自動再許可しません。失敗したオフは画面再作成後もオフ・未保存として表示します。保存不能のままプロセスが終了すると以前保存したオンへ戻る可能性があるため、画面で明示します。永続領域への保存が失敗した後のプロセスを越えるオフ保証はありません。

## 非機能要件 N01〜N12

| ID | 対応する試験・範囲 | 範囲外・追加判定 |
| --- | --- | --- |
| N01・N02 | Android に依存しない `core` JVM 試験、境界・生成操作列、失敗再現と設定別の回帰試験 | 要件ごとの変更時に維持します。件数を網羅率と見なしません |
| N03 | 接続単体と `PhysicalInputTest` の入力 E2E | Xiaomi Pad 8 と優先アプリで Enter、欄変更、選択変更、長押しを受入確認します |
| N04 | SQLiteFull、未コミット子プロセス終了、公開失敗後の旧 snapshot と再読込、入力欄の古い完了拒否、同署名更新の独立 fixture、実 provider 読取障害 | 実利用データの更新と実端末の接続・停止を確認します。電源断試験とは同一視しません |
| N05 | 保護欄迂回、学習禁止、ユーザー保存無効、待機中の方針変更のテスト | 静的なログ経路の確認と、OS・実アプリの入力種別・診断挙動は別の検証です |
| N06 | [合成辞書性能測定](dictionary-performance.md) と [入力接続の性能測定](performance.md) | エミュレーターの測定値を実機の性能値に転用しません |
| N07 | Gradle 定義の minSdk と端末試験 | 更新後の OS・アプリ版・配列・接続と制約を記録します |
| N08 | ICU4J／Unicode 16 の書記素コーパスと Android 代表試験、入力先編集の境界検査 | 対象アプリの限られた周辺文字・選択範囲で制約を確認します |
| N09 | 候補の有界プレビューは `CandidateStatusViewTest`、長い本文の分割・復元は `RedesignedCandidateViewTest`。幅・高さ、狭幅・文字倍率での代表候補の配置は `CandidateDisplayE2eTest` | 巨大本文の実画面スクロール、実機の読取り・フォーカス、読み上げはこれらの試験だけでは保証しません |
| N10 | コア、永続化、接続、表示・設定のモジュール分離と差替え可能な試験 | 構造上の分離だけでは接続の正しさを保証しません |
| N11 | Gradle 定義、JVM・Android・ホスト試験、lint と APK 通知・権限ゲート | 公開候補の commit と成果物を特定して検査します |
| N12 | [配布前確認](distribution.md) の依存通知とバックアップ、SQLite v2 移行・完全復元、API 26／30／35 の同署名更新保持と配布物検査 | 実利用データの更新は独立 fixture 試験で保証しません。本番署名・ライセンス・公開条件は成果物ごとに判断します |

## 重要な検証限界

- 実 SQLite の障害注入は実際の電源断や任意の文書プロバイダーの失敗を保証しません。出力先 close の障害は単体注入で扱います。
- 入力先がカーソル座標や周辺文字を返さない場合、注釈表示と外部編集の能力には制約があります。[入力 UI 設計](input-ui-design.md)と[編集設計](emacs-editing-design.md)を参照します。
- 辞書の適用前プレビューは件数・文字コード等を示します。本文標本は表示せず、自動文字コード判別の意味上の正しさまでは保証しません。
- 辞書読込中の待機操作キューは現行コードで 1,024 件に制限されています。上限を超えた入力を消費したまま保持しない経路があり、「受理した入力を失わない」という[キャッシュ設計の契約](dictionary-storage-cache-design.md)との未解決の差です。1,025 件目を含む回帰試験と実装修正が必要です。キャッシュ容量と外部編集キューの上限とは別です。

未消化ローマ字の境界は `PendingRomajiBoundaryTest`、`RomanizerTest`、`RomanRuleSetTest` が扱います。物理 Enter と画面キーボードの配送・予測は `EditorSessionTest`、`ScreenPredictionIntegrationTest`、`PhysicalInputTest.pendingRomajiBoundariesInMultilineEditor`、`TouchInputTest.pendingNCommitsBeforeSendAction`、`TouchInputTest.pendingRomajiTouchBoundariesInMultilineEditor` が扱います。右下のラベルは `ServiceConfigurationTest`、設定画面は `SettingsLayoutTest` が扱います。
