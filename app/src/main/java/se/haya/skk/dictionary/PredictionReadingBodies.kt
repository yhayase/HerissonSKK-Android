package se.haya.skk.dictionary

import android.database.sqlite.SQLiteDatabase
import se.haya.skk.core.PredictionCancellation

internal const val PREDICTION_READING_BATCH_SIZE = 16
private const val MAX_PREFETCH_ROWS = 256

internal fun predictionSourceScope(includePredictionOnlySources: Boolean): String =
    if (includePredictionOnlySources) "s.enabled=1" else "s.enabled=1 AND s.prediction_only=0"

internal enum class PredictionBodyKind(
    val from: String,
    val where: String,
    val columns: List<String>,
    val chargedColumns: Int,
    val batchOrder: String,
    val singleOrder: String = batchOrder,
) {
    CANDIDATE(
        "dictionary_candidates c INDEXED BY candidates_key_lookup JOIN dictionary_sources s ON c.source_id=s.source_id",
        "c.date_expression=0",
        listOf("c.source_id", "c.candidate_text", "c.annotation", "c.okuri_condition", "c.entry_section", "c.annotation_is_personal"),
        4, "c.entry_key,c.source_id,c.ordinal", "s.source_kind,s.source_order,c.ordinal",
    ),
    SUPPRESSION(
        "candidate_suppressions c INDEXED BY suppressions_key_lookup LEFT JOIN dictionary_sources s ON c.source_id=s.source_id",
        "c.date_expression=0",
        listOf("c.source_id", "c.candidate_text", "c.okuri_condition"), 3, "c.entry_key,c.source_id",
    ),
    USAGE(
        "candidate_usage c", "c.date_expression=0",
        listOf("c.template_text", "c.okuri_condition", "c.committed_text", "c.last_used_sequence"),
        3, "c.entry_key,c.template_text,c.okuri_condition,c.committed_text",
    ),
}

internal data class PredictionBodyRow(val values: List<String?>, val chars: Long)

/** 先読みは行数と文字数を制限し、読みの完了が確認できた行だけを再利用します。 */
internal class PredictionReadingBodies(
    private val database: SQLiteDatabase,
    private val charLimit: Int,
    private val sourceOrder: Map<String, Int>,
    private val sourceScope: String,
    private val usageScope: String,
    private val usageArgs: List<String>,
) {
    private val buffered = mutableMapOf<PredictionBodyKind, Map<String, List<PredictionBodyRow>>>()

    fun prefetch(keys: List<String>, remainingWork: Int) {
        buffered.clear()
        if (keys.isEmpty()) return
        val rowLimit = minOf(MAX_PREFETCH_ROWS, remainingWork)
        for (kind in PredictionBodyKind.entries) {
            val rows = keys.associateWith { mutableListOf<PredictionBodyRow>() }.toMutableMap()
            var count = 0
            var chars = 0L
            read(kind, keys, rowLimit + 1) { key, row ->
                if (++count > rowLimit || chars + row.chars > charLimit) {
                    // SQL の BINARY 順で途中まで読んだため、現在以降の読みは個別取得へ戻します。
                    val keyBytes = key.toByteArray(Charsets.UTF_8)
                    rows.keys.removeAll { compareUtf8(it.toByteArray(Charsets.UTF_8), keyBytes) >= 0 }
                    false
                } else {
                    rows.getValue(key) += row
                    chars += row.chars
                    true
                }
            }
            if (kind == PredictionBodyKind.CANDIDATE) {
                rows.values.forEach { group -> group.sortBy { sourceOrder.getValue(it.values[0]!!) } }
            }
            buffered[kind] = rows
        }
    }

    fun visit(kind: PredictionBodyKind, key: String, limit: Int, consume: (PredictionBodyRow) -> Unit) {
        val rows = buffered[kind]?.get(key)
        if (rows != null) {
            rows.forEach(consume)
        } else {
            read(kind, listOf(key), limit) { _, row -> consume(row); true }
        }
    }

    private fun read(kind: PredictionBodyKind, keys: List<String>, limit: Int, consume: (String, PredictionBodyRow) -> Boolean) {
        // UTF-8 のバイト数が UTF-16 上限の3倍を超える本文は、確実に文字数上限を超えます。
        // その本文自体を CursorWindow へ展開せず、読みが実際に訪問された時点で上限を判定します。
        val bytes = kind.columns.take(kind.chargedColumns).joinToString("+") { "COALESCE(length(CAST($it AS BLOB)),0)" }
        val oversized = "($bytes)>${charLimit * 3L}"
        val columns = kind.columns.mapIndexed { index, column ->
            if (index < kind.chargedColumns) {
                "CASE WHEN length(CAST($column AS BLOB))>${charLimit * 3L} THEN NULL ELSE $column END"
            } else column
        }.joinToString(",")
        val placeholders = keys.joinToString(",") { "?" }
        val order = if (keys.size == 1) kind.singleOrder else kind.batchOrder
        val scope = when (kind) {
            PredictionBodyKind.CANDIDATE -> " AND $sourceScope"
            PredictionBodyKind.SUPPRESSION -> " AND (s.source_id IS NULL OR ($sourceScope))"
            PredictionBodyKind.USAGE -> usageScope
        }
        predictionRead(database,
            "SELECT c.entry_key,$oversized,$columns FROM ${kind.from} WHERE ${kind.where}$scope AND c.entry_key IN ($placeholders) ORDER BY $order LIMIT $limit",
            (if (kind == PredictionBodyKind.USAGE && usageArgs.isNotEmpty()) usageArgs + keys else keys).toTypedArray(),
        ) { cursor ->
            while (cursor.moveToNext()) {
                PredictionCancellation.check()
                val key = cursor.getString(0)
                val row = if (cursor.getInt(1) != 0) {
                    PredictionBodyRow(emptyList(), charLimit.toLong() + 1)
                } else {
                    val values = kind.columns.indices.map { index ->
                        if (cursor.isNull(index + 2)) null else cursor.getString(index + 2)
                    }
                    PredictionBodyRow(values, key.length.toLong() + values.take(kind.chargedColumns).sumOf { it?.length?.toLong() ?: 0 })
                }
                if (!consume(key, row)) break
            }
        }
    }

    private fun compareUtf8(left: ByteArray, right: ByteArray): Int {
        for (index in 0 until minOf(left.size, right.size)) {
            val result = (left[index].toInt() and 255).compareTo(right[index].toInt() and 255)
            if (result != 0) return result
        }
        return left.size.compareTo(right.size)
    }
}
