# Drive での管理情報の公開試験

[同期設計](drive-sync-design.md)の成立条件を、別々の Android 端末から同じ appDataFolder を使って調べます。実機での結果はまだありません。通常のテスト実行時はスキップします。試験に成功しても製品の公開方式は変わりません。

## 準備

- 個人データのない初期化済みの試験端末を2台と、廃棄できる同一の Google テストアカウントを用意します。同期設定自体が通常の同期データを作成するため、普段使う端末やアカウントでは実行しないでください。試験コードはアカウントが使い捨てかどうかを判別できません。
- Google Play 開発者サービス、Drive API、アプリのパッケージと署名に対応する Android OAuth クライアントが必要です。両端末とホストの時計を同期します。試験中は通信可能な Wi-Fi を使います。試験リクエストは自動同期の回線設定を経由しません。
- JDK 17 で次を実行します。A と B はそれぞれの adb シリアルに置き換えます。両方に同じビルドを入れます。

```bash
./gradlew --offline :app:assembleDebug :app:assembleDebugAndroidTest
A=serialA
B=serialB
for device in "$A" "$B"; do
  adb -s "$device" install -r app/build/outputs/apk/debug/app-debug.apk
  adb -s "$device" install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
done
```

両端末の「端末間同期」で A、B の順に「同期を設定する」を完了します。表示されたアカウントが両方とも試験用であることを確認します。試験は接続済みアカウントについてアプリの AuthorizationClient から drive.appdata の認可を取得します。アカウント名、復旧キー、トークンをコマンドに渡しません。

## 実行

Linux の Bash で次を定義します。試行ごとに新しい run を使います。後日の再試験には同じ run と端末の対応を使います。試験用ファイル名は `publication-probe-<run>-` で始まり、通常の同期一覧の検索条件 `herisson-sync-v1-` には一致しません。端末間では試験専用の index ファイルで事前発行 ID を共有します。

```bash
run=$(tr -d - < /proc/sys/kernel/random/uuid)
probe() {
  local device=$A
  if [[ $1 == B ]]; then device=$B; fi
  adb -s "$device" shell am instrument -w -r \
    -e class se.haya.skk.sync.DrivePublicationProbe \
    -e driveProbe disposable-account -e runId "$run" \
    -e client "$1" -e phase "$2" -e startMs "${3:-0}" \
    se.haya.skk.test/androidx.test.runner.AndroidJUnitRunner
}
```

各段階で `OK (1 test)` と操作結果を確認します。失敗、スキップ、タイムアウトがあればそこで停止します。競合試験は両方の出力を区別できるようにします。

```bash
probe A prepare
probe B cross
start=$(( $(date +%s%3N) + 30000 ))
probe A race "$start" | sed 's/^/A /' &
job=$!
probe B race "$start" | sed 's/^/B /'
wait "$job"
```

- prepare で A が6個の ID を事前発行し、1個で index を作成します。cross で B が A の発行した別の ID を使って作成し、本文と一覧を照合します。
- race では同一 ID に異なる本文を送ります。両方の作成開始から POST 応答までの区間が重なり、一方だけが HTTP 200、他方が 409 で、両端末の「確定端末」が 200 の端末と一致することを確認します。時刻は Unix ミリ秒です。重ならなかった場合は新しい run で prepare からやり直します。端末での区間の重なりだけではサーバー内部の処理順は分かりません。
- 一覧はページ送りし、同名の重複や ID 不一致、不完全な検索結果を失敗とします。「一覧確認」は検索開始から発見までの経過時間です。作成から最初の検索までの時間は含みません。最大30回、未発見なら1秒間隔で確認します。直接取得と一覧の結果が違う場合はその時刻も記録します。

応答消失と送信中断にはそれぞれ専用の ID を使います。次の順に別々のプロセスで実行します。

```bash
probe A lost
probe A cut
probe B recover
```

lost では固定長の要求を最後まで書いてから応答を読まずに切断します。cut では同じ形式の要求を本文の途中まで書いてフラッシュし、宣言した長さに達する前に閉じます。いずれも端末側での操作です。実際にサーバーに届いたバイト数や、切断時点での処理完了は保証できません。

recover は各 ID の本文を直接取得します。200 なら元の本文と完全一致することを確認し、404 の場合だけ同じ ID、名前、本文で一度再送します。再送が 200 または 409 でも、直接取得した本文が一覧確認の前後で完全一致し、一覧でも同じ ID の1件だけが見えることが必要です。空や部分的な本文、取得不能、再利用不能は失敗です。別 ID への切り替えや上書きは行いません。lost が初回 404 の場合、作成済みの応答消失は未確認です。新しい run で再試験します。

時間を置き、両端末から同じ要求を再送します。両方が 409 で、確定端末が当初と同じことを確認します。次に A が cross の名前、ID、本文を照合してその1件だけを完全削除します。

```bash
probe A retry
probe B retry
probe A delete
```

削除の直後と後日、B から削除済み ID に別の本文を送ります。直接取得が前後とも 404、一覧が空、再作成が 409 であることを確認します。再作成が成功したら削除済み ID の再使用を防げません。その他の拒否応答は原因を調べるまで判定を保留します。

```bash
probe B reuse
```

長期間保存した未使用 ID も調べます。例えば発行から90日後に次を一度だけ実行します。短期試験と長期試験には別の run を使います。

```bash
probe B aged
```

発行からの実経過時間、削除からの実経過時間、各操作の HTTP 状態、両端末の確定結果、一覧確認時間を記録します。端末の時計変更では代用できません。アカウント情報や認証情報、ファイル ID、本文、端末ログは共有しません。長期試験を終えたら残りの試験ファイルは専用アカウントごと廃棄します。有限回の観測だけでは ID の永久的な再利用禁止は保証できません。成立条件が未確認の間は管理情報の自動削除と複数端末からの公開を有効にしません。
