# 画面キーボードの予測データ

同梱の予測データには、試行54で選んだ1,751件のひらがな連語を収録します。語彙は14,712件、文脈は20,114件、遷移は90,998件です。圧縮後は633,333バイトで、SHA-256 は `ef8d2616ef237f8bcbe5cc120be585313007b665115159f17b65abe8d3248376` です。[同梱の screen-v1.tsv.gz](../core/src/main/resources/se/haya/skk/core/prediction/screen-v1.tsv.gz)

カタカナ予測を追加した配布版（#66）は、青空文庫と補足語彙からなる基礎資産の8,000語・66,859遷移に、日本語ウェブコーパス 2010（NWC2010）由来の5,000語・8,991遷移を加えています。圧縮後は520,192バイトで、SHA-256 は `c9b078c19088ec3426831a5983ea070b2932f363ea94039d88fe0f2dff1e14c5` です。

短いかな連接の予測を追加した配布版（#67）は、13,018語・19,733文脈・76,029遷移を収録します。#66 と比べて18語と67文脈が増えました。遷移は215件を新たに収録し、文脈ごとの上限12件により以前の36件が外れたため、全体では179件増えました。圧縮後は521,730バイトで、SHA-256 は `8bf2fd9d9ae30e3ba8a5a92cf46e56ee1628f5107dca671f4fce91bfce231a19` です。

## 先行事例と謝辞

予測候補の順位付けを検討する際に、[Akaza の skip-bigram の解説](https://github.com/akaza-im/akaza/blob/46722280223ac44496c3a7c4f5b4b8abf999f8f9/README.md#L197-L199)を参考にしました。Akaza は隣接する2語の関係（bigram）と、間に1語を挟む2語の関係（skip-bigram）をビタビ法による変換経路の探索に組み込みます。例えば、名詞と形容詞の間に助詞が入っても、名詞を手掛かりに同音の形容詞を区別できます。

HerissonSKK の予備実験では、この考え方を SKK の補完候補の順位付けに応用しました。試作モデル M3 では、単語の出現頻度から求めた対数スコアに、直前の語とその一つ前の語からそれぞれ求めた後続語の相対頻度の平方根を、重みを付けて加えました。配布版では、直前の明示確定語と入力末尾1〜3文字を手掛かりにします。Akaza の変換コード、ビタビ法による連文節変換、M3 の単語単位の skip-bigram は採用していません。

### コーパスの共通点と違い

| 用途 | 集計元と処理 |
| --- | --- |
| 予備実験 M3 | [akaza-corpus-stats v2026.0216.0](https://github.com/akaza-im/akaza-corpus-stats/releases/tag/v2026.0216.0) の full 版から unigram、bigram、skip-bigram の集計値を取り込みました。[アーカイブと同じ内容の出典表示](https://github.com/akaza-im/akaza-corpus-stats/blob/b2f7d6b3ea08eca8f68d62add2ee42750a4ddeac/NOTICE) によると、集計元は日本語 Wikipedia、青空文庫、CC-100 日本語版で、形態素解析には Vibrato と IPADIC を使っています。 |
| HerissonSKK の基礎資産 | 青空文庫の11作品を MeCab と IPADIC で解析し、独自に集計しました。補足語彙を19件加えています。 |

実験に使用した `akaza-corpus-stats-full.tar.gz` の SHA-256 は `4eaafb8135ae733b29c88db755a3033eba7872896539be8e02103a4aa47ebb78` です。

両者は青空文庫と解析辞書 IPADIC を共通に使っています。Akaza の[集計手順](https://github.com/akaza-im/akaza-corpus-stats/blob/b2f7d6b3ea08eca8f68d62add2ee42750a4ddeac/Makefile#L112-L118)が参照する[青空文庫テキストの固定版](https://github.com/aozorahack/aozorabunko_text/tree/0984f7dc18a2270bdfd2ff99bf14fd1b3ebb4f65/cards)と、下記の固定版一覧の `lexicon` 行を作品番号で照合すると、11作品すべてに対応する計12ファイルがあります。

ただし、[リリース当時の Akaza の読み込み処理](https://github.com/akaza-im/akaza/blob/be2d2be2881d08650413a0bd6ec5602e64a824f6/akaza-data/src/corpus_reader/aozora_bunko.rs#L93-L114)を適用すると、11ファイルはパスに `_ruby_` を含むため、残る[森鴎外『青年』の別ファイル](https://github.com/aozorahack/aozorabunko_text/blob/0984f7dc18a2270bdfd2ff99bf14fd1b3ebb4f65/cards/000129/files/2522_ruby/2522_ruby.txt)は「第3水準」を含むため、すべて集計対象から外れます。[ビルド手順](https://github.com/akaza-im/akaza-corpus-stats/blob/b2f7d6b3ea08eca8f68d62add2ee42750a4ddeac/README.md#L20)は読み込みツールの版を固定しておらず、公開アーカイブに処理済みの作品一覧もありません。実際の集計結果での重複や、ほかの資料を経由した本文の重複までは判定できません。

手法の解説と再現実験に使える統計を公開した Akaza の開発者の皆さん、作品の入力・校正・公開に携わる青空文庫の皆さんに感謝します。

## 青空文庫の出典と分割

青空文庫で著作権が切れていると表示される作品のうち、1930 年までに初出の 11 作品を使用します。入力ファイルの URL と SHA-256、役割は[固定版一覧](../scripts/prediction/aozora-sources.tsv)にあります。生成には `lexicon` の行を使います。`fit` と `dev` は予測ラボで係数を試作した際の分割です。端末では語彙・頻度と入力履歴を用いる方式を採用したため、試作の係数は配布データに収録しません。[同梱の出典・許諾通知](../core/src/main/resources/META-INF/Screen-Prediction.txt)

[補足語彙](../scripts/prediction/supplemental.tsv)に、現代の日常入力で使う語と定型句を 19 件収録します。収集した作品に出現しない補足語は、頻度 0 として扱います。補足語の例は候補生成の動作確認に使い、評価用の正解データには加えません。

## NWC2010 からの追加

出現回数1,000以上の形態素1〜3-gram を使います。配布元は N-gram 版の二次配布を認めています。[配布ページと利用条件](https://www.s-yata.jp/corpus/nwc2010/ngrams/)

表記を NFKC で正規化し、カタカナをひらがなに変えて読みを作ります。IPADIC 2.7.0-20070801 の一般名詞・形容動詞語幹・サ変接続名詞と読み・表記が一致する場合は、採用順の比較で語の頻度を2倍とします。辞書外では4文字以上か、出現回数1万以上の3文字の語を対象とします。2形態素を連結する場合は、構成語が候補条件を満たし、共起が2,500回以上で、連結形が辞書にあるか、各構成語の出現回数に占める割合がそれぞれ1%以上であることを求めます。一語の頻度と分割を連結した頻度は大きい方を使います。基礎資産と同じ表記は除き、成人向けの語や Web サイトの表示に偏った語などを生成スクリプトの除外一覧で取り除きます。評価語は生成に使用しません。[生成スクリプト](../scripts/prediction/extend_screen_asset.py)

基礎資産と NWC2010 に共通する IPADIC のカタカナ名詞96語を基準とし、追加語の頻度は `14 × √(出現回数 / 662749.5)` を丸めて1〜186に収めます。追加語の文頭回数は0です。

追加遷移はカタカナか漢字を含む確定語をアンカーにし、表記から読みが一意に決まる語だけを対象にします。少なくとも片方を追加語とします。2-gram の共起回数と、追加した複合語の前後を含む3-gram の共起回数のうち、大きい方を使います。選んだ複合語の構成語どうしの遷移や、「この → ページ」「メール → マガジン」など画面表示に偏る連接を除きます。既存遷移と一致する13,671件の頻度比の中央値15,854.75で割って丸め、2未満を省き、100を上限とします。遷移の重みと連接率で採用順を決め、既存の語・文脈・遷移と各行の頻度を維持します。

## #67 の短いかな連接

NWC2010 の2・3-gram と IPADIC の品詞・活用から、助動詞の活用、補助動詞、「する」の活用のうち、200万回以上出現する短いかな連接を追加します。IPADIC の自立動詞の連用形やサ変接続名詞から丁寧体への遷移も集計します。4形態素にまたがる遷移は、先頭3形態素の頻度と、後続の形態素が続く割合から推定します。[短いかな連接の生成スクリプト](../scripts/prediction/extend_phrase_asset.py)

## 収録するひらがな列の選定

京都大学ウェブ文書リードコーパス（KWDLC）の記事と RealPersonaChat の対話を、[訓練用の文書一覧](../scripts/prediction/optimize/corpus-fit.tsv)に対応する計4,382件使います。各記事の行と対話の各発話を MeCab と UTF-8 版 IPADIC で分かち書きします。原文上で隣り合う、ひらがなだけからなる2形態素以上の連なりを両端の形態素境界で区切って数えます。共起の文脈は、直前のひらがな1〜3文字と、基準 C の確定語の文脈に含まれる直前語です。訓練用文書と調整・評価用の文書一覧に重複がないことを確認します。[集計スクリプト](../scripts/prediction/optimize/inventory.py)

出現回数5回以上、かつ出現回数を原文中の先頭1文字の出現回数で割った割合が0.05%以上の3,512件を固定候補とします。試行54で収録が有効になった1,751件を、短いかな連接を追加する前の基準 A に重ねます。対応する文脈の遷移は共起回数1回以上を対象にし、回数に `0.5` を掛けて最も近い整数に丸めた重みが正のものを収録します。ちょうど中間の値は偶数に丸めます。[選定結果](../scripts/prediction/optimize/results.md) [収録連語と再生設定](../scripts/prediction/optimize/selection.json)

配布するのは候補となる文字列と集計した回数・遷移です。収録した文字列には、元の短い発話全体と一致するものがあります。元の記事や対話を文書単位で収録する項目はなく、元の出現順、文書や発話の ID、話者との対応も記録していません。KWDLC の配布元は収録記事の著作権者から許諾を取得していないことを明記しています。RealPersonaChat は著者の山下紗苗、井上昂治、郭傲、望月翔太、河原達也、東中竜一郎が公開した CC BY-SA 4.0 のコーパスです。[KWDLC の利用上の注意](https://github.com/ku-nlp/KWDLC/blob/c6ae49d29eca4e1134c6676d682adf5ed6a25f5a/README.md#notes) [RealPersonaChat の論文](https://aclanthology.org/2023.paclic-1.85/) [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/deed.ja)

## 形式

UTF-8 のタブ区切りで、改行は LF、先頭行は `screen-prediction<TAB>1` です。

| 行の種類 | フィールド | 内容 |
| --- | --- | --- |
| L | 読み、表記、品詞、出現回数、文頭回数 | 読みと表記で昇順。ひらがな、カタカナ、漢字、助詞、助動詞、接続詞、句読点を収録します。ひらがな列に `chunk` を使います。 |
| T | 文脈、後続語の読み、表記、重み | 文脈で昇順。同じ文脈では回数の降順で、同数は読みと表記で昇順。 |

収録したひらがな列の出現回数は訓練原文から集計し、文頭回数は基準 A の該当語から引き継ぎます。この2つは集計元が異なるため、文頭回数が出現回数を上回る場合があります。#67 の生成では20,000文脈、文脈あたり12遷移、圧縮後512 KiB の上限を使いました。試行54では共起回数と重みの条件を用い、文脈数・文脈あたりの遷移数・圧縮サイズの上限は設けません。

基礎資産の遷移の文脈は、直前の明示確定を近似する表記（`a:`）と、入力済みの末尾 1〜3 コードポイント（`s:`）です。本文を形態素に分割し、漢字・カタカナ・句読点の形態素を明示確定の近似に使います。接尾辞の文脈を 12,000 件までとし、1 字の文脈を優先した上で集計回数の多い文脈を残します。基礎資産は17,448文脈と66,859遷移です。文末記号 `。！？!?．` で文脈を消去し、直後の閉じ括弧をまたいで前の文の表記を持ち越しません。文頭の頻度は語ごとに集計します。候補探索では読みの昇順を使って前方一致の範囲を絞り、遷移の後続語は語彙の読み・表記の組から参照できます。

集計時の形態素列には改行が残りません。たとえば、`「ありがとう」` の次の行が `猫が鳴く。` なら、閉じ括弧までに文末記号がないため、`」` を含む文脈から `猫` への遷移を数えます。端末での予測は、明示的な文末記号で文脈を消去します。

## カタカナ予測の配布版の確認結果

辞書と予測履歴を使わない候補順位の測定では、日常カタカナ語320語のうち、かなで読みが完成する前に上位4件に入った語は基礎資産の14語から266語、QWERTY では15語から287語になりました。QWERTY で候補選択1回分を引いた短縮打鍵数は32打から769打です。既存語150語の上位4件到達数は、かな94語、QWERTY 134語で維持しました。「きーぼ」から「キーボード」、「めっせ」から「メッセージ」はいずれも1位でした。補足語は「あぷ」の「アプリ」が1位から3位、「すまー」の「スマートフォン」が1位から2位になりました。

遷移の確認では、基礎資産で圏外だった「音楽」の直後に「そ」を入力すると「ソフト」が1位になり、「メッセージ」の直後の「を」が3位から1位になりました。「この」と「メール」の直後にそれぞれ「ページ」と「マガジン」を追加していないことも確認しました。[評価方法と試作モデルの比較](katakana-prediction-nwc2010.md)

## 再生成と確認

下の固定版をダウンロードして SHA-256 を照合し、展開します。生成中はネットワークを使いません。

| コーパス | 固定版 | アーカイブの SHA-256 |
| --- | --- | --- |
| KWDLC | [c6ae49d29eca4e1134c6676d682adf5ed6a25f5a](https://codeload.github.com/ku-nlp/KWDLC/tar.gz/c6ae49d29eca4e1134c6676d682adf5ed6a25f5a) | `0aec50c1ae4e01258567cdd5edbc794e9885cd776603b05d7da5462dcda6b81f` |
| RealPersonaChat 1.0.0 | [28d0b6b3865b29cabc26c230a2db37cdf315e937](https://codeload.github.com/nu-dialogue/real-persona-chat/tar.gz/28d0b6b3865b29cabc26c230a2db37cdf315e937) | `baf3adb081ce3ec804757eafb58b59900942ba4dcf24b3176ca0f3ad6bbc09b5` |

MeCab 0.996 と UTF-8 版 IPADIC 2.7.0-20070801 を用意します。コンパイル済み辞書が `/var/lib/mecab/dic/ipadic-utf8` 以外にある場合は `MECAB_IPADIC` を設定します。Python 3.14.4 と zlib 1.3.1 で再生成した資産が同梱データとバイト単位で一致することを確認しました。

基準 A と C の固定資産をファイルで用意します。SHA-256 は文書冒頭の #66 と #67 の値です。固定版を含むローカルのクローンから取り出せます。

```sh
base_dir=$(mktemp -d)
asset=core/src/main/resources/se/haya/skk/core/prediction/screen-v1.tsv.gz
git show "e62b93483fd8e72a9d31b3eee7a092f55cd7df9a:$asset" > "$base_dir/prior.tsv.gz"
git show "19e9322dd0bbab3a289d0926c67d55be895399c7:$asset" > "$base_dir/baseline-c.tsv.gz"
```

リポジトリーのルートで、KWDLC の `org/` を含むディレクトリーと、RealPersonaChat の `dialogues/` を含む `real_persona_chat` ディレクトリーを指定します。出力先には新規ディレクトリーを指定します。

```sh
python3.14 scripts/prediction/rebuild_screen_asset.py \
  --prior-asset "$base_dir/prior.tsv.gz" --c-asset "$base_dir/baseline-c.tsv.gz" \
  --kwdlc /path/to/KWDLC-c6ae49d29eca4e1134c6676d682adf5ed6a25f5a \
  --chat /path/to/real-persona-chat-28d0b6b3865b29cabc26c230a2db37cdf315e937/real_persona_chat \
  --output-dir build/screen-prediction-rebuilt
```

基準資産と、原文から集計した `pool.json`（3,512件）の SHA-256 を[固定した値](../scripts/prediction/optimize/selection.json)と照合します。選定済みの連語、遷移の下限と倍率から `screen-v1.tsv.gz` を生成し、同梱データとバイト単位で比較します。集計済みの `pool.json` がある場合は、`--kwdlc` と `--chat` の代わりに `--pool /path/to/pool.json` を指定できます。

```sh
python3.14 -m unittest discover -s scripts -p 'test_screen*asset_test.py'
```

配布物の検査では、予測データと出典・許諾通知を APK・AAB から読み出し、リポジトリーのファイルと照合します。

### #67 の資産を再生成する

旧版の再生成コマンドは基準 C のコミットにあります。`git worktree add --detach /path/to/baseline-c 19e9322dd0bbab3a289d0926c67d55be895399c7` で展開し、その作業ツリーで以下のコマンドを実行します。NWC2010 と IPADIC は事前に用意します。

NWC2010 の3ファイルを以下の名前で同じディレクトリーに保存します。

| 保存名 | 配布元のファイル | SHA-256 |
| --- | --- | --- |
| `1.xz` | [1gms/1gm-0000.xz](https://s3-ap-northeast-1.amazonaws.com/nwc2010-ngrams/word/over999/1gms/1gm-0000.xz) | `64ceb4c2494fb3bb292bcf1270c5ae0c407bae47ab758a49f4c102f02719ce5c` |
| `2.xz` | [2gms/2gm-0000.xz](https://s3-ap-northeast-1.amazonaws.com/nwc2010-ngrams/word/over999/2gms/2gm-0000.xz) | `3f7899c3d7c28385423a5284f41c9a562be025015ce845df38caf9f9734e1187` |
| `3.xz` | [3gms/3gm-0000.xz](https://s3-ap-northeast-1.amazonaws.com/nwc2010-ngrams/word/over999/3gms/3gm-0000.xz) | `8dec643d02d5925567426c2468625c7b572cc3e45975c77b025660934ea682f6` |

EUC-JP 版 IPADIC 2.7.0-20070801 の次の CSV を用意します。Ubuntu 26.04.1 LTS では `mecab-ipadic` パッケージの `/usr/share/mecab/dic/ipadic` にあります。

| IPADIC のファイル | SHA-256 |
| --- | --- |
| `Noun.csv` | `2b3079bc7e30bbd0072d30b0ca859477cc9ca63ab2306f153491ffb97ea13c6e` |
| `Noun.adjv.csv` | `e1be88858408754f45f4f322b15c20c4030e8f60e76af4ad98567bd374a70b4b` |
| `Noun.verbal.csv` | `8cef570bf12a83b8adf569d55921cfd3fa27c769b4e3ed7a3c52d60af28cc2d0` |

短いかな連接の生成では上の `Noun.verbal.csv` と、次の3ファイルを使用します。

| IPADIC の追加ファイル | SHA-256 |
| --- | --- |
| `Auxil.csv` | `076f1efe2f1981a6172dba931e10b8d2e514a2d2814dd64c74e347a62dac462a` |
| `Verb.csv` | `c61a0174fa0081eff979eda28fc74ba4ff3563b723f435d77ea2b378bc1e494f` |
| `Postp.csv` | `09d6c1873321edd52421735302eb800f66ae2d5e5bbcb24d7d88fe4a4ffbbf2e` |

再現を確認した環境は Ubuntu 26.04.1 LTS の Python 3.14.4（`python3.14` パッケージ `3.14.4-1ubuntu0.2`）、zlib 1.3.1（`zlib1g` パッケージ `1:1.3.dfsg+really1.3.1-1ubuntu3.2`）、`mecab-ipadic` パッケージ `2.7.0-20070801+main-3build1` です。Git と Python の標準ライブラリーを使います。Ubuntu 26.04 では以下のパッケージをインストールして環境を用意できます。

```sh
sudo apt-get install git python3.14 zlib1g mecab-ipadic=2.7.0-20070801+main-3build1
python3.14 -c 'import platform, zlib; print(platform.python_version(), zlib.ZLIB_RUNTIME_VERSION)'
```

```sh
python3.14 scripts/prediction/rebuild_screen_asset.py \
  --inputs /path/to/nwc-inputs --ipadic /usr/share/mecab/dic/ipadic \
  --output-dir build/screen-prediction-rebuilt
```

基礎資産は Git の固定コミット `e7426a70e3bcb1680626de855ef687ab26abc564` から取り出します。基礎資産、圧縮状態の NWC2010、IPADIC の CSV の SHA-256 を検証します。新規ディレクトリーにカタカナ予測の配布版を `katakana.tsv.gz` として生成し、その SHA-256 を照合してから短いかな連接を追加します。生成した `screen-v1.tsv.gz` を `HEAD` の同梱データとバイト単位で照合します。標準出力には Python と zlib の版、生成結果の件数と SHA-256、照合結果が表示されます。再実行時は別の新規ディレクトリーを指定します。

浅いクローンなどで基礎資産のコミットが手元にない場合は、固定コミットの履歴を含むクローンから基礎資産を取り出せます。`/path/to/full-clone` をそのクローンのパスに置き換えます。

```sh
base_dir=$(mktemp -d) &&
  git -C /path/to/full-clone show \
    'e7426a70e3bcb1680626de855ef687ab26abc564:core/src/main/resources/se/haya/skk/core/prediction/screen-v1.tsv.gz' \
    > "$base_dir/base.tsv.gz"
```

取り出したファイルを、同じシェルで再生成コマンドの `--base "$base_dir/base.tsv.gz"` に指定します。基礎資産の SHA-256 は `4964571f256601b464e3646a611dc20c8c9c949534d17dc701651c879df7d2d5` です。青空文庫から集計し直す手順もあります。

### 青空文庫から基礎資産を作る

固定版一覧の `lexicon` 行にある XHTML を青空文庫から取得します。生成スクリプトは各ファイルの SHA-256 を照合してから本文を読みます。確認に用いた解析環境は MeCab Ubuntu パッケージ `0.996-15.1build4` と UTF-8 版 IPADIC `2.7.0-20070801+main-3build1` です。解析辞書の場所が異なる環境では `MECAB_IPADIC` を設定します。

```sh
books_dir=$(mktemp -d)
tail -n +2 scripts/prediction/aozora-sources.tsv |
  while IFS="$(printf '\t')" read -r id url sha256 split first_year; do
    if [ "$split" = lexicon ]; then
      curl --fail --location --output "$books_dir/$id.html" "$url" || exit 1
    fi
  done &&
  python3.14 scripts/prediction/build_screen_asset.py \
    --books "$books_dir" --output "$books_dir/base.tsv.gz"
```

生成した `$books_dir/base.tsv.gz` を再生成コマンドの `--base` に指定します。gzip の時刻と内部ファイル名は固定しています。圧縮ライブラリーの版が異なると、圧縮結果や上限内に収録できる件数が変わることがあります。
