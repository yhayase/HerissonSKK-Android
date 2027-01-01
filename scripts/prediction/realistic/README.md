# 辞書を併用した日常文の入力測定

既定では同じアプリの内蔵語彙を入れ替え、画面キーボードの拡張予測を比較します。基準の `baseline` は `e7426a70e3bcb1680626de855ef687ab26abc564` の語彙、`current` はコミット済み HEAD の語彙です。両方のコードは HEAD から `git archive` で取り出します。浅いクローンでは基準のコミットも必要です。

## 実行

[併用する辞書の準備](../README.md#併用する辞書の準備)を済ませ、同じシェルでリポジトリーのルートから実行します。Python 3.12 以降、JDK 17、ビルド用 SDK、オフラインで使える Gradle キャッシュ、[固定版 SDK](../../pinned-android-sdk.json) と KVM が必要です。出力先は毎回新しいディレクトリーにします。

```sh
python3 scripts/prediction/realistic/run.py \
  --sdk build/pinned-android-sdk --build-sdk "$HOME/Android/Sdk" \
  --dictionary "$inputs/SKK-JISYO.L" --report build/reports/realistic-01
```

既定では 2 モデル × 2 配列 × 2 打鍵間隔（80、200 ms）× 3 回の計 24 試行です。動作確認だけなら `--gap 80 --repetitions 1` で 4 試行に絞れます。エミュレーターのポートは既定で 5564 です。競合する場合は `--port` で 5554〜5584 の空いている偶数ポートを指定します。AVD とビルドで一時領域を使うため、空きが少ない場合は実行前に十分な容量のディレクトリーを `TMPDIR` に指定します。

`--baseline-model 19e9322dd0bbab3a289d0926c67d55be895399c7` を追加すると、`baseline` に #77 の、`current` にコミット済み HEAD の `ScreenPredictionRanker.kt` と内蔵語彙 `screen-v1.tsv.gz` を組み込みます。両方の APK の残りのコードは HEAD から取得し、同じ測定パッチと辞書を使います。指定するコミットはローカルに必要です。基準の順位付けと語彙を組み込んだ状態で HEAD の呼び出し側や関連クラスが動作することが前提です。`--baseline-model HEAD` で同じモデルを使った反復試験も実行できます。このモードでは `config.json` の `comparison` は `model` になり、各 APK の順位付けと語彙の出典コミットと SHA-256 を記録します。

[共通の測定パッチ](../extended-prediction-measurement.patch)、[日常文のシナリオ](scenario.patch)、[辞書の準備と検証](RealProbe.kt)は作業ツリーから読み、一時コピーだけに適用します。辞書入りの benchmark APK とテストエディターを [固定版の実行スクリプト](../../run-pinned-android-e2e.py)で専用 adb サーバーと使い捨て Android 11 エミュレーターにインストールします。終了時に APK と AVD を破棄します。

## 試行と検査

- モデルごとに各反復の開始時に SKK-JISYO.L、[合成個人辞書 1,000 見出し](../fixtures/personal.skk)、カタカナ確定に相当する履歴 10 語を登録します。新規学習を止め、各反復の前後で個人辞書の優先順位、辞書件数、履歴の内容、SQLite と語彙の SHA-256 を検査します。
- 各試行で IME とエディターを起動し直し、「あ」を入力して語彙の準備完了を確認してから消去します。区間の間では入力欄と文脈を空にし、辞書キャッシュは維持します。全区間で入力結果と操作数を照合します。QWERTY は 133 操作、10 キーは 87 操作です。
- 「コーヒー、のもっか。」の初回（`first`）、直後（`immediate_repeat`）、別の文を挟んだ後（`later_repeat`）を比較できます。さらに短文の再入力、個人辞書の「連絡メモ」への変換、カタカナ確定、通常変換を含みます。

## 出力

全試行の検査に成功すると、条件別の `sessions.tsv` と区間別の `phases.tsv` ができます。`config.json` にコミット、入力や APK のハッシュ、測定条件を記録します。各試行のフォルダーにログ、メモリー情報、個別の `measurement.json` を保存します。

| 列 | 読み方 |
| --- | --- |
| `worker_update_p95_ms`、`worker_updates` | 直接入力の要求から、ワーカーが返した空でない候補に表示内容が変わるまでの時間と回数です。全反復の更新を所要時間の昇順に並べ、件数の 95% を切り上げた順位を使います。更新なしは空欄です。キャッシュによる即時表示と通常変換は除きます。 |
| `worker_attempts`、`worker_cancelled` | 全反復で予測ワーカーが開始した処理数と、そのうちキャンセルされた数です。結果が同じ場合も候補更新は発生しないため、更新件数と併せて読みます。 |
| `worker_cpu_ms_per_key`、`worker_selects` | 試行ごとのワーカー CPU 時間を操作数で割った値と、SELECT 要求回数のそれぞれの中央値です。キャンセル分も含めます。試行全体には区間間の入力欄の消去も含めます。 |
| `vocabulary_load_ms`、`pss_kib` | ウォームアップ時の語彙準備時間と、試行終了直後の IME プロセスの PSS のそれぞれの中央値です。 |

打鍵間隔は設定値です。タッチ操作を合成するため、指の動きの認識、画面の描画完了、起動直後の初回入力の遅延やピークメモリーは測定しません。
