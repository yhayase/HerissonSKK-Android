# 画面キーボードの予測データ

画面キーボード用の候補生成と遷移の順位付けに使う第 1 版のデータは [screen-v1.tsv.gz](../core/src/main/resources/se/haya/skk/core/prediction/screen-v1.tsv.gz) です。圧縮済みのファイルは 411,953 バイトで、SHA-256 は `4964571f256601b464e3646a611dc20c8c9c949534d17dc701651c879df7d2d5` です。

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
