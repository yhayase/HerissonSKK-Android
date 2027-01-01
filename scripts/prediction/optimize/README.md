# 辞書を併用したひらがな列の予測の最適化

[今回の探索結果](results.md)

連語を候補に出すと、そのぶん別の語を選ぶ操作が増えることがあります。そこで、拡張予測を使って**文全体を入力する操作数**を [#77](https://github.com/yhayase/HerissonSKK-Android/pull/77) のモデル C と比較します。例文ごとの優先枠は設けません。

## 操作の数え方と限界

- 文ごとに空の編集欄を作り、画面の10キーと QWERTY でそれぞれ先頭から入力します。両方とも実際の `EditorSession`、非同期辞書、SQLite、SKK-JISYO.L を通します。候補を選んだ後の本文と文脈は同じ文の次の操作に引き継ぎます。
- 再生用の読み・変換位置・入力単位は MeCab と UTF-8 版 IPADIC、SKK-JISYO.L で作り、全設定で共通にします。かなの活用語と後続の助動詞をまとめます。変換は送りなしの語全体または辞書で引ける語幹に限定し、残りのかなは直接入力します。未対応の送りあり変換や登録が必要な文は失敗として数えます。
- 先に予測なしで再生し、入力単位ごとの手入力操作数を記録します。予測ありの再生では、単位の開始時と各打鍵後に、表示の先頭4候補を順に確認します。確定済みの本文を保ち、今の単位の末尾、または連続する直接ひらがな入力の後続単位の末尾まで原文どおりに確定できる候補を対象とします。直接入力中に候補が置き換えられる範囲は、今の単位に入力した文字に限ります。以前の単位と同じ本文を再挿入する場合も、置き換えが以前の単位に及ぶ候補は対象外です。対象区間の手入力操作数からその区間にすでに使った操作数を引き、2操作以上残る最初の候補を1操作で選びます。複数単位をまとめて確定したときは、先頭単位に実操作を記録し、後続単位には操作数0と予測採用を記録します。10キーでは先行する候補選択によって手入力時と異なるモードから始まるため、実際には切替を省ける候補を見送ることがあります。
- 文字入力・モード切替・変換・候補選択・ページ移動などの論理操作を数えます。QWERTY の英数区間は入力単位ごとに切り替え、10キーでは数字面も使います。手順は固定しており、全配列で最少になる保証はありません。候補の探索時間、見落とし、誤操作、物理的な指の移動は含みません。
- 確定後の原文一致と入力状態を検査し、モデル C で成功した文と配列の組を比較対象に固定します。他モデルで新たに失敗した組は C の2倍の操作数を計上します。再生結果に文・配列の組の過不足があれば計測を中止します。同じ文と配列の組で、連続する直接ひらがな入力の各区間と、それ以外の各入力単位をそれぞれ1操作で確定できると仮定した削減上限も出します。区間と単位を各1操作として数え、予測なしの総操作数から引いた値を予測なしの総操作数で割ります。この上限は候補の表示や操作順による制約を考慮しません。
- `fresh` はシステム辞書のみ、`seeded` は模擬個人辞書と固定履歴を併用し、いずれも新たな学習を止めます。`learning` は模擬個人辞書から始め、配列・モデルごとに独立した辞書で文をまたいで更新します。未対応入力による途中までの学習も起きるため、主評価は `seeded` に固定します。
- Android と JVM は同じ入力経路で確定本文、候補順・置換長、選択、操作数を照合します。ワーカーの完了を待つため、実際のジェスチャー、画面幅に応じた候補表示数、連打中の非同期処理や描画遅延は別途[端末試験](../realistic/README.md)が必要です。

## 比較と選定

| 記号 | 条件 |
| --- | --- |
| A | 連語対応前の資産と現在の入力経路を使い、直接追記・連語優先を無効にします。 |
| B | C の資産で直接追記・連語優先を無効にします。 |
| C | #77 の設定です。 |
| D | Web 75%、チャット25%で学習した13係数を現在の候補生成に適用する近似です。未確定ローマ字は1文字と見積もり、現在の辞書候補保護と連語優先を維持します。 |

主指標は、各条件で「モデルの総操作数 ÷ 同じ文での C の総操作数」を求め、Web・チャットと10キー・QWERTY の4条件を等しく平均した値です。探索はこの値をそのまま最小化します。文ごとの悪化件数や配列・領域ごとの操作数の増減も記録します。

### 通常の入力単位への影響

モデル C の21連語と訓練で観測した全表記の和集合を使い、表記がそのいずれかで終わる入力単位を除いたものを通常の入力単位とします。1文字の表記も含むため、訓練原文で観測したひらがなで終わる入力単位はすべて除外されます。この標本では、ひらがなだけの入力単位はすべてこの診断の対象外です。そうした単位で予測を選べなくなった場合は、文全体の主指標に操作数として反映されます。通常の入力単位は、すべての試行で同じ範囲を集計します。

両モデルで再生に成功した文の入力単位を、文書・文・配列・単位の位置で対応させます。先頭4候補から確定した回数と、C で選べた予測が失われた件数、新たに予測を選べた件数、両方で選べた件数を数えます。両方で手入力した単位も含め、実際に使った操作数の差を全条件で合計します。通常の入力単位で生じた追加操作は、同じ範囲内で短縮できた操作で相殺できます。

各単位はモデルごとに直前までの入力状態を引き継ぐため、同じ候補表示状態での順位変動とは別の指標です。新たに失敗した文は失敗件数に含め、その文の通常の入力単位は対応なしの件数に計上します。

### 探索と最終評価

SKK-JISYO.L、模擬個人辞書、固定履歴を使う `seeded` で、検証用の KWDLC と RealPersonaChat を各200文再生します。A〜D と Optuna の各試行を同じ文で比較します。同時探索の変数は24個です。

- **語彙と遷移（4個）**は、全表記に共通する出現回数と条件付き確率の下限、および文脈からの遷移の最小共起回数と倍率を指定します。出現回数の下限は1から最大観測回数 + 1、条件付き確率の下限は最大観測回数の逆数から1までです。どちらも対数尺度で探索します。観測した全表記を収録する設定と0表記の設定を含みます。遷移の最小共起回数は1から最大共起回数 + 1として対数尺度で探索し、倍率は0、0.5、1、2から選びます。語彙数・遷移数・圧縮サイズに配布用の上限を適用せずに再生し、各資産の実測値を記録します。
- **推薦方針（11個）**は、文脈の長さ、共起回数や割合、優先枠と順位上限、直接追記と連語優先の有無を指定します。
- **順位付け（9個）**は、頻度、文頭、確定済み文脈と接尾辞、履歴、辞書内の順序、補完文字数、連語に対する加点などを指定します。

主探索では、Optuna の既定の TPE で3群を同時に探索します。比較用として、対象外の群を C に固定した語彙・推薦方針・順位付けの単独探索をそれぞれ既定の TPE で実行します。同時探索のランダム比較には Optuna の `RandomSampler()` を使います。各スタディは `study.optimize(objective, timeout=1800)` で30分ずつ実行し、各試行を順に評価します。初期設定の手動登録、試行数の指定、サンプラーの設定変更、乱数シードの指定、試行の枝刈りは行いません。独立した再生 JVM が準備できてから、3つの単独探索、次いで2つの同時探索を並行して実行します。時間内に始まった試行は最後まで再生します。

主探索の `study.best_trial` の設定と資産をそのまま `selection.properties` と `selection.tsv.gz` に固定します。比較スタディの設定は比較結果として記録します。`report.json` と Optuna の `study.sqlite3` に試行設定と目的値を保存します。資産の件数・サイズ・SHA-256、再生失敗、通常の入力単位の操作数は `report.json`、試行の開始・完了時刻は `study.sqlite3` で確認できます。集計は再生結果、Optuna が記録した最良試行、固定した設定と資産を照合します。乱数シードを指定しないため、再実行で同じ試行列が得られるとは限りません。

最終評価では、探索に使っていない livedoor の400記事と KokoroChat の149対話から各1文を取り、主探索で固定した設定と A〜D を比較します。C からの操作削減率と対応ありブートストラップ95%区間、新たな再生失敗数、通常の入力単位での操作数の増減を記録します。製品には主探索の `study.best_trial` を反映します。

### 端末試験

辞書と履歴を用いた固定版 Android 11 エミュレーターで、両配列・打鍵間隔80 msと200 msを各3回測ります。C と最良試行について、候補更新時間の p95、1操作あたりのワーカー CPU 時間の中央値、試行後 PSS の中央値を記録します。候補の更新・キャンセル数、確定本文、操作数も照合します。

候補の実装と固定した資産をコミットした作業ツリーから、端末試験に `--baseline-model 19e9322dd0bbab3a289d0926c67d55be895399c7` を渡します。基準 APK は #77 の順位付けと内蔵語彙を、候補 APK は HEAD の順位付けと内蔵語彙を使います。残りのコードは HEAD から取得します。両方で同じ辞書、履歴、入力と端末条件を使い、`config.json` の `comparison` が `model` であることと、両 APK の順位付けと資産の出典コミットおよび SHA-256 を照合します。[端末試験の実行手順](../realistic/README.md#実行)

## コーパス

[固定版辞書の準備](../README.md#併用する辞書の準備)のほか、次の資料を各配布条件に従って用意します。青空文庫の文は検証・テストに使いません。

- [KWDLC](https://github.com/ku-nlp/KWDLC/tree/c6ae49d29eca4e1134c6676d682adf5ed6a25f5a) の展開先を `KWDLC` に指定します。自然言語処理の研究目的で公開された資料です。バージョン更新や削除の要請があれば配布元の案内に従います。
- [RealPersonaChat](https://github.com/nu-dialogue/real-persona-chat/tree/28d0b6b3865b29cabc26c230a2db37cdf315e937) の `real_persona_chat` ディレクトリーを `RPC` に指定します。配布条件は CC BY-SA 4.0 です。
- [livedoor ニュースコーパス](https://www.rondhuit.com/download/ldcc-20140209.tar.gz) を展開せず `LDCC` に指定します。記事には CC BY-ND 2.1 JP が適用され、分類ごとのクレジットは同梱の `LICENSE.txt` にあります。
- KokoroChat の固定版 `2e087b64bf21ac7779872e0c4371e10ad1e63f56` の tar.gz を展開せず `KOKORO` に指定します。この版の配布条件は CC BY-NC-SA 4.0 です。出典は Qi et al. (2025), *KokoroChat: A Japanese Psychological Counseling Dialogue Dataset Collected via Role-Playing by Trained Counselors* です。[固定版の配布条件](https://github.com/UEC-InabaLab/KokoroChat/tree/2e087b64bf21ac7779872e0c4371e10ad1e63f56) [固定版アーカイブ](https://codeload.github.com/UEC-InabaLab/KokoroChat/tar.gz/2e087b64bf21ac7779872e0c4371e10ad1e63f56) [論文](https://aclanthology.org/2025.acl-long.608/)

`corpus-splits.tsv` は従来の文書分割を固定した表です。最終評価には livedoor の9分類から計400記事と、KokoroChat の残り149対話から、それぞれ1文を使います。KokoroChat では配布元のロールプレイ区分を用い、人が入力した日本語の該当発話を対象にします。文末記号のない Web の断片は除外し、チャットは発話末も区切りにします。シードつきのハッシュ順で抽出し、以前の #67 の評価資料、#79 の検証・旧テスト2回分、前回の最終評価800件に含まれる計7,964文書・対話を除外します。KokoroChat では前回までの評価に登場した話者を含む対話も除きます。NFKC 正規化と前後の空白除去をした文面も、既存の文書と最終評価内で重複しないことを確認します。`corpus-holdout-exclusions.tsv` は前回までの除外リスト、`corpus-holdout-fresh.tsv` は前回の最終評価を再現するための固定表です。今回選んだ文書のハッシュ、文の位置、本文のハッシュは `corpus-holdout-direct.tsv` に記録します。入力と生成した TSV の SHA-256 は `holdout-audit.json` に記録します。

RealPersonaChat の過去の分割に出現した228話者を照合したところ、形式を検証できたすべての対話に既出話者が少なくとも1人含まれていました。そこで最終評価のチャットには KokoroChat を使います。除外した517話者の集計には、各資料内の識別子を使います。資料をまたいだ実人物の同一性と NWC2010 の Web 統計との重複は不明です。KokoroChat はロールプレイによる相談対話のため、雑談全般を代表するとは限りません。会話本文や話者 ID は作業領域内で扱います。

### 語彙候補の入力

`corpus-fit.tsv` は、#67 の訓練分割に含まれる KWDLC 3,913文書と RealPersonaChat 469対話の ID のハッシュを固定した表です。表の SHA-256 は `4191004fcf3407feb328a561e7007faf707af344f0490c0cba6ee34de42202e9` です。`inventory.py` は固定した調整・評価用の文書一覧と訓練用文書が重複しないことを確認し、訓練用の原文を読みます。生成した `pool.json` には基準 C の資産、訓練用文書一覧、読み込んだ訓練原文、照合した分割表の SHA-256 を記録します。読み込んだ訓練原文の SHA-256 は `c7589b563dbab6d4446449b0157a34c9eee248f57ef87bf4077b325622d9f4e1` です。

原文の各行でひらがなが連続する区間を見つけ、区間内の各位置を始点に、そこから区間末尾までのあらゆる長さの文字列を数えます。互いに重なる出現も加算します。この集計で得られる異なり表記は185,352件です。1文字の表記を含み、観測された最長は27文字です。条件付き確率は「表記の出現回数 ÷ 先頭のひらがな1文字の出現回数」です。試行で指定された回数と確率の下限を両方満たした全表記を収録します。文字数、形態素数、品詞、活用、既存の連語かどうかによる選別は行いません。

試行の資産は連語追加前の A の資産を土台に生成します。訓練原文の直前に現れるひらがな1〜3文字の接尾辞と、基準 C の資産に含まれる直前語を文脈として、共起回数を集計します。収録した表記への遷移には、試行の下限を満たす共起回数に倍率を掛けた値を使います。遷移の設定は表記の採否を変えません。

基準 C の配布資産は、下の手順で展開した作業ツリーの `core/src/main/resources/se/haya/skk/core/prediction/screen-v1.tsv.gz` です。SHA-256 は `8bf2fd9d9ae30e3ba8a5a92cf46e56ee1628f5107dca671f4fce91bfce231a19` です。連語追加前の A の資産はコミット `e62b93483fd8e72a9d31b3eee7a092f55cd7df9a` の同じパスから取得します。SHA-256 は `c9b078c19088ec3426831a5983ea070b2932f363ea94039d88fe0f2dff1e14c5` です。

## 再現手順

JDK 17、Android SDK、オフラインビルド用の Gradle・Robolectric API 30 のキャッシュ、Python 3.14、MeCab と UTF-8 IPADIC、patch、GNU tar、[固定版 SDK](../../pinned-android-sdk.json) と KVM を使います。辞書とコーパスの変数は絶対パスで指定します。MeCab 用のコンパイル済み UTF-8 版 IPADIC が `/var/lib/mecab/dic/ipadic-utf8` にない場合は、`MECAB_IPADIC` に展開先を設定します。

リポジトリーのルートで、基準 C の実装・資産と再生コードを含む固定コミットを別の作業ツリーに展開します。現在の作業ツリーから探索・集計用の Python スクリプトとそのテストを4ファイルだけ上書きします。測定用パッチは実験用作業ツリーの一時コピーに適用します。作業領域は `umask 077` で作ります。測定と集計は一つのサブシェルで実行し、コマンドが失敗した時点で止めます。

主探索で固定した `selection.properties` を最終評価に渡し、同じディレクトリーに `selection.tsv.gz` を置きます。集計後、基準 C と主探索で固定した設定について、同じ入力と辞書を使った Android と JVM の再生結果を照合します。最初のコーパス生成でできる `test.tsv` は旧テスト用です。今回の最終評価では `fresh_holdout` で生成する `holdout.tsv` を使います。

```sh
(
  set -e
  umask 077
  export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 ANDROID_HOME="$HOME/Android/Sdk"
  SDK="${PINNED_ANDROID_SDK:-$PWD/build/pinned-android-sdk}"
  D="$inputs/SKK-JISYO.L"
  W=$(mktemp -d)
  printf '%s\n' "$W"
  R=scripts/prediction/optimize
  git worktree add --detach "$W/source" 312ce0e91a46712e98fec43e2014927c49138f8c
  cp "$R/search.py" "$R/analysis.py" "$R/search_test.py" "$R/analysis_test.py" "$W/source/$R/"
  cd "$W/source"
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
  printf '%s  %s\n' c2d93ce0260fd8f71d18f7984951d3cb22ea3917da22a10f8dadc05cad3bb97e "$O/tune.tsv" \
    | sha256sum -c -
  python -m scripts.prediction.optimize.inventory --kwdlc "$KWDLC" --chat "$RPC" --output "$O/pool.json"
  printf '%s  %s\n' 078e61f16f18e53d6043174fd3a1066785d5f07a6a7fd9a17119bf7ab04d8c87 "$O/pool.json" \
    | sha256sum -c -
  python "$R/search.py" "$O/tune.tsv" "$D" "$O/tune" --mode seeded \
    --prior-asset "$O/prior.gz" --pool "$O/pool.json" --minutes 30 --study-workers 3

  python -m scripts.prediction.optimize.fresh_holdout --kwdlc "$KWDLC" --chat "$RPC" \
    --livedoor "$LDCC" --kokorochat "$KOKORO" --dictionary "$D" --output "$O"
  printf '%s  %s\n' dfa511d1a0b95faf7ef058555a57fb481b98de1b96f7338e8f62a7f485f99e8f "$O/holdout.tsv" \
    | sha256sum -c -
  python "$R/search.py" "$O/holdout.tsv" "$D" "$O/test" --mode seeded \
    --phase test --prior-asset "$O/prior.gz" --pool "$O/pool.json" --candidate "$O/tune/selection.properties"
  python "$R/analysis.py" "$O/tune" --test "$O/test" > "$O/aggregate.json"

  python -m scripts.prediction.optimize.android_sample --tune "$O/tune.tsv" --output "$O/parity.tsv"
  "$R/replay.sh" "$O/parity.tsv" "$D" "$O/jvm" seeded
  python "$R/android_replay.py" --input "$O/parity.tsv" --dictionary "$D" \
    --sdk "$SDK" --build-sdk "$ANDROID_HOME" --scenario seeded \
    --report "$O/android" --jvm "$O/jvm"

  WINNER=$(python - "$O/parity.tsv" "$D" "$O/tune" "$O/jvm-winner" <<'PY'
from contextlib import ExitStack
import json
from pathlib import Path
from shutil import copyfile
import sys

from scripts.prediction.optimize.search import ReplayServer, digest, frozen_asset

scenarios, dictionary, tune, jvm = map(Path, sys.argv[1:])
report = json.loads((tune / "report.json").read_text(encoding="utf-8"))
winner = report["selected"]
jvm.mkdir()
settings = jvm / f"{winner}.properties"
copyfile(tune / "selection.properties", settings)
copyfile(tune / "selection.tsv.gz", jvm / "selection.tsv.gz")
if digest(settings) != report["selection_sha256"] or frozen_asset(settings) is None:
    raise ValueError("選定した設定と資産が一致しません")

with ExitStack() as stack:
    replay = ReplayServer(scenarios, dictionary, jvm, "seeded", timeout=1800)
    stack.push(replay.__exit__)
    replay.wait_ready()
    replay.run(winner, settings)

for suffix in (".tsv", ".trace.tsv", ".upper.tsv", ".units.tsv"):
    (jvm / f"{winner}{suffix}").rename(jvm / f"results{suffix}")
print(winner)
PY
  )
  python "$R/android_replay.py" --input "$O/parity.tsv" --dictionary "$D" \
    --sdk "$SDK" --build-sdk "$ANDROID_HOME" --scenario seeded \
    --model "$WINNER" --config "$O/jvm-winner/$WINNER.properties" --asset "$O/jvm-winner/selection.tsv.gz" \
    --report "$O/android-winner" --jvm "$O/jvm-winner"
)
```

`report.json` には入力のハッシュ、操作数、失敗、各試行の設定が入ります。`replay_source` には、測定用パッチの適用前のアプリ・コアのソースと関連する Gradle 設定・ラッパーのハッシュ、および取得できる場合は Git の HEAD が入ります。集計時には検証と最終評価に使ったソース、共通の入力、選定した設定の一致を確認します。

ブートストラップでは、領域内で Web 文書・対話を復元抽出し、配列とモデルの対応を保って1万回の抽出を行います。95%区間は文書・対話が各領域に2件以上ある場合に算出します。異なる対話での話者の重なりは考慮していません。検証側の区間は同じデータで設定を選んだ後の参考値です。

### 製品版の Android と JVM を照合する

組み込みの設定と語彙を照合するには、製品版をコミットしたリポジトリーのルートで実行します。`W` には上の手順で表示された作業領域の絶対パスを指定し、そこで生成した `parity.tsv` と同じ辞書を使います。`HEAD` の一時コピーにある `ranker.patch` だけを空にし、JVM は既定の設定で、Android は `--config` と `--asset` を省略して再生します。結果のラベル `C` は既定の同梱モデルを表します。この手順では製品版 `HEAD` のモデルを指し、固定コミットで行う上の実験では #77 の基準モデルを指します。

```sh
(
  set -e
  umask 077
  export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 ANDROID_HOME="$HOME/Android/Sdk"
  SDK="${PINNED_ANDROID_SDK:-$PWD/build/pinned-android-sdk}"
  D="$inputs/SKK-JISYO.L"
  O="$W/run"
  P=$(mktemp -d "$W/product.XXXXXXXX")
  R=scripts/prediction/optimize
  git archive HEAD | tar -xf - -C "$P"
  : > "$P/$R/ranker.patch"

  "$P/$R/replay.sh" "$O/parity.tsv" "$D" "$P/jvm" seeded
  "$O/env/bin/python" "$P/$R/android_replay.py" --input "$O/parity.tsv" --dictionary "$D" \
    --sdk "$SDK" --build-sdk "$ANDROID_HOME" --scenario seeded \
    --report "$P/android" --jvm "$P/jvm"
)
```

作業領域には原文・履歴・候補や文ごとの記録が残ります。共有する数値は文や対話を特定できる情報を除いた集計値に絞ります。必要な集計値を取り出したら、最初に表示された作業領域の実験用作業ツリーで、上書きした4ファイルを `git restore` で実験用コミットの状態に戻します。元の作業ツリーから `git worktree remove` で実験用作業ツリーの登録を外し、作業領域を削除します。
