# ひらがな連語の選定と入力再生

配布版には Optuna スタディ `phrase3512` の試行54の連語と順位付けを反映しています。資産の生成と入力再生に使う設定は [selection.json](selection.json)、操作数の比較は [results.md](results.md) に記録しています。

## 連語候補

KWDLC 3,913文書と RealPersonaChat 469対話を、[訓練用の文書一覧](corpus-fit.tsv)に従って読みます。MeCab と UTF-8 版 IPADIC で分かち書きし、隣り合うひらがなだけの2形態素以上を両端の形態素境界で切り出します。出現回数5回以上、原文における先頭1文字の出現回数で割った割合が0.05%以上の3,512件を固定の候補集合とします。直前のひらがな1〜3文字と、基準 C に含まれる確定語の文脈について、候補との共起回数も数えます。

基準 C は #77 の設定と資産です。各試行の資産は、短いかな連接を追加する前の基準 A に選択された連語と遷移を重ねて作ります。固定版の原文と基準資産の入手先、および配布資産をバイト単位で照合するコマンドは [予測データの再生成](../../../docs/screen-prediction-data.md#再生成と確認) にあります。

## 比較方法

固定した検証用の KWDLC と RealPersonaChat の各200文を、10キーと QWERTY の両方で再生します。再生には JDK 17、Android SDK、Robolectric API 30、Gradle のオフライン依存関係と、[固定版 SKK-JISYO.L](../README.md#併用する辞書の準備)を使います。`seeded` は [模擬個人辞書](../fixtures/personal.skk)と固定の履歴を入れて比較するモードです。

基準 C が再生できた文と配列の組を比較します。候補の設定だけが再生に失敗した組には、基準 C の操作数の2倍を計上します。Web とチャット、10キーと QWERTY の組み合わせごとに、基準 C に対する総操作数の比を求めます。4条件の比の単純平均が探索の目的値です。

試行では連語ごとの採否3,512項目に加え、遷移2項目、推薦方針11項目、順位付け9項目を同時に探索しました。Optuna 5.1.0 の既定の TPE を使い、時間制限を1,800秒に設定しました。探索は [phrase_search.py](phrase_search.py) を使います。試行54の再生と資産の再生成には、固定した選定設定を使います。

## 固定入力の準備

原文と生成した再生用 TSV は作業領域で扱います。[コーパスと基準資産の固定版](../../../docs/screen-prediction-data.md#再生成と確認)を用意します。コーパスの入力生成には、展開前の [livedoor ニュースコーパス](https://www.rondhuit.com/download/ldcc-20140209.tar.gz) も使います。記事には CC BY-ND 2.1 JP が適用され、分類ごとのクレジットは配布物の `LICENSE.txt` にあります。

リポジトリーのルートで、`KWDLC`、`RPC`、`LDCC`、`DICTIONARY` にそれぞれの絶対パスを設定します。

```sh
WORK=$(mktemp -d)
python3.14 -m scripts.prediction.optimize.corpus \
  --kwdlc "$KWDLC" --chat "$RPC" --livedoor "$LDCC" \
  --dictionary "$DICTIONARY" --output "$WORK"
printf '%s  %s\n' c2d93ce0260fd8f71d18f7984951d3cb22ea3917da22a10f8dadc05cad3bb97e "$WORK/tune.tsv" |
  sha256sum -c -
```

単体の JVM 再生と Android 再生では、配布版による出力を `bundled` と表示します。基準 C を使う探索コマンドには `--c-asset` で #77 の資産を指定します。集計では既定で計測報告に保存した基準資産のパスを使います。

## 試行54の再生

上の `tune.tsv` と、[予測データの再生成](../../../docs/screen-prediction-data.md#再生成と確認)で用意した基準 C の資産を使います。再生用パッチは `replay.sh` が一時コピーに適用します。`C_ASSET` に基準 C の資産の絶対パスを設定します。

```sh
python3.14 -m venv "$WORK/env"
"$WORK/env/bin/python" -m pip install -r scripts/prediction/optimize/requirements.txt
"$WORK/env/bin/python" - "$WORK" "$DICTIONARY" "$C_ASSET" <<'PY'
from contextlib import closing
import json
from pathlib import Path
import shutil
import sys

from scripts.prediction.optimize.search import Paired, ReplayServer, digest, frozen_asset, write_properties

work, dictionary, baseline = (Path(arg).resolve() for arg in sys.argv[1:])
output = work / "replay"
output.mkdir()
selection = json.loads(Path("scripts/prediction/optimize/selection.json").read_text(encoding="utf-8"))
if digest(baseline) != selection["cAssetSha256"]:
    raise ValueError("基準 C の SHA-256 が一致しません")
asset = Path("core/src/main/resources/se/haya/skk/core/prediction/screen-v1.tsv.gz")
shutil.copyfile(asset, output / "selection.tsv.gz")
settings = output / "selection.properties"
write_properties(settings, {
    **selection["replay"], "asset": "selection.tsv.gz", "assetSha256": selection["assetSha256"],
})
frozen_asset(settings)

with closing(ReplayServer(work / "tune.tsv", dictionary, output, "seeded", timeout=1800)) as replay:
    replay.wait_ready()
    reference, _ = replay.run("C", {"asset": str(baseline)})
    candidate, _ = replay.run("trial_0054", settings)
print(Paired(reference).evaluate(candidate)["action_ratio"])
PY
```
