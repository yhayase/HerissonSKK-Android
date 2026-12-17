package se.haya.skk.core

/** 入力方式ごとに適用する予測と学習の設定です。 */
data class PredictionOptions(
    val vocabulary: Boolean = false,
    val context: Boolean = false,
    val direct: Boolean = false,
    val continuation: Boolean = false,
    val katakana: Boolean = false,
    /** 予測履歴への記録を許可します。既存の履歴は予測が有効なら参照します。 */
    val learning: Boolean = false,
) {
    val enabled: Boolean get() = vocabulary || context || direct || continuation || katakana || learning

    companion object {
        val TRADITIONAL = PredictionOptions()
        val EXTENDED = PredictionOptions(
            vocabulary = true, context = true, direct = true, continuation = true, katakana = true, learning = true,
        )
    }
}
