# 画面キーボードの予測データ

画面キーボード用の候補生成と遷移の順位付けに使う第 1 版のデータは [screen-v1.tsv.gz](../core/src/main/resources/se/haya/skk/core/prediction/screen-v1.tsv.gz) です。圧縮済みのファイルは 411,953 バイトで、SHA-256 は `4964571f256601b464e3646a611dc20c8c9c949534d17dc701651c879df7d2d5` です。

## 先行事例と謝辞

予測候補の順位付けを検討する際に、[Akaza の skip-bigram の解説](https://github.com/akaza-im/akaza/blob/46722280223ac44496c3a7c4f5b4b8abf999f8f9/README.md#L197-L199)を参考にしました。Akaza は隣接する2語の関係（bigram）と、間に1語を挟む2語の関係（skip-bigram）をビタビ法による変換経路の探索に組み込みます。例えば、名詞と形容詞の間に助詞が入っても、名詞を手掛かりに同音の形容詞を区別できます。

HerissonSKK の予備実験では、この考え方を SKK の補完候補の順位付けに応用しました。試作モデル M3 では、単語の出現頻度から求めた対数スコアに、直前の語とその一つ前の語からそれぞれ求めた後続語の相対頻度の平方根を、重みを付けて加えました。配布版では、直前の明示確定語と入力末尾1〜3文字を手掛かりにします。Akaza の変換コード、ビタビ法による連文節変換、M3 の単語単位の skip-bigram は採用していません。

### コーパスの共通点と違い

| 用途 | 集計元と処理 |
| --- | --- |
| 予備実験 M3 | [akaza-corpus-stats v2026.0216.0](https://github.com/akaza-im/akaza-corpus-stats/releases/tag/v2026.0216.0) の full 版から unigram、bigram、skip-bigram の集計値を取り込みました。[アーカイブと同じ内容の出典表示](https://github.com/akaza-im/akaza-corpus-stats/blob/b2f7d6b3ea08eca8f68d62add2ee42750a4ddeac/NOTICE) によると、集計元は日本語 Wikipedia、青空文庫、CC-100 日本語版で、形態素解析には Vibrato と IPADIC を使っています。 |
| HerissonSKK 配布版 | 青空文庫の11作品を MeCab と IPADIC で解析し、独自に集計しました。補足語彙を19件加えています。Akaza の集計値や試作モデルの係数は同梱していません。 |

実験に使用した `akaza-corpus-stats-full.tar.gz` の SHA-256 は `4eaafb8135ae733b29c88db755a3033eba7872896539be8e02103a4aa47ebb78` です。

両者は青空文庫と解析辞書 IPADIC を共通に使っています。Akaza の[集計手順](https://github.com/akaza-im/akaza-corpus-stats/blob/b2f7d6b3ea08eca8f68d62add2ee42750a4ddeac/Makefile#L112-L118)が参照する[青空文庫テキストの固定版](https://github.com/aozorahack/aozorabunko_text/tree/0984f7dc18a2270bdfd2ff99bf14fd1b3ebb4f65/cards)と、下記の固定版一覧の `lexicon` 行を作品番号で照合すると、11作品すべてに対応する計12ファイルがあります。

ただし、[リリース当時の Akaza の読み込み処理](https://github.com/akaza-im/akaza/blob/be2d2be2881d08650413a0bd6ec5602e64a824f6/akaza-data/src/corpus_reader/aozora_bunko.rs#L93-L114)を適用すると、11ファイルはパスに `_ruby_` を含むため、残る[森鴎外『青年』の別ファイル](https://github.com/aozorahack/aozorabunko_text/blob/0984f7dc18a2270bdfd2ff99bf14fd1b3ebb4f65/cards/000129/files/2522_ruby/2522_ruby.txt)は「第3水準」を含むため、すべて集計対象から外れます。[ビルド手順](https://github.com/akaza-im/akaza-corpus-stats/blob/b2f7d6b3ea08eca8f68d62add2ee42750a4ddeac/README.md#L20)は読み込みツールの版を固定しておらず、公開アーカイブに処理済みの作品一覧もありません。実際の集計結果での重複や、ほかの資料を経由した本文の重複までは判定できません。

手法の解説と再現実験に使える統計を公開した Akaza の開発者の皆さん、作品の入力・校正・公開に携わる青空文庫の皆さんに感謝します。

## 出典と分割

青空文庫で著作権が切れていると表示される作品のうち、1930 年までに初出の 11 作品を使用します。入力ファイルの URL と SHA-256、役割は[固定版一覧](../scripts/prediction/aozora-sources.tsv)にあります。生成には `lexicon` の行を使います。`fit` と `dev` は予測ラボで係数を試作した際の分割です。端末では語彙・頻度と入力履歴を用いる方式を採用したため、試作の係数は配布データに収録しません。[同梱の出典・許諾通知](../core/src/main/resources/META-INF/Screen-Prediction.txt)

[補足語彙](../scripts/prediction/supplemental.tsv)に、現代の日常入力で使う語と定型句を 19 件収録します。収集した作品に出現しない補足語は、頻度 0 として扱います。補足語の例は候補生成の動作確認に使い、評価用の正解データには加えません。

## 形式と上限

UTF-8 のタブ区切りで、改行は LF、先頭行は `screen-prediction<TAB>1` です。

| 行の種類 | フィールド | 内容 |
| --- | --- | --- |
| L | 読み、表記、品詞、出現回数、文頭回数 | 読みと表記で昇順。ひらがな、カタカナ、漢字、助詞、助動詞、接続詞、句読点を収録します。 |
| T | 文脈、後続語の読み、表記、回数 | 文脈で昇順。同じ文脈では回数の降順で、同数は読みと表記で昇順。 |

語彙を 8,000 件、各文脈の遷移先を 12 件に制限します。頻度が 3 回未満の語と遷移は省きます。補足語彙の語は頻度が低くても残します。読みと表記は NFC にそろえ、各 32 コードポイント以内に絞ります。語彙には短い語と長い語の両方があります。

遷移の文脈は、直前の明示確定を近似する表記（`a:`）と、入力済みの末尾 1〜3 コードポイント（`s:`）です。本文を形態素に分割し、漢字・カタカナ・句読点の形態素を明示確定の近似に使います。接尾辞の文脈を 12,000 件までとし、1 字の文脈を優先した上で集計回数の多い文脈を残します。第 1 版は 17,448 文脈と 66,859 遷移です。文末記号 `。！？!?．` で文脈を消去し、直後の閉じ括弧をまたいで前の文の表記を持ち越しません。文頭の頻度は語ごとに集計します。候補探索では読みの昇順を使って前方一致の範囲を絞り、遷移の後続語は語彙の読み・表記の組から参照できます。

集計時の形態素列には改行が残りません。たとえば、`「ありがとう」` の次の行が `猫が鳴く。` なら、閉じ括弧までに文末記号がないため、`」` を含む文脈から `猫` への遷移を数えます。端末での予測は、明示的な文末記号で文脈を消去します。

## 再生成と確認

固定版一覧の `lexicon` 行にある XHTML を青空文庫から取得します。生成スクリプトは各ファイルの SHA-256 を照合してから本文を読みます。生成開始後にネットワークは使いません。確認に用いた環境は Python 3.14.4、zlib 1.3.1、MeCab Ubuntu パッケージ `0.996-15.1build4`、UTF-8 版 IPADIC `2.7.0-20070801+main-3build1` です。解析辞書の場所が異なる環境では `MECAB_IPADIC` を設定します。

```sh
books_dir=$(mktemp -d)
tail -n +2 scripts/prediction/aozora-sources.tsv |
  while IFS="$(printf '\t')" read -r id url sha256 split first_year; do
    if [ "$split" = lexicon ]; then
      curl --fail --location --output "$books_dir/$id.html" "$url" || exit 1
    fi
  done
python3 scripts/prediction/build_screen_asset.py \
  --books "$books_dir" --output "$books_dir/screen-v1.tsv.gz"
cmp "$books_dir/screen-v1.tsv.gz" core/src/main/resources/se/haya/skk/core/prediction/screen-v1.tsv.gz
python3 -m unittest discover -s scripts -p test_screen_prediction_asset_test.py
```

gzip の時刻と内部ファイル名を固定しています。配布物の検査では予測データと出典・許諾通知の両方を APK・AAB から読み出し、リポジトリにあるデータと照合します。
