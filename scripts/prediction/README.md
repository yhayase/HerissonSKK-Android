# 画面予測の測定

固定 SDK と KVM を使い、コミット済み HEAD のコピーに測定用パッチを適用して実行します。作業ツリーの未コミット変更は含まれません。測定パッチは作業ツリーから読み込み、その SHA-256 を記録します。Gradle はオフラインで実行するため、依存関係を事前にキャッシュしてください。専用 adb サーバーと使い捨て AVD を起動し、終了時に破棄します。出力先は存在しないディレクトリを指定します。

```sh
python3 scripts/prediction/run_measurement.py \
  --sdk /path/to/pinned-android-sdk --build-sdk /path/to/build-sdk --report /tmp/skk-measure-01 \
  qwerty-extended-cold-80
```

試行名は `qwerty` または `ten`、`traditional` または `extended`、`cold` または `warm`、打鍵間隔 `80` または `200` をハイフンで連結します。既定のエミュレーターポートは 5556 です。競合時は `--port` で空きの偶数ポートを指定します。出力にはコミット、パッチと APK の SHA-256、集計、エミュレーター環境の記録が含まれます。各試行は別プロセスで実行してください。

毎回初期化された AVD を使い、外部辞書は追加せず、学習を明示的に抑止します。両レイアウトで同じ合成かな 38 文字を入力します。QWERTY はローマ字 75 打鍵、ten はかな 38 打鍵です。warm 試行は事前に 1 文字を入力して消去し、処理の完了と extended の語彙準備を確認してから測定します。cold の extended は語彙が未準備であることを確認します。入力は `onTouchCommand` から合成するため、実際のタッチ認識や表示までの遅延は測定しません。

集計はウォームアップ、打鍵区間、終了後の排出区間を分けます。WORK と VOCAB の回数と CPU 時間は開始時刻で区間に割り当て、END をまたいで完了した処理も開始区間に全量を計上します。CANDIDATES はイベント時刻で区間に割り当てます。メインスレッドとプロセスの CPU 時間は各区間の実際の差分です。ワーカーと語彙の CPU 時間は重複するため足し合わせません。SQL は SELECT 要求の回数であり、ディスク I/O の回数ではありません。辞書呼び出しとリポジトリー読み取りには、複数の読みをまとめて空判定する前処理も含めます。辞書呼び出し数には遅延読込後の再試行も含めます。CPU 時間や打鍵間隔は実行環境に依存します。候補本文や入力本文は集計しません。

Robolectric API 30 の native SQLite を使う SQL 測定は次のコマンドで実行できます。合成辞書の読み数と読みあたり候補数の 7 組に、履歴あり・なしの 2 条件を組み合わせ、各条件で cold と warm を測定します。cold の SELECT 数は固定値として扱いません。50 個の分岐が全て空の直接入力についても、空判定と SELECT 要求数の上限、従来の分岐ごとの検索結果との一致を検証します。結果 XML は `app/build/test-results/testDebugUnitTest/` に出力され、各条件の `PREDICTION_SQL` 行に辞書呼び出し数、リポジトリー読み取り数、SELECT 要求数などが記録されます。

```sh
./gradlew :app:testDebugUnitTest -Probolectric.enabledSdks=30 --tests 'se.haya.skk.dictionary.PredictionSqlMeasurementTest'
```
