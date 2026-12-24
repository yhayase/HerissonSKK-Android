package se.haya.skk

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.WindowManager
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import se.haya.skk.sync.NetworkWait
import se.haya.skk.sync.NetworkWaitException
import se.haya.skk.sync.SyncNetwork
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import se.haya.skk.core.sync.SyncChanges
import se.haya.skk.core.sync.SyncCodec
import se.haya.skk.core.sync.SyncData
import se.haya.skk.core.sync.SyncMerge
import se.haya.skk.dictionary.DictionaryRuntime
import se.haya.skk.settings.SyncSettings
import se.haya.skk.sync.JoinEvidenceWriteException
import se.haya.skk.sync.SyncConfirmation
import se.haya.skk.sync.SyncConflictException
import se.haya.skk.sync.SyncDisableException
import se.haya.skk.sync.SyncError
import se.haya.skk.sync.SyncScheduler
import se.haya.skk.sync.SyncStatus
import se.haya.skk.sync.remoteDigest
import se.haya.skk.sync.syncError
import se.haya.skk.sync.drive.DriveAccess
import se.haya.skk.sync.drive.DriveAuthException
import se.haya.skk.sync.drive.DriveDataException
import se.haya.skk.sync.drive.DriveKeyException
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
        // 復元された認証画面からの結果だけを引き継ぎます。復旧キーは保存しません。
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
        status.lastSuccess?.let { text("前回の同期成功　${DateFormat.getDateTimeInstance().format(Date(it))}") }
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
            if (status.error == SyncError.KEY || status.error == SyncError.CONFLICT) {
                action("同期を設定し直す", !busy && !status.running) {
                    MaterialAlertDialogBuilder(this).setMessage("同期を停止し、同じアカウントの共有内容を再確認します。")
                        .setPositiveButton("設定し直す") { _, _ ->
                            work({ SyncScheduler.disable(applicationContext) }) { consent(status.account) }
                        }.setNegativeButton("キャンセル", null).show()
                }
            }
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
                "個人辞書、候補の使用履歴、予測用の個人統計（直接入力した末尾1〜3文字を含みます）、入力規則・句読点・キー・補完／予測・候補表示の設定を同期します。入力内容に由来する情報が含まれます。Google Drive に暗号化して保存し、同じ Google アカウントと復旧キーを使う端末で共有します。\n\n" +
                    "同期を有効にすると、初回の統合が終わる前でも、他の端末で行った次の操作がこの端末に反映されます。\n" +
                    "・個人辞書の全置換で候補と候補順が置き換わります。完全復元では候補使用履歴と予測履歴も置き換わります。同期の確認後に手動で登録した未送信の候補は残ります。\n" +
                    "・予測履歴の消去で、この端末が消去を受信するまでに学習した予測履歴も失われます。"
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
        } else work({ drive.prepare(selected) }) { generated -> keyDialog(selected, generated) }
    }

    private fun keyDialog(selected: String, generated: String?) {
        val input = EditText(this).apply {
            hint = "復旧キー"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@SyncSettingsActivity).apply {
                text = if (generated == null) "他の端末で保存した復旧キーを入力してください。"
                    else "復旧キーを安全な場所に保存し、確認のため入力してください。失うと暗号化した共有データを復元できなくなります。\n\n$generated"
                if (generated != null) setTextIsSelectable(true)
            })
            addView(input)
        }
        val dialog = MaterialAlertDialogBuilder(this).setTitle("復旧キー")
            .setView(content)
            .setPositiveButton("確認") { _, _ ->
                val entered = input.text.toString().trim()
                input.text.clear()
                if (generated != null && generated != entered) {
                    MaterialAlertDialogBuilder(this).setMessage("復旧キーが一致しません。")
                        .setPositiveButton("入力し直す") { _, _ -> keyDialog(selected, generated) }
                        .setNegativeButton("キャンセル") { _, _ -> reset() }
                        .setOnCancelListener { reset() }.show()
                } else preview(selected, generated, entered)
            }.setNegativeButton("キャンセル") { _, _ -> reset() }
            .setOnCancelListener { reset() }.create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
    }

    private data class Preview(val local: SyncData, val merged: SyncData, val shared: SyncData?,
                               val confirmation: SyncConfirmation, val linked: Boolean)

    private fun preview(selected: String, generated: String?, entered: String) {
        val binding = try {
            drive.previewBinding(selected, generated, entered)
        } catch (_: DriveKeyException) {
            reset()
            MaterialAlertDialogBuilder(this).setMessage(errorText(SyncError.KEY))
                .setPositiveButton("閉じる", null).show()
            return
        }
        val attempt = SyncScheduler.beginSetup(applicationContext, binding) ?: return reset()
        work({
            val remoteBytes = drive.preview(selected, generated, entered)
            val remote = remoteBytes.map(SyncCodec::decode)
            val snapshot = DictionaryRuntime.get(applicationContext).syncSnapshot()
            val local = snapshot.data.copy(settings = SyncSettings.read(applicationContext))
            val linked = snapshot.accountBinding == attempt.binding
            val join = if (linked) null else SyncScheduler.joinStore(applicationContext)
                .preview(binding, snapshot.revision, remote)
            val confirmation = SyncConfirmation(snapshot.revision, SyncScheduler.settingsDigest(local.settings),
                remoteDigest(remoteBytes), attempt, join = join)
            val changes = join?.let { it.evidence.filter(remote, snapshot.changesSince(it.revision)) } ?: SyncChanges()
            val merged = SyncMerge.merge("preview", null, local, remote, changes,
                confirmedJoin = !linked, joinEvidence = join?.evidence).data
            val shared = if (remote.isEmpty()) null else
                SyncMerge.merge("preview", null, SyncData(), remote, takeShared = true).data
            if (!linked) SyncSettings.validate(applicationContext, local.settings, merged.settings)
            Preview(local, merged, shared, confirmation, linked)
        }) { (local, merged, shared, confirmation, linked) ->
            val resuming = linked || confirmation.join?.resuming == true
            val summary = buildString {
                append("Google アカウント　$selected\n\nこの端末　${counts(local)}")
                if (!linked) append("\n統合後　${counts(merged)}")
                if (shared != null) append("\n共有データ　${counts(shared)}")
                if (linked) append("\n前回の同期からの変更を反映します。")
                else if (resuming) append("\n最初の統合確認後に行った未送信の操作を反映します。")
                else if (shared != null) append("\n初回の統合では設定は共有側を優先し、重複する予測統計は大きい方の件数を使います。")
            }
            val dialog = MaterialAlertDialogBuilder(this).setTitle("同期内容を確認")
                .setMessage(summary)
                .setPositiveButton(when { resuming -> "再開時の影響を確認"; shared == null -> "同期を開始"; else -> "統合して開始" }) { _, _ ->
                    if (resuming) confirmResume(selected, confirmation.join?.missingEvidence == true) {
                        connect(selected, generated, entered, false, confirmation.copy(resumeConfirmed = true))
                    } else connect(selected, generated, entered, false, confirmation)
                }.setNegativeButton("キャンセル") { _, _ -> reset() }
                .setOnCancelListener { reset() }
            if (shared != null && !linked) dialog.setNeutralButton("共有データで置換") { _, _ ->
                MaterialAlertDialogBuilder(this).setTitle("この端末のデータを置き換えますか？")
                    .setMessage("この端末だけにある個人辞書、学習履歴、同期対象設定は失われます。")
                    .setPositiveButton("置き換えて開始") { _, _ -> connect(selected, generated, entered, true, confirmation) }
                    .setNegativeButton("キャンセル") { _, _ -> reset() }
                    .setOnCancelListener { reset() }.show()
            }
            dialog.show()
        }
    }

    // 端末内で確定後に送信だけ失敗した場合、操作記録が消えていても未送信の置換が残ります。
    internal fun confirmResume(selected: String, missingEvidence: Boolean = false, resume: () -> Unit) {
        val warning = if (missingEvidence) {
            "前回の確認記録を読み取れないため、今回の共有内容を基準に統合します。" +
                "他の端末で履歴を消去したり辞書を置換・復元したりしていても、この端末に残る古い候補や履歴が全端末に戻ることがあります。" +
                "前回の確認後にこの端末で削除した候補は、" +
                "他の端末でその後に再登録された場合も、今回確認した共有データから削除されることがあります。\n\n"
        } else ""
        MaterialAlertDialogBuilder(this)
            .setTitle("全端末への変更を確認して再開しますか？")
            .setMessage(
                "Google アカウント　$selected\n\n" + warning +
                    "停止前に送信待ちだった操作や停止中の操作は、再開すると同期する全端末に反映されます。端末に保存した後で送信に失敗した操作も対象です。\n\n" +
                    "・候補の削除は、候補と関連する学習履歴を削除します。\n" +
                    "・個人辞書の全置換は個人辞書と候補順を置き換えます。\n" +
                    "・完全辞書バックアップの復元は個人辞書と候補順に加え、候補使用履歴と予測履歴も置き換えます。\n" +
                    "・予測履歴の消去は、他の端末が消去を受信するまでに学習した内容も消去します。\n\n" +
                    "これらの操作後に他の端末で加えた変更も失われることがあります。" +
                    "既存の候補を残すには、個人辞書の取り込み時にマージを選んでください。" +
                    "未送信の操作を反映したくない場合はキャンセルしてください。"
            )
            .setPositiveButton("全端末に反映して再開") { _, _ -> resume() }
            .setNegativeButton("キャンセル") { _, _ -> reset() }
            .setOnCancelListener { reset() }
            .show()
    }

    private fun connect(selected: String, generated: String?, entered: String, replace: Boolean,
                        confirmation: SyncConfirmation) {
        work({
            SyncScheduler.connect(applicationContext, selected, generated, entered, replace, confirmation)
        }) { reset() }
    }

    private fun counts(data: SyncData) =
        "個人辞書 ${data.candidates.size} 件、使用履歴 ${data.usage.size} 件、予測統計 ${data.history.size} 件"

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
                        is SyncConflictException -> "確認後にデータが更新されました。同期を有効にする前に、もう一度内容を確認してください。"
                        is se.haya.skk.sync.drive.DriveCapacityException -> errorText(SyncError.CAPACITY)
                        is DriveAuthException -> errorText(SyncError.AUTH)
                        is DriveKeyException -> errorText(SyncError.KEY)
                        is DriveDataException, is IllegalArgumentException -> errorText(SyncError.DATA)
                        is NetworkWaitException -> waitText(error.reason)
                        is JoinEvidenceWriteException, is java.io.IOException -> errorText(syncError(error))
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
        SyncError.KEY -> "復旧キーを確認してください。"
        SyncError.DATA -> "共有データを読み取れませんでした。"
        SyncError.NETWORK -> "通信できませんでした。再試行してください。"
        SyncError.LOCAL -> "端末のデータを読み込み・保存できませんでした。"
        SyncError.CONFLICT -> "同期中にデータが更新されました。共有内容を再確認してください。"
    }
}
