package se.haya.skk.testeditor

internal class UiAutomationStartup<T>(
    private val now: () -> Long,
    private val waitForNextObservation: (Long) -> Unit,
    private val connect: () -> T,
    private val report: (String) -> Unit,
) {
    fun await(timeoutMs: Long): T {
        val started = now()
        val failures = mutableListOf<RuntimeException>()
        var attempts = 0
        var last = "未観測"
        do {
            attempts++
            try {
                val connection = connect()
                val elapsed = now() - started
                if (elapsed > timeoutMs) {
                    last = "${elapsed}ms に接続を確認しました"
                    break
                }
                if (failures.isNotEmpty()) {
                    report("UiAutomation の接続が復帰しました（試行=$attempts、経過=${elapsed}ms、" +
                        "初回の失敗=${failures.first().message}）")
                }
                return connection
            } catch (failure: RuntimeException) {
                if (!isConnectionPending(failure)) throw failure
                failures += failure
                last = failure.message.orEmpty()
            }
            val remaining = timeoutMs - (now() - started)
            if (remaining <= 0) break
            waitForNextObservation(minOf(100, remaining))
        } while (now() - started < timeoutMs)
        val timeout = AssertionError("UiAutomation の接続（期待=アクセシビリティサービスが応答、" +
            "最終観測=$last、試行=$attempts、待機=${now() - started}ms、期限=${timeoutMs}ms）",
            failures.firstOrNull())
        failures.drop(1).filter { it !== failures.first() }.distinct().forEach(timeout::addSuppressed)
        throw timeout
    }

    private fun isConnectionPending(error: RuntimeException): Boolean {
        val message = error.message.orEmpty()
        // API 30 は接続通知の待機で時間切れになっても、その後に同じ接続が有効になる場合があります。
        return error.cause == null && (message.startsWith("Error while connecting UiAutomation") ||
            message.startsWith("UiAutomation not connected") ||
            message == "アクセシビリティサービスの接続情報がまだありません")
    }
}
