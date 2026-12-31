# 実機の性能測定

拡張予測の変更を評価するときは、[モデルの再生成と測定](../scripts/prediction/README.md)で、同じ入力に対する候補順位と辞書併用時の候補更新時間を比較できます。[日常カタカナ語の評価](katakana-prediction-validation.md)では、エミュレーターで測った時間と Pixel 7 での使用感を分けて記録しています。

## 測定用ビルド

`benchmark` は release の設定を継承し、デバッグ不可とした測定用 IME です。開発用の署名鍵を使い、別パッケージ `se.haya.skk.benchmark` と表示名「SKK（性能測定用）」でインストールします。日常の開発版 `se.haya.skk` は置き換えません。入力エンジンは `BasicSkkEngine` と SQLite の辞書管理器を使います。この起動・打鍵シナリオだけでは大辞書の検索性能を分離できないため、[辞書性能測定](dictionary-performance.md) も用います。

```sh
./gradlew :app:assembleBenchmark :test-editor:assembleDebug :test-editor:assembleDebugAndroidTest
python3 scripts/measure-device.py --serial <端末シリアル>
```

スクリプトは初回起動と起動済みをそれぞれ 30 回、準備入力後の打鍵を 1,000 回測定します。原因切り分けには `--startup-samples` を 1〜30、`--input-samples` を 1〜1,000 で指定して短いスモーク試験にできます。省略時は通常の 30／1,000 回です。instrumentation を直接起動する場合は同じ上限で `startup_samples` と `input_samples` を渡せます。

測定中は端末をロックせず、他の入力操作を行わないでください。スクリプトは指定端末に測定用 APK を導入し、測定用 IME を一時的に選択します。終了時は入力確認アプリを停止し、以前の IME 選択と測定用 IME の有効状態を戻します。試験は測定前にシステムと測定用 IME の画面キーボード表示を有効にし、終了時に両方の設定を元に戻します。端末切断やスクリプトの強制終了では復旧処理を完了できない場合があります。その場合は端末の入力方法選択から元の IME に戻します。APK は端末に残ります。

USB インストールが拒否される場合は、次の 3 ファイルを端末のファイルアプリから導入し、`--skip-install` を付けます。手動導入の場合も端末上の APK とローカル APK の SHA-256 が一致することを確認してから測定します。

- `app/build/outputs/apk/benchmark/app-benchmark.apk`
- `test-editor/build/outputs/apk/debug/test-editor-debug.apk`
- `test-editor/build/outputs/apk/androidTest/debug/test-editor-debug-androidTest.apk`

## 測る値と限界

| 指標 | 条件・測定境界 |
| --- | --- |
| 初回起動 30 回 | 別の有効な IME に切り替えてから測定用 IME を停止し、プロセス不在を確認します。IME の再選択要求から、入力確認 Activity を起動して画面キーボードの表示を要求し、測定用 IME の窓で操作可能なかなモードキーをアクセシビリティで観測するまでを測ります |
| 起動済み 30 回 | IME プロセスが存在することを確認し、入力確認 Activity の起動要求から同じ表示の観測までを測ります |
| 打鍵 1,000 回 | 20 回の準備入力後、検索欄へ合成キーを注入し、合成した期待文字列を描画する `OnDraw` までを測ります |
| メモリ | 連続入力後と入力確認 Activity を閉じた後に、測定用 IME の `dumpsys meminfo` を取得します |

初回起動時間には IME の再選択要求も含まれます。Android は選択中の IME を強制停止すると別の IME に切り替えるため、先に待避します。`ime set` の終了だけでは以前の IME の切断完了を示さないため、待避先について InputMethodManager の選択、サービス接続、bind 完了を確認してから測定用 IME を停止します。停止後の測定用 IME 再選択から計時するため、測定用プロセスの起動時間は除外しません。両方の起動時間には入力確認 Activity の起動、ウィンドウと入力欄の準備待ち、アクセシビリティ観測の時間が含まれます。打鍵時間にはテストのキー注入と Android の配送時間が含まれます。`OnDraw` は描画処理の呼び出しであり、画面への提示完了時刻ではありません。また、物理 Bluetooth キーボードの通信遅延は含みません。現段階の値は比較用の代理指標とし、検証計画にある「IME の入力開始要求／キー受信から表示反映」の測定完了とは扱いません。正確な境界の計測と性能目標の固定は残っています。

接続完了の判定には `dumpsys input_method` の `mCurMethodId`、`mCurId`、`mHaveConnection`、`mBoundToMethod`、`mCurMethod` を使います。これは公開 API ではなく OS 版やメーカー実装で出力形式が変わる可能性があります。対応しない形式では10秒以内に診断値を付けて測定前に失敗し、待機時間を起動時間へ混ぜたり、失敗した標本を再試行したりしません。

入力欄は単一行で、合成文字が順に蓄積する条件です。デバッグ版の入力確認アプリと instrumentation の負荷も測定に含まれます。辞書導入前後・大辞書検索の測定は [辞書性能測定](dictionary-performance.md) と分担します。初回の両端末での代表測定と操作感の評価は [検証計画](validation-plan.md) に従います。

結果は `test-editor/build/reports/performance/<UTC日時>/` に保存します。`metadata.json` に端末情報、ソースコミットと未コミット変更の有無、APK の SHA-256、測定境界を記録します。`instrumentation.txt` に全サンプル、p50／p95／最大値、メモリ情報を記録します。入力先に既存の本文を用いず、合成文字だけで測定します。

## 予測履歴の保存測定

2026-12-26 に Core i7-13700K、JDK 17、Robolectric API 30 の native SQLite で合成データを測定しました。比較前は本体 `0fe5915` と測定コード `49f52f7`、比較後は今回の変更です。端末間の同期機能は無効です。各条件で準備 15 回の後に 50 回測定しました。実機の入力遅延を示す値ではありません。

```sh
SKK_MEASURE_HISTORY_WRITES=1 ./gradlew :app:testDebugUnitTest --rerun -Probolectric.enabledSdks=30 --tests 'se.haya.skk.dictionary.PredictionHistoryTest' --tests 'se.haya.skk.dictionary.PredictionHistoryWriteMeasurementTest'
```

JDK 17 を選択して実行します。CI 用の Robolectric jar ディレクトリを用意した場合は、`SKK_CI_ROBOLECTRIC_DIR` にそのパスを指定できます。結果は `app/build/test-results/testDebugUnitTest/TEST-se.haya.skk.dictionary.PredictionHistoryWriteMeasurementTest.xml` の `HISTORY_WRITE` 行に出力されます。

文脈ありは単語・直前語・末尾 1〜3 文字の計 5 行を対象とする条件です。結果をミリ秒で示します。各セルは比較前 → 比較後の中央値 / p95 です。満杯は 16,384 行、同順位は全行の sequence が同じ条件です。挿入時の削除件数は満杯で 5 件、それ以外は 0 件です。

| 行数・条件 | 操作 | 保存 | ロック待ち |
| --- | --- | --- | --- |
| 2,000 | 更新 | 0.869 / 0.906 → 0.195 / 0.329 | 0.869 / 1.016 → 0.188 / 0.284 |
| 2,000 | 挿入 | 0.784 / 0.838 → 0.164 / 0.518 | 0.762 / 0.914 → 0.253 / 0.528 |
| 16,000 | 更新 | 4.807 / 4.840 → 0.103 / 0.124 | 4.801 / 4.930 → 0.103 / 0.137 |
| 16,000 | 挿入 | 4.808 / 4.875 → 0.113 / 0.128 | 4.785 / 4.899 → 0.118 / 0.146 |
| 満杯 | 更新 | 4.929 / 6.240 → 0.094 / 0.109 | 4.901 / 5.374 → 0.094 / 0.105 |
| 満杯 | 挿入 | 4.978 / 5.069 → 0.172 / 0.202 | 5.056 / 6.360 → 0.177 / 0.211 |
| 満杯・同順位 | 更新 | 6.512 / 6.591 → 0.092 / 0.229 | 6.531 / 6.948 → 0.087 / 0.144 |
| 満杯・同順位 | 挿入 | 6.573 / 6.682 → 4.673 / 4.731 | 6.624 / 6.700 → 4.658 / 4.777 |

文脈なしでも保存中央値は 2,000 行で 0.786〜1.010 から 0.141〜0.188、16,000 行で 4.783〜4.838 から 0.086〜0.104、満杯で 4.907〜4.916 から 0.091〜0.129、満杯・同順位で 6.566〜6.599 から 0.055〜4.203 ミリ秒になりました。同順位の満杯挿入は比較後も他の条件より長くかかります。

保存は競合のない `recordPredictionHistory` 呼び出し全体を測ります。ロック待ちは保存中に検索スレッドがリポジトリーのロックで待機したことを確認し、保存の再開から検索側のロック取得までを測ります。スレッドのスケジューリングを含み、検索処理や画面描画は含みません。データの準備と復元も計測区間外です。
