package se.haya.skk.dictionary

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.Closeable
import java.io.OutputStream
import java.net.URI
import se.haya.skk.core.sync.SyncChanges
import se.haya.skk.core.sync.SyncData
import se.haya.skk.sync.PendingBaseline
import se.haya.skk.core.dictionary.BackupRecord
import se.haya.skk.core.dictionary.BackupSummary
import se.haya.skk.core.dictionary.CompleteDictionaryBackupCodec
import java.util.Collections
import se.haya.skk.core.CompletionQuery
import se.haya.skk.core.CompletionScope
import se.haya.skk.core.CompletionException
import se.haya.skk.core.CompletionFailure
import se.haya.skk.core.PredictionCancellation
import se.haya.skk.core.PredictionCandidate
import se.haya.skk.core.PredictionHistoryTarget
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.PredictionQuery
import se.haya.skk.core.PredictionSearchFailure
import se.haya.skk.core.PredictionSearchResult
import se.haya.skk.core.PredictionCandidateCollector
import se.haya.skk.core.predictionCandidateRetainedChars
import se.haya.skk.core.dictionary.DictionaryUnavailableException
import se.haya.skk.core.dictionary.DictionaryUnavailableReason
import se.haya.skk.core.dictionary.CompositeSkkDictionary
import se.haya.skk.core.dictionary.CandidateSelection
import se.haya.skk.core.dictionary.SkkDictionaryCandidate
import se.haya.skk.core.dictionary.SkkDictionaryCodec
import se.haya.skk.core.dictionary.SkkDictionaryDocument
import se.haya.skk.core.dictionary.SkkDictionaryEncoding
import se.haya.skk.core.dictionary.SkkDictionaryEntry
import se.haya.skk.core.dictionary.SkkDictionarySection
import se.haya.skk.core.dictionary.SkkDictionarySource
import se.haya.skk.core.dictionary.SuppressedDictionaryCandidate

enum class DictionarySourceKind { PERSONAL, SYSTEM }

data class DictionarySourceInfo(
    val id: String,
    val name: String,
    val kind: DictionarySourceKind,
    val generation: Long,
    val enabled: Boolean,
    val order: Int,
    val originUrl: String? = null,
    val predictionOnly: Boolean = false,
)

/** 同じ読み取り時点で固定した個人辞書書き出しと、テキストへ含めない抑止件数です。 */
class PersonalDictionaryExport(bytes: ByteArray, val excludedSuppressionCount: Int) {
    private val encoded = bytes.copyOf()
    val bytes: ByteArray get() = encoded.copyOf()

    init {
        require(excludedSuppressionCount >= 0) { "非表示候補件数が不正です" }
    }
}

internal data class DictionaryReadStats(
    val metadataReads: Long,
    val keyReads: Long,
    val prefixReads: Long,
    val fullSnapshotReads: Long,
)

/** 確定した履歴の可視行の差分です。使用順を詰め直した場合は再読み込みが必要です。 */
internal data class HistoryDelta(
    val baseRevision: Long,
    val targetRevision: Long,
    val upserts: List<PredictionHistoryEntry>,
    val removed: List<PredictionHistoryEntry>,
    val invalidate: Boolean,
    val syncDeadline: SyncDeadline?,
)

/** 候補行を読まずに固定する公開世代です。 */
data class DictionaryMetadata(
    val sources: List<DictionarySourceInfo>,
    val revision: Long,
    val allowFallback: Boolean,
)

/** 一回のキー検索で固定した、複合辞書へ渡す読み取り専用スナップショットです。 */
class DictionaryLookupSnapshot(
    val personal: SkkDictionarySource?,
    systems: List<SkkDictionarySource>,
    suppressions: List<CandidateSuppressionInfo> = emptyList(),
    storedSourceIds: Set<String> = systems.map { it.id }.toSet() + listOfNotNull(personal?.id),
    val dictionaryRevision: Long = 0,
    val allowFallback: Boolean = true,
) {
    val storedSourceIds: Set<String> = Collections.unmodifiableSet(HashSet(storedSourceIds))
    val systems: List<SkkDictionarySource> = Collections.unmodifiableList(ArrayList(systems))
    val suppressions: List<CandidateSuppressionInfo> =
        Collections.unmodifiableList(ArrayList(suppressions))

    fun asComposite(fallbackSystems: List<SkkDictionarySource> = emptyList()): CompositeSkkDictionary =
        CompositeSkkDictionary(personal, systems + if (allowFallback) fallbackSystems.filterNot { it.id in storedSourceIds } else emptyList(), suppressions.map { suppression ->
            suppression.key.let {
                SuppressedDictionaryCandidate(it.sourceId, it.entryKey, it.templateText, it.okuriCondition, it.dateExpression)
            }
        })
}

enum class DictionaryWritePoint {
    AFTER_ROWS_CHANGED,
    BEFORE_PUBLICATION,
}

fun interface DictionaryWriteFailpoint {
    fun hit(point: DictionaryWritePoint)
}

/** 実 SQLite 接続へ故障条件を設定する Android 試験専用の継ぎ目です。 */
internal fun interface DictionaryDatabaseConfigurator {
    fun configure(database: SQLiteDatabase)
}

class StaleDictionaryGenerationException(
    val sourceId: String,
    val expected: Long,
    val actual: Long,
) : IllegalStateException("辞書世代が更新されています: $sourceId (expected=$expected, actual=$actual)")

class DictionaryDatabaseCorruptionException : SQLiteException("辞書データベースが破損しています")

/**
 * Android SQLite に公開済み辞書を保存します。
 *
 * すべての公開メソッドはブロッキング I/O です。呼出側がバックグラウンドスレッドで実行し、
 * 解析・検証済みの [SkkDictionaryDocument] だけを渡します。このクラスはスレッドを生成しません。
 */
class SQLiteDictionaryRepository internal constructor(
    context: Context,
    databaseName: String = DEFAULT_DATABASE_NAME,
    private val failpoint: DictionaryWriteFailpoint,
    databaseConfigurator: DictionaryDatabaseConfigurator,
    private val syncEnabled: () -> Boolean = { false },
    private val pendingMerge: () -> Boolean = { false },
) : Closeable {
    constructor(
        context: Context,
        databaseName: String = DEFAULT_DATABASE_NAME,
        failpoint: DictionaryWriteFailpoint = DictionaryWriteFailpoint { },
    ) : this(context, databaseName, failpoint, DictionaryDatabaseConfigurator { })

    private val helper = Helper(context.applicationContext, databaseName, databaseConfigurator)

    private var closed = false
    private var metadataReads = 0L
    private var keyReads = 0L
    private var prefixReads = 0L
    private var fullSnapshotReads = 0L
    internal val readStats: DictionaryReadStats
        @Synchronized get() = DictionaryReadStats(metadataReads, keyReads, prefixReads, fullSnapshotReads)

    /** 同じ ID のシステム辞書だけを、新しい世代へ原子的に置き換えます。 */
    @Synchronized
    fun importSystem(
        id: String,
        name: String,
        document: SkkDictionaryDocument,
        expectedGeneration: Long? = null,
        originUrl: String? = null,
    ): DictionarySourceInfo {
        require(id.isNotBlank() && id != PERSONAL_SOURCE_ID) { "システム辞書IDが不正です" }
        require(name.isNotBlank()) { "システム辞書名は空にできません" }
        require(originUrl == null || isValidStoredOrigin(originUrl)) { "辞書の取得元 URI が不正です" }
        return replaceDocument(id, name, DictionarySourceKind.SYSTEM, document, expectedGeneration, originUrl)
    }

    /** 指定した世代のシステム辞書だけを削除し、他の辞書と優先順は変更しません。 */
    @Synchronized
    fun removeSystem(id: String, expectedGeneration: Long): DictionarySourceInfo {
        require(id != PERSONAL_SOURCE_ID) { "個人辞書は削除できません" }
        val database = helper.writableDatabase
        return database.inTransaction {
            val source = requireSource(database, id)
            require(source.kind == DictionarySourceKind.SYSTEM) { "システム辞書ではありません" }
            checkGeneration(source, expectedGeneration)
            check(database.delete(TABLE_SOURCES, "$COLUMN_ID = ?", arrayOf(id)) == 1)
            failpoint.hit(DictionaryWritePoint.AFTER_ROWS_CHANGED)
            failpoint.hit(DictionaryWritePoint.BEFORE_PUBLICATION)
            source
        }
    }

    /** 個人辞書全体を、新しい世代へ原子的に置き換えます。 */
    @Synchronized
    fun replacePersonal(
        document: SkkDictionaryDocument,
        expectedGeneration: Long? = null,
    ): DictionarySourceInfo = replaceDocument(
        PERSONAL_SOURCE_ID,
        PERSONAL_SOURCE_NAME,
        DictionarySourceKind.PERSONAL,
        document,
        expectedGeneration,
        null,
    )

    /** 取り込み側を先頭にし、既存だけの候補を後ろへ残して個人辞書を更新します。 */
    @Synchronized
    fun mergePersonal(
        document: SkkDictionaryDocument,
        expectedGeneration: Long? = null,
    ): DictionarySourceInfo {
        SkkDictionaryCodec.validate(document)
        val database = helper.writableDatabase
        return database.inTransaction {
            val current = requireSource(database, PERSONAL_SOURCE_ID)
            checkGeneration(current, expectedGeneration)
            // 取込対象外の順位は共有済みのため維持し、対象の読みだけを現在の先頭より上に置きます。
            val maximum = maximumEntryRank(database, PERSONAL_SOURCE_ID)
            document.entries.forEachIndexed { index, entry ->
                val previous = readEntries(database, PERSONAL_SOURCE_ID, entry.key)
                val merged = mergeEntries(listOf(entry), previous)
                database.delete(TABLE_CANDIDATES,
                    "$COLUMN_SOURCE_ID=? AND $COLUMN_ENTRY_KEY=? AND $COLUMN_ENTRY_RANK<=?",
                    arrayOf(PERSONAL_SOURCE_ID, entry.key, maximum.toString()))
                val rank = Math.addExact(maximum, (document.entries.size - index).toLong())
                insertRows(database, PERSONAL_SOURCE_ID, merged, rank)
                database.dirtyReading(entry.key)
            }
            val revision = database.advanceSyncRevision()
            if (syncEnabled()) {
                val batch = SyncBatch(database, revision, EXPLICIT_DELAY)
                for (entry in document.entries) {
                    for (candidate in entry.candidates) {
                        batch.candidate(entry.key, candidate)
                        if (batch.complete) break
                    }
                    if (batch.complete) break
                }
            }
            failpoint.hit(DictionaryWritePoint.AFTER_ROWS_CHANGED)
            val published = publishNextGeneration(database, current)
            failpoint.hit(DictionaryWritePoint.BEFORE_PUBLICATION)
            published
        }
    }

    /** 最新の個人辞書の一見出しだけを更新し、登録・学習候補を先頭へ移します。 */
    fun promotePersonalCandidate(
        key: String,
        candidate: SkkDictionaryCandidate,
        historyTarget: PredictionHistoryTarget? = null,
        section: SkkDictionarySection? = null,
        explicitlyRegistered: Boolean = false,
        mayWrite: () -> Boolean = { true },
    ): DictionarySourceInfo =
        promotePersonalCandidateWithSchedule(key, candidate, historyTarget, section, explicitlyRegistered, mayWrite).first

    @Synchronized
    internal fun promotePersonalCandidateWithSchedule(
        key: String,
        candidate: SkkDictionaryCandidate,
        historyTarget: PredictionHistoryTarget?,
        section: SkkDictionarySection?,
        explicitlyRegistered: Boolean,
        mayWrite: () -> Boolean,
        selection: CandidateSelection? = null,
        approvedImmutableSources: Map<String, Long> = emptyMap(),
    ): Pair<DictionarySourceInfo, SyncDeadline?> {
        val incoming = SkkDictionaryEntry(key, listOf(candidate), section ?: SkkDictionarySection.infer(key))
        // 公開されたモデルを直接渡す経路でも、不正な辞書値を永続化しません。
        SkkDictionaryCodec.validate(SkkDictionaryDocument(listOf(incoming), SkkDictionaryEncoding.UTF8))
        val database = helper.writableDatabase
        return database.inTransaction {
            if (!mayWrite()) throw PersonalDataPolicyRejectedException()
            if (!explicitlyRegistered && selection != null) {
                validateLearningOrigins(database, selection, approvedImmutableSources)
            }
            val current = requireSource(database, PERSONAL_SOURCE_ID)
            val previous = readEntries(database, PERSONAL_SOURCE_ID, key)
            val retainedSection = previous.firstOrNull()?.section ?: incoming.section
            val merged = mergeEntries(listOf(SkkDictionaryEntry(key, listOf(candidate), retainedSection)), previous)
            val rank = Math.addExact(maximumEntryRank(database, PERSONAL_SOURCE_ID), 1L)
            database.delete(TABLE_CANDIDATES,
                "$COLUMN_SOURCE_ID = ? AND $COLUMN_ENTRY_KEY = ?", arrayOf(PERSONAL_SOURCE_ID, key))
            insertRows(database, PERSONAL_SOURCE_ID, merged, rank)
            database.dirtyReading(key)
            if (explicitlyRegistered && database.revivesDeletedWord(key, candidate)) {
                // 再登録そのものに伴う使用を記録する前に、削除後の通常学習を破棄します。
                deleteOriginLearning(database, UsageDeletionIdentity(key, candidate.text, candidate.okuriCondition, candidate.dateExpression))
            }
            val syncRevision = database.advanceSyncRevision()
            historyTarget?.let { recordPredictionUsage(database, it, syncRevision) }
            val schedule = if (syncEnabled()) {
                val batch = SyncBatch(database, syncRevision, if (explicitlyRegistered) EXPLICIT_DELAY else LEARNING_DELAY)
                batch.candidate(key, candidate)
                historyTarget?.let { batch.usage(it) }
                batch.reservation()
            } else null
            if (explicitlyRegistered) {
                database.trackSyncCandidate(syncRevision, true, key, candidate, retainedSection)
            }
            failpoint.hit(DictionaryWritePoint.AFTER_ROWS_CHANGED)
            val published = publishNextGeneration(database, current)
            failpoint.hit(DictionaryWritePoint.BEFORE_PUBLICATION)
            published to schedule
        }
    }

    /** 辞書の全置換を受け取ったときは、置換前の候補を戻さずに使用履歴だけを保存します。 */
    @Synchronized
    internal fun recordPredictionUsage(target: PredictionHistoryTarget, mayWrite: () -> Boolean): SyncDeadline? {
        val database = helper.writableDatabase
        return database.inTransaction {
            if (!mayWrite()) throw PersonalDataPolicyRejectedException()
            val revision = database.advanceSyncRevision()
            recordPredictionUsage(database, target, revision)
            val schedule = if (syncEnabled()) SyncBatch(database, revision, LEARNING_DELAY).run {
                usage(target)
                reservation()
            } else null
            failpoint.hit(DictionaryWritePoint.AFTER_ROWS_CHANGED)
            schedule
        }
    }

    private fun SyncBatch.usage(target: PredictionHistoryTarget) =
        record("usage", target.readingKey, target.templateText, target.okuriCondition,
            target.dateExpression.toString(), target.committedText)

    /** 入力先へ受理された候補の予測順位を、通常学習と同じトランザクションで更新します。 */
    private fun recordPredictionUsage(database: SQLiteDatabase, target: PredictionHistoryTarget, revision: Long) {
        require(target.readingKey.isNotEmpty() && target.templateText.isNotEmpty() && target.committedText.isNotEmpty())
        val current = database.rawQuery(
            "SELECT $COLUMN_USAGE_SEQUENCE FROM $TABLE_METADATA WHERE singleton=1", null,
        ).use { cursor -> check(cursor.moveToFirst()); cursor.getLong(0) }
        val spacing = if (database.scalar("SELECT EXISTS(SELECT 1 FROM delta_state WHERE bucket='live')") != 0L &&
            current <= Long.MAX_VALUE - USAGE_GAP) USAGE_GAP else 1L
        val next = Math.addExact(current, spacing)
        database.execSQL(
            "UPDATE $TABLE_METADATA SET $COLUMN_USAGE_SEQUENCE=? WHERE singleton=1", arrayOf(next),
        )
        val values = ContentValues().apply {
            put(COLUMN_ENTRY_KEY, target.readingKey)
            put(COLUMN_TEMPLATE_TEXT, target.templateText)
            put(COLUMN_OKURI, target.okuriCondition ?: NO_OKURI)
            put(COLUMN_COMMITTED_TEXT, target.committedText)
            put(COLUMN_LAST_USED_SEQUENCE, next)
            put(COLUMN_DATE_EXPRESSION, if (target.dateExpression) 1 else 0)
        }
        values.put("delta_revision", revision)
        check(database.insertWithOnConflict(TABLE_USAGE, null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
    }

    /** 個人辞書を UTF-8、BOM なし、LF、末尾改行ありの SKK テキストへ書き出します。 */
    @Synchronized fun exportPersonal(): ByteArray = exportPersonalWithMetadata().bytes

    /** 個人候補行と、同じ読み取りトランザクションで数えた非出力の抑止件数を返します。 */
    @Synchronized
    fun exportPersonalWithMetadata(): PersonalDictionaryExport {
        val database = helper.readableDatabase
        return database.inReadTransaction {
            val entries = readEntries(database, PERSONAL_SOURCE_ID)
            PersonalDictionaryExport(
                SkkDictionaryCodec.encodeUtf8(SkkDictionaryDocument(entries, SkkDictionaryEncoding.UTF8)),
                database.rawQuery("SELECT COUNT(*) FROM $TABLE_SUPPRESSIONS", null).use { cursor ->
                    check(cursor.moveToFirst())
                    Math.toIntExact(cursor.getLong(0))
                },
            )
        }
    }

    @Synchronized
    fun listSources(): List<DictionarySourceInfo> {
        val database = helper.readableDatabase
        return database.inReadTransaction { querySources(database) }
    }

    /** 固定した表示候補の全保存由来を、一つの世代変更として削除・抑止します。 */
    @Synchronized
    fun deleteCandidate(
        request: DeleteCandidateRequest,
        approvedImmutableSources: Map<String, Long>,
        mayWrite: () -> Boolean = { true },
    ): DictionarySourceInfo {
        val immutableApprovals = approvedImmutableSources.toMap()
        require(immutableApprovals.none { (id, generation) ->
            id.isBlank() || id == PERSONAL_SOURCE_ID || generation < 0
        }) {
            "組み込み辞書の承認表が不正です"
        }
        val database = helper.writableDatabase
        return database.inTransaction {
            if (!mayWrite()) throw PersonalDataPolicyRejectedException()
            val personal = requireSource(database, PERSONAL_SOURCE_ID)
            checkGeneration(personal, request.expectedPersonalGeneration)
            validateDeletionOrigins(database, request.origins, immutableApprovals)

            val syncRevision = database.advanceSyncRevision()
            val enabled = syncEnabled()
            // 初回統合を確認した後の停止中も、送信を予約せずに削除だけを記録します。
            val trackDeletion = enabled || pendingMerge()
            if (enabled) {
                val batch = SyncBatch(database, syncRevision, EXPLICIT_DELAY)
                for (origin in request.origins) {
                    batch.record("candidate", origin.entryKey, origin.templateText, origin.okuriCondition,
                        origin.dateExpression.toString())
                }
            }
            request.origins.filter { it.kind == CandidateOriginKind.PERSONAL }
                .groupBy { it.entryKey }
                .forEach { (entryKey, origins) ->
                    database.dirtyReading(entryKey)
                    val removed = origins.map { CandidateIdentity(it.templateText, it.okuriCondition, it.dateExpression) }.toSet()
                    val previous = readEntries(database, PERSONAL_SOURCE_ID, entryKey).singleOrNull()
                        ?: throw CandidateOriginMismatchException()
                    val retained = previous.candidates.filterNot {
                        CandidateIdentity(it.text, it.okuriCondition, it.dateExpression) in removed
                    }
                    if (previous.candidates.size - retained.size != removed.size) {
                        throw CandidateOriginMismatchException()
                    }
                    previous.candidates.filter {
                        CandidateIdentity(it.text, it.okuriCondition, it.dateExpression) in removed
                    }.forEach { database.trackSyncCandidate(syncRevision, false, entryKey, it, previous.section, trackDeletion) }
                    val rank = entryRank(database, PERSONAL_SOURCE_ID, entryKey) ?: throw CandidateOriginMismatchException()
                    database.delete(
                        TABLE_CANDIDATES,
                        "$COLUMN_SOURCE_ID = ? AND $COLUMN_ENTRY_KEY = ?",
                        arrayOf(PERSONAL_SOURCE_ID, entryKey),
                    )
                    if (retained.isNotEmpty()) {
                        insertRows(database, PERSONAL_SOURCE_ID, listOf(SkkDictionaryEntry(entryKey, retained, previous.section)), rank)
                    }
                }

            request.origins.filter { it.kind != CandidateOriginKind.PERSONAL }.forEach { origin ->
                insertSuppression(database, origin.suppressionKey())
            }
            // 表示候補の全由来を削除・抑止した時点で、元候補に結び付く展開済み履歴も破棄します。
            request.origins.map { it.usageDeletionIdentity() }.distinct().forEach { deleteOriginLearning(database, it) }
            failpoint.hit(DictionaryWritePoint.AFTER_ROWS_CHANGED)
            val published = publishNextGeneration(database, personal)
            failpoint.hit(DictionaryWritePoint.BEFORE_PUBLICATION)
            published
        }
    }

    /** 復元画面に必要な抑止と対応する個人辞書世代を一つの読み取りで返します。 */
    @Synchronized
    fun listCandidateSuppressions(): CandidateSuppressionSnapshot {
        val database = helper.readableDatabase
        return database.inReadTransaction {
            CandidateSuppressionSnapshot(
                requireSource(database, PERSONAL_SOURCE_ID).generation,
                readSuppressions(database, null),
            )
        }
    }

    /** 完全一致する抑止一件だけを復元し、個人辞書世代を進めます。 */
    @Synchronized
    fun restoreCandidateSuppression(
        key: CandidateSuppressionKey,
        expectedPersonalGeneration: Long,
    ): DictionarySourceInfo {
        val database = helper.writableDatabase
        return database.inTransaction {
            val personal = requireSource(database, PERSONAL_SOURCE_ID)
            checkGeneration(personal, expectedPersonalGeneration)
            val deleted = database.delete(
                TABLE_SUPPRESSIONS,
                suppressionWhereClause(),
                suppressionWhereArgs(key),
            )
            if (deleted != 1) throw CandidateSuppressionMissingException()
            failpoint.hit(DictionaryWritePoint.AFTER_ROWS_CHANGED)
            val published = publishNextGeneration(database, personal)
            failpoint.hit(DictionaryWritePoint.BEFORE_PUBLICATION)
            published
        }
    }

    /** システム辞書の有効状態を保存します。個人辞書は常に有効です。 */
    @Synchronized
    fun setSourceEnabled(id: String, enabled: Boolean) {
        require(id != PERSONAL_SOURCE_ID) { "個人辞書は無効にできません" }
        val database = helper.writableDatabase
        database.inTransaction {
            val source = requireSource(database, id)
            require(source.kind == DictionarySourceKind.SYSTEM) { "システム辞書ではありません" }
            updateSource(database, source.copy(enabled = enabled))
        }
    }

    /** 全システム辞書 ID を優先順に指定し、重複や欠落を拒否します。 */
    @Synchronized
    fun setSystemOrder(ids: List<String>) {
        require(ids.distinct().size == ids.size) { "辞書順に重複があります" }
        val database = helper.writableDatabase
        database.inTransaction {
            val current = querySources(database).filter { it.kind == DictionarySourceKind.SYSTEM }
            require(ids.toSet() == current.map { it.id }.toSet()) { "辞書順には全システム辞書を一度ずつ指定します" }
            ids.forEachIndexed { order, id ->
                val values = ContentValues().apply { put(COLUMN_ORDER, order) }
                check(database.update(TABLE_SOURCES, values, "$COLUMN_ID = ?", arrayOf(id)) == 1)
            }
        }
    }

    /** 設定画面の編集を一つの DB トランザクションで確定します。失敗時は全操作を取り消します。 */
    @Synchronized
    fun applySettingsEdits(edits: List<DictionarySettingsEdit>, baselineSystems: List<DictionarySourceInfo>) {
        if (edits.isEmpty()) return
        val database = helper.writableDatabase
        database.inTransaction {
            // 個別操作の入れ子トランザクションは外側の確定まで永続化されません。
            if (edits.any { it is DictionarySettingsEdit.ImportSystem || it is DictionarySettingsEdit.RemoveSystem ||
                    it is DictionarySettingsEdit.SetEnabled || it is DictionarySettingsEdit.SetPredictionOnly ||
                    it is DictionarySettingsEdit.SetOrder }) {
                check(querySources(database).filter { it.kind == DictionarySourceKind.SYSTEM } == baselineSystems) {
                    "システム辞書は編集開始後に変更されました"
                }
            }
            var personalChanged = false
            edits.forEach { edit ->
                when (edit) {
                    is DictionarySettingsEdit.ImportSystem -> importSystem(
                        edit.id, edit.name, edit.document, edit.expectedGeneration, edit.originUrl)
                    is DictionarySettingsEdit.RemoveSystem -> removeSystem(edit.id, edit.expectedGeneration)
                    is DictionarySettingsEdit.ReplacePersonal -> {
                        replacePersonal(edit.document, if (personalChanged) null else edit.expectedGeneration)
                        personalChanged = true
                    }
                    is DictionarySettingsEdit.MergePersonal -> {
                        mergePersonal(edit.document, if (personalChanged) null else edit.expectedGeneration)
                        personalChanged = true
                    }
                    is DictionarySettingsEdit.SetEnabled -> setSourceEnabled(edit.id, edit.enabled)
                    is DictionarySettingsEdit.SetPredictionOnly, is DictionarySettingsEdit.SetOrder -> Unit
                }
            }
            edits.filterIsInstance<DictionarySettingsEdit.SetPredictionOnly>().forEach { edit ->
                val source = requireSource(database, edit.id)
                require(source.kind == DictionarySourceKind.SYSTEM) { "システム辞書ではありません" }
                updateSource(database, source.copy(predictionOnly = edit.predictionOnly))
            }
            edits.filterIsInstance<DictionarySettingsEdit.SetOrder>().lastOrNull()?.let { setSystemOrder(it.ids) }
        }
    }

    /** 有効な辞書について [key] の行だけを索引検索し、検索開始時の世代と順を固定します。 */
    @Synchronized
    fun lookup(key: String, expectedRevision: Long? = null): DictionaryLookupSnapshot {
        check(!closed) { "辞書保管庫は閉じています" }
        keyReads++
        val database = helper.readableDatabase
        return database.inReadTransaction {
            checkReadRevision(database, expectedRevision)
            readSnapshot(database, key)
        }
    }

    /** 明示的な書き出し・検証用です。起動・学習・通常検索には使用しません。 */
    @Synchronized
    fun loadSnapshot(): DictionaryLookupSnapshot {
        check(!closed) { "辞書保管庫は閉じています" }
        fullSnapshotReads++
        val database = helper.readableDatabase
        return database.inReadTransaction { readSnapshot(database, null) }
    }

    /** 起動と変更の公開では、候補や抑止の全件を列挙しません。 */
    @Synchronized
    fun loadMetadata(): DictionaryMetadata {
        check(!closed) { "辞書保管庫は閉じています" }
        metadataReads++
        val database = helper.readableDatabase
        return database.inReadTransaction {
            DictionaryMetadata(querySources(database), readRevision(database), readAllowFallback(database))
        }
    }

    private fun checkReadRevision(database: SQLiteDatabase, expected: Long?) {
        if (expected != null && readRevision(database) != expected) {
            throw DictionaryUnavailableException(DictionaryUnavailableReason.FAILED)
        }
    }

    /** 前方一致索引の範囲を走査し、候補本文をメモリーへ読み込まずに表示可能な見出しを返します。 */
    @Synchronized
    fun complete(
        query: CompletionQuery,
        expectedRevision: Long,
        fallbackSystems: List<SkkDictionarySource> = emptyList(),
    ): List<String> {
        check(!closed) { "辞書保管庫は閉じています" }
        prefixReads++
        // コアと同じ入力検証を行います。空の辞書なので候補は読みません。
        CompositeSkkDictionary().complete(query)
        if (query.prefix.isEmpty()) return emptyList()
        val database = helper.readableDatabase
        return database.inReadTransaction {
            checkReadRevision(database, expectedRevision)
            val sources = querySources(database)
            val result = linkedSetOf<String>()
            var work = 0
            var totalChars = 0L
            fun charge() {
                if (++work > CompletionQuery.MAX_WORK_ITEMS) throw CompletionException(CompletionFailure.WORK_LIMIT)
            }
            fun eligible(key: String, section: SkkDictionarySection): Boolean = key != query.prefix &&
                (query.abbrev && key.all { it.code in 0x20..0x7e } ||
                    !query.abbrev && section == SkkDictionarySection.OKURI_NASI)
            fun append(key: String) {
                if (key.length > CompletionQuery.MAX_RESULT_CHARS) throw CompletionException(CompletionFailure.RESULT_LIMIT)
                if (result.add(key)) {
                    totalChars += key.length
                    if (totalChars > CompletionQuery.MAX_TOTAL_RESULT_CHARS) throw CompletionException(CompletionFailure.RESULT_LIMIT)
                }
            }
            val upper = prefixUpperBound(query.prefix)
            for (source in sources) {
                if (!source.enabled || source.predictionOnly || query.scope == CompletionScope.PERSONAL_ONLY &&
                    source.kind != DictionarySourceKind.PERSONAL) continue
                var after: String? = null
                while (result.size < query.limit) {
                    val args = mutableListOf(source.id, after ?: query.prefix)
                    val upperClause = if (upper == null) "" else " AND $COLUMN_ENTRY_KEY < ?".also { args += upper }
                    // 直前の見出しを越える索引 seek により、採用済み見出しの残り候補は走査しません。
                    val entry = database.rawQuery(
                        "SELECT $COLUMN_ENTRY_KEY,$COLUMN_SECTION FROM $TABLE_CANDIDATES WHERE $COLUMN_SOURCE_ID=? " +
                            "AND $COLUMN_ENTRY_KEY ${if (after == null) ">=" else ">"} ?$upperClause " +
                            "ORDER BY $COLUMN_ENTRY_KEY LIMIT 1", args.toTypedArray(),
                    ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) to readSection(cursor.getString(1)) else null } ?: break
                    val key = entry.first
                    if (!key.startsWith(query.prefix)) break
                    after = key
                    charge()
                    if (!eligible(key, entry.second)) continue
                    val visible = if (source.kind == DictionarySourceKind.PERSONAL) true else {
                        database.rawQuery(
                            """SELECT NOT EXISTS (SELECT 1 FROM $TABLE_SUPPRESSIONS x
                                WHERE x.$COLUMN_SOURCE_ID=c.$COLUMN_SOURCE_ID
                                AND x.$COLUMN_ENTRY_KEY=c.$COLUMN_ENTRY_KEY
                                AND x.$COLUMN_TEXT=c.$COLUMN_TEXT
                                AND x.$COLUMN_OKURI=COALESCE(c.$COLUMN_OKURI, '')
                                AND x.$COLUMN_DATE_EXPRESSION=c.$COLUMN_DATE_EXPRESSION)
                                FROM $TABLE_CANDIDATES c
                                WHERE c.$COLUMN_SOURCE_ID=? AND c.$COLUMN_ENTRY_KEY=?
                                ORDER BY c.$COLUMN_ORDINAL LIMIT ${CompletionQuery.MAX_WORK_ITEMS - work + 1}""".trimIndent(),
                            arrayOf(source.id, key),
                        ).use { cursor ->
                            var found = false
                            while (cursor.moveToNext()) {
                                charge()
                                if (cursor.getInt(0) != 0) { found = true; break }
                            }
                            found
                        }
                    }
                    if (visible) append(key)
                }
                if (result.size >= query.limit) return@inReadTransaction result.toList()
            }
            if (query.scope == CompletionScope.ALL && readAllowFallback(database)) {
                val storedIds = sources.map { it.id }.toSet()
                for (source in fallbackSystems.filter { it.enabled && !it.predictionOnly && it.id !in storedIds }) {
                    for (key in source.completionKeys(query.prefix)) {
                        if (result.size >= query.limit) return@inReadTransaction result.toList()
                        charge()
                        if (!eligible(key, source.section(key) ?: SkkDictionarySection.infer(key))) continue
                        val suppressions = readSuppressions(database, key).map { it.key }.toSet()
                        val visible = source.candidates(key).any { candidate ->
                            charge()
                            CandidateSuppressionKey(source.id, key, candidate.text, candidate.okuriCondition, candidate.dateExpression) !in suppressions
                        }
                        if (visible) append(key)
                    }
                }
            }
            result.toList()
        }
    }

    /** 現在有効な候補だけを有界に読み、使用履歴を重ねた予測結果を返します。 */
    @Synchronized
    fun predict(
        query: PredictionQuery,
        expectedRevision: Long,
        fallbackSystems: List<SkkDictionarySource> = emptyList(),
    ): PredictionSearchResult {
        check(!closed) { "辞書保管庫は閉じています" }
        prefixReads++
        val database = helper.readableDatabase
        return database.inReadTransaction {
            checkReadRevision(database, expectedRevision)
            if (query.prefix.isEmpty() || query.prefix.length > PredictionQuery.MAX_PREFIX_CHARS ||
                query.prefix.codePoints().anyMatch { it in 0xd800..0xdfff } ||
                query.limit !in 1..PredictionQuery.MAX_RESULTS ||
                query.workLimit !in 1..PredictionQuery.MAX_WORK_ITEMS ||
                query.totalResultCharsLimit !in 1..PredictionQuery.MAX_TOTAL_RESULT_CHARS
            ) return@inReadTransaction PredictionSearchResult.Indeterminate(PredictionSearchFailure.INVALID_INPUT)
            PredictionCancellation.check()
            val upper = prefixUpperBound(query.prefix)
            val args = mutableListOf(query.prefix)
            val upperClause = if (upper == null) "" else " AND c.$COLUMN_ENTRY_KEY < ?".also { args += upper }
            val (allSources, fallbackInfo) = predictionSources(database, expectedRevision, fallbackSystems)
            val sourceInfo = allSources.filter { it.enabled && (query.includePredictionOnlySources || !it.predictionOnly) }
            val fallbacks = fallbackInfo.filter { it.enabled && (query.includePredictionOnlySources || !it.predictionOnly) }
            val sourceScope = predictionSourceScope(query.includePredictionOnlySources)
            val hasPredictionOnlySources = allSources.any { it.predictionOnly }
            val usageArgs = try {
                if (hasPredictionOnlySources) fallbackUsageArguments(query, fallbacks) else emptyList()
            } catch (failure: PredictionReadLimitException) {
                return@inReadTransaction PredictionSearchResult.Indeterminate(failure.failure)
            }
            val usageScope = if (hasPredictionOnlySources) predictionUsageScope(query.abbrev, usageArgs) else ""
            val collector = PredictionCandidateCollector(query.limit, query.totalResultCharsLimit)
            val distinct = hashSetOf<String>()
            var work = 0
            fun charge(chars: Long = 0) {
                PredictionCancellation.check()
                if (++work > query.workLimit) throw PredictionReadLimitException(PredictionSearchFailure.WORK_LIMIT)
                if (chars > query.totalResultCharsLimit) throw PredictionReadLimitException(PredictionSearchFailure.RESULT_LIMIT)
            }
            fun add(candidate: PredictionCandidate) {
                collector.add(candidate)
                if (distinct.size <= query.limit) distinct += candidate.committedText
            }
            // 読みの解決結果を再利用し、履歴順から読み順へ移る場合にも同じ読みを再取得しません。
            val readings = object : LinkedHashMap<String, List<PredictionCandidate>>(64, 0.75f, true) {}
            var cachedChars = 0L
            val bodies = PredictionReadingBodies(database, query.totalResultCharsLimit,
                sourceInfo.mapIndexed { index, source -> source.id to index }.toMap(), sourceScope, usageScope, usageArgs)
            fun prefetch(keys: List<String>) = bodies.prefetch(keys.distinct().filterNot(readings::containsKey), query.workLimit - work)
            fun resolve(key: String): List<PredictionCandidate> {
                PredictionCancellation.check()
                readings[key]?.let { return it }
                var scratchChars = 0L
                fun chargeBody(row: PredictionBodyRow) {
                    scratchChars += row.chars
                    charge(scratchChars)
                }
                // 空の辞書も残し、辞書順位と個人辞書世代を読みごとに変えません。
                val builders = sourceInfo.associate { source ->
                    source.id to SnapshotBuilder(source.id, source.generation, source.kind == DictionarySourceKind.PERSONAL,
                        source.predictionOnly)
                }
                bodies.visit(PredictionBodyKind.CANDIDATE, key, query.workLimit - work + 1) { row ->
                    chargeBody(row)
                    val id = row.values[0]!!
                    builders.getValue(id).sections.putIfAbsent(key, readSection(row.values[4]!!))
                    builders.getValue(id).entries.getOrPut(key) { mutableListOf() } +=
                        SkkDictionaryCandidate(row.values[1]!!, row.values[2], row.values[3], row.values[5] == "1")
                }
                val hidden = mutableListOf<SuppressedDictionaryCandidate>()
                bodies.visit(PredictionBodyKind.SUPPRESSION, key, query.workLimit - work + 1) { row ->
                    chargeBody(row)
                    hidden += SuppressedDictionaryCandidate(row.values[0]!!, key, row.values[1]!!, row.values[2]?.takeIf(String::isNotEmpty))
                }
                val history = linkedMapOf<PredictionHistoryTarget, Long>()
                bodies.visit(PredictionBodyKind.USAGE, key, query.workLimit - work + 1) { row ->
                    chargeBody(row)
                    history[PredictionHistoryTarget(key, row.values[0]!!, row.values[1]?.takeIf(String::isNotEmpty), row.values[2]!!)] = row.values[3]!!.toLong()
                }
                fallbacks.forEach { source ->
                    PredictionCancellation.check()
                    source.candidates(key).forEach { candidate ->
                        scratchChars += key.length.toLong() + source.id.length + candidate.text.length +
                            (candidate.annotation?.length ?: 0) + (candidate.okuriCondition?.length ?: 0)
                        charge(scratchChars)
                    }
                }
                val composite = CompositeSkkDictionary(
                    builders.values.firstOrNull { it.personal }?.asSource(),
                    builders.values.filterNot { it.personal }.map { it.asSource() } + fallbacks,
                    hidden, history::get,
                )
                val resolved = composite.predictionCandidatesForReading(key, query.abbrev,
                    includePredictionOnlySources = query.includePredictionOnlySources)
                val chars = resolved.sumOf(::predictionCandidateRetainedChars)
                if (chars > query.totalResultCharsLimit) throw PredictionReadLimitException(PredictionSearchFailure.RESULT_LIMIT)
                while (readings.isNotEmpty() && (readings.size >= PredictionQuery.MAX_RESULTS || cachedChars + chars > query.totalResultCharsLimit)) {
                    val iterator = readings.entries.iterator()
                    cachedChars -= iterator.next().value.sumOf(::predictionCandidateRetainedChars)
                    iterator.remove()
                }
                readings[key] = resolved
                cachedChars += chars
                return resolved
            }
            try {
                // 使用済み候補の順位は索引の降順で確定します。同一連番の塊は最後まで解決します。
                val historyComplete = predictionRead(database,
                    """SELECT c.$COLUMN_ENTRY_KEY,
                              CASE WHEN length(CAST($COLUMN_TEMPLATE_TEXT AS BLOB))<=${query.totalResultCharsLimit * 3L} THEN $COLUMN_TEMPLATE_TEXT END,
                              CASE WHEN length(CAST($COLUMN_OKURI AS BLOB))<=${query.totalResultCharsLimit * 3L} THEN $COLUMN_OKURI END,
                              CASE WHEN length(CAST($COLUMN_COMMITTED_TEXT AS BLOB))<=${query.totalResultCharsLimit * 3L} THEN $COLUMN_COMMITTED_TEXT END,
                              $COLUMN_LAST_USED_SEQUENCE
                         FROM $TABLE_USAGE c INDEXED BY prediction_usage_recency
                         WHERE c.$COLUMN_DATE_EXPRESSION=0 AND c.$COLUMN_ENTRY_KEY>=?$upperClause$usageScope
                         ORDER BY $COLUMN_LAST_USED_SEQUENCE DESC,$COLUMN_ENTRY_KEY COLLATE BINARY,$COLUMN_COMMITTED_TEXT
                         LIMIT ${query.workLimit + 1}""".trimIndent(),
                    (if (usageArgs.isEmpty()) args else args + usageArgs).toTypedArray(),
                ) { cursor ->
                    var previousSequence: Long? = null
                    var ready = cursor.moveToNext()
                    while (ready) {
                        if (distinct.size > query.limit && previousSequence != cursor.getLong(4)) return@predictionRead false
                        val start = cursor.position
                        val keys = mutableListOf<String>()
                        do {
                            PredictionCancellation.check()
                            keys += cursor.getString(0)
                            ready = cursor.moveToNext()
                        } while (ready && keys.size < PREDICTION_READING_BATCH_SIZE)
                        prefetch(keys)
                        keys.indices.forEach { index ->
                            PredictionCancellation.check()
                            check(cursor.moveToPosition(start + index))
                            val sequence = cursor.getLong(4)
                            if (distinct.size > query.limit && previousSequence != sequence) return@predictionRead false
                            previousSequence = sequence
                            val key = keys[index]
                            // 先読みだけで巨大な履歴本文を展開しないよう、実際の訪問時に上限を判定します。
                            if (cursor.isNull(1) || cursor.isNull(2) || cursor.isNull(3)) {
                                charge(query.totalResultCharsLimit.toLong() + 1)
                            }
                            val text = cursor.getString(1)
                            val okuri = cursor.getString(2).takeIf(String::isNotEmpty)
                            val committed = cursor.getString(3)
                            charge(key.length.toLong() + text.length + (okuri?.length ?: 0) + committed.length)
                            val target = PredictionHistoryTarget(key, text, okuri, committed)
                            resolve(key).firstOrNull { it.historyTarget == target && it.lastUsedSequence == sequence }?.let(::add)
                        }
                        if (ready) check(cursor.moveToPosition(start + keys.size))
                    }
                    true
                }
                if (!historyComplete || distinct.size > query.limit) return@inReadTransaction collector.result()

                // 後半では未使用候補だけを、SQL の BINARY 順と同じコードポイント順で併合します。
                val fallbackIterators = fallbacks.map { it.completionKeys(query.prefix).iterator() }
                val fallbackKeys = fallbackIterators.map { if (it.hasNext()) it.next() else null }.toMutableList()
                predictionRead(database,
                    """SELECT DISTINCT c.$COLUMN_ENTRY_KEY FROM $TABLE_CANDIDATES c
                         JOIN $TABLE_SOURCES s ON c.$COLUMN_SOURCE_ID=s.$COLUMN_ID
                         WHERE $sourceScope AND c.$COLUMN_DATE_EXPRESSION=0 AND c.$COLUMN_ENTRY_KEY>=?$upperClause
                         ORDER BY c.$COLUMN_ENTRY_KEY COLLATE BINARY LIMIT ${query.workLimit - work + 1}""".trimIndent(), args.toTypedArray(),
                ) { cursor ->
                    var ready = cursor.moveToNext()
                    while (ready || fallbackKeys.any { it != null }) {
                        val keys = mutableListOf<String>()
                        while (keys.size < PREDICTION_READING_BATCH_SIZE && (ready || fallbackKeys.any { it != null })) {
                            PredictionCancellation.check()
                            val key = (listOfNotNull(if (ready) cursor.getString(0) else null) + fallbackKeys.filterNotNull()).minWith(CODE_POINT_ORDER)
                            keys += key
                            if (ready && cursor.getString(0) == key) ready = cursor.moveToNext()
                            fallbackIterators.forEachIndexed { index, iterator ->
                                if (fallbackKeys[index] == key) {
                                    PredictionCancellation.check()
                                    fallbackKeys[index] = if (iterator.hasNext()) iterator.next() else null
                                }
                            }
                        }
                        prefetch(keys)
                        keys.forEach { key ->
                            charge(key.length.toLong())
                            resolve(key).filter { it.lastUsedSequence == null }.forEach(::add)
                            if (distinct.size > query.limit) return@predictionRead
                        }
                    }
                }
                collector.result()
            } catch (failure: PredictionReadLimitException) {
                PredictionSearchResult.Indeterminate(failure.failure)
            }
        }
    }

    private data class PredictionSourcesKey(
        val repository: SQLiteDictionaryRepository,
        val revision: Long,
        val fallbackSystems: List<SkkDictionarySource>,
    )

    // 同じ公開版であることを各読取トランザクションで確認した後、要求内の辞書構成を再利用します。
    private fun predictionSources(
        database: SQLiteDatabase,
        expectedRevision: Long,
        fallbackSystems: List<SkkDictionarySource>,
    ): Pair<List<DictionarySourceInfo>, List<SkkDictionarySource>> {
        val scope = se.haya.skk.core.dictionary.DictionaryReadScope.current
        val key = PredictionSourcesKey(this, expectedRevision, fallbackSystems)
        @Suppress("UNCHECKED_CAST")
        (scope?.get(key) as? Pair<List<DictionarySourceInfo>, List<SkkDictionarySource>>)?.let { return it }
        val allSources = querySources(database)
        val storedIds = allSources.map { it.id }.toSet()
        val fallbacks = if (readAllowFallback(database)) {
            fallbackSystems.filter { it.id !in storedIds }
        } else emptyList()
        return (allSources to fallbacks).also { scope?.put(key, it) }
    }

    private fun fallbackUsageArguments(
        query: PredictionQuery,
        fallbacks: List<SkkDictionarySource>,
    ): List<String> = buildList {
        var work = 0
        var chars = 0L
        fun chargeWork() {
            PredictionCancellation.check()
            if (++work > PredictionQuery.MAX_WORK_ITEMS) throw PredictionReadLimitException(PredictionSearchFailure.WORK_LIMIT)
        }
        for (source in fallbacks) {
            if (!source.enabled || source.predictionOnly) continue
            for (key in source.completionKeys(query.prefix)) {
                chargeWork()
                if (query.abbrev && key.any { it.code !in 0x20..0x7e }) continue
                val requiresOkuri = !query.abbrev && source.section(key) == SkkDictionarySection.OKURI_ARI
                for (candidate in source.candidates(key)) {
                    chargeWork()
                    if (candidate.dateExpression || requiresOkuri && candidate.okuriCondition == null) continue
                    val okuri = candidate.okuriCondition.orEmpty()
                    val suffix = if (requiresOkuri) okuri else ""
                    chars += source.id.length.toLong() + key.length + candidate.text.length * 2L + okuri.length + suffix.length
                    if (chars > PredictionQuery.MAX_TOTAL_RESULT_CHARS) {
                        throw PredictionReadLimitException(PredictionSearchFailure.RESULT_LIMIT)
                    }
                    // API 26 のバインド数上限に一括読み込みの見出し分を残します。
                    if (size >= 128 * 5) throw PredictionReadLimitException(PredictionSearchFailure.WORK_LIMIT)
                    add(source.id)
                    add(key)
                    add(candidate.text)
                    add(okuri)
                    add(candidate.text + suffix)
                }
            }
        }
    }

    private fun predictionUsageScope(
        abbrev: Boolean,
        fallbackArgs: List<String> = emptyList(),
    ): String {
        // 専用辞書だけに一致する使用記録は候補の順位にも作業上限にも含めません。
        // 出典のない古い記録や通常辞書にも一致する記録は従来の扱いを維持します。
        val origin = """SELECT 1 FROM $TABLE_CANDIDATES d
            JOIN $TABLE_SOURCES s ON d.$COLUMN_SOURCE_ID=s.$COLUMN_ID
            WHERE d.$COLUMN_ENTRY_KEY=c.$COLUMN_ENTRY_KEY AND d.$COLUMN_TEXT=c.$COLUMN_TEMPLATE_TEXT
            AND COALESCE(d.$COLUMN_OKURI,'')=c.$COLUMN_OKURI AND d.$COLUMN_DATE_EXPRESSION=0""".trimIndent()
        val committed = if (abbrev) "d.$COLUMN_TEXT" else {
            // 送りありで条件がない候補は連結結果が NULL になり、履歴に一致しません。
            """CASE WHEN d.$COLUMN_SECTION='${SkkDictionarySection.OKURI_ARI.serializedName}'
                THEN d.$COLUMN_TEXT || d.$COLUMN_OKURI ELSE d.$COLUMN_TEXT END""".trimIndent()
        }
        val ordinary = """$origin AND ${predictionSourceScope(false)} AND c.$COLUMN_COMMITTED_TEXT=$committed
            AND (d.$COLUMN_SOURCE_ID='$PERSONAL_SOURCE_ID' OR NOT EXISTS (SELECT 1 FROM $TABLE_SUPPRESSIONS x
                WHERE x.$COLUMN_SOURCE_ID=d.$COLUMN_SOURCE_ID AND x.$COLUMN_ENTRY_KEY=d.$COLUMN_ENTRY_KEY
                AND x.$COLUMN_TEXT=d.$COLUMN_TEXT AND x.$COLUMN_OKURI=c.$COLUMN_OKURI AND x.$COLUMN_DATE_EXPRESSION=0))""".trimIndent()
        val fallback = if (fallbackArgs.isEmpty()) "" else {
            val rows = List(fallbackArgs.size / 5) { "(?,?,?,?,?)" }.joinToString(",")
            """ OR EXISTS (SELECT 1 FROM (VALUES $rows) f
                WHERE f.column2=c.$COLUMN_ENTRY_KEY AND f.column3=c.$COLUMN_TEMPLATE_TEXT AND f.column4=c.$COLUMN_OKURI
                AND f.column5=c.$COLUMN_COMMITTED_TEXT AND NOT EXISTS (SELECT 1 FROM $TABLE_SUPPRESSIONS x
                    WHERE x.$COLUMN_SOURCE_ID=f.column1 AND x.$COLUMN_ENTRY_KEY=f.column2 AND x.$COLUMN_TEXT=f.column3
                    AND x.$COLUMN_OKURI=f.column4 AND x.$COLUMN_DATE_EXPRESSION=0))""".trimIndent()
        }
        return " AND (NOT EXISTS ($origin AND s.$COLUMN_PREDICTION_ONLY=1) OR " +
            "EXISTS ($ordinary)$fallback)"
    }

    @Synchronized
    internal fun confirmedEmptyPredictions(
        queries: List<PredictionQuery>,
        expectedRevision: Long,
        fallbackSystems: List<SkkDictionarySource>,
    ): Set<PredictionQuery> {
        if (queries.size !in 2..PredictionQuery.MAX_PREFIXES) return emptySet()
        check(!closed) { "辞書保管庫は閉じています" }
        prefixReads++
        val database = helper.readableDatabase
        return database.inReadTransaction {
            checkReadRevision(database, expectedRevision)
            val (allSources, fallbacks) = predictionSources(database, expectedRevision, fallbackSystems)
            val eligible = queries.filter { query ->
                PredictionCancellation.check()
                query.prefix.isNotEmpty() && query.prefix.length <= PredictionQuery.MAX_PREFIX_CHARS &&
                    query.prefix.codePoints().noneMatch { it in 0xd800..0xdfff } &&
                    query.limit in 1..PredictionQuery.MAX_RESULTS &&
                    query.workLimit in 1..PredictionQuery.MAX_WORK_ITEMS &&
                    query.totalResultCharsLimit in 1..PredictionQuery.MAX_TOTAL_RESULT_CHARS &&
                    fallbacks.none {
                        it.enabled && (query.includePredictionOnlySources || !it.predictionOnly) &&
                            it.completionKeys(query.prefix).iterator().hasNext()
                    }
            }
            if (eligible.isEmpty()) return@inReadTransaction emptySet()
            // 使用履歴だけが残る読みも従来の検索で作業上限を消費するため除外しません。
            // 各 EXISTS は読みの索引範囲だけを調べ、候補本文を取得しません。
            val args = mutableListOf<String>()
            val sql = eligible.mapIndexed { index, query ->
                val upper = prefixUpperBound(query.prefix)
                val upperClause = if (upper == null) "" else " AND c.$COLUMN_ENTRY_KEY < ?"
                val sourceScope = predictionSourceScope(query.includePredictionOnlySources)
                // ここまで残る読みには代替辞書の候補がありません。
                val usageScope = if (allSources.any { it.predictionOnly }) predictionUsageScope(query.abbrev) else ""
                repeat(2) {
                    args += query.prefix
                    if (upper != null) args += upper
                }
                """SELECT $index,
                    EXISTS(SELECT 1 FROM $TABLE_USAGE c WHERE c.$COLUMN_DATE_EXPRESSION=0 AND c.$COLUMN_ENTRY_KEY>=?$upperClause$usageScope),
                    EXISTS(SELECT 1 FROM $TABLE_SOURCES s
                    CROSS JOIN $TABLE_CANDIDATES c ON c.$COLUMN_SOURCE_ID=s.$COLUMN_ID
                    WHERE $sourceScope AND c.$COLUMN_DATE_EXPRESSION=0 AND c.$COLUMN_ENTRY_KEY>=?$upperClause)""".trimIndent()
            }.joinToString(" UNION ALL ")
            predictionRead(database, sql, args.toTypedArray()) { cursor ->
                buildSet {
                    while (cursor.moveToNext()) {
                        PredictionCancellation.check()
                        if (cursor.getInt(1) == 0 && cursor.getInt(2) == 0) add(eligible[cursor.getInt(0)])
                    }
                }
            }
        }
    }

    private class PredictionReadLimitException(val failure: PredictionSearchFailure) : RuntimeException()


    @Synchronized
    internal fun recordPredictionHistory(
        reading: String, surface: String, previousWord: String?, katakana: Boolean,
        suffix: String? = null, opening: Boolean = false, mayWrite: () -> Boolean,
    ): SyncDeadline? {
        val database = helper.writableDatabase
        return database.inTransaction {
            writePredictionHistory(database, reading, surface, previousWord, katakana, suffix, opening, mayWrite)
        }
    }

    @Synchronized
    internal fun recordPredictionHistoryDelta(
        reading: String, surface: String, previousWord: String?, katakana: Boolean,
        suffix: String? = null, opening: Boolean = false, mayWrite: () -> Boolean,
    ): HistoryDelta {
        val database = helper.writableDatabase
        return database.inTransaction {
            val baseRevision = readRevision(database)
            val capture = HistoryDeltaCapture(UNSUPPRESSED_HISTORY)
            val schedule = writePredictionHistory(database, reading, surface, previousWord, katakana, suffix, opening, mayWrite, capture)
            HistoryDelta(baseRevision, Math.addExact(baseRevision, 1L), capture.upserts,
                capture.removed.toList(), capture.invalidate, schedule)
        }
    }

    private fun writePredictionHistory(
        database: SQLiteDatabase,
        reading: String, surface: String, previousWord: String?, katakana: Boolean,
        suffix: String?, opening: Boolean, mayWrite: () -> Boolean, capture: HistoryDeltaCapture? = null,
    ): SyncDeadline? {
        if (!mayWrite()) throw PersonalDataPolicyRejectedException()
        val schedule = database.recordHistory(reading, surface, previousWord, katakana, suffix, opening, syncEnabled(), capture)
        failpoint.hit(DictionaryWritePoint.AFTER_ROWS_CHANGED)
        return schedule
    }

    @Synchronized
    internal fun clearPredictionHistory() {
        val database = helper.writableDatabase
        database.inTransaction {
            database.delete("prediction_history", null, null)
            database.clearDeltaHistory()
            val baseline = database.readSyncBaseline()
            if (baseline.isNotEmpty()) {
                database.writeSyncBaseline(PendingBaseline.decode(baseline).withoutHistory())
            }
            val revision = database.advanceSyncRevision()
            if (syncEnabled()) database.scheduleImmediate(revision)
            database.execSQL("UPDATE sync_metadata SET clear_revision=?", arrayOf(revision))
        }
    }

    @Synchronized
    internal fun predictionHistory(
        prefix: String, previousWord: String?, exact: Boolean, expectedRevision: Long,
    ): List<PredictionHistoryEntry> {
        val database = helper.readableDatabase
        return database.inReadTransaction {
            checkReadRevision(database, expectedRevision)
            database.readHistory(prefix, previousWord, exact, UNSUPPRESSED_HISTORY)
        }
    }

    @Synchronized
    internal fun allPredictionHistory(expectedRevision: Long): List<PredictionHistoryEntry> {
        val database = helper.readableDatabase
        return database.inReadTransaction {
            checkReadRevision(database, expectedRevision)
            database.readAllHistory(UNSUPPRESSED_HISTORY)
        }
    }

    @Synchronized
    internal fun katakanaPredictionHistory(prefix: String, exact: Boolean, expectedRevision: Long): List<PredictionHistoryEntry> {
        val database = helper.readableDatabase
        return database.inReadTransaction {
            checkReadRevision(database, expectedRevision)
            database.readKatakanaHistory(prefix, exact, UNSUPPRESSED_HISTORY)
        }
    }

    @Synchronized
    fun predictionUsage(target: PredictionHistoryTarget, expectedRevision: Long): Long? {
        val database = helper.readableDatabase
        return database.inReadTransaction {
            checkReadRevision(database, expectedRevision)
            readPredictionUsage(database, target)
        }
    }

    private fun readPredictionUsage(database: SQLiteDatabase, target: PredictionHistoryTarget): Long? =
        database.query(TABLE_USAGE, arrayOf(COLUMN_LAST_USED_SEQUENCE),
            "$COLUMN_ENTRY_KEY=? AND $COLUMN_TEMPLATE_TEXT=? AND $COLUMN_OKURI=? AND $COLUMN_COMMITTED_TEXT=? AND $COLUMN_DATE_EXPRESSION=?",
            arrayOf(target.readingKey, target.templateText, target.okuriCondition ?: NO_OKURI, target.committedText, if (target.dateExpression) "1" else "0"),
            null, null, null, "1").use { if (it.moveToFirst()) it.getLong(0) else null }

    private fun prefixUpperBound(prefix: String): String? {
        val points = prefix.codePoints().toArray()
        for (index in points.indices.reversed()) {
            if (points[index] < Character.MAX_CODE_POINT) {
                points[index]++
                if (points[index] in 0xd800..0xdfff) points[index] = 0xe000
                return String(points, 0, index + 1)
            }
        }
        return null
    }

    /** 差分の準備だけでは辞書の版を進めません。反映した場合だけ同じトランザクションで公開します。 */
    @Synchronized
    internal fun <T> deltaTransaction(block: SQLiteDatabase.(() -> Unit) -> T): T {
        check(!closed)
        val database = helper.writableDatabase
        return database.inReadTransaction {
            database.block {
                failpoint.hit(DictionaryWritePoint.AFTER_ROWS_CHANGED)
                publishNextGeneration(database, requireSource(database, PERSONAL_SOURCE_ID))
                database.execSQL("UPDATE dictionary_metadata SET revision=? WHERE singleton=1",
                    arrayOf(Math.addExact(readRevision(database), 1L)))
                database.advanceSyncRevision()
                failpoint.hit(DictionaryWritePoint.BEFORE_PUBLICATION)
            }
        }
    }

    @Synchronized internal fun syncSchedule() = helper.readableDatabase.syncSchedule()

    @Synchronized internal fun syncSetupState(): Pair<Long, String?> =
        helper.readableDatabase.rawQuery("SELECT revision,account_binding FROM sync_metadata", null).use {
            check(it.moveToFirst())
            it.getLong(0) to it.nullableString(1)
        }

    @Synchronized internal fun finishPublication() {
        helper.writableDatabase.delete("sync_schedule", "identity=X'01'", null)
    }

    @Synchronized fun dictionaryRevision(): Long = readRevision(helper.readableDatabase)

    private fun readRevision(database: SQLiteDatabase): Long =
        database.rawQuery("SELECT revision FROM dictionary_metadata WHERE singleton=1", null).use {
            check(it.moveToFirst()); it.getLong(0)
        }

    private fun readAllowFallback(database: SQLiteDatabase): Boolean =
        database.rawQuery("SELECT allow_fallback FROM dictionary_metadata WHERE singleton=1", null).use {
            check(it.moveToFirst()); it.getInt(0) != 0
        }

    @Synchronized
    internal fun syncSnapshot(): LocalSyncSnapshot {
        val database = helper.readableDatabase
        return database.inReadTransaction {
            val candidates = buildList {
                readEntries(database, PERSONAL_SOURCE_ID).forEachIndexed { index, entry ->
                    entry.candidates.forEachIndexed { ordinal, candidate ->
                        add(BackupRecord.Candidate(PERSONAL_SOURCE_ID, entry.key, ordinal, candidate.text,
                            candidate.annotation, candidate.okuriCondition, entry.section, index.toLong(),
                            candidate.annotationIsPersonal, candidate.dateExpression))
                    }
                }
            }
            val usage = database.rawQuery("SELECT entry_key,template_text,okuri_condition,committed_text,last_used_sequence,date_expression FROM candidate_usage", null).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(BackupRecord.Usage(cursor.getString(0), cursor.getString(1),
                        cursor.getString(2).ifEmpty { null }, cursor.getString(3), cursor.getLong(4), cursor.getInt(5) != 0))
                }
            }
            val insertedHistory = hashSetOf<PredictionHistoryEntry>()
            val history = database.rawQuery("SELECT * FROM prediction_history", null).use { cursor ->
                val inserted = cursor.getColumnIndexOrThrow("inserted_revision")
                buildList {
                    while (cursor.moveToNext()) {
                        val entry = cursor.historyEntry()
                        add(entry)
                        if (cursor.getLong(inserted) != 0L) insertedHistory.add(entry)
                    }
                }
            }
            val registered = linkedMapOf<BackupRecord.Candidate, Long>()
            val deleted = linkedMapOf<BackupRecord.Candidate, Long>()
            database.rawQuery("SELECT reading,candidate,okuri,date_expression,annotation,annotation_is_personal,section,registered,revision FROM sync_candidate_changes", null).use { cursor ->
                while (cursor.moveToNext()) {
                    val candidate = BackupRecord.Candidate(PERSONAL_SOURCE_ID, cursor.getString(0), 0,
                        cursor.getString(1), cursor.nullableString(4), cursor.getString(2).ifEmpty { null },
                        readSection(cursor.getString(6)), annotationIsPersonal = cursor.getInt(5) != 0,
                        dateExpression = cursor.getInt(3) != 0)
                    if (cursor.getInt(7) != 0) registered[candidate] = cursor.getLong(8) else deleted[candidate] = cursor.getLong(8)
                }
            }
            database.rawQuery("SELECT revision,replace_revision,clear_revision,restore_revision,account_binding FROM sync_metadata", null).use { cursor ->
                check(cursor.moveToFirst())
                val changeRevisions = SyncChangeRevisions(registered, deleted, cursor.getLong(1), cursor.getLong(2), cursor.getLong(3))
                LocalSyncSnapshot(SyncData(candidates, usage, history),
                    SyncChanges(registered = registered.keys.toList(), deleted = deleted.keys.toList(), replaceDictionary = cursor.getLong(1) != 0L,
                        clearHistory = cursor.getLong(2) != 0L, restore = cursor.getLong(3) != 0L,
                        deletedAfterReplace = changeRevisions.deletedAfterReplace(), insertedHistory = insertedHistory),
                    cursor.getLong(0), cursor.nullableString(4), if (cursor.isNull(4)) null else database.readSyncBaseline(),
                    changeRevisions)
            }
        }
    }

    /** 同期処理中の入力があった場合は適用せず、最新の状態から再計算できるようにします。 */
    internal fun applySyncSnapshot(
        expectedRevision: Long, data: SyncData, accountBinding: String, baseline: ByteArray,
        original: SyncData? = null,
        runCommit: (() -> Boolean) -> Boolean = { it() },
    ): Boolean {
        val old = original ?: syncSnapshot().let {
            if (it.revision != expectedRevision) return false
            it.data
        }
        fun entries(records: List<BackupRecord.Candidate>) = records.groupBy { it.entryKey }.values
            .sortedBy { it.first().entryOrder }.map { group ->
                val candidates = group.sortedBy { it.ordinal }
                SkkDictionaryEntry(candidates.first().entryKey, candidates.map {
                    SkkDictionaryCandidate(it.text, it.annotation, it.okuriCondition, it.annotationIsPersonal, it.dateExpression)
                }, candidates.first().section)
            }
        val previous = entries(old.candidates)
        val target = entries(data.candidates)
        SkkDictionaryCodec.validate(SkkDictionaryDocument(target, SkkDictionaryEncoding.UTF8))
        val previousByKey = previous.associateBy { it.key }
        val targetByKey = target.associateBy { it.key }
        val changed = (previousByKey.keys + targetByKey.keys).filterTo(hashSetOf()) { previousByKey[it] != targetByKey[it] }
        val reorder = previous.map { it.key } != target.map { it.key }
        val ranks = target.mapIndexed { index, entry -> entry.key to (target.size - index).toLong() }.toMap()
        val retainedRanks = if (reorder) ranks.filterKeys { it !in changed } else emptyMap()
        fun usageKey(usage: BackupRecord.Usage) = usage.copy(lastUsedSequence = 0)
        val oldUsage = old.usage.associateBy(::usageKey)
        val newUsage = data.usage.associateBy(::usageKey)
        val usageChanges = (oldUsage.keys + newUsage.keys).filter { oldUsage[it] != newUsage[it] }
        fun historyKey(entry: PredictionHistoryEntry) = entry.copy(count = 1, lastUsedSequence = 0, katakana = false)
        val oldHistory = old.history.associateBy(::historyKey)
        val newHistory = data.history.associateBy(::historyKey)
        val historyChanges = (oldHistory.keys + newHistory.keys).filter { oldHistory[it] != newHistory[it] }

        fun commit(): Boolean = synchronized(this) {
            val database = helper.writableDatabase
            database.inReadTransaction {
                if (database.syncRevision() != expectedRevision) return@inReadTransaction false
                for (key in changed) {
                    val rank = if (reorder) ranks[key] else entryRank(database, PERSONAL_SOURCE_ID, key)
                    database.delete(TABLE_CANDIDATES, "$COLUMN_SOURCE_ID=? AND $COLUMN_ENTRY_KEY=?", arrayOf(PERSONAL_SOURCE_ID, key))
                    targetByKey[key]?.let { insertRows(database, PERSONAL_SOURCE_ID, listOf(it), checkNotNull(rank), verifySyncRows = true) }
                }
                if (reorder) {
                    for ((key, rank) in retainedRanks) {
                        database.execSQL("UPDATE dictionary_candidates SET entry_rank=? WHERE source_id=? AND entry_key=? AND entry_rank!=?",
                            arrayOf<Any>(rank, PERSONAL_SOURCE_ID, key, rank))
                    }
                }
                for (key in usageChanges) {
                    database.delete(TABLE_USAGE, "entry_key=? AND template_text=? AND okuri_condition=? AND committed_text=? AND date_expression=?",
                        arrayOf(key.readingKey, key.templateText, key.okuriCondition.orEmpty(), key.committedText, if (key.dateExpression) "1" else "0"))
                    newUsage[key]?.let { usage ->
                        database.execSQL("INSERT INTO candidate_usage(entry_key,template_text,okuri_condition,committed_text,last_used_sequence,date_expression) VALUES(?,?,?,?,?,?)",
                            arrayOf<Any>(usage.readingKey, usage.templateText, usage.okuriCondition.orEmpty(), usage.committedText,
                                usage.lastUsedSequence, if (usage.dateExpression) 1 else 0))
                        if (usage.readingKey.length + usage.templateText.length + usage.okuriCondition.orEmpty().length +
                            usage.committedText.length >= SYNC_ROW_READBACK_CHARS
                        ) database.verifyLastSyncRow(TABLE_USAGE)
                    }
                }
                if (usageChanges.isNotEmpty()) database.execSQL("UPDATE dictionary_metadata SET usage_sequence=? WHERE singleton=1",
                    arrayOf(data.usage.maxOfOrNull { it.lastUsedSequence } ?: 0L))
                for (key in historyChanges) {
                    database.delete("prediction_history", "reading=? AND surface=? AND previous_word=? AND suffix=? AND opening=?",
                        arrayOf(key.reading, key.surface, key.previousWord.orEmpty(), key.suffix.orEmpty(), if (key.opening) "1" else "0"))
                    newHistory[key]?.let(database::insertHistory)
                }
                failpoint.hit(DictionaryWritePoint.AFTER_ROWS_CHANGED)
                if (changed.isNotEmpty() || reorder) publishNextGeneration(database, requireSource(database, PERSONAL_SOURCE_ID))
                if (changed.isNotEmpty() || reorder || usageChanges.isNotEmpty() || historyChanges.isNotEmpty()) {
                    database.execSQL("UPDATE dictionary_metadata SET revision=? WHERE singleton=1", arrayOf(Math.addExact(readRevision(database), 1L)))
                }
                database.acknowledgeSyncChanges(expectedRevision, accountBinding, baseline)
                val revision = database.advanceSyncRevision()
                // 統合の確定と公開待ちの記録を不可分にし、版の不一致や失敗では元の予約を残します。
                if (syncEnabled()) {
                    database.execSQL("INSERT INTO sync_schedule VALUES(X'01',?,0,0)", arrayOf(revision))
                }
                failpoint.hit(DictionaryWritePoint.BEFORE_PUBLICATION)
                true
            }
        }
        return runCommit(::commit)
    }

    /** 送信済みの版までを確定し、その後の変更を未送信として保持します。 */
    @Synchronized
    internal fun acknowledgeSyncSnapshot(revision: Long, accountBinding: String, baseline: ByteArray): Boolean {
        val database = helper.writableDatabase
        return database.inReadTransaction {
            val allowed = database.rawQuery("SELECT revision,acknowledged_revision FROM sync_metadata", null).use {
                check(it.moveToFirst()); revision in it.getLong(1)..it.getLong(0)
            }
            if (!allowed) return@inReadTransaction false
            database.acknowledgeSyncChanges(revision, accountBinding, baseline)
            database.advanceSyncRevision()
            true
        }
    }

    /** 無効辞書と削除済み台帳も含め、同じ読取時点から順次出力します。 */
    @Synchronized fun writeCompleteBackup(
        output: OutputStream,
        fallbackSources: List<SkkDictionarySource>,
        producerVersion: String,
    ): BackupSummary {
        val database = helper.readableDatabase
        return database.inReadTransaction {
            val stored = querySources(database)
            val storedIds = stored.map { it.id }.toSet()
            val fallback = if (readAllowFallback(database)) fallbackSources.filterNot { it.id in storedIds } else emptyList()
            require(fallback.map { it.id }.distinct().size == fallback.size)
            val systemOrder = stored.count { it.kind == DictionarySourceKind.SYSTEM }
            val sources = stored.mapIndexed { index, source -> source.copy(order = if (source.kind == DictionarySourceKind.PERSONAL) 0 else index - 1) } +
                fallback.mapIndexed { index, source ->
                    DictionarySourceInfo(source.id, source.id, DictionarySourceKind.SYSTEM, source.generation, source.enabled,
                        systemOrder + index, predictionOnly = source.predictionOnly)
                }
            val records = sequence<BackupRecord> {
                yield(BackupRecord.Header(
                    se.haya.skk.core.dictionary.COMPLETE_DICTIONARY_BACKUP_FORMAT,
                    se.haya.skk.core.dictionary.COMPLETE_DICTIONARY_BACKUP_VERSION,
                    producerVersion,
                ))
                sources.forEach { source -> yield(BackupRecord.Source(source.id, source.name,
                    if (source.kind == DictionarySourceKind.PERSONAL) se.haya.skk.core.dictionary.BackupSourceKind.PERSONAL else se.haya.skk.core.dictionary.BackupSourceKind.SYSTEM,
                    source.generation, source.enabled, source.order, source.originUrl, source.predictionOnly)) }
                var candidates = 0
                stored.forEach { source ->
                    val maximumRank = maximumEntryRank(database, source.id)
                    database.rawQuery("SELECT entry_key,ordinal,candidate_text,annotation,okuri_condition,entry_section,entry_rank,annotation_is_personal,date_expression FROM dictionary_candidates WHERE source_id=? ORDER BY entry_key,ordinal", arrayOf(source.id)).use { cursor ->
                        while (cursor.moveToNext()) {
                            yield(BackupRecord.Candidate(source.id, cursor.getString(0), cursor.getInt(1), cursor.getString(2), cursor.nullableString(3), cursor.nullableString(4), readSection(cursor.getString(5)), maximumRank - cursor.getLong(6), cursor.getInt(7) != 0, cursor.getInt(8) != 0))
                            candidates = Math.addExact(candidates, 1)
                        }
                    }
                }
                fallback.forEach { source ->
                    val ordered = source.entriesForBackup().withIndex().toList().sortedWith(Comparator { left, right ->
                        CODE_POINT_ORDER.compare(left.value.key, right.value.key)
                    })
                    ordered.forEach { indexed ->
                        val entry = indexed.value
                        entry.candidates.forEachIndexed { ordinal, candidate ->
                            yield(BackupRecord.Candidate(source.id, entry.key, ordinal, candidate.text, candidate.annotation?.takeIf(String::isNotEmpty), candidate.okuriCondition, entry.section, indexed.index.toLong(), candidate.annotationIsPersonal, candidate.dateExpression))
                            candidates = Math.addExact(candidates, 1)
                        }
                    }
                }
                var suppressions = 0
                database.rawQuery("SELECT source_id,entry_key,candidate_text,okuri_condition,date_expression FROM candidate_suppressions ORDER BY source_id,entry_key,candidate_text,okuri_condition,date_expression", null).use { cursor ->
                    while (cursor.moveToNext()) {
                        yield(BackupRecord.Suppression(cursor.getString(0), cursor.getString(1), cursor.getString(2), cursor.getString(3).takeIf(String::isNotEmpty), cursor.getInt(4) != 0))
                        suppressions = Math.addExact(suppressions, 1)
                    }
                }
                val pending = fallback.associate { it.id to it.generation }.toMutableMap()
                // 台帳は一行ずつ送り、組み込みソースの小さな集合だけを併合します。
                val fallbackIds = pending.keys.sortedWith(CODE_POINT_ORDER)
                var fallbackIndex = 0
                var versions = 0
                database.rawQuery("SELECT source_id,last_generation FROM dictionary_source_versions ORDER BY source_id", null).use { cursor ->
                    while (cursor.moveToNext()) {
                        val id = cursor.getString(0)
                        while (fallbackIndex < fallbackIds.size && CODE_POINT_ORDER.compare(fallbackIds[fallbackIndex], id) < 0) {
                            val next = fallbackIds[fallbackIndex++]
                            yield(BackupRecord.SourceVersion(next, pending.getValue(next))); versions++
                        }
                        val generation = maxOf(cursor.getLong(1), pending[id] ?: 0)
                        if (fallbackIndex < fallbackIds.size && fallbackIds[fallbackIndex] == id) fallbackIndex++
                        yield(BackupRecord.SourceVersion(id, generation)); versions++
                    }
                }
                while (fallbackIndex < fallbackIds.size) {
                    val next = fallbackIds[fallbackIndex++]
                    yield(BackupRecord.SourceVersion(next, pending.getValue(next))); versions++
                }
                var usages = 0
                database.rawQuery("SELECT $COLUMN_ENTRY_KEY,$COLUMN_TEMPLATE_TEXT,$COLUMN_OKURI,$COLUMN_COMMITTED_TEXT,$COLUMN_LAST_USED_SEQUENCE,$COLUMN_DATE_EXPRESSION FROM $TABLE_USAGE ORDER BY $COLUMN_ENTRY_KEY,$COLUMN_TEMPLATE_TEXT,$COLUMN_OKURI,$COLUMN_COMMITTED_TEXT,$COLUMN_DATE_EXPRESSION", null).use { cursor ->
                    while (cursor.moveToNext()) {
                        yield(BackupRecord.Usage(cursor.getString(0), cursor.getString(1),
                            cursor.getString(2).takeIf(String::isNotEmpty), cursor.getString(3), cursor.getLong(4), cursor.getInt(5) != 0))
                        usages = Math.addExact(usages, 1)
                    }
                }
                var historyCount = 0
                database.rawQuery("SELECT * FROM prediction_history ORDER BY reading,surface,previous_word,suffix,opening", null).use { cursor ->
                    while (cursor.moveToNext()) {
                        yield(BackupRecord.History(cursor.historyEntry()))
                        historyCount++
                    }
                }
                yield(BackupRecord.End(sources.size, candidates, suppressions, versions, usages, historyCount))
            }
            CompleteDictionaryBackupCodec().write(records, output)
        }
    }

    /** 検証済みファイルの全件を、revision の一致時だけ一つのトランザクションで置換します。 */
    @Synchronized fun restoreComplete(validated: ValidatedDictionaryBackup, expectedRevision: Long): RestoreSummary =
        validated.readVerified { staging ->
            val database = helper.writableDatabase
            database.inTransaction {
                val actual = readRevision(database)
                if (actual != expectedRevision) throw StaleDictionaryRevisionException(expectedRevision, actual)
                // 削除されるソースの世代も台帳へ残します。
                querySources(database).forEach { source -> mergeLedger(database, source.id, source.generation) }
                staging.rawQuery("SELECT source,generation FROM versions", null).use { cursor ->
                    while (cursor.moveToNext()) mergeLedger(database, cursor.getString(0), cursor.getLong(1))
                }
                val generations = linkedMapOf<String, RestoredSourceGeneration>()
                validated.sources.forEach { source ->
                    val next = allocateNextGeneration(database, source)
                    generations[source.id] = RestoredSourceGeneration(source.generation, next)
                }
                database.delete(TABLE_SOURCES, null, null)
                database.delete(TABLE_SUPPRESSIONS, null, null)
                database.delete(TABLE_USAGE, null, null)
                database.delete("prediction_history", null, null)
                staging.rawQuery("SELECT * FROM prediction_history", null).use { cursor ->
                    while (cursor.moveToNext()) database.insertHistory(cursor.historyEntry())
                }
                validated.sources.forEach { source -> insertSource(database, source.copy(generation = generations.getValue(source.id).generation)) }
                val maximumOrders = linkedMapOf<String, Long>()
                staging.rawQuery("SELECT source,MAX(entry_order) FROM candidates GROUP BY source", null).use { cursor ->
                    while (cursor.moveToNext()) maximumOrders[cursor.getString(0)] = cursor.getLong(1)
                }
                staging.rawQuery("SELECT source,entry,ordinal,text,annotation,okuri,section,entry_order,annotation_is_personal,date_expression FROM candidates ORDER BY source,entry,ordinal", null).use { cursor ->
                    while (cursor.moveToNext()) {
                        val values = ContentValues().apply {
                            put(COLUMN_SOURCE_ID, cursor.getString(0)); put(COLUMN_ENTRY_KEY, cursor.getString(1))
                            put(COLUMN_ORDINAL, cursor.getInt(2)); put(COLUMN_TEXT, cursor.getString(3))
                            putNullable(COLUMN_ANNOTATION, cursor.nullableString(4))
                            putNullable(COLUMN_OKURI, cursor.getString(5).takeIf(String::isNotEmpty))
                            put(COLUMN_SECTION, cursor.getString(6))
                            put(COLUMN_ENTRY_RANK, maximumOrders.getValue(cursor.getString(0)) - cursor.getLong(7))
                            put(COLUMN_ANNOTATION_IS_PERSONAL, cursor.getInt(8))
                            put(COLUMN_DATE_EXPRESSION, cursor.getInt(9))
                        }
                        database.insertOrThrow(TABLE_CANDIDATES, null, values)
                        failpoint.hit(DictionaryWritePoint.AFTER_ROWS_CHANGED)
                    }
                }
                staging.rawQuery("SELECT source,entry,text,okuri,date_expression FROM suppressions", null).use { cursor ->
                    while (cursor.moveToNext()) insertSuppression(database, CandidateSuppressionKey(cursor.getString(0), cursor.getString(1), cursor.getString(2), cursor.getString(3).takeIf(String::isNotEmpty), cursor.getInt(4) != 0))
                }
                var maximumUsage = 0L
                staging.rawQuery("SELECT reading,template,okuri,committed,sequence,date_expression FROM usages ORDER BY sequence", null).use { cursor ->
                    while (cursor.moveToNext()) {
                        val values = ContentValues().apply {
                            put(COLUMN_ENTRY_KEY, cursor.getString(0)); put(COLUMN_TEMPLATE_TEXT, cursor.getString(1))
                            put(COLUMN_OKURI, cursor.getString(2)); put(COLUMN_COMMITTED_TEXT, cursor.getString(3))
                            put(COLUMN_LAST_USED_SEQUENCE, cursor.getLong(4))
                            put(COLUMN_DATE_EXPRESSION, cursor.getInt(5))
                        }
                        database.insertOrThrow(TABLE_USAGE, null, values)
                        maximumUsage = maxOf(maximumUsage, cursor.getLong(4))
                    }
                }
                database.execSQL("UPDATE $TABLE_METADATA SET $COLUMN_USAGE_SEQUENCE=? WHERE singleton=1", arrayOf(maximumUsage))
                database.execSQL("UPDATE dictionary_metadata SET allow_fallback=0 WHERE singleton=1")
                val syncRevision = database.advanceSyncRevision()
                if (syncEnabled()) database.scheduleImmediate(syncRevision)
                database.delete("sync_candidate_changes", null, null)
                database.execSQL("UPDATE sync_metadata SET replace_revision=?,clear_revision=?,restore_revision=?", arrayOf(syncRevision, syncRevision, syncRevision))
                failpoint.hit(DictionaryWritePoint.AFTER_ROWS_CHANGED)
                failpoint.hit(DictionaryWritePoint.BEFORE_PUBLICATION)
                RestoreSummary(validated.summary, Collections.unmodifiableMap(generations))
            }
        }

    private fun mergeLedger(database: SQLiteDatabase, id: String, generation: Long) {
        database.execSQL("INSERT OR IGNORE INTO dictionary_source_versions(source_id,last_generation) VALUES(?,?)", arrayOf<Any>(id, generation))
        database.execSQL("UPDATE dictionary_source_versions SET last_generation=MAX(last_generation,?) WHERE source_id=?", arrayOf<Any>(generation, id))
    }

    @Synchronized
    override fun close() {
        closed = true
        helper.close()
    }

    private fun replaceDocument(
        id: String,
        name: String,
        kind: DictionarySourceKind,
        document: SkkDictionaryDocument,
        expectedGeneration: Long?,
        originUrl: String?,
    ): DictionarySourceInfo {
        SkkDictionaryCodec.validate(document)
        val database = helper.writableDatabase
        return database.inTransaction {
            val existing = findSource(database, id)
            val base = if (existing != null) {
                require(existing.kind == kind) { "辞書IDの種別が一致しません" }
                checkGeneration(existing, expectedGeneration)
                existing
            } else {
                if (expectedGeneration != null) {
                    throw StaleDictionaryGenerationException(id, expectedGeneration, MISSING_GENERATION)
                }
                check(kind == DictionarySourceKind.SYSTEM)
                DictionarySourceInfo(
                    id, name, kind, 0, true, nextSystemOrder(database), originUrl,
                ).also { insertSource(database, it) }
            }
            replaceRows(database, id, document.entries)
            if (kind == DictionarySourceKind.PERSONAL) {
                database.delete("sync_candidate_changes", "registered=1", null)
                val revision = database.advanceSyncRevision()
                if (syncEnabled()) database.scheduleImmediate(revision)
                database.execSQL("UPDATE sync_metadata SET replace_revision=?", arrayOf(revision))
            }
            failpoint.hit(DictionaryWritePoint.AFTER_ROWS_CHANGED)
            val published = publishNextGeneration(database, base.copy(name = name, originUrl = originUrl))
            failpoint.hit(DictionaryWritePoint.BEFORE_PUBLICATION)
            published
        }
    }

    private fun replaceRows(database: SQLiteDatabase, sourceId: String, entries: List<SkkDictionaryEntry>) {
        database.delete(TABLE_CANDIDATES, "$COLUMN_SOURCE_ID = ?", arrayOf(sourceId))
        insertRows(database, sourceId, entries)
    }

    // 同じトランザクションの挿入直後に全列を読み、受信端末の CursorWindow に収まらなければ適用を取り消します。
    private fun SQLiteDatabase.verifyLastSyncRow(table: String) {
        // readSnapshot の結合結果は候補テーブルより数値列が一つ多いため、同じ列数で確認します。
        val columns = if (table == TABLE_CANDIDATES) "*, 0" else "*"
        rawQuery("SELECT $columns FROM $table WHERE rowid=last_insert_rowid()", null).use {
            check(it.moveToFirst()) { "同期した行を読み取れません" }
        }
    }

    private fun insertRows(
        database: SQLiteDatabase, sourceId: String, entries: List<SkkDictionaryEntry>,
        rank: Long? = null, verifySyncRows: Boolean = false,
    ) {
        entries.forEachIndexed { entryIndex, entry ->
            entry.candidates.forEachIndexed { ordinal, candidate ->
                val values = ContentValues().apply {
                    put(COLUMN_SOURCE_ID, sourceId)
                    put(COLUMN_ENTRY_KEY, entry.key)
                    put(COLUMN_ORDINAL, ordinal)
                    put(COLUMN_TEXT, candidate.text)
                    putNullable(COLUMN_ANNOTATION, candidate.annotation?.takeIf(String::isNotEmpty))
                    putNullable(COLUMN_OKURI, candidate.okuriCondition)
                    put(COLUMN_SECTION, entry.section.serializedName)
                    put(COLUMN_ENTRY_RANK, rank ?: (entries.size - entryIndex).toLong())
                    put(COLUMN_ANNOTATION_IS_PERSONAL, if (candidate.annotationIsPersonal) 1 else 0)
                    put(COLUMN_DATE_EXPRESSION, if (candidate.dateExpression) 1 else 0)
                }
                check(database.insertOrThrow(TABLE_CANDIDATES, null, values) != -1L)
                if (verifySyncRows && entry.key.length + candidate.text.length + candidate.annotation.orEmpty().length +
                    candidate.okuriCondition.orEmpty().length >= SYNC_ROW_READBACK_CHARS
                ) database.verifyLastSyncRow(TABLE_CANDIDATES)
            }
        }
    }

    private fun validateDeletionOrigins(
        database: SQLiteDatabase,
        origins: List<StoredCandidateOriginRef>,
        approvedImmutableSources: Map<String, Long>,
    ) {
        origins.forEach { origin ->
            when (origin.kind) {
                CandidateOriginKind.PERSONAL -> {
                    if (origin.sourceId != PERSONAL_SOURCE_ID) throw CandidateOriginMismatchException()
                    val source = requireSource(database, PERSONAL_SOURCE_ID)
                    if (source.generation != origin.sourceGeneration) throw CandidateOriginMismatchException()
                    if (!candidateExists(database, origin)) throw CandidateOriginMismatchException()
                }
                CandidateOriginKind.STORED_SYSTEM -> {
                    if (origin.sourceId == PERSONAL_SOURCE_ID) throw CandidateOriginMismatchException()
                    val source = findSource(database, origin.sourceId) ?: throw CandidateOriginMismatchException()
                    if (source.kind != DictionarySourceKind.SYSTEM || !source.enabled || source.predictionOnly ||
                        source.generation != origin.sourceGeneration) {
                        throw CandidateOriginMismatchException()
                    }
                    if (!candidateExists(database, origin)) throw CandidateOriginMismatchException()
                }
                CandidateOriginKind.IMMUTABLE_SYSTEM -> {
                    if (origin.sourceId == PERSONAL_SOURCE_ID || findSource(database, origin.sourceId) != null) {
                        throw CandidateOriginMismatchException()
                    }
                    if (approvedImmutableSources[origin.sourceId] != origin.sourceGeneration) {
                        throw CandidateOriginMismatchException()
                    }
                }
            }
        }
    }

    private fun validateLearningOrigins(
        database: SQLiteDatabase,
        selection: CandidateSelection,
        approvedImmutableSources: Map<String, Long>,
    ) {
        val eligible = selection.origins.any { origin ->
            if (origin.predictionOnly) return@any false
            if (origin.personal) return@any true
            val source = findSource(database, origin.dictionaryId)
            if (source == null) {
                readAllowFallback(database) && approvedImmutableSources[origin.dictionaryId] == origin.generation
            } else {
                source.kind == DictionarySourceKind.SYSTEM && source.enabled && !source.predictionOnly &&
                    source.generation == origin.generation
            }
        }
        if (!eligible) throw CandidateOriginMismatchException()
    }

    private fun candidateExists(database: SQLiteDatabase, origin: StoredCandidateOriginRef): Boolean {
        val okuriClause = if (origin.okuriCondition == null) "$COLUMN_OKURI IS NULL" else "$COLUMN_OKURI = ?"
        val args = mutableListOf(origin.sourceId, origin.entryKey, origin.templateText, if (origin.dateExpression) "1" else "0")
        origin.okuriCondition?.let(args::add)
        return database.query(
            TABLE_CANDIDATES,
            arrayOf("1"),
            "$COLUMN_SOURCE_ID = ? AND $COLUMN_ENTRY_KEY = ? AND $COLUMN_TEXT = ? AND $COLUMN_DATE_EXPRESSION = ? AND $okuriClause",
            args.toTypedArray(),
            null,
            null,
            null,
            "1",
        ).use { it.moveToFirst() }
    }

    private fun insertSuppression(database: SQLiteDatabase, key: CandidateSuppressionKey) {
        val values = ContentValues().apply {
            put(COLUMN_SOURCE_ID, key.sourceId)
            put(COLUMN_ENTRY_KEY, key.entryKey)
            put(COLUMN_TEXT, key.templateText)
            put(COLUMN_OKURI, key.okuriCondition ?: NO_OKURI)
            put(COLUMN_DATE_EXPRESSION, if (key.dateExpression) 1 else 0)
        }
        if (database.insertWithOnConflict(
                TABLE_SUPPRESSIONS,
                null,
                values,
                SQLiteDatabase.CONFLICT_IGNORE,
            ) == -1L
        ) {
            throw CandidateOriginMismatchException()
        }
    }

    private fun readSuppressions(
        database: SQLiteDatabase,
        key: String?,
        includePredictionOnlySources: Boolean = true,
    ): List<CandidateSuppressionInfo> = buildList {
        val conditions = listOfNotNull(
            if (key == null) null else "c.$COLUMN_ENTRY_KEY=?",
            if (includePredictionOnlySources) null else "(s.$COLUMN_ID IS NULL OR ${predictionSourceScope(false)})",
        )
        val where = if (conditions.isEmpty()) "" else conditions.joinToString(" AND ", prefix = "WHERE ")
        database.rawQuery(
            """SELECT c.$COLUMN_SOURCE_ID,c.$COLUMN_ENTRY_KEY,c.$COLUMN_TEXT,c.$COLUMN_OKURI,c.$COLUMN_DATE_EXPRESSION
                FROM $TABLE_SUPPRESSIONS c LEFT JOIN $TABLE_SOURCES s ON c.$COLUMN_SOURCE_ID=s.$COLUMN_ID
                $where ORDER BY c.$COLUMN_SOURCE_ID,c.$COLUMN_ENTRY_KEY,c.$COLUMN_TEXT,c.$COLUMN_OKURI""".trimIndent(),
            key?.let { arrayOf(it) },
        ).use { cursor ->
            while (cursor.moveToNext()) {
                add(CandidateSuppressionInfo(CandidateSuppressionKey(
                    sourceId = cursor.getString(0),
                    entryKey = cursor.getString(1),
                    templateText = cursor.getString(2),
                    okuriCondition = cursor.getString(3).takeIf(String::isNotEmpty),
                    dateExpression = cursor.getInt(4) != 0,
                )))
            }
        }
    }

    private fun StoredCandidateOriginRef.suppressionKey() = CandidateSuppressionKey(
        sourceId,
        entryKey,
        templateText,
        okuriCondition,
        dateExpression,
    )

    private fun suppressionWhereClause(): String =
        "$COLUMN_SOURCE_ID = ? AND $COLUMN_ENTRY_KEY = ? AND $COLUMN_TEXT = ? AND $COLUMN_OKURI = ? AND $COLUMN_DATE_EXPRESSION = ?"

    private fun suppressionWhereArgs(key: CandidateSuppressionKey): Array<String> = arrayOf(
        key.sourceId,
        key.entryKey,
        key.templateText,
        key.okuriCondition ?: NO_OKURI,
        if (key.dateExpression) "1" else "0",
    )

    private fun allocateNextGeneration(database: SQLiteDatabase, source: DictionarySourceInfo): Long {
        val ledgerGeneration = database.query(
            TABLE_SOURCE_VERSIONS,
            arrayOf(COLUMN_LAST_GENERATION),
            "$COLUMN_SOURCE_ID = ?",
            arrayOf(source.id),
            null,
            null,
            null,
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else 0L }
        val next = Math.addExact(maxOf(ledgerGeneration, source.generation), 1L)
        val values = ContentValues().apply {
            put(COLUMN_SOURCE_ID, source.id)
            put(COLUMN_LAST_GENERATION, next)
        }
        check(database.insertWithOnConflict(
            TABLE_SOURCE_VERSIONS,
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE,
        ) != -1L)
        return next
    }

    private fun publishNextGeneration(
        database: SQLiteDatabase,
        source: DictionarySourceInfo,
    ): DictionarySourceInfo = source.copy(
        generation = allocateNextGeneration(database, source),
    ).also { updateSource(database, it) }

    private fun maximumEntryRank(database: SQLiteDatabase, sourceId: String): Long =
        database.rawQuery("SELECT COALESCE(MAX($COLUMN_ENTRY_RANK),0) FROM $TABLE_CANDIDATES WHERE $COLUMN_SOURCE_ID=?", arrayOf(sourceId)).use { cursor ->
            check(cursor.moveToFirst())
            cursor.getLong(0)
        }

    private fun entryRank(database: SQLiteDatabase, sourceId: String, key: String): Long? =
        database.rawQuery("SELECT $COLUMN_ENTRY_RANK FROM $TABLE_CANDIDATES WHERE $COLUMN_SOURCE_ID=? AND $COLUMN_ENTRY_KEY=? LIMIT 1", arrayOf(sourceId, key)).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else null
        }

    private fun readSection(value: String): SkkDictionarySection =
        SkkDictionarySection.entries.firstOrNull { it.serializedName == value }
            ?: throw DictionaryDatabaseCorruptionException()

    private fun readEntries(database: SQLiteDatabase, sourceId: String, key: String? = null): List<SkkDictionaryEntry> {
        val entries = linkedMapOf<String, MutableList<SkkDictionaryCandidate>>()
        val sections = linkedMapOf<String, SkkDictionarySection>()
        database.query(
            TABLE_CANDIDATES,
            arrayOf(COLUMN_ENTRY_KEY, COLUMN_TEXT, COLUMN_ANNOTATION, COLUMN_OKURI, COLUMN_SECTION, COLUMN_ANNOTATION_IS_PERSONAL, COLUMN_DATE_EXPRESSION),
            "$COLUMN_SOURCE_ID = ?" + if (key == null) "" else " AND $COLUMN_ENTRY_KEY = ?",
            if (key == null) arrayOf(sourceId) else arrayOf(sourceId, key),
            null,
            null,
            "$COLUMN_ENTRY_RANK DESC, $COLUMN_ENTRY_KEY ASC, $COLUMN_ORDINAL ASC",
        ).use { cursor ->
            while (cursor.moveToNext()) {
                sections.putIfAbsent(cursor.getString(0), readSection(cursor.getString(4)))
                entries.getOrPut(cursor.getString(0)) { mutableListOf() } += SkkDictionaryCandidate(
                    cursor.getString(1), cursor.nullableString(2), cursor.nullableString(3), cursor.getInt(5) != 0, cursor.getInt(6) != 0,
                )
            }
        }
        return entries.map { (key, candidates) -> SkkDictionaryEntry(key, candidates, sections.getValue(key)) }
    }

    private fun mergeEntries(
        imported: List<SkkDictionaryEntry>,
        existing: List<SkkDictionaryEntry>,
    ): List<SkkDictionaryEntry> {
        val oldEntries = existing.associateBy { it.key }
        val result = imported.map { entry ->
            val old = oldEntries[entry.key]?.candidates.orEmpty().associateBy { CandidateIdentity(it.text, it.okuriCondition, it.dateExpression) }
            val merged = linkedMapOf<CandidateIdentity, SkkDictionaryCandidate>()
            entry.candidates.forEach { candidate ->
                val identity = CandidateIdentity(candidate.text, candidate.okuriCondition, candidate.dateExpression)
                val prior = old[identity]
                merged[identity] = if (candidate.annotation.isNullOrEmpty() && !prior?.annotation.isNullOrEmpty()) {
                    candidate.copy(annotation = prior?.annotation, annotationIsPersonal = prior?.annotationIsPersonal ?: false)
                } else candidate
            }
            old.forEach { (identity, candidate) -> merged.putIfAbsent(identity, candidate) }
            SkkDictionaryEntry(entry.key, merged.values.toList(), entry.section)
        }
        val importedKeys = imported.map { it.key }.toSet()
        return result + existing.filterNot { it.key in importedKeys }
    }

    private fun readSnapshot(database: SQLiteDatabase, key: String?): DictionaryLookupSnapshot {
        val allSources = querySources(database)
        val scope = predictionSourceScope(includePredictionOnlySources = key == null)
        // 個人辞書に一致行がない検索でも削除用の個人世代を保持します。
        val sources = allSources.filter { it.enabled && (key == null || !it.predictionOnly) }.associate { source ->
            source.id to SnapshotBuilder(source.id, source.generation, source.kind == DictionarySourceKind.PERSONAL,
                source.predictionOnly)
        }
        val join = if (key == null) "LEFT JOIN" else "JOIN"
        val keyClause = if (key == null) "" else " AND c.$COLUMN_ENTRY_KEY = ?"
        database.rawQuery(
            """
            SELECT s.$COLUMN_ID, c.$COLUMN_ENTRY_KEY, c.$COLUMN_TEXT,
                   c.$COLUMN_ANNOTATION, c.$COLUMN_OKURI, c.$COLUMN_SECTION, c.$COLUMN_ANNOTATION_IS_PERSONAL, c.$COLUMN_DATE_EXPRESSION
              FROM $TABLE_SOURCES s
              $join $TABLE_CANDIDATES c ON c.$COLUMN_SOURCE_ID = s.$COLUMN_ID$keyClause
             WHERE $scope
             ORDER BY s.$COLUMN_KIND ASC, s.$COLUMN_ORDER ASC,
                      c.$COLUMN_ENTRY_RANK DESC, c.$COLUMN_ENTRY_KEY ASC, c.$COLUMN_ORDINAL ASC
            """.trimIndent(),
            key?.let { arrayOf(it) },
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0)
                val builder = sources.getValue(id)
                if (!cursor.isNull(2)) {
                    builder.sections.putIfAbsent(cursor.getString(1), readSection(cursor.getString(5)))
                    builder.entries.getOrPut(cursor.getString(1)) { mutableListOf() } += SkkDictionaryCandidate(
                        text = cursor.getString(2),
                        annotation = cursor.nullableString(3),
                        okuriCondition = cursor.nullableString(4),
                        annotationIsPersonal = cursor.getInt(6) != 0,
                        dateExpression = cursor.getInt(7) != 0,
                    )
                }
            }
        }
        var personal: SkkDictionarySource? = null
        val systems = mutableListOf<SkkDictionarySource>()
        sources.values.forEach { source ->
            val snapshot = source.asSource()
            if (source.personal) personal = snapshot else systems += snapshot
        }
        return DictionaryLookupSnapshot(personal, systems, readSuppressions(database, key, includePredictionOnlySources = key == null),
            allSources.map { it.id }.toSet(), readRevision(database), readAllowFallback(database))
    }

    private fun querySources(database: SQLiteDatabase): List<DictionarySourceInfo> = buildList {
        database.query(
            TABLE_SOURCES,
            SOURCE_COLUMNS,
            null,
            null,
            null,
            null,
            "$COLUMN_KIND ASC, $COLUMN_ORDER ASC",
        ).use { cursor -> while (cursor.moveToNext()) add(cursor.sourceInfo()) }
    }

    private fun findSource(database: SQLiteDatabase, id: String): DictionarySourceInfo? =
        database.query(
            TABLE_SOURCES,
            SOURCE_COLUMNS,
            "$COLUMN_ID = ?",
            arrayOf(id),
            null,
            null,
            null,
        ).use { cursor -> if (cursor.moveToFirst()) cursor.sourceInfo() else null }

    private fun requireSource(database: SQLiteDatabase, id: String): DictionarySourceInfo =
        requireNotNull(findSource(database, id)) { "辞書IDが存在しません: $id" }

    private fun checkGeneration(source: DictionarySourceInfo, expected: Long?) {
        if (expected != null && expected != source.generation) {
            throw StaleDictionaryGenerationException(source.id, expected, source.generation)
        }
    }

    private fun nextSystemOrder(database: SQLiteDatabase): Int = database.rawQuery(
        "SELECT COALESCE(MAX($COLUMN_ORDER), -1) + 1 FROM $TABLE_SOURCES WHERE $COLUMN_KIND = $KIND_SYSTEM",
        null,
    ).use { cursor -> cursor.moveToFirst(); cursor.getInt(0) }

    private fun insertSource(database: SQLiteDatabase, source: DictionarySourceInfo) {
        check(database.insertOrThrow(TABLE_SOURCES, null, source.values()) != -1L)
    }

    private fun updateSource(database: SQLiteDatabase, source: DictionarySourceInfo) {
        check(database.update(TABLE_SOURCES, source.values(includeId = false), "$COLUMN_ID = ?", arrayOf(source.id)) == 1)
    }

    private fun DictionarySourceInfo.values(includeId: Boolean = true) = ContentValues().apply {
        if (includeId) put(COLUMN_ID, id)
        put(COLUMN_NAME, name)
        put(COLUMN_KIND, if (kind == DictionarySourceKind.PERSONAL) KIND_PERSONAL else KIND_SYSTEM)
        put(COLUMN_GENERATION, generation)
        put(COLUMN_ENABLED, if (enabled) 1 else 0)
        put(COLUMN_ORDER, order)
        putNullable(COLUMN_ORIGIN_URL, originUrl)
        put(COLUMN_PREDICTION_ONLY, if (predictionOnly) 1 else 0)
    }

    private fun Cursor.sourceInfo() = DictionarySourceInfo(
        id = getString(0),
        name = getString(1),
        kind = if (getInt(2) == KIND_PERSONAL) DictionarySourceKind.PERSONAL else DictionarySourceKind.SYSTEM,
        generation = getLong(3),
        enabled = getInt(4) != 0,
        order = getInt(5),
        originUrl = nullableString(6),
        predictionOnly = getInt(7) != 0,
    )

    private fun deleteOriginLearning(database: SQLiteDatabase, origin: UsageDeletionIdentity) {
        val (entryKey, templateText, okuriCondition, dateExpression) = origin
        database.delete(
            TABLE_USAGE,
            "$COLUMN_ENTRY_KEY=? AND $COLUMN_TEMPLATE_TEXT=? AND $COLUMN_OKURI=? AND $COLUMN_DATE_EXPRESSION=?",
            arrayOf(entryKey, templateText, okuriCondition ?: NO_OKURI, if (dateExpression) "1" else "0"),
        )
        if (!dateExpression && okuriCondition == null) {
            database.delete("prediction_history", "reading=? AND surface=?", arrayOf(entryKey, templateText))
        }
    }

    private data class UsageDeletionIdentity(val entryKey: String, val templateText: String, val okuriCondition: String?, val dateExpression: Boolean)
    private fun StoredCandidateOriginRef.usageDeletionIdentity() = UsageDeletionIdentity(entryKey, templateText, okuriCondition, dateExpression)

    private data class CandidateIdentity(val text: String, val okuri: String?, val dateExpression: Boolean)
    private data class SnapshotBuilder(
        val id: String,
        val generation: Long,
        val personal: Boolean,
        val predictionOnly: Boolean,
        val entries: LinkedHashMap<String, MutableList<SkkDictionaryCandidate>> = linkedMapOf(),
        val sections: LinkedHashMap<String, SkkDictionarySection> = linkedMapOf(),
    ) {
        fun asSource() = SkkDictionarySource(
            id, generation, entries.map { (key, candidates) -> SkkDictionaryEntry(key, candidates, sections.getValue(key)) },
            predictionOnly = predictionOnly,
        )
    }

    private class Helper(
        context: Context,
        name: String,
        private val databaseConfigurator: DictionaryDatabaseConfigurator,
    ) : SQLiteOpenHelper(
        context,
        name,
        null,
        DATABASE_VERSION,
        PreservingCorruptionHandler,
    ) {
        override fun onConfigure(database: SQLiteDatabase) {
            database.setForeignKeyConstraintsEnabled(true)
        }

        override fun onOpen(database: SQLiteDatabase) {
            super.onOpen(database)
            databaseConfigurator.configure(database)
        }

        override fun onCreate(database: SQLiteDatabase) {
            database.execSQL(
                """
                CREATE TABLE $TABLE_SOURCES (
                    $COLUMN_ID TEXT PRIMARY KEY NOT NULL,
                    $COLUMN_NAME TEXT NOT NULL,
                    $COLUMN_KIND INTEGER NOT NULL,
                    $COLUMN_GENERATION INTEGER NOT NULL,
                    $COLUMN_ENABLED INTEGER NOT NULL,
                    $COLUMN_ORDER INTEGER NOT NULL,
                    $COLUMN_ORIGIN_URL TEXT,
                    $COLUMN_PREDICTION_ONLY $PREDICTION_ONLY_DEFINITION
                )
                """.trimIndent(),
            )
            database.execSQL(
                """
                CREATE TABLE $TABLE_CANDIDATES (
                    $COLUMN_SOURCE_ID TEXT NOT NULL,
                    $COLUMN_ENTRY_KEY TEXT NOT NULL,
                    $COLUMN_ORDINAL INTEGER NOT NULL,
                    $COLUMN_TEXT TEXT NOT NULL,
                    $COLUMN_ANNOTATION TEXT,
                    $COLUMN_OKURI TEXT,
                    $COLUMN_SECTION TEXT NOT NULL,
                    $COLUMN_ENTRY_RANK INTEGER NOT NULL CHECK($COLUMN_ENTRY_RANK>=0),
                    $COLUMN_ANNOTATION_IS_PERSONAL INTEGER NOT NULL CHECK($COLUMN_ANNOTATION_IS_PERSONAL IN (0,1)),
                    PRIMARY KEY ($COLUMN_SOURCE_ID, $COLUMN_ENTRY_KEY, $COLUMN_ORDINAL),
                    FOREIGN KEY ($COLUMN_SOURCE_ID) REFERENCES $TABLE_SOURCES($COLUMN_ID) ON DELETE CASCADE
                )
                """.trimIndent(),
            )
            database.execSQL(
                "CREATE INDEX candidates_key_lookup ON $TABLE_CANDIDATES($COLUMN_ENTRY_KEY, $COLUMN_SOURCE_ID, $COLUMN_ORDINAL)",
            )
            createEntryRankIndex(database)
            createVersion2Tables(database)
            createVersion3Tables(database)
            createVersion5Tables(database)
            migrateVersion7(database)
            database.createPredictionHistory()
            database.createSyncTracking()
            database.createSyncSchedule()
            database.createDeltaTables()
            val personal = ContentValues().apply {
                put(COLUMN_ID, PERSONAL_SOURCE_ID)
                put(COLUMN_NAME, PERSONAL_SOURCE_NAME)
                put(COLUMN_KIND, KIND_PERSONAL)
                put(COLUMN_GENERATION, 0)
                put(COLUMN_ENABLED, 1)
                put(COLUMN_ORDER, 0)
            }
            check(database.insertOrThrow(TABLE_SOURCES, null, personal) != -1L)
            val version = ContentValues().apply {
                put(COLUMN_SOURCE_ID, PERSONAL_SOURCE_ID)
                put(COLUMN_LAST_GENERATION, 0)
            }
            check(database.insertOrThrow(TABLE_SOURCE_VERSIONS, null, version) != -1L)
        }

        override fun onUpgrade(database: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            require(oldVersion in 1..12 && newVersion == DATABASE_VERSION)
            if (oldVersion == 1) {
                createVersion2Tables(database)
                database.execSQL("INSERT INTO $TABLE_SOURCE_VERSIONS SELECT $COLUMN_ID, $COLUMN_GENERATION FROM $TABLE_SOURCES")
            }
            if (oldVersion < 3) createVersion3Tables(database)
            if (oldVersion < 4) database.execSQL("ALTER TABLE $TABLE_SOURCES ADD COLUMN $COLUMN_ORIGIN_URL TEXT")
            if (oldVersion < 5) createVersion5Tables(database)
            if (oldVersion < 6) migrateVersion6(database)
            if (oldVersion < 7) migrateVersion7(database)
            if (oldVersion < 8) database.createPredictionHistory() else if (oldVersion == 8) database.migratePredictionHistoryFromV8()
            if (oldVersion < 10) database.createSyncTracking()
            database.createSyncSchedule()
            database.createDeltaTables()
            if (oldVersion == 10) {
                database.execSQL("""INSERT INTO sync_schedule
                    SELECT X'00', revision, 0, 0 FROM sync_metadata WHERE account_binding IS NOT NULL""")
            }
            val hasPredictionOnly = database.rawQuery("PRAGMA table_info($TABLE_SOURCES)", null).use { columns ->
                val nameColumn = columns.getColumnIndexOrThrow("name")
                var found = false
                while (!found && columns.moveToNext()) found = columns.getString(nameColumn) == COLUMN_PREDICTION_ONLY
                found
            }
            if (!hasPredictionOnly) {
                database.execSQL("ALTER TABLE $TABLE_SOURCES ADD COLUMN $COLUMN_PREDICTION_ONLY $PREDICTION_ONLY_DEFINITION")
            }
        }

        private fun migrateVersion7(database: SQLiteDatabase) {
            database.execSQL("ALTER TABLE $TABLE_CANDIDATES ADD COLUMN $COLUMN_DATE_EXPRESSION INTEGER NOT NULL DEFAULT 0 CHECK($COLUMN_DATE_EXPRESSION IN (0,1))")
            database.execSQL("DROP INDEX IF EXISTS suppressions_key_lookup")
            database.execSQL("ALTER TABLE $TABLE_SUPPRESSIONS RENAME TO legacy_suppressions")
            database.execSQL("CREATE TABLE $TABLE_SUPPRESSIONS ($COLUMN_SOURCE_ID TEXT NOT NULL,$COLUMN_ENTRY_KEY TEXT NOT NULL,$COLUMN_TEXT TEXT NOT NULL,$COLUMN_OKURI TEXT NOT NULL,$COLUMN_DATE_EXPRESSION INTEGER NOT NULL DEFAULT 0 CHECK($COLUMN_DATE_EXPRESSION IN (0,1)),PRIMARY KEY($COLUMN_SOURCE_ID,$COLUMN_ENTRY_KEY,$COLUMN_TEXT,$COLUMN_OKURI,$COLUMN_DATE_EXPRESSION))")
            database.execSQL("INSERT INTO $TABLE_SUPPRESSIONS SELECT $COLUMN_SOURCE_ID,$COLUMN_ENTRY_KEY,$COLUMN_TEXT,$COLUMN_OKURI,0 FROM legacy_suppressions")
            database.execSQL("DROP TABLE legacy_suppressions")
            database.execSQL("CREATE INDEX suppressions_key_lookup ON $TABLE_SUPPRESSIONS($COLUMN_ENTRY_KEY,$COLUMN_SOURCE_ID)")
            database.execSQL("DROP INDEX IF EXISTS prediction_usage_recency")
            database.execSQL("ALTER TABLE $TABLE_USAGE RENAME TO legacy_usage")
            database.execSQL("CREATE TABLE $TABLE_USAGE ($COLUMN_ENTRY_KEY TEXT NOT NULL,$COLUMN_TEMPLATE_TEXT TEXT NOT NULL,$COLUMN_OKURI TEXT NOT NULL,$COLUMN_COMMITTED_TEXT TEXT NOT NULL,$COLUMN_LAST_USED_SEQUENCE INTEGER NOT NULL,$COLUMN_DATE_EXPRESSION INTEGER NOT NULL DEFAULT 0 CHECK($COLUMN_DATE_EXPRESSION IN (0,1)),PRIMARY KEY($COLUMN_ENTRY_KEY,$COLUMN_TEMPLATE_TEXT,$COLUMN_OKURI,$COLUMN_COMMITTED_TEXT,$COLUMN_DATE_EXPRESSION))")
            database.execSQL("INSERT INTO $TABLE_USAGE SELECT $COLUMN_ENTRY_KEY,$COLUMN_TEMPLATE_TEXT,$COLUMN_OKURI,$COLUMN_COMMITTED_TEXT,$COLUMN_LAST_USED_SEQUENCE,0 FROM legacy_usage")
            database.execSQL("DROP TABLE legacy_usage")
            database.execSQL("CREATE INDEX prediction_usage_recency ON $TABLE_USAGE($COLUMN_LAST_USED_SEQUENCE DESC,$COLUMN_ENTRY_KEY,$COLUMN_COMMITTED_TEXT)")
        }

        private fun migrateVersion6(database: SQLiteDatabase) {
            database.execSQL("ALTER TABLE $TABLE_CANDIDATES ADD COLUMN $COLUMN_SECTION TEXT NOT NULL DEFAULT 'okuri-nasi'")
            database.execSQL("ALTER TABLE $TABLE_CANDIDATES ADD COLUMN $COLUMN_ENTRY_RANK INTEGER NOT NULL DEFAULT 0 CHECK($COLUMN_ENTRY_RANK>=0)")
            database.execSQL("ALTER TABLE $TABLE_CANDIDATES ADD COLUMN $COLUMN_ANNOTATION_IS_PERSONAL INTEGER NOT NULL DEFAULT 0 CHECK($COLUMN_ANNOTATION_IS_PERSONAL IN (0,1))")
            // 旧版には元の見出し順がないため、従来の辞書順を決定的に再現します。
            var previousSource: String? = null
            var rank = 0L
            database.rawQuery("SELECT DISTINCT $COLUMN_SOURCE_ID,$COLUMN_ENTRY_KEY FROM $TABLE_CANDIDATES ORDER BY $COLUMN_SOURCE_ID,$COLUMN_ENTRY_KEY DESC", null).use { cursor ->
                while (cursor.moveToNext()) {
                    val sourceId = cursor.getString(0)
                    val key = cursor.getString(1)
                    if (sourceId != previousSource) rank = 0
                    rank = Math.addExact(rank, 1L)
                    previousSource = sourceId
                    database.execSQL("UPDATE $TABLE_CANDIDATES SET $COLUMN_SECTION=?,$COLUMN_ENTRY_RANK=? WHERE $COLUMN_SOURCE_ID=? AND $COLUMN_ENTRY_KEY=?",
                        arrayOf(SkkDictionarySection.infer(key).serializedName, rank, sourceId, key))
                }
            }
            createEntryRankIndex(database)
        }

        private fun createEntryRankIndex(database: SQLiteDatabase) {
            database.execSQL("CREATE INDEX candidates_entry_order ON $TABLE_CANDIDATES($COLUMN_SOURCE_ID,$COLUMN_ENTRY_RANK DESC,$COLUMN_ENTRY_KEY,$COLUMN_ORDINAL)")
        }

        private fun createVersion3Tables(database: SQLiteDatabase) {
            database.execSQL("CREATE TABLE $TABLE_METADATA (singleton INTEGER PRIMARY KEY CHECK(singleton=1), revision INTEGER NOT NULL, allow_fallback INTEGER NOT NULL)")
            database.execSQL("INSERT INTO $TABLE_METADATA(singleton,revision,allow_fallback) VALUES(1, 0, 1)")
        }

        private fun createVersion5Tables(database: SQLiteDatabase) {
            database.execSQL("ALTER TABLE $TABLE_METADATA ADD COLUMN $COLUMN_USAGE_SEQUENCE INTEGER NOT NULL DEFAULT 0")
            database.execSQL("""
                CREATE TABLE IF NOT EXISTS $TABLE_USAGE (
                    $COLUMN_ENTRY_KEY TEXT NOT NULL,
                    $COLUMN_TEMPLATE_TEXT TEXT NOT NULL,
                    $COLUMN_OKURI TEXT NOT NULL,
                    $COLUMN_COMMITTED_TEXT TEXT NOT NULL,
                    $COLUMN_LAST_USED_SEQUENCE INTEGER NOT NULL,
                    PRIMARY KEY ($COLUMN_ENTRY_KEY,$COLUMN_TEMPLATE_TEXT,$COLUMN_OKURI,$COLUMN_COMMITTED_TEXT)
                )
            """.trimIndent())
            database.execSQL("CREATE INDEX IF NOT EXISTS prediction_usage_recency ON $TABLE_USAGE($COLUMN_LAST_USED_SEQUENCE DESC,$COLUMN_ENTRY_KEY,$COLUMN_COMMITTED_TEXT)")
        }

        private fun createVersion2Tables(database: SQLiteDatabase) {
            database.execSQL(
                """
                CREATE TABLE $TABLE_SUPPRESSIONS (
                    $COLUMN_SOURCE_ID TEXT NOT NULL,
                    $COLUMN_ENTRY_KEY TEXT NOT NULL,
                    $COLUMN_TEXT TEXT NOT NULL,
                    $COLUMN_OKURI TEXT NOT NULL,
                    PRIMARY KEY ($COLUMN_SOURCE_ID, $COLUMN_ENTRY_KEY, $COLUMN_TEXT, $COLUMN_OKURI)
                )
                """.trimIndent(),
            )
            database.execSQL(
                "CREATE INDEX suppressions_key_lookup ON $TABLE_SUPPRESSIONS($COLUMN_ENTRY_KEY, $COLUMN_SOURCE_ID)",
            )
            database.execSQL(
                """
                CREATE TABLE $TABLE_SOURCE_VERSIONS (
                    $COLUMN_SOURCE_ID TEXT PRIMARY KEY NOT NULL,
                    $COLUMN_LAST_GENERATION INTEGER NOT NULL
                )
                """.trimIndent(),
            )
        }
    }

    /** 既定ハンドラーの自動削除を避け、破損ファイルを復旧判断のために残します。 */
    private object PreservingCorruptionHandler : DatabaseErrorHandler {
        override fun onCorruption(dbObj: SQLiteDatabase) {
            throw DictionaryDatabaseCorruptionException()
        }
    }

    companion object {
        private val CODE_POINT_ORDER = Comparator<String> { left, right ->
            val a = left.codePoints().iterator()
            val b = right.codePoints().iterator()
            var result = 0
            while (a.hasNext() && b.hasNext() && result == 0) result = a.nextInt().compareTo(b.nextInt())
            if (result != 0) result else a.hasNext().compareTo(b.hasNext())
        }
        const val PERSONAL_SOURCE_ID = "personal"
        private const val PERSONAL_SOURCE_NAME = "個人辞書"
        private const val DEFAULT_DATABASE_NAME = "skk-dictionaries.db"
        // 通常の短い行では追加照会を省きます。同期データの長さの上限ではありません。
        private const val SYNC_ROW_READBACK_CHARS = 64 * 1024
        private const val DATABASE_VERSION = 13
        private const val MISSING_GENERATION = -1L
        private const val KIND_PERSONAL = 0
        private const val KIND_SYSTEM = 1
        private const val TABLE_SOURCES = "dictionary_sources"
        private const val TABLE_CANDIDATES = "dictionary_candidates"
        private const val TABLE_SUPPRESSIONS = "candidate_suppressions"
        private const val COLUMN_DATE_EXPRESSION = "date_expression"
        private const val TABLE_SOURCE_VERSIONS = "dictionary_source_versions"
        private const val TABLE_METADATA = "dictionary_metadata"
        private const val TABLE_USAGE = "candidate_usage"
        private const val COLUMN_ID = "source_id"
        private const val COLUMN_NAME = "source_name"
        private const val COLUMN_KIND = "source_kind"
        private const val COLUMN_GENERATION = "generation"
        private const val COLUMN_ENABLED = "enabled"
        private const val COLUMN_ORDER = "source_order"
        private const val COLUMN_ORIGIN_URL = "origin_url"
        private const val COLUMN_PREDICTION_ONLY = "prediction_only"
        private const val PREDICTION_ONLY_DEFINITION =
            "INTEGER NOT NULL DEFAULT 0 CHECK($COLUMN_PREDICTION_ONLY=0 OR ($COLUMN_PREDICTION_ONLY=1 AND $COLUMN_KIND=$KIND_SYSTEM))"
        private const val COLUMN_SOURCE_ID = "source_id"
        private const val COLUMN_ENTRY_KEY = "entry_key"
        private const val COLUMN_ORDINAL = "ordinal"
        private const val COLUMN_TEXT = "candidate_text"
        private const val COLUMN_ANNOTATION = "annotation"
        private const val COLUMN_SECTION = "entry_section"
        private const val COLUMN_ENTRY_RANK = "entry_rank"
        private const val COLUMN_ANNOTATION_IS_PERSONAL = "annotation_is_personal"
        private const val COLUMN_OKURI = "okuri_condition"
        private const val COLUMN_LAST_GENERATION = "last_generation"
        private const val COLUMN_TEMPLATE_TEXT = "template_text"
        private const val COLUMN_COMMITTED_TEXT = "committed_text"
        private const val COLUMN_LAST_USED_SEQUENCE = "last_used_sequence"
        private const val COLUMN_USAGE_SEQUENCE = "usage_sequence"
        private const val NO_OKURI = ""
        private const val UNSUPPRESSED_HISTORY = """
            NOT EXISTS (
                SELECT 1 FROM $TABLE_SUPPRESSIONS x
                WHERE x.$COLUMN_ENTRY_KEY=h.reading AND x.$COLUMN_TEXT=h.surface
                    AND x.$COLUMN_DATE_EXPRESSION=0 AND x.$COLUMN_OKURI=''
            )
        """
        private val SOURCE_COLUMNS = arrayOf(
            COLUMN_ID, COLUMN_NAME, COLUMN_KIND, COLUMN_GENERATION, COLUMN_ENABLED, COLUMN_ORDER, COLUMN_ORIGIN_URL,
            COLUMN_PREDICTION_ONLY,
        )
    }
}

private fun isValidStoredOrigin(value: String): Boolean = try {
    val uri = URI(value)
    when {
        uri.scheme.equals("https", ignoreCase = true) ->
            !uri.host.isNullOrBlank() && uri.userInfo == null && uri.fragment == null
        uri.scheme.equals("content", ignoreCase = true) ->
            !uri.isOpaque && !uri.rawAuthority.isNullOrBlank() && uri.userInfo == null && uri.fragment == null
        else -> false
    }
} catch (_: Exception) {
    false
}

private fun ContentValues.putNullable(key: String, value: String?) {
    if (value == null) putNull(key) else put(key, value)
}

private fun Cursor.nullableString(index: Int): String? = if (isNull(index)) null else getString(index)

private inline fun <T> SQLiteDatabase.inTransaction(block: () -> T): T {
    beginTransaction()
    return finishTransaction {
        val result = block()
        val revision = rawQuery("SELECT revision FROM dictionary_metadata WHERE singleton=1", null).use {
            check(it.moveToFirst()); it.getLong(0)
        }
        execSQL("UPDATE dictionary_metadata SET revision=? WHERE singleton=1", arrayOf(Math.addExact(revision, 1L)))
        result
    }
}

private inline fun <T> SQLiteDatabase.inReadTransaction(block: () -> T): T {
    beginTransactionNonExclusive()
    return finishTransaction(block)
}

private inline fun <T> SQLiteDatabase.finishTransaction(block: () -> T): T {
    var failure: Throwable? = null
    return try {
        block().also { setTransactionSuccessful() }
    } catch (error: Throwable) {
        failure = error
        throw error
    } finally {
        try {
            endTransaction()
        } catch (cleanup: Throwable) {
            // SQLITE_FULL 等の自動ロールバック後の終了失敗で、元の原因を隠しません。
            val original = failure
            if (original == null) throw cleanup
            if (original !== cleanup) original.addSuppressed(cleanup)
        }
    }
}
