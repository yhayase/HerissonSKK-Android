package se.haya.skk

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import se.haya.skk.dictionary.DeltaPreview
import se.haya.skk.sync.NetworkWait
import se.haya.skk.sync.NetworkWaitException
import se.haya.skk.sync.SyncConflictException
import se.haya.skk.sync.SyncDisableException
import se.haya.skk.sync.SyncError
import se.haya.skk.sync.SyncMembers
import se.haya.skk.sync.Participation
import se.haya.skk.sync.SyncNetwork
import se.haya.skk.sync.SyncPreview
import se.haya.skk.sync.SyncScheduler
import se.haya.skk.sync.SyncStatus
import se.haya.skk.sync.delta.DeltaMember
import se.haya.skk.sync.drive.DriveAccess
import se.haya.skk.sync.syncError
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

class SyncSettingsActivity : SettingsPageActivity() {
    private lateinit var body: LinearLayout
    private val drive get() = DriveAccess(applicationContext)
    private val executor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private var account: String? = null
    private var authenticating = false
    private var awaitingAuthorization = false
    private var busy = false
    private var renderedStatus: SyncStatus? = null
    private val refresh = object : Runnable {
        override fun run() {
            if (!busy && account == null && renderedStatus != SyncScheduler.status(this@SyncSettingsActivity)) render()
            handler.postDelayed(this, 1000)
        }
    }

    private val accountPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == Activity.RESULT_OK) {
            val selected = drive.accountFrom(it.data)
            if (selected != null) authorize(selected, false) else reset()
        } else reset()
    }
    private val authorization = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        val selected = account
        awaitingAuthorization = false
        if (it.resultCode == Activity.RESULT_OK && selected != null) authorized(selected) else reset()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (16 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
        }
        installSettingsPage("端末間同期", ScrollView(this).apply { addView(body) })
        // 復元された認証画面からの結果だけを引き継ぎます。
        awaitingAuthorization = savedInstanceState?.getBoolean("awaitingAuthorization") == true
        if (awaitingAuthorization) {
            account = savedInstanceState?.getString("account")
            authenticating = savedInstanceState?.getBoolean("authenticating") ?: false
            busy = account != null
        }
        render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (awaitingAuthorization) {
            outState.putBoolean("awaitingAuthorization", true)
            outState.putString("account", account)
            outState.putBoolean("authenticating", authenticating)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        refresh.run()
    }

    override fun onStop() {
        handler.removeCallbacks(refresh)
        super.onStop()
    }

    override fun onDestroy() {
        handler.removeCallbacks(refresh)
        executor.shutdown()
        super.onDestroy()
    }

    private fun text(value: String) {
        body.addView(TextView(this).apply { text = value; textSize = 16f })
    }

    private fun action(label: String, enabled: Boolean = true, onClick: () -> Unit) {
        body.addView(MaterialButton(this).apply {
            text = label
            isEnabled = enabled
            setOnClickListener { onClick() }
        })
    }

    private fun render() {
        body.removeAllViews()
        val status = SyncScheduler.status(this)
        renderedStatus = status
        text(if (status.enabled) "同期は有効です" else "同期は無効です")
        status.account?.let { text("Google アカウント　$it") }
        status.lastSuccess?.let { text("前回の同期成功　${dateTime(it)}") }
        if (status.running) text("同期しています…")
        if (!status.running) status.waiting?.let { text(waitText(it)) }
        status.error?.let {
            text(errorText(it))
            if (it == SyncError.NETWORK || it == SyncError.LOCAL || it == SyncError.CAPACITY) text("自動で再試行します。")
        }
        body.addView(CheckBox(this).apply {
            text = "モバイルネットワークでは同期しない"
            isChecked = SyncScheduler.blockMobile(context)
            isEnabled = !busy && !status.running
            setOnCheckedChangeListener { _, checked ->
                SyncScheduler.setBlockMobile(context, checked)
                render()
            }
        })
        if (!status.enabled) {
            text("Google Drive を使って、自分の端末間で個人辞書・学習履歴と入力設定を同期します。")
            action("同期を設定する", !busy) { consent() }
        } else {
            action("今すぐ同期", !busy && !status.running) { syncNow() }
            if (status.error == SyncError.AUTH) {
                action("Google アカウントを再認証", !busy && !status.running) {
                    status.account?.let { authorize(it, true) }
                }
            }
            if (status.error == SyncError.CONFLICT) {
                action("同期を設定し直す", !busy && !status.running) {
                    MaterialAlertDialogBuilder(this).setMessage("同期を停止し、同じアカウントの共有内容を再確認します。")
                        .setPositiveButton("設定し直す") { _, _ ->
                            work({ SyncScheduler.disable(applicationContext) }) { consent(status.account) }
                        }.setNegativeButton("キャンセル", null).show()
                }
            }
            action("参加端末を管理", !busy && !status.running) { loadMembers() }
            action("同期を停止", !busy) {
                MaterialAlertDialogBuilder(this).setTitle("同期を停止しますか？")
                    .setMessage("この端末の個人辞書や設定、Google Drive の共有データは保持されます。")
                    .setPositiveButton("停止") { _, _ -> work({ SyncScheduler.disable(applicationContext) }) { reset() } }
                    .setNegativeButton("キャンセル", null).show()
            }
        }
        renderPageState(false, busy, if (busy) "処理しています…" else null)
    }

    private fun waitText(reason: NetworkWait) = when (reason) {
        NetworkWait.OFFLINE -> "ネットワークへの接続を待っています。"
        NetworkWait.MOBILE -> "モバイル回線を使用しているため、Wi-Fi または有線接続を待っています。"
        NetworkWait.UNKNOWN -> "回線の種類を確認できないため、Wi-Fi または有線接続を待っています。"
    }

    private fun syncNow() {
        val scope = SyncScheduler.manualScope(this) ?: return
        when (val reason = SyncNetwork(this).waiting()) {
            null -> SyncScheduler.manual(this)
            NetworkWait.OFFLINE -> SyncScheduler.manual(this)
            else -> MaterialAlertDialogBuilder(this)
                .setTitle("この回線で同期しますか？")
                .setMessage("${waitText(reason)}\n${scope.account} の同期で大量の通信が発生し、通信料がかかる場合があります。")
                .setPositiveButton("今回だけ許可") { _, _ -> SyncScheduler.manualOnce(this, scope) }
                .setNegativeButton("キャンセル", null).show()
        }
    }

    private fun consent(requiredAccount: String? = null) {
        MaterialAlertDialogBuilder(this).setTitle("個人データを同期しますか？")
            .setMessage(
                "個人辞書と候補順、変換候補の使用履歴、予測履歴（直前に直接入力した1〜3文字を含みます）、" +
                    "入力規則・句読点・キー割当・補完／予測・候補表示などの共通設定をまとめて同期します。" +
                    "入力内容に由来する情報が含まれます。同期する項目は個別に選べません。\n\n" +
                    "選んだ Google アカウントの Google Drive のアプリ専用領域（appDataFolder）に保存します。" +
                    "保存時の暗号化は Google が管理し、アプリ独自の暗号鍵は使いません。\n\n" +
                    "個人辞書の全置換、完全バックアップの復元、予測履歴の消去は同期する端末にも反映されます。" +
                    "消去を受信するまでに他の端末が記録した予測履歴も消去されます。"
            )
            .setPositiveButton("同意して続ける") { _, _ ->
                if (requiredAccount != null) authorize(requiredAccount, false)
                else runCatching { accountPicker.launch(drive.chooseAccount()) }.onFailure {
                    MaterialAlertDialogBuilder(this).setMessage("Google アカウントを選択できませんでした。")
                        .setPositiveButton("閉じる", null).show()
                }
            }
            .setNegativeButton("キャンセル", null).show()
    }

    private fun authorize(selected: String, reauthorize: Boolean) {
        account = selected
        authenticating = reauthorize
        work({ drive.authorize(selected) }) { pending ->
            if (pending != null) {
                awaitingAuthorization = true
                busy = true
                render()
                try {
                    authorization.launch(IntentSenderRequest.Builder(pending).build())
                } catch (_: RuntimeException) {
                    reset()
                    MaterialAlertDialogBuilder(this).setMessage(errorText(SyncError.AUTH))
                        .setPositiveButton("閉じる", null).show()
                }
            } else authorized(selected)
        }
    }

    private fun authorized(selected: String) {
        if (authenticating) {
            SyncScheduler.manual(this)
            reset()
        } else {
            work({ SyncScheduler.preview(applicationContext, selected) }) { preview ->
                showPreview(preview) { takeShared ->
                    work({ SyncScheduler.connect(applicationContext, preview, takeShared) }) { reset() }
                }
            }
        }
    }

    internal fun showPreview(preview: SyncPreview, connect: (Boolean) -> Unit) {
        val shared = preview.setup.shared
        val summary = buildString {
            append("Google アカウント　${preview.account}\n\nこの端末　${counts(preview.setup.local)}")
            if (shared == null) append("\n共有データはまだありません。")
            else append("\n共有データ　${counts(shared)}")
            when {
                preview.replaceRequired -> append("\n\nこの端末は参加端末から除外されています。共有データで置き換えると再参加できます。")
                preview.linked -> append("\n\n前回の同期からの変更を反映します。")
                preview.pendingMerge -> append("\n\n前回確認した初回の統合を続け、未送信の操作を反映します。")
                shared != null -> append("\n\n初回の統合では、共通設定は共有側を優先します。" +
                    "重複する学習回数は大きい方を引き継ぎ、以後の学習は加算します。")
            }
        }
        val dialog = MaterialAlertDialogBuilder(this).setTitle("同期内容を確認")
            .setMessage(summary)
            .setNegativeButton("キャンセル") { _, _ -> reset() }
            .setOnCancelListener { reset() }
        when {
            preview.replaceRequired -> dialog.setPositiveButton("共有データで置換") { _, _ ->
                confirmReplace(rejoining = true) { connect(true) }
            }
            preview.linked || preview.pendingMerge -> dialog.setPositiveButton("再開時の影響を確認") { _, _ ->
                confirmResume(preview.account) { connect(false) }
            }
            shared == null -> dialog.setPositiveButton("同期を開始") { _, _ -> connect(false) }
            else -> dialog.setPositiveButton("統合して開始") { _, _ -> connect(false) }
        }
        if (shared != null && !preview.linked && !preview.replaceRequired) {
            dialog.setNeutralButton("共有データで置換") { _, _ -> confirmReplace(rejoining = false) { connect(true) } }
        }
        dialog.show()
    }

    private fun confirmReplace(rejoining: Boolean, replace: () -> Unit) {
        MaterialAlertDialogBuilder(this).setTitle("この端末のデータを置き換えますか？")
            .setMessage("この端末の個人辞書と候補順、候補使用履歴、予測履歴、同期対象の設定を共有データで置き換えます。" +
                "この端末だけのデータや未送信の変更は失われます。")
            .setPositiveButton(if (rejoining) "置き換えて再参加" else "置き換えて開始") { _, _ -> replace() }
            .setNegativeButton("キャンセル") { _, _ -> reset() }
            .setOnCancelListener { reset() }.show()
    }

    private fun confirmResume(selected: String, resume: () -> Unit) {
        MaterialAlertDialogBuilder(this)
            .setTitle("全端末への変更を確認して再開しますか？")
            .setMessage(
                "Google アカウント　$selected\n\n" +
                    "停止前に送信待ちだった操作や停止中の操作は、再開すると同期する全端末に反映されます。端末に保存した後で送信に失敗した操作も対象です。\n\n" +
                    "・候補の削除は、候補と関連する学習履歴を削除します。\n" +
                    "・個人辞書の全置換は個人辞書と候補順を置き換えます。\n" +
                    "・完全辞書バックアップの復元は個人辞書と候補順に加え、候補使用履歴と予測履歴も置き換えます。\n" +
                    "・予測履歴の消去は、他の端末が消去を受信するまでに学習した内容も消去します。\n\n" +
                    "未送信の操作を反映したくない場合はキャンセルしてください。"
            )
            .setPositiveButton("全端末に反映して再開") { _, _ -> resume() }
            .setNegativeButton("キャンセル") { _, _ -> reset() }
            .setOnCancelListener { reset() }
            .show()
    }

    private fun loadMembers() {
        work({ SyncScheduler.members(applicationContext) }) { list ->
            render()
            showMembers(list) { actor ->
                work({ SyncScheduler.remove(applicationContext, list, actor) }) { loadMembers() }
            }
        }
    }

    internal fun showMembers(list: SyncMembers, remove: (String) -> Unit) {
        val devices = list.members
        val active = list.participation == Participation.ACTIVE
        val labels = devices.map { member ->
            buildString {
                append(member.name)
                if (member.actor == list.actor) append("（この端末）")
                if (member.removed) append("（除外済み）")
                append("\n${lastContact(member)}")
                if (active && member.recommendRemoval && member.actor != list.actor) {
                    append("\n90日以上接続がありません。今後使わない端末なら除外をおすすめします。")
                }
            }
        }
        val dialog = MaterialAlertDialogBuilder(this).setTitle(if (active) "参加端末" else "参加端末（閲覧のみ）")
            .setPositiveButton("閉じる", null)
        if (list.participation == Participation.PENDING) dialog.setMessage("この端末の初回同期が完了すると、参加端末を確認して除外できます。")
        else if (devices.isEmpty()) dialog.setMessage("参加端末はありません。")
        else {
            val adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, labels) {
                override fun areAllItemsEnabled() = false

                override fun isEnabled(position: Int): Boolean = with(devices[position]) {
                    active && actor != list.actor && !removed
                }
            }
            dialog.setAdapter(adapter) { _, position ->
                if (adapter.isEnabled(position)) confirmRemoval(list, devices[position], remove)
            }
        }
        dialog.show()
    }

    private fun confirmRemoval(list: SyncMembers, member: DeltaMember, remove: (String) -> Unit) {
        MaterialAlertDialogBuilder(this).setTitle("「${member.name}」を同期から除外しますか？")
            .setMessage("${lastContact(member)}\n\n除外した端末の未送信の変更は、他の端末に反映されなくなります。" +
                "再参加するには、その端末の個人辞書・学習履歴・同期対象の設定を共有データで置き換える必要があります。\n\n" +
                "除外した端末に保存済みのデータは残ります。Google アカウントや Google Drive へのアクセス権は取り消されません。")
            .setPositiveButton("端末を除外") { _, _ -> remove(member.actor) }
            .setNegativeButton("キャンセル") { _, _ -> showMembers(list, remove) }
            .setOnCancelListener { showMembers(list, remove) }.show()
    }

    private fun counts(data: DeltaPreview) =
        "個人辞書 ${data.words} 件、使用履歴 ${data.usages} 件、予測履歴 ${data.history} 件"

    private fun lastContact(member: DeltaMember) = "最終接続　${member.lastContact?.let(::dateTime) ?: "不明"}"

    private fun dateTime(time: Long) = DateFormat.getDateTimeInstance().format(Date(time))

    private fun reset() {
        account = null
        authenticating = false
        awaitingAuthorization = false
        busy = false
        render()
    }

    private fun <T> work(operation: () -> T, next: (T) -> Unit) {
        busy = true
        render()
        executor.execute {
            val result = runCatching(operation)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                busy = false
                result.fold(next) { error ->
                    reset()
                    val message = when (error) {
                        is SyncDisableException -> "この端末で同期の停止処理を完了できませんでした。アプリを再起動して同期の状態を確認してください。"
                        is SyncConflictException -> "確認後に同期データが更新されました。内容をもう一度確認してください。"
                        is NetworkWaitException -> waitText(error.reason)
                        is Exception -> errorText(syncError(error))
                        else -> errorText(SyncError.LOCAL)
                    }
                    MaterialAlertDialogBuilder(this).setMessage(message).setPositiveButton("閉じる", null).show()
                }
                renderPageState(false, busy, if (busy) "処理しています…" else null)
            }
        }
    }

    private fun errorText(error: SyncError): String = when (error) {
        SyncError.CAPACITY -> "Google Drive の空き容量が不足しています。空き容量を増やしてください。"
        SyncError.AUTH -> "Google Drive の認証を確認してください。"
        SyncError.KEY, SyncError.DATA -> "共有データを読み取れませんでした。旧形式の暗号化データのみがあるか、" +
            "新旧の形式が混在しているか、共有データが破損している可能性があります。旧形式のデータは保持され、自動移行は行われません。"
        SyncError.NETWORK -> "通信できませんでした。再試行してください。"
        SyncError.LOCAL -> "端末のデータを読み込み・保存できませんでした。"
        SyncError.CONFLICT -> "同期中にデータが更新されました。共有内容を再確認してください。"
    }
}
