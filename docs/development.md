# 開発ガイド

## 開発環境と構成

JDK 17、Android SDK Platform 36、Build Tools 35.0.0、Python 3 とリポジトリの Gradle Wrapper を使います。SDK の場所は各自の Git 管理外 `local.properties` の `sdk.dir` または `ANDROID_HOME` で指定します。`core` は Android に依存しない入力・辞書契約、`app` は IME・設定・保存・Android 接続、`test-editor` は別アプリとの入力試験を担当します。Gradle 9.1.0、Android Gradle Plugin 8.13.2、Kotlin Gradle Plugin 2.3.21 を使い、Java と Kotlin の JVM ターゲットは 17 です。現行の `minSdk`、`compileSdk`、`targetSdk`、依存版は各モジュールの Gradle 定義を確認します。

Gradle は JDK 17 のみでも実行できます。CI と同じ JDK 25 で Gradle を実行する場合は、コンパイルとホストテスト用の JDK 17 も必要です。Gradle の実行に使う JDK のインストール先を `JAVA_HOME` に設定し、その `bin` を `PATH` の先頭に追加します。JDK 17 は Gradle の Java toolchain に自動検出される場所にインストールします。自動検出されない場合は、JDK 17 のインストール先を `JAVA_HOME_17_X64` に設定し、Gradle ユーザーホーム（既定は `~/.gradle`）の `gradle.properties` に `org.gradle.java.installations.fromEnv=JAVA_HOME_17_X64` を追加します。下のコマンドで Gradle の Launcher JVM と Daemon JVM が選択した JDK の版（17 または 25）であることと、Java toolchain の一覧に JDK 17 があることを確認します。

```sh
./gradlew --version
./gradlew -q javaToolchains
./gradlew :core:test
./gradlew :app:testDebugUnitTest -Probolectric.enabledSdks=26
./gradlew :app:lintDebug :app:assembleDebug \
  :test-editor:lintDebug :test-editor:assembleDebug :test-editor:assembleDebugAndroidTest
python3 scripts/verify-local.py
```

`verify-local.py` は単体・ホスト試験、Lint、配布物の通知・権限を検査し、結果を `build/reports/local-verification/` へ保存します。既存キャッシュだけで実行する場合は `--offline` を付けます。debug APK は `app/build/outputs/apk/debug/app-debug.apk` に生成します。

別アプリとの入力経路を専用エミュレーターで確認する場合は、APK を作成してからシリアルを指定します。Android SDK の Command-line Tools と端末試験では、必要に応じて JDK 17 を使用します。

```sh
./gradlew :app:assembleDebug :test-editor:assembleDebug :test-editor:assembleDebugAndroidTest
python3 scripts/test-emulator.py --serial emulator-5554
```

入力確認と instrumentation は IME とは別の `test-editor` アプリで動作します。日常利用データのない専用エミュレーターを指定します。ランナーは試験中だけ対象 IME を選択し、終了時に元の入力方法へ戻します。終了後は復元結果を確認します。実機はこのランナーの対象外です。エミュレーターでは「入力モード・候補を表示する」を有効にします（初期値）。APK の再導入でも設定は残るため、無効にしたままだと準備待ちが失敗します。

上の単体試験とビルドは Android の実入力配送を検証しません。専用エミュレーターでの入力、辞書、表示、更新試験は[検証手順](validation-plan.md)と各ランナーの `--help` を参照します。指定する端末のシリアルを確認し、試験前後の IME・辞書・設定の復元結果を確認します。実機の性能は[起動・打鍵測定](performance.md)、辞書は[辞書性能測定](dictionary-performance.md)、同一 package・署名の APK 更新は[更新検証](upgrade-validation.md)に従います。実機、エミュレーター、Robolectric の結果は区別します。

## Pull Request の CI

`main` 宛ての PR では、マージ予定のコミットで依存関係を準備し、アプリと試験用エディターの debug APK と instrumentation APK を 1 回の準備ジョブでビルドします。準備後にホスト検証とエミュレーターでの端末試験を並行実行します。必須チェックの `Android CI` は、準備とホスト検証（ビルド・単体試験・Lint）の両方の成功を条件とします。端末試験は実行と結果の記録を続け、当面はマージの必須条件から外します。間欠失敗は [Issue #19](https://github.com/yhayase/HerissonSKK-Android/issues/19) で追跡します。

準備ジョブとホスト検証ジョブは、Ubuntu 24.04 のランナーに導入済みの JDK 25 で Gradle を実行し、JDK 17 を Java toolchain として検出できるよう設定します。SDK の準備とエミュレーターでの端末試験には JDK 17 を使います。

準備ジョブは、同じ PR の Gradle の外部依存と Robolectric の JAR をキャッシュから復元します。キャッシュがない場合や一部不足している場合は、必要な依存関係を取得します。Gradle Wrapper は準備ジョブごとに公式配布元から取得した ZIP を固定の SHA-256 で検証し、展開した配布物を同じ実行のホスト検証へ渡します。CI では Maven Central の依存を Google Cloud の公開ミラーからのみ取得し、Android Gradle Plugin や AndroidX などの依存には Google Maven を使います。Robolectric の API 26・30・35 用 JAR は、キャッシュから復元した場合もサイズと固定の SHA-256 を検証します。依存バージョンを変更するときは、Gradle の検証メタデータ `gradle/verification-metadata.xml` と、Robolectric に該当する場合は `scripts/prepare-ci-robolectric.py` の JAR 情報を確認して更新します。

準備ジョブから受け取ったアーカイブは、展開前に検証対象 SHA とアーカイブの SHA-256 を照合します。ホスト検証は準備済みの Gradle 依存と Robolectric JAR で `verify-local.py` を `--offline` で実行し、準備済みの debug APK を検査します。release・benchmark APK と release AAB はホスト検証でビルドします。端末試験は受け取った 4 つの APK を使い捨ての API 30 エミュレーターに導入します。

端末試験では、CI と手元で共通の Linux x86_64 専用 SDK を使います。Android Emulator、Platform Tools、Command-line Tools、API 30 の Google APIs x86_64 システムイメージは版と配布アーカイブの SHA-256 を固定しています。毎回、ハードウェアキーボードを有効にした新しい `pixel_2` の AVD を作成し、起動した端末のビルドフィンガープリントを記録します。固定する版、SHA-256、ビルドフィンガープリントは[固定 SDK のマニフェスト](../scripts/pinned-android-sdk.json)で管理します。

端末試験ではホスト側の仮想キーボードデバイスを使い、物理キー経由の入力・Unicode、入力設定・候補・タッチ・テンキー・登録画面、240 dp 幅・文字倍率 1.3 の表示、辞書と SAF、完全バックアップの復元とプロバイダー障害を検証します。

Actions の `android-prepare-…` 成果物には依存関係の準備と端末試験用 APK のビルドログ、`android-host-verification-…` にはホスト検証の結果と各モジュールのレポート、`android-ci-…` には固定 SDK の情報、端末の API とビルドフィンガープリント、試験ごとの JSON・ログ、instrumentation 出力、logcat、各モジュールの端末試験レポートが含まれます。端末試験の失敗時は、取得できた画面とウィンドウ情報も保存します。`running` のままの JSON は、その試験の途中で実行が中断したことを示します。検証記録には PR 先端 SHA と検証対象 SHA を収録します。記録と受け渡し用の成果物はどちらも 7 日間保持します。受け渡し用の成果物が失効した場合は、準備を含む全ジョブを再実行します。

手元で CI と同じ端末試験を実行するには、Linux x86_64 ホストから `/dev/kvm` を読み書きできることを確認します。`verify-local.py` で試験に必要な 4 つの APK をビルドし、普段使う Android SDK とは別のディレクトリに固定 SDK を準備してから端末試験を実行します。

```sh
python3 scripts/verify-local.py
python3 scripts/prepare-pinned-android-sdk.py --sdk-root build/pinned-android-sdk
python3 scripts/run-pinned-android-e2e.py --sdk-root build/pinned-android-sdk
```

SDK の ZIP は、既定で SDK の配置先に `-downloads` を付けた隣のディレクトリに保存します。`--download-dir` で SDK の配置先の外にある別のキャッシュ先を指定できます。

試験ランナーは端末の起動からログの回収、終了までを行います。既定の記録先は `build/reports/android-ci/` です。以前の端末試験の記録がある出力先を指定すると、試験開始前にエラーになります。続けて実行するときは、`--report-dir build/reports/android-ci/run-2` などで実行ごとに別のディレクトリを指定します。

同じ固定 SDK で一部のスイートを確認するには、`--suite` をスイートごとに指定します。スイート名は `python3 scripts/test-ci-emulator.py --help` で確認できます。

## 変更と検証

変更する振る舞いの期待結果は[要件](requirements.md)、[互換性仕様](compatibility.md)、担当する[設計](README.md)から決めます。参照実装の出力や変更中のコードを、そのまま期待値にしません。正常系に加え、取消、入力先の変更、遅い応答、保存失敗など変更範囲に関係する境界を検証します。既存データを扱う試験は独立した fixture を使い、失敗時の復旧も成功条件に含めます。

関連試験、必要な結合試験、Lint、ビルドを実行し、結果を対象コミット・成果物と結び付けて PR に記録します。テスト件数や網羅率だけを品質の判定にしません。入力消失、二重確定、誤送信、別の入力欄への誤挿入、辞書破損などの重大な回帰は解消してから完了とします。合格済みの無関係な試験を、成果物ハッシュが変わったという理由だけで繰り返す必要はありません。

## 文書の更新

利用者の操作は[利用手順](usage.md)、要求は[要件](requirements.md)、観察可能な操作差は[互換性仕様](compatibility.md)、内部契約と採用理由は担当設計、検証方法は[検証手順](validation-plan.md)、公開方法は[配布手順](distribution.md)を正本とします。要件の F／S／N／I／U などの識別子を維持し、他文書には必要な要約とリンクだけを置きます。試験対応表は要件と試験の関係を示し、現行版での合格宣言には使いません。

作業経緯、担当者・モデル、日々の成功件数や次の作業は docs に追記しません。未解決の個別事項は Issue、変更と検証結果は PR・CI の成果物、公開版固有の判断は対象版のリリース記録に置きます。ライセンス・出典の版付き証拠は[監査資料](audit/README.md)で保持します。文書の末尾に日付付きの進捗を積まず、読者に必要な現行の説明を更新します。
