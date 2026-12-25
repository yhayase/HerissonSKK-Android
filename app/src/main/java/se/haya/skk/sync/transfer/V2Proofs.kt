package se.haya.skk.sync.transfer

import android.content.SharedPreferences
import java.io.File
import java.security.MessageDigest
import se.haya.skk.sync.shared.V2File

internal class V2Proofs(
    private val binding: String = "", private val prefs: SharedPreferences? = null, metadataDirectory: File? = null,
    val checkActive: () -> Unit = {},
) {
    val metadata = V2MetadataCache(binding, metadataDirectory)
    val journal = V2Journal(binding, prefs)

    // 区画の重複や回収済みの目録が残る場合だけ、直前に検証を終えた一覧の照合値を一つ保存します。
    private var accepted = prefs?.getString("inventory", null)

    fun clear() {
        if (accepted != null) {
            accepted = null
            prefs?.edit()?.remove("inventory")?.apply()
        }
    }

    fun verify(
        dataset: String?, files: List<V2File>, covering: Collection<RemoteRoot>, fresh: Boolean, check: () -> Unit,
    ) {
        if (dataset == null || files.any { (it.version ?: 0) <= 0 }) {
            clear()
            check()
            return
        }
        val hash = MessageDigest.getInstance("SHA-256")
        fun add(value: String) {
            hash.update(value.toByteArray())
            hash.update(0)
        }
        add(binding)
        add(dataset)
        // 名前には期待する長さとダイジェストが含まれます。実際に復旧に使う辞書も固定します。
        for (file in files.sortedBy { it.id }) add("${file.id}:${file.version}:${file.name}")
        for (root in covering.sortedBy { it.id }) add("${root.id}:${root.digest}")
        val inventory = hash.digest().toHexString()
        if (!fresh && accepted == inventory) return
        clear()
        check()
        accepted = inventory
        prefs?.edit()?.putString("inventory", inventory)?.apply()
    }
}
