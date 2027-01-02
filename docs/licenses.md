# ライセンスの適用範囲と出典

HerissonSKK 本体の独自コードと独自文書には [MIT ライセンス](../LICENSE)が適用されます。アプリ同梱の同一本文は [`HerissonSKK-MIT.txt`](../core/src/main/resources/META-INF/HerissonSKK-MIT.txt)です。ハリネズミのアプリアイコンは MIT の対象外で、[アイコンの利用条件](../core/src/main/resources/META-INF/icon-usage.txt)が適用されます。第三者ライブラリ・資料と外部辞書にはそれぞれの条件が残ります。アプリ内の「その他」→「ライセンス」から適用範囲、第三者通知、Apache、ICU、GPLv2 の本文、外部辞書の説明をオフラインで確認できます。

## 第三者ライブラリ

リリース時の依存物、正確な座標・版、出典と条件の正本はアプリ同梱の[第三者通知](../core/src/main/resources/META-INF/third-party-notices.txt)です。現在の通知は AndroidX、Material Components、Kotlin、ICU4J、Android-Iconics と Google Material Typeface 等を含みます。依存版の選択元はビルド定義です。通知に記載する Apache License 2.0 の対象物には [Apache 本文](../core/src/main/resources/META-INF/Apache-2.0.txt)を、ICU4J には [ICU の本文・第三者通知](../core/src/main/resources/META-INF/icu-LICENSE.txt)を収録します。第三者部分の条件を本体 MIT に置き換えません。

特定の依存グラフと成果物に対する確認方法・結果・ハッシュは[ライセンス監査資料](audit/README.md)に残します。調査時点の一覧は、変更後の依存物や公開 AAB を自動的に保証しません。POM のライセンス欄だけで判断しにくい `com.google.guava:listenablefuture:1.0` は、親 POM と[公式ソースのヘッダー](https://raw.githubusercontent.com/google/guava/v26.0/android/guava/src/com/google/common/util/concurrent/ListenableFuture.java)も根拠にしています。ICU の原文にある GPL の記載は ICU4C 用ファイルに関するもので、ICU4J 全体を GPL とする記載ではありません。

## 文字コード対応表

EUC-JIS-2004 の復号には Project X0213 の[対応表](https://x0213.org/codetable/euc-jis-2004-std.txt)（2009 年 5 月 3 日版）を同梱しています。この表は自由な利用・変更・配布が許可されており、原表の著作権表示と許諾文を保持します。[原表](../core/src/main/resources/se/haya/skk/core/dictionary/euc-jis-2004-std.txt)は変更せず、取得元・SHA-256 と許諾原文を [Project X0213 の通知](../core/src/main/resources/META-INF/Project-X0213.txt)に記録します。独自の復号コードには本体の MIT ライセンスが適用されますが、表の許諾を MIT へ置き換えません。GPL の実装や対応表は同梱していません。

## 画面キーボードの予測データ

拡張予測の設計で参考にした Akaza の手法、予備実験で使用した公開統計、配布版とのコーパスの共通点は[先行事例と謝辞](screen-prediction-data.md#先行事例と謝辞)に記載しています。

画面用の予測には、青空文庫で著作権が切れている作品の本文から集計した語彙・頻度と、日本語ウェブコーパス 2010（NWC2010）の形態素 N-gram 集計から抽出したカタカナ語・遷移を同梱します。NWC2010 の配布元は N-gram 版の二次配布を認めています。[青空文庫収録ファイルの取り扱い規準](https://www.aozora.gr.jp/guide/kijyunn.html) [NWC2010 の利用条件](https://www.s-yata.jp/corpus/nwc2010/ngrams/)

京都大学ウェブ文書リードコーパス（KWDLC）と RealPersonaChat は、同梱するひらがな列と遷移の集計に使いました。配布資産に収録するのは、選定した文字列と集計値です。収録した文字列には、元の短い発話全体と一致するものがあります。元の記事や対話を文書単位で収録する項目はなく、元の出現順、文書や発話の ID、話者との対応も記録していません。KWDLC の配布元は収録記事の著作権者から許諾を取得していないことを明記しています。RealPersonaChat の出典と CC BY-SA 4.0 の条件は同梱の通知にも記載します。[KWDLC の利用上の注意](https://github.com/ku-nlp/KWDLC/blob/c6ae49d29eca4e1134c6676d682adf5ed6a25f5a/README.md#notes) [RealPersonaChat のライセンス](https://github.com/nu-dialogue/real-persona-chat/blob/28d0b6b3865b29cabc26c230a2db37cdf315e937/LICENSE)

「その他」→「ライセンス」→「画面キーボードの予測データ」で作品・著者・底本・入力・校正の出典、コーパスの出典と利用条件、生成時に使用する IPADIC の許諾原文を確認できます。解析器と辞書ファイルは生成環境で使います。独自の補足語彙と生成スクリプトには本体と同じ MIT ライセンスを適用します。作品の固定版、集計・配布対象、確認方法は[予測データの生成](screen-prediction-data.md)に記録します。[同梱の通知](../core/src/main/resources/META-INF/Screen-Prediction.txt)

## 外部辞書

公式カタログの S、L、人名、地名辞書には GPL-2.0-or-later、郵便番号辞書データには public domain の指定があります。郵便番号辞書を生成するプログラムの GPL と、生成後の辞書データの指定は区別します。[アプリ同梱の外部辞書説明](../core/src/main/resources/META-INF/external-dictionaries.txt)に取得元と表示を記載しています。取得時点のファイル、ヘッダー、ハッシュ、文字コードと条件の根拠は[辞書出典資料](audit/dictionary-sources.md)から確認できます。取得 URL が将来返すファイルは変わり得るため、その資料だけで端末ごとの取得版を保証しません。

公式辞書は現行 APK に同梱せず、利用者の端末から配布元へ直接接続して取得します。初回の S 辞書取得は製品が開始する操作であり、任意の持込み辞書と同じ扱いにはしません。辞書の GPL を独立した本体コードへ一律に適用する必要はないと判断していますが、辞書本文や変換済み辞書を今後同梱・転載・加工配布する場合は、その版の著作権、許諾、無保証表示、変更表示、GPL 本文、対応ソースの提供条件を別途確認します。更新される URL の提示だけを、配布した版の対応ソースの証拠にしません。[公式配布案内](https://skk-dev.github.io/dict/)と[辞書の編集・配布条件](https://github.com/skk-dev/dict/blob/master/committers.md)を参照してください。

## アイコンとソースの由来

アプリアイコンの原本、APK 内の画像、掲載画像に適用する条件と、Google Material アイコンの出典は[アイコンの出典](icon-provenance.md)に記載しています。DDSKK、AndroidSKK、ブラウザ版は挙動・互換性の参考資料です。参照実装のライセンスを本体へ転用せず、コードの複製と動作の独立実装を区別します。AZIK の規則と由来は[AZIK 仕様](azik-profile.md)を参照してください。Unicode の試験データと Gradle Wrapper も第三者部分であり、本体の独自コード・文書と同一の許諾表示にはしません。

コードの類似性は機能上の入出力一致だけから断定できません。[SCANOSS による限定照合](audit/scanoss-20260923.md)と[追加確認](audit/scanoss-20260923-followup.md)は、対象版・検出内容・判断根拠・未確認範囲を記録しています。調査はコード全体の独立性を無条件に証明しません。

## 配布時の確認

依存物、アイコン、辞書の同梱範囲を変更したら、ビルド定義、通知、許諾原文、アプリ内表示、公開成果物を照合します。`scripts/verify-local.py` はルート MIT と同梱本文の一致、およびライセンスリソースの収録を確認します。版固有の検査と配布手順は[配布・更新](distribution.md)に従います。アプリ利用時のデータの扱いは[プライバシーポリシー](site/privacy-policy.html)が正本です。
