package se.haya.skk.dictionary

import android.database.sqlite.SQLiteDatabase
import java.io.ByteArrayOutputStream
import java.util.UUID
import se.haya.skk.core.sync.checkpoint.CheckpointRow.History
import se.haya.skk.core.sync.checkpoint.CheckpointRow.Setting
import se.haya.skk.core.sync.SyncLearningReset
import se.haya.skk.core.sync.delta.*
import se.haya.skk.core.sync.rows.*
import se.haya.skk.sync.SyncConflictException

internal data class DeltaIdentity(val actor: String, val blocked: Boolean)

internal data class DeltaPreview(
    val revision: Long, val words: Long, val usages: Long, val history: Long,
    val settings: Map<String, String>, val evidence: String? = null,
)

/** 通信は呼び出し側で行います。各ページの読み書きが終わると辞書の排他を解放します。 */
internal class SQLiteDeltaStore(
    private val repository: SQLiteDictionaryRepository,
    private val binding: String,
    val actor: String,
    private val guard: (Long?, () -> Boolean) -> Boolean = { _, block -> block() },
    private val validateSettings: (Map<String, String>, Map<String, String>) -> Unit = { _, _ -> },
    private val runCommit: (() -> SyncLearningReset?) -> Unit = { it() },
) {
    init { require(binding.isNotBlank() && actor.isNotBlank()) }

    private fun SQLiteDatabase.live() = checkNotNull(position(LIVE, binding, actor))
    private fun SQLiteDatabase.blocked() = scalar("SELECT EXISTS(SELECT 1 FROM delta_state WHERE bucket='live' AND blocked=1)") != 0L
    private fun SQLiteDatabase.paused() = scalar("SELECT EXISTS(SELECT 1 FROM delta_state WHERE bucket='live' AND paused=1)") != 0L
    private fun SQLiteDatabase.pendingSettings() = scalar("SELECT EXISTS(SELECT 1 FROM delta_settings)") != 0L
    private fun SQLiteDatabase.committed() = !blocked() && !paused() && !pendingSettings() && firstFrozen(actor) == null &&
        scalar("SELECT clear_revision FROM sync_metadata") == 0L &&
        scalar("SELECT EXISTS(SELECT 1 FROM delta_cutoff_pending WHERE bucket='live')") == 0L

    fun knownDigest(dot: Dot): String? = repository.deltaTransaction {
        if (position(LIVE, binding, actor) == null) null else knownDigest(LIVE, dot)
    }

    // 初回参加を別のアカウントで中断した場合も、元の参加者の連番を引き継ぎます。
    fun activeIdentity(): DeltaIdentity? = repository.deltaTransaction {
        rawQuery("SELECT actor,blocked FROM delta_state WHERE bucket='live' AND binding=?", arrayOf(binding)).use {
            if (it.moveToFirst()) DeltaIdentity(it.getString(0), it.getInt(1) != 0) else null
        }
    }

    fun state(): ReplicaState? = repository.deltaTransaction { position(LIVE, binding, actor)?.state }
    /** 境界を超えた本文と適用位置は変更せず、端末一覧にだけ停止時の除外記録を反映します。 */
    fun displayMembership(): Membership? = repository.deltaTransaction {
        val known = position(LIVE, binding, actor)?.state?.membership ?: return@deltaTransaction null
        val fences = rawQuery("SELECT actor,boundary FROM delta_fence", null).use { cursor ->
            buildMap { while (cursor.moveToNext()) put(cursor.getString(0), cursor.getLong(1)) }
        }
        known.merge(Membership(fences.keys, fences))
    }

    fun epochs(): RowEpochs = repository.deltaTransaction { live().epochs }
    fun committedState(): ReplicaState? = repository.deltaTransaction {
        position(LIVE, binding, actor)?.state?.takeIf { committed() && actor in it.membership.active }
    }

    fun resume() {
        if (!guard(null) {
                repository.deltaTransaction {
                    execSQL("UPDATE delta_state SET paused=0 WHERE bucket='live' AND binding=? AND actor=? AND paused=1",
                        arrayOf(binding, actor))
                    true
                }
            }) throw SyncConflictException()
    }

    fun observe(membership: Membership): Boolean = guard(null) { observeCurrent(membership) }

    private fun observeCurrent(membership: Membership): Boolean = repository.deltaTransaction {
        if (paused()) return@deltaTransaction false
        val current = live()
        val next = current.state.observeMembership(membership)
        if (blocked() || next == null || actor !in next.membership.active) {
            // 境界超過時に本文と位置は変更しません。観測した除外を後の一覧消失で忘れません。
            for ((id, n) in membership.cuts) {
                execSQL("INSERT OR REPLACE INTO delta_fence VALUES(?,MIN(?,COALESCE((SELECT boundary FROM delta_fence WHERE actor=?),?)))",
                    arrayOf<Any>(id, n, id, n))
            }
            execSQL("UPDATE delta_state SET blocked=1 WHERE bucket='live'")
            false
        } else {
            savePosition(LIVE, binding, actor, current.copy(state = next))
            true
        }
    }

    fun frozen(): FrozenDelta? = repository.deltaTransaction {
        live()
        check(!blocked())
        firstFrozen(actor)
    }

    fun freeze(settings: Map<String, String>): FrozenDelta? {
        var frozen: FrozenDelta? = null
        runCommit {
            repository.deltaTransaction { publish ->
                val before = live()
                check(!blocked() && !paused() && !pendingSettings())
                var changed = false
                if (firstFrozen(actor) == null || scalar("SELECT clear_revision FROM sync_metadata") != 0L) {
                    val journal = DeltaJournal(this, binding, actor, before)
                    journal.capture(settings)
                    changed = journal.projectionChanged
                }
                frozen = firstFrozen(actor)
                if (changed) {
                    publish()
                    SyncLearningReset()
                } else null
            }
        }
        return frozen
    }

    fun frozenPage(after: String? = null, limit: Int = 128): List<SyncRow> = repository.deltaTransaction {
        live()
        check(!blocked())
        val seq = checkNotNull(firstFrozen(actor)).header.dot.sequence
        deltaPage("out:$seq", after, limit)
    }

    fun checkpointPage(after: String? = null, limit: Int = 128): List<SyncRow> = repository.deltaTransaction {
        live()
        check(committed())
        deltaPage(LIVE, after, limit)
    }

    fun beginPublication(digest: String) = repository.deltaTransaction {
        live()
        check(!blocked() && !paused() && !pendingSettings() && firstFrozen(actor)?.digest == digest)
        execSQL("UPDATE delta_outbox SET attempted=1 WHERE digest=?", arrayOf(digest))
    }

    fun published(digest: String) = repository.deltaTransaction {
        live()
        check(!blocked())
        val frozen = checkNotNull(firstFrozen(actor))
        require(frozen.digest == digest)
        val seq = frozen.header.dot.sequence.toString()
        delete("delta_registered", "seq=?", arrayOf(seq))
        delete("delta_rows", "bucket=?", arrayOf("out:$seq"))
        delete("delta_outbox", "seq=?", arrayOf(seq))
        if (firstFrozen(actor) == null) delete("sync_schedule", "identity=X'01'", null)
        Unit
    }

    private fun SQLiteDatabase.requireStage(token: String) {
        check(scalar("SELECT EXISTS(SELECT 1 FROM delta_stage WHERE token=? AND binding=? AND actor=?)", token, binding, actor) != 0L)
    }

    private fun SQLiteDatabase.discardStage(token: String) {
        for (table in listOf("delta_rows", "delta_members", "delta_receipts", "delta_state", "delta_cutoff_pending")) {
            delete(table, "bucket=?", arrayOf(token))
        }
        delete("delta_stage", "token=?", arrayOf(token))
    }

    private fun SQLiteDatabase.newStage(preview: Boolean): String {
        val prefix = if (preview) "preview:" else "stage:"
        rawQuery("SELECT token FROM delta_stage WHERE token LIKE ?", arrayOf("$prefix%")).use {
            if (it.moveToFirst()) discardStage(it.getString(0))
        }
        val token = prefix + UUID.randomUUID()
        execSQL("INSERT INTO delta_stage VALUES(?,?,?)", arrayOf(token, binding, actor))
        return token
    }

    fun beginStage(): String = repository.deltaTransaction { newStage(false) }
    fun stage(token: String, rows: List<SyncRow>) = repository.deltaTransaction {
        requireStage(token)
        require(token.startsWith("stage:"))
        rows.forEach { putDeltaRow(token, it, replace = false) }
    }

    fun beginPreview(membership: Membership): String = repository.deltaTransaction {
        val token = newStage(true)
        savePosition(token, binding, actor, DeltaPosition(ReplicaState(membership), RowEpochs(), 0))
        token
    }

    fun previewState(preview: String): ReplicaState = repository.deltaTransaction {
        requireStage(preview)
        checkNotNull(position(preview, binding, actor)).state
    }

    fun previewEpochs(preview: String): RowEpochs = repository.deltaTransaction {
        requireStage(preview)
        checkNotNull(position(preview, binding, actor)).epochs
    }

    fun mergeCheckpoint(preview: String, token: String, state: ReplicaState, epochs: RowEpochs): Boolean =
        repository.deltaTransaction {
            requireStage(preview)
            requireStage(token)
            require(state.clears == epochs.clears)
            val before = checkNotNull(position(preview, binding, actor))
            val after = before.state.mergeCheckpoint(state) ?: return@deltaTransaction false
            val result = DeltaActivation(this, preview, before).merge(token, after, epochs)
            savePosition(preview, binding, actor, result)
            discardStage(token)
            true
        }

    fun mergeDelta(preview: String, token: String, header: DeltaHeader, epochs: RowEpochs, digest: String): Receipt =
        repository.deltaTransaction {
            requireStage(preview)
            requireStage(token)
            val before = checkNotNull(position(preview, binding, actor))
            verifyDelta(token, header, epochs, digest)
            val receipt = before.state.decide(header, digest, knownDigest(preview, header.dot))
            if (receipt is Receipt.Apply) {
                val after = DeltaActivation(this, preview, before).merge(token, receipt.state, epochs)
                savePosition(preview, binding, actor, after)
                execSQL("INSERT INTO delta_receipts VALUES(?,?,?,?)", arrayOf<Any>(preview, header.dot.actor, header.dot.sequence, digest))
            }
            if (receipt is Receipt.Apply || receipt == Receipt.Duplicate) discardStage(token)
            receipt
        }

    fun localPreview(settings: Map<String, String>): DeltaPreview = repository.deltaTransaction {
        DeltaPreview(syncRevision(), scalar("SELECT COUNT(*) FROM dictionary_candidates WHERE source_id='personal'"),
            scalar("SELECT COUNT(*) FROM candidate_usage"), scalar("SELECT COUNT(*) FROM prediction_history"), settings)
    }

    fun stagedPreview(token: String, epochs: RowEpochs): DeltaPreview = repository.deltaTransaction {
        requireStage(token)
        fun count(kind: Int) = scalar("SELECT COUNT(*) FROM delta_rows WHERE bucket=? AND kind=$kind AND deleted=0", token)
        execSQL("INSERT OR REPLACE INTO delta_preview VALUES(?,?,?)", arrayOf<Any>(token, binding, RowCodec.encodeEpochs(epochs)))
        delete("delta_evidence", "token=?", arrayOf(token))
        execSQL("""INSERT INTO delta_evidence SELECT bucket,origin,clock,actor FROM delta_rows
            WHERE bucket=? AND kind=$RESET""", arrayOf(token))
        delete("delta_history_evidence", "token=?", arrayOf(token))
        if (scalar("SELECT EXISTS(SELECT 1 FROM delta_evidence WHERE token=?)", token) != 0L) {
            rawQuery("SELECT * FROM prediction_history", null).use {
                val increments = it.getColumnIndexOrThrow("delta_increments")
                while (it.moveToNext()) {
                    val record = History(it.historyEntry())
                    execSQL("""INSERT INTO delta_history_evidence SELECT ?,?,?
                        WHERE EXISTS(SELECT 1 FROM delta_evidence WHERE token=? AND origin=?)""",
                        arrayOf<Any?>(token, RowMerge.key(record), it.getInt(increments), token, RowMerge.originKey(record)))
                }
            }
        }
        DeltaPreview(syncRevision(), count(WORD), count(USAGE), count(HISTORY), readDeltaSettings(token), token)
    }

    private fun <T> activate(
        token: String, settings: Map<String, String>, join: DeltaJoin? = null,
        block: SQLiteDatabase.((SyncLearningReset) -> Unit) -> T,
    ): T {
        // 設定ストアのキューを待つ間は辞書のキューや設定の世代ロックを保持しません。
        val changed = repository.deltaTransaction {
            requireStage(token)
            val current = if (join == null) live() else null
            buildMap {
                forRows(token, "kind=$SETTING") { row ->
                    val name = (row.record as Setting).key
                    val localValue = settings[name] ?: return@forRows
                    val selected = if (current == null) row else {
                        val prior = deltaRow(LIVE, row.key)
                        val local = Setting(name, localValue)
                        val saved = if (prior?.record == local) prior else RowMerge.local(local,
                            RowStamp(Math.addExact(current.clock, 1L), actor), current.epochs, prior)
                        RowMerge.merge(saved, row, current.epochs)
                    }
                    val value = (selected?.record as? Setting)?.value
                    if (value != null && value != localValue) put(name, value)
                }
            }
        }
        if (changed.isNotEmpty()) validateSettings(settings, settings + changed)
        var result: T? = null
        runCommit {
            var reset: SyncLearningReset? = null
            if (!guard(join?.settingsGeneration) {
                    result = repository.deltaTransaction { publish ->
                        val outcome = block {
                            reset = it
                            publish()
                        }
                        if (outcome == true || outcome is Receipt.Apply) pending(settings, changed)
                        outcome
                    }
                    true
                }) throw SyncConflictException()
            reset
        }
        return checkNotNull(result)
    }

    private fun SQLiteDatabase.pending(original: Map<String, String>, validated: Map<String, String>) {
        val changed = readDeltaSettings(LIVE, original.keys).filter { (name, value) -> value != original[name] }
        if (changed != validated) throw SyncConflictException()
        if (changed.isEmpty()) return
        for ((name, value) in original) {
            val bytes = value.encodeToByteArray()
            var offset = 0
            do {
                val end = minOf(offset + 256 * 1024, bytes.size)
                execSQL("INSERT INTO delta_settings VALUES(?,?,?)", arrayOf<Any>(name, offset, bytes.copyOfRange(offset, end)))
                offset = end
            } while (offset < bytes.size)
        }
    }

    /** 外部設定の保存は辞書のトランザクションとキューの外で行います。成功するまで受領通知を止めます。 */
    fun replaySettings(apply: (Map<String, String>, Map<String, String>) -> Unit) {
        val pair = repository.deltaTransaction {
            if (position(LIVE, binding, actor) == null || !pendingSettings()) return@deltaTransaction null
            check(!blocked())
            val original = rawQuery("SELECT name,part,original FROM delta_settings ORDER BY name,part", null).use {
                buildMap {
                    val buffer = ByteArrayOutputStream()
                    var name: String? = null
                    while (it.moveToNext()) {
                        if (name != it.getString(0)) {
                            name?.let { key -> put(key, buffer.toByteArray().decodeToString()) }
                            buffer.reset()
                            name = it.getString(0)
                        }
                        check(buffer.size() == it.getInt(1))
                        buffer.write(it.getBlob(2))
                    }
                    name?.let { key -> put(key, buffer.toByteArray().decodeToString()) }
                }
            }
            original to readDeltaSettings(LIVE, original.keys)
        } ?: return
        apply(pair.first, pair.second)
        repository.deltaTransaction {
            live()
            delete("delta_settings", null, null)
        }
    }

    fun receive(token: String, header: DeltaHeader, epochs: RowEpochs, digest: String,
                settings: Map<String, String>): Receipt = activate(token, settings) { publish ->
        requireStage(token)
        val current = live()
        if (blocked() || paused() || actor !in current.state.membership.active) return@activate Receipt.Fenced
        check(!pendingSettings())
        verifyDelta(token, header, epochs, digest)
        val retained = knownDigest(LIVE, header.dot)
        val decision = current.state.decide(header, digest, retained)
        if (decision !is Receipt.Apply) {
            if (decision == Receipt.Duplicate) discardStage(token)
            return@activate decision
        }
        require(header.dot.actor != actor)
        val journal = DeltaJournal(this, binding, actor, current)
        val before = journal.capture(settings)
        val receipt = before.state.decide(header, digest, retained) as Receipt.Apply
        val activation = DeltaActivation(this, LIVE, before)
        var after = activation.merge(token, receipt.state, epochs)
        savePosition(LIVE, binding, actor, after)
        if (after.epochs.dictionary != before.epochs.dictionary) {
            after = DeltaJournal(this, binding, actor, after).reapplyRegistrations()
        }
        execSQL("INSERT INTO delta_receipts VALUES('live',?,?,?)", arrayOf<Any>(header.dot.actor, header.dot.sequence, digest))
        val reset = activation.project(after, false, false)
        if (reset != null || journal.projectionChanged) publish(reset ?: SyncLearningReset())
        discardStage(token)
        Receipt.Apply(after.state, receipt.keepLearning)
    }

    fun checkpoint(token: String, state: ReplicaState, epochs: RowEpochs, settings: Map<String, String>,
                   join: DeltaJoin? = null): Boolean = activate(token, settings, join) { publish ->
        requireStage(token)
        require(state.clears == epochs.clears)
        val current = position(LIVE, binding, actor)
        if (join != null) {
            if (current != null || join.confirmedRevision !in 0..syncRevision() ||
                join.takeShared && syncRevision() != join.confirmedRevision) return@activate false
            if (scalar("SELECT COUNT(*) FROM delta_state WHERE bucket='live'") != 0L) {
                if (!join.switchBinding || !paused()) return@activate false
                val sameGroup = scalar("SELECT COUNT(*) FROM delta_state WHERE bucket='live' AND binding=?", binding) != 0L
                if (sameGroup && !join.takeShared) return@activate false
            }
        } else if (current == null) return@activate false
        val original = current ?: DeltaPosition(ReplicaState(Membership(setOf(actor))), RowEpochs(), 0)
        val merged = original.state.mergeCheckpoint(state) ?: return@activate false
        if (actor !in merged.membership.active || merged.applied[actor] > original.state.applied[actor]) return@activate false
        if (join?.switchBinding == true && paused()) {
            // 停止した別の参加者の送信待ち・照合表・設定を、新しい参加者の変更として送信しません。
            delete("delta_rows", "bucket='live' OR bucket LIKE 'out:%' OR bucket=?", arrayOf(EVICTION))
            for (table in listOf("delta_state", "delta_members", "delta_receipts", "delta_cutoff_pending")) delete(table, "bucket='live'", null)
            for (table in listOf("delta_outbox", "delta_registered", "delta_settings", "delta_fence")) delete(table, null, null)
            execSQL("DELETE FROM delta_history_evidence WHERE token IN (SELECT token FROM delta_preview WHERE binding!=?)", arrayOf(binding))
            execSQL("DELETE FROM delta_evidence WHERE token IN (SELECT token FROM delta_preview WHERE binding!=?)", arrayOf(binding))
            delete("delta_preview", "binding!=?", arrayOf(binding))
        }
        check(!pendingSettings() && !blocked() && !paused())
        val journal = if (join == null) DeltaJournal(this, binding, actor, original) else null
        val before = journal?.capture(settings) ?: original
        val result = checkNotNull(before.state.mergeCheckpoint(state))
        val activation = DeltaActivation(this, LIVE, before)
        var after = activation.merge(token, result, epochs)
        savePosition(LIVE, binding, actor, after)
        if (join != null) {
            if (join.takeShared) cleanJournal(syncRevision(), binding)
            else after = DeltaJournal(this, binding, actor, after, join).capture(settings)
            execSQL("""INSERT OR IGNORE INTO delta_receipts SELECT 'live',actor,seq,digest
                FROM delta_receipts WHERE bucket=?""", arrayOf(token))
            execSQL("DELETE FROM delta_history_evidence WHERE token IN (SELECT token FROM delta_preview WHERE binding=?)", arrayOf(binding))
            execSQL("DELETE FROM delta_evidence WHERE token IN (SELECT token FROM delta_preview WHERE binding=?)", arrayOf(binding))
            delete("delta_preview", "binding=?", arrayOf(binding))
        } else if (after.epochs.dictionary != before.epochs.dictionary) {
            after = DeltaJournal(this, binding, actor, after).reapplyRegistrations()
        }
        val reset = activation.project(after, join != null, join?.takeShared == true)
        if (reset != null || journal?.projectionChanged == true) publish(reset ?: SyncLearningReset())
        discardStage(token)
        true
    }

    /** 停止中も端末の変更と未確認の送信を保持し、同じ参加 ID で再開します。 */
    fun disable() = repository.deltaTransaction {
        execSQL("UPDATE delta_state SET paused=1 WHERE bucket='live' AND binding=? AND actor=?", arrayOf(binding, actor))
        rawQuery("SELECT token FROM delta_stage WHERE binding=? AND actor=?", arrayOf(binding, actor)).use {
            while (it.moveToNext()) discardStage(it.getString(0))
        }
    }
}
