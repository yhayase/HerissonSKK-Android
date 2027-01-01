# 辞書を併用した連語予測の最適化

[今回の結果と採用判断](results.md)

連語を候補に出すと、そのぶん別の語を選ぶ操作が増えることがあります。そこで、拡張予測を使って**文全体を入力する操作数**を [#77](https://github.com/yhayase/HerissonSKK-Android/pull/77) のモデル C と比較します。例文ごとの優先枠は設けません。

## 操作の数え方と限界

- 文ごとに空の編集欄を作り、画面の10キーと QWERTY でそれぞれ先頭から入力します。両方とも実際の `EditorSession`、非同期辞書、SQLite、SKK-JISYO.L を通します。候補を選んだ後の本文と文脈は同じ文の次の操作に引き継ぎます。
- 形態素と辞書に基づいて、モデルに依存しない読み・変換位置・入力単位を作ります。かなの活用語と後続の助動詞をまとめます。変換は送りなしの語全体または辞書で引ける語幹に限定します。残りのかなは直接入力します。未対応の送りあり変換や登録が必要な文は失敗として数えます。
- 先に予測なしで入力します。予測ありの試行では、単位の開始時と各打鍵後に、先頭4候補のうちそれまでの本文を保って今の単位を完成できる最初の候補を選びます。予測なしで記録した単位ごとの手入力操作数から、予測ありの試行でその単位にすでに使った操作数を引き、残りが1操作以下なら候補を選びません。10キーでは、前の単位で候補を選ぶと手入力時と異なるモードで次の単位が始まることがあります。この場合、現在のモードなら切替を省ける候補も見送ることがあります。途中までの部分補完や次の単位をまたぐ補完は使いません。
- 文字入力・モード切替・変換・候補選択・ページ移動などの論理操作を数えます。QWERTY の英数区間は入力単位ごとに切り替え、10キーでは数字面も使います。手順は固定しており、全配列で最少になる保証はありません。候補の探索時間、見落とし、誤操作、物理的な指の移動は含みません。
- 確定後の原文一致と入力状態を検査し、モデル C で成功した文と配列の組を比較対象に固定します。他モデルで新たに失敗した組は C の2倍の操作数を計上し、その試行を候補の選定から外します。同じ文と配列の組で、全入力単位を各1操作で確定できると仮定した理論上の削減上限も出します。上限は「予測なしの総操作数 − 入力単位数」を予測なしの総操作数で割った値です。実際に表示される候補や操作の順序はこの仮定に含みません。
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

モデル C の21連語と固定した候補集合の和集合を使い、表記がそのいずれかで終わる入力単位を除いたものを通常の入力単位とします。どの試行でも同じ範囲を使います。両モデルで再生に成功した文の入力単位を、文書・文・配列・単位の位置で対応させます。先頭4候補から確定した回数と、C で選べた予測が失われた件数、新たに予測を選べた件数、両方で選べた件数を数えます。両方で手入力した単位も含め、実際に使った操作数の差を全条件で合計します。通常の入力単位で生じた追加操作は、同じ範囲内で短縮できた操作で相殺できます。

各単位はモデルごとに直前までの入力状態を引き継ぐため、同じ候補表示状態での順位変動とは別の指標です。新たに失敗した文は失敗件数に含め、その文の通常の入力単位は対応なしの件数に計上します。

### 探索と最終評価

SKK-JISYO.L、模擬個人辞書、固定履歴を使う `seeded` で、従来の検証用各200文を再生します。A〜D に加え、連語扱いの解除、語彙からの除外、直接追記の無効化、連語優先の無効化、連語への順位加点の5条件を測ります。

- **語彙**は、NWC2010 の形態素1〜3-gram と IPADIC で抽出した短いかな連語を対象にします。出現数、結びつき、長さ、形態素数、収録上限、訓練用文書での頻度条件と重み、遷移の回数条件と倍率を変えます。基準 C の21連語の保持を必須にする場合、収録上限は22〜35語です。保持を必須にしない場合は0〜35語です。ランダム探索では、保持条件が決まった後の範囲内で各上限を等確率で選びます。C の連語を減らす設定、すべて保持して増やす設定、入れ替える設定を比較します。
- **推薦方針**は、文脈の長さ、共起回数や割合、優先枠と順位上限、直接追記と連語優先の有無を変えます。直接追記や連語優先を無効にした場合は、対応する処理を行いません。
- **順位付け**は、頻度、文頭、確定済み文脈と接尾辞、履歴、辞書内の順序、補完文字数、連語に対する加点などを変えます。

語彙・推薦方針・順位付けをそれぞれ単独の Optuna TPE で24試行し、対象外の群は C に固定します。その後、各群の選定条件を満たした最良設定を組み合わせます。該当する設定がなかった群は制約適用前の最良設定を組み合わせに使います。同時探索の TPE、多変量 TPE、ランダムの各64試行は、C、語彙の縮小、語彙の拡大、単独探索からの組み合わせの順に同じ4設定から始めます。

語彙の単独探索と同時探索では、サンプラーが提案する設定ごとに資産を生成します。同時探索で資産を生成する試行の変数は30個で、語彙10個、推薦方針11個、順位付け9個です。最初に登録する C の試行では C の同梱資産を使います。語彙の単独探索で組み合わせに選ばれた設定が C の場合、その組み合わせでも C の同梱資産を使います。候補の絞り込みによっては、異なる設定で同じ SHA-256 の資産が生成されます。

各方式で同じ検証全文を再生し、乱数シードは77、TPE の初期試行数は5です。合計264試行と基準・切り分け9条件を実行します。各探索内の試行は順に実行し、独立した探索は最大3つの JVM で並行します。途中打ち切りや近似評価は使いません。計算時間の目安は24時間です。

各試行の生成資産は語彙・遷移の件数と SHA-256 を検査します。探索中は主指標を Optuna に返し、再生失敗と通常の入力単位の成績を試行ごとに保存します。方式ごとの最良値の推移、生成資産の多様性、試行時間を `report.json` と Optuna の `study.sqlite3` で確認します。試行時間は Optuna の開始・完了時刻から確認できます。計測した組み合わせの範囲で比較し、探索の収束は仮定しません。

`eligible` は操作数の比が1未満、新たな再生失敗が0、通常の入力単位の追加操作数が0以下という条件を示します。検証では、これを満たす探索試行のうち主指標が最小の設定を固定します。最終評価では、固定した設定で Web・チャット各400文を一度再生し、同じ再生失敗と通常操作数の条件に加え、C からの操作削減率の対応ありブートストラップ95%区間の下限が0を上回ることを確認します。最終評価を見て設定を選び直すことはありません。製品への反映は、評価用パッチを外した実装との照合と、次の端末試験を含めて判断します。

### 端末試験

辞書と履歴を用いた固定版 Android 11 エミュレーターで、両配列・打鍵間隔80 msと200 msを各3回測ります。各条件で C に対する候補更新 p95 の増加は10 ms以内、ワーカー CPU 中央値の増加は1操作あたり2.2 ms以内、試行後 PSS 中央値の増加は6 MiB以内を条件とします。許容幅は同一条件を繰り返したときの C の振れ幅に基づきます。候補の更新・キャンセル数、確定本文、操作数も照合します。

候補の実装と固定した資産をコミットした作業ツリーから、端末試験に `--baseline-model 19e9322dd0bbab3a289d0926c67d55be895399c7` を渡します。基準 APK は #77 の順位付けと内蔵語彙を、候補 APK は HEAD の順位付けと内蔵語彙を使います。残りのコードは HEAD から取得します。両方で同じ辞書、履歴、入力と端末条件を使い、`config.json` の `comparison` が `model` であることと、両 APK の順位付けと資産の出典コミットおよび SHA-256 を照合します。[端末試験の実行手順](../realistic/README.md#実行)

## コーパス

[固定版辞書の準備](../README.md#併用する辞書の準備)のほか、次の資料を各配布条件に従って用意します。青空文庫の文は検証・テストに使いません。

- [KWDLC](https://github.com/ku-nlp/KWDLC/tree/c6ae49d29eca4e1134c6676d682adf5ed6a25f5a) の展開先を `KWDLC` に指定します。自然言語処理の研究目的で公開された資料です。バージョン更新や削除の要請があれば配布元の案内に従います。
- [RealPersonaChat](https://github.com/nu-dialogue/real-persona-chat/tree/28d0b6b3865b29cabc26c230a2db37cdf315e937) の `real_persona_chat` ディレクトリーを `RPC` に指定します。配布条件は CC BY-SA 4.0 です。
- [livedoor ニュースコーパス](https://www.rondhuit.com/download/ldcc-20140209.tar.gz) を展開せず `LDCC` に指定します。記事には CC BY-ND 2.1 JP が適用され、分類ごとのクレジットは同梱の `LICENSE.txt` にあります。
- KokoroChat の固定版 `2e087b64bf21ac7779872e0c4371e10ad1e63f56` の tar.gz を展開せず `KOKORO` に指定します。この版の配布条件は CC BY-NC-SA 4.0 です。出典は Qi et al. (2025), *KokoroChat: A Japanese Psychological Counseling Dialogue Dataset Collected via Role-Playing by Trained Counselors* です。[固定版の配布条件](https://github.com/UEC-InabaLab/KokoroChat/tree/2e087b64bf21ac7779872e0c4371e10ad1e63f56) [固定版アーカイブ](https://codeload.github.com/UEC-InabaLab/KokoroChat/tar.gz/2e087b64bf21ac7779872e0c4371e10ad1e63f56) [論文](https://aclanthology.org/2025.acl-long.608/)

`corpus-splits.tsv` は従来の文書分割を固定した表です。最終評価には livedoor の9分類から計400記事と、KokoroChat の400対話から、それぞれ1文を使います。KokoroChat では配布元のロールプレイ区分を用い、人が入力した日本語の該当発話を対象にします。文末記号のない Web の断片は除外し、チャットは発話末も区切りにします。シードつきのハッシュ順で抽出し、以前の #67 の評価資料と #79 の検証・旧テスト2回分に含まれる計7,164文書・対話を除外します。NFKC 正規化と前後の空白除去をした文面も、既存の文書と最終評価内で重複しないことを確認します。`corpus-holdout-exclusions.tsv` に除外文書のハッシュを、`corpus-holdout-fresh.tsv` に選んだ文書のハッシュ、文の位置、本文のハッシュを記録します。`holdout-audit.json` に入力と生成した TSV の SHA-256 を記録します。

RealPersonaChat の過去の分割に出現した228話者を照合したところ、形式を検証できたすべての対話に既出話者が少なくとも1人含まれていました。そこで最終評価のチャットには KokoroChat を使います。チャット側の289話者 ID は KokoroChat 内の識別子です。資料をまたいだ実人物の同一性と NWC2010 の Web 統計との重複は不明です。KokoroChat はロールプレイによる相談対話のため、雑談全般を代表するとは限りません。会話本文や話者 ID は作業領域内で扱います。

### 語彙候補の入力

NWC2010 の固定ファイル `1.xz`〜`3.xz` のディレクトリーを `NWC` に、EUC-JP 版 IPADIC 2.7.0-20070801 の CSV のディレクトリーを `IPADIC` に指定します。`inventory.py` は `Adj.csv` を含む使用ファイルのハッシュを照合します。[NWC2010 と IPADIC の準備](../../../docs/screen-prediction-data.md#再生成と確認)

候補となる連語の形態素分割を、#67 の訓練分割の4,382文書から確認します。元の行を MeCab と UTF-8 版 IPADIC で文脈ごとに解析し、候補と同じ形態素が空白などを挟まず連続して、品詞・活用の接続条件を満たした文書を数えます。この確認を通った部分だけを収録候補にするため、探索時の文書数下限を0にしても、新規追加には少なくとも1文書での出現が必要です。固定した候補集合は異なり表記574件、形態素分割576件です。出現確認にはこの訓練分割と解析辞書を使うため、他の分野や別の形態素分割での出現まで保証するものではありません。

同梱の `inventory-support.json` は文書頻度の集計で、訓練用 TSV と本文、UTF-8 版 IPADIC のファイル、除外する分割表の SHA-256 を記録しています。通常の再現にはこれを使います。集計から作り直す場合は、下の再現手順で候補集合を生成するコマンドを次のコマンドに置き換えます。`FIT` には #67 の `domains/expanded/units.tsv` の絶対パスを、`MECAB_IPADIC` には MeCab 用のコンパイル済み UTF-8 版 IPADIC のディレクトリーを指定します。生成した集計と候補集合を同梱の集計および下記の候補集合のハッシュと照合します。

```sh
python -m scripts.prediction.optimize.inventory --inputs "$NWC" --ipadic "$IPADIC" \
  --fit-units "$FIT" --kwdlc "$KWDLC" --chat "$RPC" --mecab-dictionary "$MECAB_IPADIC" \
  --write-fit-support "$O/inventory-support.json" --output "$O/pool.json"
cmp "$O/inventory-support.json" "$R/inventory-support.json"
```

基準 C の配布資産は、下の手順でコミット `94df1ab9c0f89010c2a3a921d3901f7bd49476a7` から展開した実験用作業ツリーの `core/src/main/resources/se/haya/skk/core/prediction/screen-v1.tsv.gz` です。SHA-256 は `8bf2fd9d9ae30e3ba8a5a92cf46e56ee1628f5107dca671f4fce91bfce231a19` です。連語追加前の A の資産はコミット `e62b93483fd8e72a9d31b3eee7a092f55cd7df9a` の同じパスから取得します。SHA-256 は `c9b078c19088ec3426831a5983ea070b2932f363ea94039d88fe0f2dff1e14c5` です。

## 再現手順

JDK 17、Android SDK、オフラインビルド用の Gradle・Robolectric API 30 のキャッシュ、Python 3.14、MeCab と UTF-8 IPADIC、patch、GNU tar、[固定版 SDK](../../pinned-android-sdk.json) と KVM を使います。辞書とコーパスの変数は絶対パスで指定します。

リポジトリーのルートで実験用のコミットを別の作業ツリーに展開します。この版の測定コードと C の実装・資産を一緒に使い、測定用パッチは一時コピーに適用します。作業領域は `umask 077` で作ります。測定と集計は一つのサブシェルで実行し、コマンドが失敗した時点で止めます。

Android と JVM の照合が一致したら、検証を実行します。選定可能な試行があれば `selection.properties` が作成されます。その設定を最終評価に渡します。選定可能な試行がなければ C を維持し、最終評価では A〜D を比較します。生成資産を使う設定では同じディレクトリーの `selection.tsv.gz` も保持します。最初のコーパス生成でできる `test.tsv` は旧テスト用です。今回の最終評価では `fresh_holdout` で生成する `holdout.tsv` を使います。

```sh
(
  set -e
  umask 077
  export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 ANDROID_HOME="$HOME/Android/Sdk"
  SDK="${PINNED_ANDROID_SDK:-$PWD/build/pinned-android-sdk}"
  D="$inputs/SKK-JISYO.L"
  W=$(mktemp -d)
  printf '%s\n' "$W"
  git worktree add --detach "$W/source" 94df1ab9c0f89010c2a3a921d3901f7bd49476a7
  cd "$W/source"
  R=scripts/prediction/optimize
  O="$W/run"
  mkdir -p "$O/tmp"
  export TMPDIR="$O/tmp"
  python3 -m venv "$O/env"
  . "$O/env/bin/activate"
  python -m pip install -r "$R/requirements.txt"
  python -m unittest scripts.prediction.optimize.corpus_test scripts.prediction.optimize.ordinary_test \
    scripts.prediction.optimize.search_test scripts.prediction.optimize.analysis_test \
    scripts.prediction.optimize.inventory_test scripts.prediction.optimize.fresh_holdout_test
  git show e62b93483fd8e72a9d31b3eee7a092f55cd7df9a:core/src/main/resources/se/haya/skk/core/prediction/screen-v1.tsv.gz > "$O/prior.gz"
  python -m scripts.prediction.optimize.corpus --kwdlc "$KWDLC" --chat "$RPC" \
    --livedoor "$LDCC" --dictionary "$D" --output "$O"
  python -m scripts.prediction.optimize.android_sample --tune "$O/tune.tsv" --output "$O/parity.tsv"
  "$R/replay.sh" "$O/parity.tsv" "$D" "$O/jvm" seeded
  python "$R/android_replay.py" --input "$O/parity.tsv" --dictionary "$D" \
    --sdk "$SDK" --build-sdk "$ANDROID_HOME" --scenario seeded \
    --report "$O/android" --jvm "$O/jvm"

  python -m scripts.prediction.optimize.inventory --inputs "$NWC" --ipadic "$IPADIC" \
    --fit-support "$R/inventory-support.json" --output "$O/pool.json"
  printf '%s  %s\n' 2a68ed4f4ced46f1e67206a66dedaa2e36cc841dd9b43234466dc098b350940b "$O/pool.json" \
    | sha256sum -c -
  python "$R/search.py" "$O/tune.tsv" "$D" "$O/tune" --mode seeded \
    --prior-asset "$O/prior.gz" --pool "$O/pool.json" --seed 77 --trials 64 --independent-trials 24 --study-workers 3
  python -m scripts.prediction.optimize.fresh_holdout --kwdlc "$KWDLC" --chat "$RPC" \
    --livedoor "$LDCC" --kokorochat "$KOKORO" --dictionary "$D" --output "$O"
  printf '%s  %s\n' ba6f0a17fd44ac112be7981fd66dff319f255e37ab1a8241e8a06bcd367e9e8a "$O/holdout.tsv" \
    | sha256sum -c -
  set --
  if test -f "$O/tune/selection.properties"; then
    set -- --candidate "$O/tune/selection.properties"
  fi
  python "$R/search.py" "$O/holdout.tsv" "$D" "$O/test" --mode seeded \
    --phase test --prior-asset "$O/prior.gz" --pool "$O/pool.json" "$@"
  python "$R/analysis.py" "$O/tune" --test "$O/test" > "$O/aggregate.json"
)
```

`report.json` には入力のハッシュ、操作数、失敗、各試行の設定が入ります。`replay_source` には、測定用パッチの適用前のアプリ・コアのソースと関連する Gradle 設定・ラッパーのハッシュ、および取得できる場合は Git の HEAD が入ります。集計時には検証と最終評価に使ったソース、共通の入力、選定した設定の一致を確認します。

ブートストラップでは、領域内で Web 文書・対話を復元抽出し、配列とモデルの対応を保って1万回の抽出を行います。95%区間は文書・対話が各領域に2件以上ある場合に算出します。異なる対話での話者の重なりは考慮していません。検証側の区間は同じデータで設定を選んだ後の参考値です。

作業領域には原文・履歴・候補や文ごとの記録が残ります。共有する数値は文や対話を特定できる情報を除いた集計値に絞ります。必要な集計値を取り出したら、最初に表示された作業領域にある実験用の作業ツリーを `git worktree remove` で登録から外し、作業領域を削除します。
