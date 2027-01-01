# 辞書を併用した連語予測の最適化

[今回の結果と採用判断](results.md)

連語を候補に出すと、そのぶん別の語を選ぶ操作が増えることがあります。そこで、拡張予測を使って**文全体を入力する操作数**を [#77](https://github.com/yhayase/HerissonSKK-Android/pull/77) のモデル C と比較します。例文ごとの優先枠は設けません。

## 操作の数え方と限界

- 文ごとに空の編集欄を作り、画面の10キーと QWERTY でそれぞれ先頭から入力します。両方とも実際の `EditorSession`、非同期辞書、SQLite、SKK-JISYO.L を通します。候補を選んだ後の本文と文脈は同じ文の次の操作に引き継ぎます。
- 形態素と辞書に基づいて、モデルに依存しない読み・変換位置・入力単位を作ります。かなの活用語と後続の助動詞をまとめます。変換は送りなしの語全体または辞書で引ける語幹に限定します。残りのかなは直接入力します。未対応の送りあり変換や登録が必要な文は失敗として数えます。
- 先に予測なしで入力します。予測ありの試行では、単位の開始時と各打鍵後に、先頭4候補のうちそれまでの本文を保って今の単位を完成できる最初の候補を選びます。予測なしで記録した単位ごとの手入力操作数から、予測ありの試行でその単位にすでに使った操作数を引き、残りが1操作以下なら候補を選びません。10キーでは、前の単位で候補を選ぶと手入力時と異なるモードで次の単位が始まることがあります。この場合、現在のモードなら切替を省ける候補も見送ることがあります。途中までの部分補完や次の単位をまたぐ補完は使いません。
- 文字入力・モード切替・変換・候補選択・ページ移動などの論理操作を数えます。QWERTY の英数区間は入力単位ごとに切り替え、10キーでは数字面も使います。手順は固定しており、全配列で最少になる保証はありません。候補の探索時間、見落とし、誤操作、物理的な指の移動は含みません。
- 確定後の原文一致と入力状態を検査し、モデル C で成功した文と配列の組を比較対象に固定します。他モデルで新たに失敗した組は C の2倍の操作数を計上し、採用対象から外します。全入力単位を各1操作とした削減上限も出します。実際の候補で到達できる最短経路を示す値ではありません。
- `fresh` はシステム辞書のみ、`seeded` は模擬個人辞書と固定履歴を併用し、いずれも新たな学習を止めます。`learning` は模擬個人辞書から始め、配列・モデルごとに独立した辞書で文をまたいで更新します。未対応入力による途中までの学習も起きるため、主評価は `seeded` に固定します。
- Android と JVM は同じ入力経路で確定本文、候補順・置換長、選択、操作数を照合します。ワーカーの完了を待つため、実際のジェスチャー、画面幅に応じた候補表示数、連打中の非同期処理や描画遅延は別途[端末試験](../realistic/README.md)が必要です。

## 比較と選定

| 記号 | 条件 |
| --- | --- |
| A | 連語対応前の資産と現在の入力経路を使い、直接追記・連語優先を無効にします。 |
| B | C の資産で直接追記・連語優先を無効にします。 |
| C | #77 の設定です。 |
| D | Web 75%、チャット25%で学習した13係数を現在の候補生成に適用する近似です。未確定ローマ字は1文字と見積もり、現在の辞書候補保護と連語優先を維持します。 |

各条件で「モデルの総操作数 ÷ 同じ文での C の総操作数」を求め、Web・チャットと両配列の4条件を等しく平均します。探索時は新しい失敗の件数も加え、値を最小化します。検証時の採用候補は、平均が C を上回る効率で、新しい失敗がなく、各条件の操作増加率が0.25%以下、操作が増えた文の割合が1%以下のものに限ります。これは今回の探索用に設定した許容幅です。例数が100未満の条件では1文の悪化でも許容幅を超えます。

語彙は C の21連語のうち、頻度と長さで連語扱いを外すか語自体を除外します。新しい連語の追加は対象外です。推薦枠数、頻度・連語・補完長の重みも個別に探索します。同時探索では、これらに加え直接追記の有無と共起回数の下限を変えます。TPE とランダム探索に同じ試行数を割り当て、各要因の単独探索も含めた検証結果から設定を一つ選びます。試行の途中打ち切りは使いません。

## 再現手順

リポジトリーのルートで実行します。JDK 17、Android SDK、オフラインビルド用の Gradle・Robolectric API 30 のキャッシュ、Python 3.14、MeCab と UTF-8 IPADIC、patch、GNU tar を使います。測定用の変更は一時コピーにだけ適用します。作業ディレクトリーには原文・履歴・候補が残るため、結果を共有する際は集計値だけを取り出します。

[固定版辞書の準備](../README.md#併用する辞書の準備)のほか、次の資料を各配布条件に従って用意します。青空文庫の文は検証・テストに使いません。

- [KWDLC](https://github.com/ku-nlp/KWDLC/tree/c6ae49d29eca4e1134c6676d682adf5ed6a25f5a) の展開先を `KWDLC` に指定します。バージョン更新や削除の要請があれば配布元の案内に従います。
- [RealPersonaChat](https://github.com/nu-dialogue/real-persona-chat/tree/28d0b6b3865b29cabc26c230a2db37cdf315e937) の `real_persona_chat` ディレクトリーを `RPC` に指定します。
- [livedoor ニュースコーパス](https://www.rondhuit.com/download/ldcc-20140209.tar.gz) を展開せず `LDCC` に指定します。

検証とテストで文書・話者を分けます。`corpus-splits.tsv` は文書 ID の SHA-256 を固定した表です。Web の文末を欠く断片は除外し、チャットは発話末も区切りにします。検証用に選んだ文と完全に一致する文をテスト候補から除き、文書やニュースの分類が偏らないよう順番に抽出します。語彙作成に使われた既存 Web 統計との重複は不明です。

```sh
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 ANDROID_HOME="$HOME/Android/Sdk"
R=scripts/prediction/optimize
O="$PWD/build/optimize"
D="$inputs/SKK-JISYO.L"
mkdir -p "$O/tmp"
export TMPDIR="$O/tmp"
python3 -m venv "$O/env"
. "$O/env/bin/activate"
python -m pip install -r "$R/requirements.txt"
python -m unittest scripts.prediction.optimize.corpus_test scripts.prediction.optimize.search_test scripts.prediction.optimize.analysis_test
git show e62b93483fd8e72a9d31b3eee7a092f55cd7df9a:core/src/main/resources/se/haya/skk/core/prediction/screen-v1.tsv.gz > "$O/prior.gz"
python -m scripts.prediction.optimize.corpus --kwdlc "$KWDLC" --chat "$RPC" \
  --livedoor "$LDCC" --dictionary "$D" --output "$O"
python -m scripts.prediction.optimize.android_sample --tune "$O/tune.tsv" --output "$O/parity.tsv"
"$R/replay.sh" "$O/parity.tsv" "$D" "$O/jvm" seeded
python "$R/android_replay.py" --input "$O/parity.tsv" --dictionary "$D" \
  --sdk build/pinned-android-sdk --build-sdk "$ANDROID_HOME" --scenario seeded \
  --report "$O/android" --jvm "$O/jvm"
```

[固定版 SDK](../../pinned-android-sdk.json) と KVM が必要です。照合で差がある場合は探索に進みません。出力先は試行ごとに新しくします。

```sh
python "$R/search.py" "$O/tune.tsv" "$D" "$O/tune" --mode seeded \
  --prior-asset "$O/prior.gz" --trials 12 --independent-trials 4
set --
if test -f "$O/tune/selection.properties"; then
  set -- --candidate "$O/tune/selection.properties"
fi
python "$R/search.py" "$O/test.tsv" "$D" "$O/test" --mode seeded \
  --phase test --prior-asset "$O/prior.gz" "$@"
python "$R/analysis.py" "$O/tune" --test "$O/test" > "$O/aggregate.json"
```

`report.json` に入力のハッシュ、操作数、失敗、各試行の設定を記録します。新しい計測では、模擬個人辞書と Gradle 初期化スクリプトのハッシュも `inputs` に記録します。`replay_source` には、測定用パッチを当てる前の作業ツリーにある `app/src` と `core/src` の通常ファイルと、関連する Gradle 設定・ラッパーを、相対パスと内容に基づく一つのハッシュとして記録します。取得できる場合は Git の HEAD も記録します。選定可能な試行がなければ C を維持し、テストでは A〜D だけを比較します。テスト結果を見てパラメータを選び直すことはしません。

集計では Web 文書・対話を領域内で復元抽出し、両配列とモデル間の対応を保って1万回のブートストラップで95%区間を求めます。対話間での話者の重なりは考慮していません。片方でも文書・対話が2件未満なら区間は出しません。検証側の区間は同じデータで設定を選んだ後の参考値です。

通常語への影響の目安として、C の連語で終わる入力単位を含まない文に絞った悪化数も数えます。これは同じ入力状態で通常候補が何位下がったかを測る指標とは異なります。

## 追加の比較

初期状態と学習を伴う状態の差を調べるには、同じ検証文で固定した設定だけを再生します。主評価の採否は変えません。

```sh
for mode in fresh learning; do
  python "$R/search.py" "$O/tune.tsv" "$D" "$O/extra-$mode" \
    --mode "$mode" --prior-asset "$O/prior.gz" --fixed-only
done
```

許容幅を超えた案のうち、検証での平均操作数が最小だった案も、採用対象と区別して別のディレクトリーで比較できます。今回の対象は `ranking_001` です。設定を選び直さず、同じテストで再生した A〜D の結果が主評価と一致することを確認します。

```sh
python "$R/search.py" "$O/test.tsv" "$D" "$O/diagnostic" --phase test \
  --mode seeded --prior-asset "$O/prior.gz" --candidate "$O/tune/ranking_001.properties"
for model in A B C D; do
  cmp "$O/test/$model.tsv" "$O/diagnostic/$model.tsv"
done
```

`diagnostic/report.json` の `entries.selected_candidate` にその案の操作数が出ます。この参考比較を主評価の `analysis.py --test` に渡すと、検証時の選定結果と異なるためエラーになります。

参考比較だけの区間と連語を含まない文への影響は、同じ集計関数で確認します。

```sh
python - "$O" <<'PY'
from pathlib import Path
import sys
from scripts.prediction.optimize import analysis

root = Path(sys.argv[1])
directory = root / "diagnostic"
report = analysis.load_report(directory, "test")
analysis.checked_input(report, "candidate", root / "tune/ranking_001.properties")
print(analysis.summarize(directory, report, None, analysis.search.C_ASSET)["models"]["selected_candidate"])
PY
```
