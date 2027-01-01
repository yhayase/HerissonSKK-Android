# 辞書を併用した連語予測の最適化

[今回の結果と採用判断](results.md)

連語を候補に出すと、そのぶん別の語を選ぶ操作が増えることがあります。そこで、拡張予測を使って**文全体を入力する操作数**を [#77](https://github.com/yhayase/HerissonSKK-Android/pull/77) のモデル C と比較します。例文ごとの優先枠は設けません。

## 操作の数え方と限界

- 文ごとに空の編集欄を作り、画面の10キーと QWERTY でそれぞれ先頭から入力します。両方とも実際の `EditorSession`、非同期辞書、SQLite、SKK-JISYO.L を通します。候補を選んだ後の本文と文脈は同じ文の次の操作に引き継ぎます。
- 形態素と辞書に基づいて、モデルに依存しない読み・変換位置・入力単位を作ります。かなの活用語と後続の助動詞をまとめます。変換は送りなしの語全体または辞書で引ける語幹に限定します。残りのかなは直接入力します。未対応の送りあり変換や登録が必要な文は失敗として数えます。
- 先に予測なしで入力します。予測ありの試行では、単位の開始時と各打鍵後に、先頭4候補のうちそれまでの本文を保って今の単位を完成できる最初の候補を選びます。予測なしで記録した単位ごとの手入力操作数から、予測ありの試行でその単位にすでに使った操作数を引き、残りが1操作以下なら候補を選びません。10キーでは、前の単位で候補を選ぶと手入力時と異なるモードで次の単位が始まることがあります。この場合、現在のモードなら切替を省ける候補も見送ることがあります。途中までの部分補完や次の単位をまたぐ補完は使いません。
- 文字入力・モード切替・変換・候補選択・ページ移動などの論理操作を数えます。QWERTY の英数区間は入力単位ごとに切り替え、10キーでは数字面も使います。手順は固定しており、全配列で最少になる保証はありません。候補の探索時間、見落とし、誤操作、物理的な指の移動は含みません。
- 確定後の原文一致と入力状態を検査し、モデル C で成功した文と配列の組を比較対象に固定します。他モデルで新たに失敗した組は C の2倍の操作数を計上し、そのモデルを採用対象から外します。同じ文と配列の組で、全入力単位を各1操作で確定できると仮定した理論上の削減上限も出します。上限は「予測なしの総操作数 − 入力単位数」を予測なしの総操作数で割った値です。実際に表示される候補や操作の順序はこの仮定に含みません。
- `fresh` はシステム辞書のみ、`seeded` は模擬個人辞書と固定履歴を併用し、いずれも新たな学習を止めます。`learning` は模擬個人辞書から始め、配列・モデルごとに独立した辞書で文をまたいで更新します。未対応入力による途中までの学習も起きるため、主評価は `seeded` に固定します。
- Android と JVM は同じ入力経路で確定本文、候補順・置換長、選択、操作数を照合します。ワーカーの完了を待つため、実際のジェスチャー、画面幅に応じた候補表示数、連打中の非同期処理や描画遅延は別途[端末試験](../realistic/README.md)が必要です。

## 比較と選定

| 記号 | 条件 |
| --- | --- |
| A | 連語対応前の資産と現在の入力経路を使い、直接追記・連語優先を無効にします。 |
| B | C の資産で直接追記・連語優先を無効にします。 |
| C | #77 の設定です。 |
| D | Web 75%、チャット25%で学習した13係数を現在の候補生成に適用する近似です。未確定ローマ字は1文字と見積もり、現在の辞書候補保護と連語優先を維持します。 |

主指標は、各条件で「モデルの総操作数 ÷ 同じ文での C の総操作数」を求め、Web・チャットと10キー・QWERTY の4条件を等しく平均した値です。探索はこの値を最小化します。検証では、C より主指標が小さく、新しい再生失敗がなく、通常の入力単位全体で操作数が増えない試行のうち、主指標が最小の試行を選びます。文ごとの悪化件数や配列・領域ごとの操作数の増減は参考値として記録します。

### 通常の入力単位への影響

モデル C の21連語のいずれかで表記が終わる入力単位を除いたものを、通常の入力単位とします。両モデルで再生に成功した文の入力単位を、文書・文・配列・単位の位置で対応させます。先頭4候補から確定した回数と、C で選べた予測が失われた件数、新たに予測を選べた件数、両方で選べた件数を数えます。両方で手入力した単位も含め、実際に使った操作数の差を全条件で合計します。通常の入力単位で生じた追加操作は、同じ範囲内で短縮できた操作で相殺できます。

各単位はモデルごとに直前までの入力状態を引き継ぐため、同じ候補表示状態での順位変動とは別の指標です。新たに失敗した文は失敗件数に含め、その文の通常の入力単位は対応なしの件数に計上します。

### 探索と最終評価

SKK-JISYO.L、模擬個人辞書、固定履歴を使う `seeded` で、従来の検証用各200文を再生します。シード77で Optuna TPE とランダム探索を各24試行、語彙・連語の優先枠・順位の単独 TPE 探索を各8試行行います。A〜D の固定比較に加え、連語扱いの解除、語彙からの除外、直接追記の無効化、連語優先の無効化、連語の順位加点の5条件も測ります。

語彙の探索は C の21連語を対象に、頻度や長さで連語扱いを外すか語自体を除外します。優先枠の数、頻度・連語・補完長の重みを変え、同時探索では直接追記の有無と共起回数の下限も変えます。TPE の初期試行は各5回で、途中打ち切りは使いません。計算時間の上限目安は24時間です。

設定を固定してから、独立テストを Web・チャット各400文で一度行います。主指標の改善を対応ありブートストラップ95%区間で確認し、通常の入力単位全体の操作数増加と新たな再生失敗がないことを確認します。テスト後の再調整は行いません。

応答への影響は、辞書と履歴を用いた固定版 Android 11 エミュレーターの[端末試験](../realistic/README.md)で、両配列・打鍵間隔80 msと200 msを各3回測ります。各条件における C からの増加を、候補更新 p95 で10 ms以内、検索 CPU 中央値で2.2 ms/操作以内、試行後 PSS 中央値で6 MiB以内とします。許容幅は過去の C の試行で観測した同一条件内の振れ幅に基づきます。候補の更新数、キャンセル数、原文と操作の一致も確認します。採用時は評価用パッチを外したアプリでも一致を確認します。

順位付けだけを変えた案の端末試験では、`selection.properties` の選定設定を実装し、その動作を照合済みのコミットを HEAD にした別の作業ツリーから実行します。評価時のコミットと順位付けのソースは[結果](results.md)に記録します。固定した探索用の作業ツリーを出て、候補の作業ツリーのルートから [端末試験のコマンド](../realistic/README.md#実行)に `--baseline-ranker 19e9322dd0bbab3a289d0926c67d55be895399c7` を追加します。この引数で比較対象の C の順位付けを指定し、候補の設定はコミット済み HEAD のソースから取り込みます。

両方の APK で候補の HEAD の同じ内蔵語彙を使います。順位付けを変えた場合は、`config.json` の両モデルの `ranker_sha256` が異なり、それぞれ意図したソースの SHA-256 と一致することを確認します。語彙や順位付け以外のソースにも変更がある案では、この方法で測れるのはその構成で順位付けを入れ替えたときの影響に限られます。

## コーパス

[固定版辞書の準備](../README.md#併用する辞書の準備)のほか、次の資料を各配布条件に従って用意します。青空文庫の文は検証・テストに使いません。

- [KWDLC](https://github.com/ku-nlp/KWDLC/tree/c6ae49d29eca4e1134c6676d682adf5ed6a25f5a) の展開先を `KWDLC` に指定します。自然言語処理の研究目的で公開された資料です。バージョン更新や削除の要請があれば配布元の案内に従います。
- [RealPersonaChat](https://github.com/nu-dialogue/real-persona-chat/tree/28d0b6b3865b29cabc26c230a2db37cdf315e937) の `real_persona_chat` ディレクトリーを `RPC` に指定します。配布条件は CC BY-SA 4.0 です。
- [livedoor ニュースコーパス](https://www.rondhuit.com/download/ldcc-20140209.tar.gz) を展開せず `LDCC` に指定します。記事には CC BY-ND 2.1 JP が適用され、分類ごとのクレジットは同梱の `LICENSE.txt` にあります。

`corpus-splits.tsv` は従来の文書 ID の SHA-256 を固定した表です。Web の文末を欠く断片は除外し、チャットは発話末も区切りにします。最終評価用の `corpus-holdout.tsv` には、livedoor の記事と RealPersonaChat の対話から、文書 ID の SHA-256、文の位置、本文の SHA-256 を固定しています。各文書・対話から1文を使用します。従来の検証・旧テストの文書と話者を除外し、NFKC 正規化と前後の空白除去をした文面も、従来の文書と新しい分割内で重複しないことを確認します。

この独立性は今回の最適化の分割に対するものです。過去の #67 の `domains/expanded` では、新しいチャット側の187話者のうち153話者が使われており、新しい400対話のすべてにその話者が少なくとも1人含まれます。語彙作成に使われた既存 Web 統計との重複は不明です。

## 再現手順

JDK 17、Android SDK、オフラインビルド用の Gradle・Robolectric API 30 のキャッシュ、Python 3.14、MeCab と UTF-8 IPADIC、patch、GNU tar、[固定版 SDK](../../pinned-android-sdk.json) と KVM を使います。辞書とコーパスの変数は絶対パスで指定します。

リポジトリーのルートで実験用のコミットを別の作業ツリーに展開します。この版の測定コードと C の実装・資産を一緒に使い、測定用パッチは一時コピーに適用します。作業領域は `umask 077` で作ります。測定と集計は一つのサブシェルで実行し、コマンドが失敗した時点で止めます。

Android と JVM の照合が一致したら、検証を実行します。選定可能な試行があれば `selection.properties` が作成されます。その設定を最終評価に渡します。選定可能な試行がなければ C を維持し、最終評価では A〜D を比較します。最初のコーパス生成でできる `test.tsv` は旧テスト用です。最終評価には `--holdout` で生成する `holdout.tsv` を使います。

```sh
(
  set -e
  umask 077
  export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 ANDROID_HOME="$HOME/Android/Sdk"
  SDK="${PINNED_ANDROID_SDK:-$PWD/build/pinned-android-sdk}"
  D="$inputs/SKK-JISYO.L"
  W=$(mktemp -d)
  printf '%s\n' "$W"
  git worktree add --detach "$W/source" 5532f2241265df14cdac33a5f8da717695363526
  cd "$W/source"
  R=scripts/prediction/optimize
  O="$W/run"
  mkdir -p "$O/tmp"
  export TMPDIR="$O/tmp"
  python3 -m venv "$O/env"
  . "$O/env/bin/activate"
  python -m pip install -r "$R/requirements.txt"
  python -m unittest scripts.prediction.optimize.corpus_test scripts.prediction.optimize.ordinary_test \
    scripts.prediction.optimize.search_test scripts.prediction.optimize.analysis_test
  git show e62b93483fd8e72a9d31b3eee7a092f55cd7df9a:core/src/main/resources/se/haya/skk/core/prediction/screen-v1.tsv.gz > "$O/prior.gz"
  python -m scripts.prediction.optimize.corpus --kwdlc "$KWDLC" --chat "$RPC" \
    --livedoor "$LDCC" --dictionary "$D" --output "$O"
  python -m scripts.prediction.optimize.android_sample --tune "$O/tune.tsv" --output "$O/parity.tsv"
  "$R/replay.sh" "$O/parity.tsv" "$D" "$O/jvm" seeded
  python "$R/android_replay.py" --input "$O/parity.tsv" --dictionary "$D" \
    --sdk "$SDK" --build-sdk "$ANDROID_HOME" --scenario seeded \
    --report "$O/android" --jvm "$O/jvm"

  python "$R/search.py" "$O/tune.tsv" "$D" "$O/tune" --mode seeded \
    --prior-asset "$O/prior.gz" --seed 77 --trials 24 --independent-trials 8
  python -m scripts.prediction.optimize.corpus --holdout --kwdlc "$KWDLC" --chat "$RPC" \
    --livedoor "$LDCC" --dictionary "$D" --output "$O"
  set --
  if test -f "$O/tune/selection.properties"; then
    set -- --candidate "$O/tune/selection.properties"
  fi
  python "$R/search.py" "$O/holdout.tsv" "$D" "$O/test" --mode seeded \
    --phase test --prior-asset "$O/prior.gz" "$@"
  python "$R/analysis.py" "$O/tune" --test "$O/test" > "$O/aggregate.json"
)
```

`report.json` には入力のハッシュ、操作数、失敗、各試行の設定が入ります。`replay_source` には、測定用パッチの適用前のアプリ・コアのソースと関連する Gradle 設定・ラッパーのハッシュ、および取得できる場合は Git の HEAD が入ります。集計時には検証と最終評価に使ったソース、共通の入力、選定した設定の一致を確認します。

ブートストラップでは、領域内で Web 文書・対話を復元抽出し、配列とモデルの対応を保って1万回の抽出を行います。95%区間は文書・対話が各領域に2件以上ある場合に算出します。異なる対話での話者の重なりは考慮していません。検証側の区間は同じデータで設定を選んだ後の参考値です。

作業領域には原文・履歴・候補や文ごとの記録が残ります。共有する数値は文や対話を特定できる情報を除いた集計値に絞ります。必要な集計値を取り出したら、最初に表示された作業領域にある実験用の作業ツリーを `git worktree remove` で登録から外し、作業領域を削除します。
