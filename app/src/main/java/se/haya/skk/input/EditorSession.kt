package se.haya.skk.input

import android.view.KeyEvent
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference
import android.view.inputmethod.InputConnection
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import se.haya.skk.core.BasicSkkAction
import se.haya.skk.core.BasicSkkDictionary
import se.haya.skk.core.BasicSkkEngine
import se.haya.skk.core.BasicSkkView
import se.haya.skk.core.BasicSkkEffect
import se.haya.skk.core.BasicSkkResult
import se.haya.skk.core.CompletionConfig
import se.haya.skk.core.editing.EditCommand
import se.haya.skk.core.InputMode
import se.haya.skk.core.InputPhase
import se.haya.skk.core.RegistrationPolicy
import se.haya.skk.core.RegistrationSaveRequest
import se.haya.skk.core.RegistrationSaveOutcome
import se.haya.skk.core.RegistrationSaveCompletion
import se.haya.skk.core.RegistrationSaveFailure
import se.haya.skk.core.CandidateCommitRequest
import se.haya.skk.core.CandidateDeletionRequest
import se.haya.skk.core.CandidateDeletionOutcome
import se.haya.skk.core.CandidateDeletionCompletion
import se.haya.skk.core.DictionaryCandidate
import se.haya.skk.core.TouchCandidatePageMeasurement
import se.haya.skk.core.dictionary.DictionaryReadScope
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.PredictionOptions
import se.haya.skk.core.PredictionPhase
import se.haya.skk.core.ScreenPredictionContext
import se.haya.skk.core.ScreenPredictionQuery
import se.haya.skk.core.isPredictionPunctuation
import se.haya.skk.core.supportsDirectContinuation
import se.haya.skk.core.dictionary.DeferredDictionaryReadException
import se.haya.skk.dictionary.BuiltinDictionary

/**
 * 入力接続をセッションに固定し、終了後の新しい要求を送りません。
 * 送信済みの標準キーは非同期に配送されるため、配送時のフォーカスは Android に依存します。
 */
class EditorSession(
    val generation: Long,
    connection: InputConnection,
    val protectedInput: Boolean,
    val learningAllowed: Boolean,
    initialStart: Int,
    initialEnd: Int,
    dictionary: BasicSkkDictionary = BuiltinDictionary.dictionary,
    private val registrationSaver: ((RegistrationSaveRequest, (RegistrationSaveOutcome) -> Unit) -> Unit)? = null,
    private val onStateChanged: () -> Unit = {},
    private val candidateLearner: ((CandidateCommitRequest, (RegistrationSaveOutcome) -> Unit) -> Unit)? = null,
    private val candidateDeleter: ((CandidateDeletionRequest, (CandidateDeletionOutcome) -> Unit) -> Unit)? = null,
    completionConfig: CompletionConfig = CompletionConfig(),
    romanRuleSet: se.haya.skk.core.romaji.RomanRuleSet = se.haya.skk.core.romaji.RomanRuleSet.standard,
    punctuationConfig: se.haya.skk.core.PunctuationConfig = se.haya.skk.core.PunctuationConfig(),
    candidateDisplayConfig: se.haya.skk.core.CandidateDisplayConfig = se.haya.skk.core.CandidateDisplayConfig(),
    candidatePageSizeProvider: () -> Int = { candidateDisplayConfig.fixedPageSize },
    candidatePageCapacityProvider: ((List<DictionaryCandidate>, Int) -> Int)? = null,
    touchCandidatePageCapacityProvider:
        ((List<DictionaryCandidate>, Int, Boolean, Boolean) -> TouchCandidatePageMeasurement)? = null,
    private val emacsEnabled: Boolean = false,
    private val internalEmacsEnabled: Boolean = false,
    private val touchEditorAction: Int = android.view.inputmethod.EditorInfo.IME_ACTION_NONE,
    private val touchEditorMultiline: Boolean = true,
    private val touchEditorNoEnterAction: Boolean = false,
    private val confirmOnlyEnter: Boolean = false,
    private val copyKilledText: (String) -> Boolean = { true },
    private val ownsKilledText: (String) -> Boolean = { true },
    private val callbackExecutor: Executor = Executor { Handler(Looper.getMainLooper()).post(it) },
    private val dictionaryExecutor: Executor = DICTIONARY_EXECUTOR,
    private val screenPredictionEnabled: Boolean = false,
    private val predictionLearner: ((PredictionHistoryEntry, String?) -> Unit)? = null,
    editPortFactory: (InputConnection, Long, () -> EditorEditState, Executor,
        (EditorEditState, Int) -> Boolean) -> EditorEditPort = { input, token, state, callbacks, before ->
        EditorEditPort(input, token, state, callbacks, beforeRequest = before,
            copyKilledText = copyKilledText, ownsKilledText = ownsKilledText)
    },
    private val touchPredictionOptions: PredictionOptions =
        if (screenPredictionEnabled) PredictionOptions.EXTENDED else PredictionOptions.TRADITIONAL,
    private val physicalPredictionOptions: PredictionOptions = PredictionOptions.TRADITIONAL,
    physicalPredictionPageCapacityProvider: ((List<DictionaryCandidate>, Int) -> Int?)? = null,
    private val predictionHistoryRecorder: ((PredictionHistoryEntry, String?, String?, Boolean) -> Unit)? = null,
    initialMode: InputMode = InputMode.HIRAGANA,
    predictionQwerty: () -> Boolean = { false },
) {
    private var connection = connection
    private val editPortFactory = editPortFactory
    private val predictionRevision = AtomicReference(AsyncPredictionRevision(generation, 0, 0))
    private var predictionGrowthPosted = false
    private var screenContext = ScreenPredictionContext()
    private var checkInitialOpening = initialStart == 0 && initialEnd == 0
    private val managesPrediction = screenPredictionEnabled || touchPredictionOptions.enabled || physicalPredictionOptions.enabled
    private var predictionFromTouch = false
    private var physicalSelection: BasicSkkAction.CommitPrediction? = null
    private var physicalPageSelection: Pair<Int, Boolean>? = null
    internal val activePredictionOptions: PredictionOptions
        get() = if (predictionFromTouch) touchPredictionOptions else physicalPredictionOptions
    internal val physicalPredictionSelectedIndex: Int?
        get() = selectedPhysicalPrediction()?.index

    internal fun dismissPhysicalPrediction() {
        if (view.prediction?.physical == true) clearScreenPrediction(refresh = false)
    }
    private data class CommittedSuffix(val text: String, val end: Int, val connectionEpoch: Long)
    private data class DirectKana(
        val suffix: CommittedSuffix,
        val beforeLast: ScreenPredictionContext,
        val query: ScreenPredictionQuery,
    )
    private var directKana: DirectKana? = null
    private var continuationAnchor: CommittedSuffix? = null
    private val predictionDictionary = AsyncPredictionDictionary(
        dictionary, dictionaryExecutor, callbackExecutor, predictionRevision::get,
        predictionHistoryAllowed = !protectedInput,
    ) { revision, _ -> refreshPredictionIfCurrent(revision) }
    val engine = BasicSkkEngine(predictionDictionary, RegistrationPolicy(
        enabled = registrationSaver != null,
        sessionGeneration = generation,
        savingAllowed = learningAllowed,
    ), learningEnabled = candidateLearner != null, deletionEnabled = candidateDeleter != null,
        completionConfig = completionConfig, romanRuleSet = romanRuleSet,
        punctuationConfig = punctuationConfig, candidateDisplayConfig = candidateDisplayConfig,
        candidatePageSizeProvider = candidatePageSizeProvider,
        candidatePageCapacityProvider = candidatePageCapacityProvider,
        touchCandidatePageCapacityProvider = touchCandidatePageCapacityProvider,
        physicalPredictionPageCapacityProvider = physicalPredictionPageCapacityProvider,
        initialMode = initialMode, predictionQwerty = predictionQwerty)
    private var predictionPublication = predictionDictionary.predictionPublication
    private var conversionScopePublication = predictionDictionary.conversionScopePublication
    var view = BasicSkkView(null, null, null)
        // 辞書更新の通知が入力スレッドに届く前も、旧版の候補を表示しません。
        get() = if (field.prediction != null && !isPredictionPublicationCurrent()) field.copy(prediction = null) else field
        private set
    var notice: String? = null
        private set
    var active = true
        private set
    var failed = false
        private set
    private var selectionStart = initialStart
    private var selectionEnd = initialEnd
    private var composingStart = -1
    private var composingEnd = -1
    private var hasEditorComposition = false
    private val compositionMarkersRequested = candidateDisplayConfig.showCompositionMarkers && !protectedInput
    private var lastEditorText = ""
    private var lastEditorMarkerLength = 0
    private var touchCandidatePresentation = false

    private var dictionaryRevision = 0L
    private var pendingReadScope: DictionaryReadScope? = null
    var dictionaryReadPending = false
        private set
    private val queuedDictionaryOperations = ArrayDeque<() -> Boolean>()
    private var expiredPhysicalKeyPassed = false
    internal var expiredPhysicalKeyAwaitingDictionary = false
        private set

    /** 未処理のキーは辞書の到着後に最新の候補状態で解釈します。 */
    fun deferKey(action: BasicSkkAction? = null, operation: () -> Boolean): Boolean {
        if (!dictionaryReadPending) return false
        val scope = conversionScopePublication
        val candidateAction = action != null && !isOrdinaryInput(action) &&
            (engine.state.phase == InputPhase.SELECTING || engine.state.completionCycling)
        enqueueDictionaryOperation {
            if (candidateAction && scope !== predictionDictionary.conversionScopePublication) true else operation()
        }
        return true
    }

    internal fun noteExpiredPhysicalKey() {
        if (!active || failed || protectedInput) return
        // Android へ渡すキーで本文に触れず、受付済みのキーがあればその処理後に引き継ぎます。
        if (dictionaryReadPending) {
            if (expiredPhysicalKeyAwaitingDictionary) return
            expiredPhysicalKeyAwaitingDictionary = true
            queuedDictionaryOperations.addLast {
                expiredPhysicalKeyAwaitingDictionary = false
                expiredPhysicalKeyPassed = true
                true
            }
        } else {
            expiredPhysicalKeyPassed = true
        }
    }

    internal fun finishCompositionAfterExpiredPhysicalKey(invalidateQueuedInput: Boolean = false): Boolean {
        if (!expiredPhysicalKeyPassed && !(invalidateQueuedInput && expiredPhysicalKeyAwaitingDictionary)) return false
        // 選択通知より次のキーが先に届いても、古い合成範囲で入力先の変更を置換しません。
        preserveTextInternal(invalidateQueuedInput)
        return true
    }

    /** 辞書待ち中に入力先が本文を変更した場合、古い読みへの操作を打ち切ります。 */
    private fun releaseChangedDictionaryComposition(): Boolean {
        if (!expiredPhysicalKeyAwaitingDictionary) return false
        val snapshot = configurationExtractedText(connection)
        val checkpoint = configurationCheckpoint()
        val unchanged = snapshot != null && if (checkpoint != null) {
            matchesCheckpointSnapshot(checkpoint, snapshot)
        } else checkpointFrom(snapshot) != null
        if (unchanged) return false
        preserveTextInternal(invalidateQueuedInput = true, snapshot = snapshot)
        return true
    }

    private fun updateSelectionFrom(snapshot: ExtractedText?) {
        selectionStart = snapshot?.let { it.startOffset + it.selectionStart } ?: -1
        selectionEnd = snapshot?.let { it.startOffset + it.selectionEnd } ?: -1
    }

    /** 待機中に先行操作が入力段階を変えるため、画面操作の意味を実行時に決め直します。 */
    private fun deferTouchSemantic(operation: () -> Boolean): Boolean {
        editPort.breakKillChain()
        if (dictionaryReadPending) {
            enqueueDictionaryOperation(operation)
            return true
        }
        if (!externalPending) return false
        if (queuedExternalCommands.size < MAX_QUEUED_EXTERNAL_COMMANDS) {
            queuedExternalCommands.addLast(operation)
        }
        return true
    }

    /** 既に受け取った待機キーが確定後に素通しとなる場合、同じ入力接続へ配送します。 */
    fun replayUnhandledKey(event: KeyEvent): Boolean {
        if (!active || failed) return true
        if (!preserveTextInternal(invalidateQueuedInput = false)) return true
        connection.sendKeyEvent(event)
        connection.sendKeyEvent(KeyEvent.changeAction(event, KeyEvent.ACTION_UP))
        return true
    }

    private fun enqueueDictionaryOperation(operation: () -> Boolean) {
        if (queuedDictionaryOperations.size >= MAX_QUEUED_DICTIONARY_OPERATIONS) {
            notice = "辞書の検索待ち入力が上限に達しました。追加の入力を受け付けられません"
            onStateChanged()
            return
        }
        queuedDictionaryOperations.addLast(operation)
    }

    private fun invalidateDictionaryRead() {
        expiredPhysicalKeyAwaitingDictionary = false
        dictionaryRevision++
        pendingReadScope?.close()
        pendingReadScope = null
        dictionaryReadPending = false
        queuedDictionaryOperations.clear()
    }

    private fun failDictionaryRead(message: String) {
        if (expiredPhysicalKeyAwaitingDictionary) preserveText() else invalidateDictionaryRead()
        notice = message
        // 入力版の更新で中断した予測を、公開済みの候補と要求範囲を保って再開します。
        if (active && !failed && view.prediction != null) refreshPredictionStateOnly()
        onStateChanged()
        schedulePredictionFirstPageGrowth()
    }

    private fun dictionaryOperation(attempt: Int = 0, scope: DictionaryReadScope? = null,
        immediate: (() -> Boolean)? = null, operation: () -> Boolean): Boolean {
        if (dictionaryReadPending) {
            enqueueDictionaryOperation(operation)
            return true
        }
        val readScope = scope ?: DictionaryReadScope()
        var deferred = false
        return try {
            readScope.run(immediate ?: operation)
        } catch (pending: DeferredDictionaryReadException) {
            if (attempt >= MAX_DICTIONARY_RETRIES) {
                failDictionaryRead("辞書の検索を完了できませんでした。入力をやり直してください")
                return true
            }
            deferred = true
            pendingReadScope = readScope
            dictionaryReadPending = true
            val revision = dictionaryRevision
            try {
                dictionaryExecutor.execute {
                    val failure = runCatching { pending.load() }.exceptionOrNull()
                    callbackExecutor.execute callback@{
                        if (!active || failed || revision != dictionaryRevision) return@callback
                        dictionaryReadPending = false
                        pendingReadScope = null
                        if (failure != null) {
                            readScope.close()
                            failDictionaryRead("辞書の検索に失敗しました。入力をやり直してください")
                            return@callback
                        }
                        if (releaseChangedDictionaryComposition()) {
                            readScope.close()
                            onStateChanged()
                            return@callback
                        }
                        dictionaryOperation(attempt + 1, readScope, operation = operation)
                        while (!dictionaryReadPending && queuedDictionaryOperations.isNotEmpty()) {
                            dictionaryOperation(operation = queuedDictionaryOperations.removeFirst())
                        }
                        onStateChanged()
                        schedulePredictionFirstPageGrowth()
                    }
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                failDictionaryRead("辞書の検索を開始できませんでした")
            }
            true
        } finally {
            if (!deferred) readScope.close()
        }
    }

    private fun marker(): String {
        if (!compositionMarkersRequested || selectionStart < 0 || readEditorSnapshot() == null) return ""
        return when {
            view.registration != null -> "▽"
            view.candidate != null -> "▼"
            engine.state.phase == InputPhase.READING || engine.state.phase == InputPhase.ABBREV -> "▽"
            else -> ""
        }
    }

    private fun readEditorSnapshot(input: InputConnection = connection, maxChars: Int = 8192,
        styled: Boolean = false): ExtractedText? =
        input.getExtractedText(ExtractedTextRequest().apply {
            hintMaxChars = maxChars
            if (styled) flags = InputConnection.GET_TEXT_WITH_STYLES
        }, 0)
            ?.takeIf { it.text != null && it.startOffset >= 0 && it.partialStartOffset < 0 &&
                it.selectionStart in 0..it.text.length && it.selectionEnd in 0..it.text.length &&
                it.startOffset.toLong() + it.text.length <= Int.MAX_VALUE }

    private data class ConfirmedEditorSnapshot(
        val startOffset: Int,
        val text: String,
        val selectionStart: Int,
        val selectionEnd: Int,
    )
    private data class Selection(
        val start: Int,
        val end: Int,
        val composingStart: Int,
        val composingEnd: Int,
        val blocksExternalEditing: Boolean = true,
        val confirmation: ConfirmedEditorSnapshot? = null,
        val finishesComposition: Boolean = false,
    ) {
        fun samePosition(other: Selection): Boolean = start == other.start && end == other.end &&
            composingStart == other.composingStart && composingEnd == other.composingEnd
    }
    private val expectedSelections = ArrayDeque<Selection>()

    private data class ExternalSelection(val revision: Long, val target: Int)
    private val editState = AtomicReference(EditorEditState(true, generation, initialStart, initialEnd, 0,
        protectedInput = protectedInput))
    private val externalSelections = ArrayDeque<ExternalSelection>()
    private val contextSelections = ArrayDeque<Selection>()
    private var externalPending = false
    private val queuedExternalCommands = ArrayDeque<() -> Boolean>()
    private var dispatchingTouch = false
    private var editNoticeShown = false
    private var connectionEpoch = 0L
    private var editPort = createEditPort(connection)
    private var cachedConfigurationCheckpoint: ConfigurationCheckpoint? = null

    private fun createEditPort(input: InputConnection): EditorEditPort =
        editPortFactory(input, generation, { editState.get() }, callbackExecutor) { initial, target ->
        synchronized(externalSelections) {
            if (editState.get() != initial) false else {
                externalSelections.addLast(ExternalSelection(initial.revision, target))
                // 遅延通知を次の操作まで保持し、通知のない入力先でも履歴を制限します。
                while (externalSelections.size > 64) externalSelections.removeFirst()
                true
            }
        }
    }

    class ConfigurationCheckpoint internal constructor(
        val sessionGeneration: Long,
        internal val connectionEpoch: Long,
        val selectionStart: Int,
        val selectionEnd: Int,
        val composingStart: Int,
        val composingEnd: Int,
        internal val composingText: String,
        internal val snapshotStart: Int,
        internal val snapshotText: String,
    )

    /** 構成変更開始時には旧接続が無効な場合があるため、直前の自前更新後に検証した状態を返します。 */
    fun configurationCheckpoint(): ConfigurationCheckpoint? =
        cachedConfigurationCheckpoint?.takeIf(::matchesConfigurationCheckpoint)

    private fun checkpointFrom(extracted: ExtractedText): ConfigurationCheckpoint? {
        if (!canCacheConfigurationCheckpoint()) return null
        val snapshotText = extracted.text.toString()
        val snapshotStart = extracted.startOffset
        val relativeStart = composingStart - snapshotStart
        val relativeEnd = composingEnd - snapshotStart
        if (relativeStart < 0 || relativeEnd > snapshotText.length ||
            snapshotText.substring(relativeStart, relativeEnd) != lastEditorText ||
            snapshotStart.toLong() + extracted.selectionStart != selectionStart.toLong() ||
            snapshotStart.toLong() + extracted.selectionEnd != selectionEnd.toLong()
        ) return null
        return ConfigurationCheckpoint(generation, connectionEpoch, selectionStart, selectionEnd,
            composingStart, composingEnd, lastEditorText, snapshotStart, snapshotText)
    }

    private fun canCacheConfigurationCheckpoint(): Boolean =
        active && !failed && !protectedInput && !externalPending && hasEditorComposition &&
            composingStart >= 0 && composingEnd >= composingStart &&
            composingEnd - composingStart == lastEditorText.length && lastEditorText.isNotEmpty()

    private fun refreshConfigurationCheckpoint() {
        cachedConfigurationCheckpoint = if (canCacheConfigurationCheckpoint()) {
            configurationExtractedText(connection)?.let(::checkpointFrom)
        } else null
    }

    /** 構成変更中に Android が送る、本文不変で composing span だけ失った通知かを判定します。 */
    fun matchesConfigurationSpanLoss(
        checkpoint: ConfigurationCheckpoint,
        start: Int,
        end: Int,
        candidatesStart: Int,
        candidatesEnd: Int,
    ): Boolean = matchesConfigurationCheckpoint(checkpoint) && start == checkpoint.selectionStart &&
        end == checkpoint.selectionEnd && candidatesStart == -1 && candidatesEnd == -1

    /**
     * 同じ入力欄だとサービスが検証した新接続へ、本文を書き直さず composing 範囲を移します。
     * 本文・選択・取得窓が一致しない場合は何も変更しません。
     */
    fun rebindAfterConfiguration(
        checkpoint: ConfigurationCheckpoint,
        newConnection: InputConnection,
    ): Boolean {
        if (!matchesConfigurationCheckpoint(checkpoint) || externalPending) return false
        val extracted = configurationExtractedText(newConnection) ?: return false
        val text = extracted.text.toString()
        if (extracted.startOffset != checkpoint.snapshotStart || text != checkpoint.snapshotText) return false
        val windowStart = extracted.startOffset.toLong()
        val windowEnd = windowStart + text.length
        val composingStart = checkpoint.composingStart.toLong()
        val composingEnd = checkpoint.composingEnd.toLong()
        if (composingStart < windowStart || composingEnd > windowEnd) return false
        val relativeStart = (composingStart - windowStart).toInt()
        val relativeEnd = (composingEnd - windowStart).toInt()
        if (text.substring(relativeStart, relativeEnd) != checkpoint.composingText) return false
        val absoluteSelectionStart = windowStart + extracted.selectionStart
        val absoluteSelectionEnd = windowStart + extracted.selectionEnd
        if (absoluteSelectionStart != checkpoint.selectionStart.toLong() ||
            absoluteSelectionEnd != checkpoint.selectionEnd.toLong()) return false
        val accepted = try {
            newConnection.beginBatchEdit()
            try {
                newConnection.setComposingRegion(checkpoint.composingStart, checkpoint.composingEnd)
            } finally {
                newConnection.endBatchEdit()
            }
        } catch (_: RuntimeException) {
            false
        }
        if (!accepted) return false
        editPort.close()
        connectionEpoch++
        connection = newConnection
        clearScreenPrediction()
        clearTouchComposition()
        synchronized(externalSelections) { externalSelections.clear() }
        queuedExternalCommands.clear()
        expectedSelections.clear()
        editPort = createEditPort(newConnection)
        publishEditState(invalidate = true)
        cachedConfigurationCheckpoint = checkpointFrom(extracted)
        return true
    }

    private fun matchesConfigurationCheckpoint(checkpoint: ConfigurationCheckpoint): Boolean =
        active && !failed && !protectedInput && checkpoint.sessionGeneration == generation &&
            checkpoint.connectionEpoch == connectionEpoch && hasEditorComposition &&
            selectionStart == checkpoint.selectionStart && selectionEnd == checkpoint.selectionEnd &&
            composingStart == checkpoint.composingStart && composingEnd == checkpoint.composingEnd &&
            lastEditorText == checkpoint.composingText

    private fun configurationExtractedText(input: InputConnection): ExtractedText? {
        return try {
            readEditorSnapshot(input, MAX_REBIND_TEXT_CHARS)?.takeIf { it.text.length <= MAX_REBIND_TEXT_CHARS }
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun publishEditState(invalidate: Boolean = false) {
        synchronized(externalSelections) {
            if (invalidate) {
                editPort.resetNativeNavigation()
                externalSelections.clear()
                contextSelections.clear()
                if (!dispatchingTouch || !active || failed) queuedExternalCommands.clear()
            }
            editState.updateAndGet { old -> EditorEditState(active && !failed, generation, selectionStart,
                selectionEnd, old.revision + if (invalidate) 1 else 0, protectedInput,
                hasComposition || expectedSelections.any { it.blocksExternalEditing }) }
        }
    }

    val displayedComposition: String
        get() = if (touchCandidatePresentation && view.candidate != null) view.composing.orEmpty()
            else view.candidate?.committedText ?: view.composing.orEmpty()
    val hasComposition: Boolean
        get() = displayedComposition.isNotEmpty() || engine.state.phase != InputPhase.IDLE || view.registration != null

    data class TouchComposition(val text: String, val cursor: Int?)

    private var previewComposition: TouchComposition? = null
    val touchComposition: TouchComposition?
        get() = previewComposition.takeIf {
            active && !failed && !protectedInput && !externalPending && hasEditorComposition &&
                touchCandidatePresentation && view.registration == null
        }

    fun clearTouchComposition() {
        previewComposition = null
    }

    /** 構成変更で照合済みの本文と選択位置を、現在の接続の表示へ引き継ぎます。 */
    fun restoreTouchCompositionAfterConfiguration() {
        val checkpoint = configurationCheckpoint() ?: return
        if (!touchCandidatePresentation || view.registration != null || externalPending) return
        val cursor = (checkpoint.selectionStart - checkpoint.composingStart).takeIf {
            checkpoint.selectionStart == checkpoint.selectionEnd && it in 0..checkpoint.composingText.length
        }
        previewComposition = TouchComposition(checkpoint.composingText, cursor)
    }

    /** 遅延した座標通知を現在の入力接続・セッションへ結び付けるための期待値です。 */
    val expectedCursorSelection: Pair<Int, Int>
        get() = selectionStart to selectionEnd
    val expectedCursorComposition: Pair<Int, String>?
        get() = if (hasEditorComposition && composingStart >= 0) composingStart to lastEditorText else null

    // 物理キーの通常入力は独立した入力として保留中の外部編集を無効化します。
    // タッチ入力同士の順序保証は handleTouch の待機列で行います。
    fun handle(action: BasicSkkAction): Boolean = handle(action, null)

    internal fun handlePhysicalKey(action: BasicSkkAction, afterAcknowledgment: (() -> Unit) -> Unit): Boolean =
        handle(action, afterAcknowledgment.takeUnless { action == BasicSkkAction.Enter })

    private fun handle(action: BasicSkkAction, afterAcknowledgment: ((() -> Unit) -> Unit)?): Boolean {
        if (action != BasicSkkAction.Edit(EditCommand.KILL_LINE) && action != BasicSkkAction.RefreshPrediction) editPort.breakKillChain()
        if (!active || protectedInput || failed) return false
        if (action is BasicSkkAction.Edit && !acceptsEmacsEdit()) return false
        if (action == BasicSkkAction.Cancel) {
            if (releaseChangedDictionaryComposition()) return true
            invalidateDictionaryRead()
        }
        // 辞書待ちの再試行には、現在の物理キーの応答に属する処理を引き継ぎません。
        if (deferKey(action) { handleReady(action) }) return true
        val immediate = afterAcknowledgment?.let { { handleReady(action, it) } }
        return dictionaryOperation(immediate = immediate) { handleReady(action) }
    }

    /** 通常入力の確定後だけ、同じ Enter を入力欄の改行・アクションとして続けます。 */
    fun handleHardwareEnter(): Boolean {
        if (!active || protectedInput || failed) return false
        if (deferKey(BasicSkkAction.Enter) { handleHardwareEnter() }) return true
        val forwards = selectedPhysicalPrediction() == null && shouldForwardConfirmedEnter()
        val handled = handle(BasicSkkAction.Enter)
        if (handled && forwards && active && !failed) dispatchEditorEnter()
        return handled
    }

    /** タッチ操作を、このセッションに固定した接続と EditorInfo 契約へ配送します。 */
    fun handleTouch(action: BasicSkkAction): Boolean {
        return when (action) {
            is BasicSkkAction.TouchText -> handleTouchLiteralText(action)
            BasicSkkAction.CycleTouchKana -> handleTouchCycleKana()
            else -> handleTouch(action, forwardConfirmedEnter = true)
        }
    }

    /** 画面の矢印は候補ページ操作から分離し、未確定内容の所有中に入力先へ漏らしません。 */
    fun handleTouchMoveCursor(command: EditCommand): Boolean {
        val keyCode = when (command) {
            EditCommand.LEFT -> KeyEvent.KEYCODE_DPAD_LEFT
            EditCommand.DOWN -> KeyEvent.KEYCODE_DPAD_DOWN
            EditCommand.UP -> KeyEvent.KEYCODE_DPAD_UP
            EditCommand.RIGHT -> KeyEvent.KEYCODE_DPAD_RIGHT
            else -> return false
        }
        if (deferTouchSemantic { handleTouchMoveCursor(command) }) return true
        if (!active || failed) return false
        if (protectedInput) return sendTouchNavigation(keyCode)
        if (hasComposition || ownsInternalEditing()) {
            return when (command) {
                EditCommand.LEFT -> handleTouch(BasicSkkAction.Left)
                EditCommand.RIGHT -> handleTouch(BasicSkkAction.Right)
                // 縦移動で読み・登録・候補を暗黙に確定せず、その下の本文も動かしません。
                else -> true
            }
        }
        // 選択範囲や表示行からの移動先は、物理矢印と同じく入力先に任せます。
        clearScreenPrediction()
        if (expectedSelections.none { it.blocksExternalEditing }) editPort.expectNativeNavigation()
        return sendTouchNavigation(keyCode)
    }

    /** 10キーの文字は候補ラベルやローマ字にせず、現在の入力対象へ一度だけ挿入します。 */
    private fun handleTouchLiteralText(action: BasicSkkAction.TouchText): Boolean {
        if (deferTouchSemantic { handleTouchLiteralText(action) }) return true
        if (!active || failed) return false
        // 候補確定で消えるシフト指定を、次に入力する文字へ引き継ぎます。
        val next = action.copy(boundary = action.boundary || engine.state.touchShiftPending)
        if (!protectedInput && (view.candidate != null || view.registration?.innerCandidate != null) &&
            !handleTouch(touchPageHeadAction(explicit = false), forwardConfirmedEnter = false)) return false
        return handleTouch(next, forwardConfirmedEnter = false)
    }

    /** 通常入力の直前かなは、入力先の本文とカーソルを照合してから置き換えます。 */
    private fun handleTouchCycleKana(): Boolean {
        if (deferTouchSemantic(::handleTouchCycleKana)) return true
        if (!active || failed || protectedInput) return false
        if (engine.state.phase != InputPhase.IDLE || view.registration != null) {
            return handleTouch(BasicSkkAction.CycleTouchKana, forwardConfirmedEnter = false)
        }
        val tail = directKana.takeIf { predictionFromTouch }
        clearScreenPrediction()
        val snapshot = readEditorSnapshot(styled = tail != null) ?: return false
        val owned = tail?.takeIf { matchesCommittedSuffix(it.suffix, snapshot) }
        val originalText = snapshot.text.toString()
        val cursor = snapshot.selectionStart
        val absolute = snapshot.startOffset + cursor
        if (cursor < 1 || cursor != snapshot.selectionEnd || absolute != selectionStart ||
            absolute != selectionEnd || hasEditorComposition) return false
        val old = originalText.substring(cursor - 1, cursor)
        val replacement = se.haya.skk.core.TouchKana.cycle(old) ?: return false
        cachedConfigurationCheckpoint = null
        publishEditState(invalidate = true)
        connection.beginBatchEdit()
        try {
            if (!connection.setComposingRegion(absolute - 1, absolute)) return false
            composingStart = absolute - 1
            composingEnd = absolute
            expectReplacement(replacement.length, composing = false)
            if (!connection.commitText(replacement, 1)) return fail()
            connection.finishComposingText()
            hasEditorComposition = false
            lastEditorText = ""
            lastEditorMarkerLength = 0
        } finally {
            connection.endBatchEdit()
        }
        val applied = readEditorSnapshot()
        if (applied != null && active && !failed && !hasComposition &&
            selectionStart == absolute && selectionEnd == absolute &&
            applied.startOffset == snapshot.startOffset && applied.selectionStart == cursor &&
            applied.selectionEnd == cursor &&
            applied.text.toString() == originalText.replaceRange(cursor - 1, cursor, replacement)
        ) {
            // 本文と位置が置換後も一致した場合だけ、適用済みの通知待ちを編集の障害から外します。
            // 履歴は遅延通知の識別に残し、後続の編集も新しい本文照合を行います。
            val confirmation = ConfirmedEditorSnapshot(applied.startOffset, applied.text.toString(),
                applied.selectionStart, applied.selectionEnd)
            val confirmed = expectedSelections.map {
                it.copy(blocksExternalEditing = false, confirmation = confirmation)
            }
            expectedSelections.clear()
            expectedSelections.addAll(confirmed)
            publishEditState()
            if (owned != null && owned.suffix.connectionEpoch == connectionEpoch) {
                showDirectPrediction(owned.suffix.text.dropLast(1), owned.beforeLast, replacement,
                    offer = directPredictionEnabled())
            }
        }
        refreshConfigurationCheckpoint()
        return true
    }

    fun handleTouchCandidateRow(action: BasicSkkAction.SelectCandidate): Boolean =
        handleTouch(action, forwardConfirmedEnter = false, fromCandidateRow = true)

    private fun handleTouch(action: BasicSkkAction, forwardConfirmedEnter: Boolean,
        fromCandidateRow: Boolean = false): Boolean {
        if (action != BasicSkkAction.Edit(EditCommand.KILL_LINE)) editPort.breakKillChain()
        if (!active || failed) return false
        if (externalPending) {
            if (queuedExternalCommands.size < MAX_QUEUED_EXTERNAL_COMMANDS) {
                queuedExternalCommands.addLast { handleTouch(action, forwardConfirmedEnter, fromCandidateRow) }
            }
            return true
        }
        if (action == BasicSkkAction.Cancel) {
            if (releaseChangedDictionaryComposition()) return true
            invalidateDictionaryRead()
        }
        return dictionaryOperation {
            dispatchingTouch = true
            try { handleTouchReady(action, forwardConfirmedEnter, fromCandidateRow) } finally { dispatchingTouch = false }
        }
    }

    internal fun usesTouchCandidatePresentation(enabled: Boolean): Boolean = touchCandidatePresentation == enabled

    /** 画面候補では入力先に読みを残し、物理候補では従来どおり選択候補を表示します。 */
    fun setTouchCandidatePresentation(enabled: Boolean): Boolean {
        if (touchCandidatePresentation == enabled) return true
        touchCandidatePresentation = enabled
        if (!enabled && predictionFromTouch) clearScreenPrediction()
        if (!active || failed || protectedInput) return true
        return handleTouch(BasicSkkAction.SetTouchPrediction(enabled))
    }

    internal fun repaginateTouchMenu(): Boolean {
        if (!active || failed || protectedInput || !touchCandidatePresentation) return false
        val hasMenu = view.candidate != null || view.prediction?.items?.isNotEmpty() == true ||
            view.registration?.innerCandidate != null
        val updated = engine.repaginateTouchMenu()
        val changed = hasMenu && updated != view
        if (changed) view = updated
        schedulePredictionFirstPageGrowth()
        return changed
    }

    /** 右下キーで確定する内容があるかを、表示と操作で共通に判定します。 */
    val touchPrimaryConfirmsComposition: Boolean
        get() = !protectedInput && (view.registration != null || view.deletion != null ||
            engine.state.phase != InputPhase.IDLE)

    /** 通常入力の待機ローマ字を終端処理してから、同じ押下で入力先へ進みます。 */
    fun handleTouchPrimary(allowEditorEnter: Boolean = !touchPrimaryConfirmsComposition): Boolean {
        // 確定・登録として受け付けた押下は、待機中に入力段階が変わっても入力先へ送りません。
        if (deferTouchSemantic { handleTouchPrimary(allowEditorEnter) }) return true
        if (!active || failed) return false
        val forwardEditorEnter = allowEditorEnter && !touchPrimaryConfirmsComposition
        if (protectedInput) return !forwardEditorEnter || dispatchEditorEnter()
        val action = when {
            view.registration?.innerCandidate != null || view.candidate != null -> touchPageHeadAction()
            engine.state.phase == InputPhase.READING || engine.state.phase == InputPhase.ABBREV ->
                BasicSkkAction.CommitTouchReading
            view.registration != null || engine.state.phase != InputPhase.IDLE ||
                engine.state.pendingRomaji.isNotEmpty() -> BasicSkkAction.Enter
            else -> return !forwardEditorEnter || dispatchEditorEnter()
        }
        return handleTouch(action, forwardConfirmedEnter = forwardEditorEnter)
    }

    /** 画面の文字は通常変換中の候補ラベルとして解釈せず、ページ先頭確定後に一度だけ処理します。 */
    fun handleTouchText(text: String): Boolean {
        // 検索待ちの間に候補状態が変わり得るため、低水準のTextへ確定せず画面操作として再評価します。
        if (deferTouchSemantic { handleTouchText(text) }) return true
        if (view.candidate == null && view.registration?.innerCandidate == null) {
            return handleTouch(BasicSkkAction.Text(text))
        }
        return when (text) {
            " " -> {
                val candidate = view.registration?.innerCandidate ?: view.candidate
                handleTouch(if (candidate?.canNextPage == true) BasicSkkAction.NextCandidatePage
                    else BasicSkkAction.RegisterCandidate)
            }
            "x" -> {
                val candidate = view.registration?.innerCandidate ?: view.candidate
                handleTouch(if (candidate?.canPreviousPage == true) BasicSkkAction.PreviousCandidatePage
                    else BasicSkkAction.Cancel)
            }
            else -> handleTouch(touchPageHeadAction(explicit = false)) &&
                handleTouch(BasicSkkAction.Text(text))
        }
    }

    fun handleTouchSpaceOrConvert(fullWidthSpace: Boolean = false): Boolean {
        if (deferTouchSemantic { handleTouchSpaceOrConvert(fullWidthSpace) }) return true
        return when {
            view.prediction?.phase == PredictionPhase.READING -> handleTouch(BasicSkkAction.ConvertNext)
            view.candidate != null || view.registration?.innerCandidate != null -> handleTouchText(" ")
            protectedInput || engine.state.phase == InputPhase.IDLE ->
                handleTouch(BasicSkkAction.Text(if (fullWidthSpace) "　" else " ", interpretCommands = false))
            else -> handleTouch(BasicSkkAction.ConvertNext)
        }
    }

    /** 通常変換中の画面BackspaceはC-gとして読みへ戻し、読みの文字は次の押下で削除します。 */
    fun handleTouchBackspace(): Boolean {
        if (deferTouchSemantic(::handleTouchBackspace)) return true
        return handleTouch(
            if (view.candidate != null || view.registration?.innerCandidate != null) BasicSkkAction.Cancel
            else BasicSkkAction.Backspace,
        )
    }

    /** 登録見出しの取消は、内側の読みや候補より現在の登録階層を優先して破棄します。 */
    fun cancelTouchRegistration(): Boolean = handleTouch(BasicSkkAction.CancelRegistrationFrame)

    fun saveRegistration(expected: se.haya.skk.core.RegistrationView): Boolean {
        if (deferTouchSemantic { saveRegistration(expected) }) return true
        if (!active || failed || protectedInput || view.registration !== expected || expected.saving ||
            expected.body.isEmpty() || engine.state.phase != InputPhase.IDLE ||
            engine.state.pendingRomaji.isNotEmpty() || view.deletion != null) return false
        return handleTouch(BasicSkkAction.Enter, forwardConfirmedEnter = false)
    }

    fun cancelRegistration(expected: se.haya.skk.core.RegistrationView): Boolean {
        if (deferTouchSemantic { cancelRegistration(expected) }) return true
        if (!active || failed || protectedInput || view.registration !== expected || expected.saving) return false
        return handleTouch(BasicSkkAction.CancelRegistrationFrame, forwardConfirmedEnter = false)
    }

    /** 古い描画の座標を別の登録状態へ適用せず、確定済み本文のカーソルだけを移動します。 */
    fun moveRegistrationCursor(position: Int, expected: se.haya.skk.core.RegistrationView): Boolean {
        if (deferTouchSemantic { moveRegistrationCursor(position, expected) }) return true
        if (!active || failed || protectedInput || view.registration !== expected) return false
        advancePredictionInputRevision()
        return applyResult(engine.moveRegistrationCursor(position))
    }

    /** モード選択は未確定内容の確定成功を確認してから適用し、失敗時は切替を続けません。 */
    fun handleTouchSetInputMode(mode: se.haya.skk.core.InputMode): Boolean {
        if (deferTouchSemantic { handleTouchSetInputMode(mode) }) return true
        if (!active || failed || protectedInput || view.deletion != null || engine.state.registrationSaving) return false
        val confirmation = when {
            view.candidate != null || view.registration?.innerCandidate != null -> touchPageHeadAction(explicit = false)
            view.prediction?.phase == PredictionPhase.READING || engine.state.phase != InputPhase.IDLE ||
                engine.state.pendingRomaji.isNotEmpty() -> BasicSkkAction.Enter
            else -> null
        }
        if (confirmation != null && !handleTouch(confirmation, forwardConfirmedEnter = false)) return false
        if (!active || failed || view.candidate != null || view.registration?.innerCandidate != null ||
            view.prediction?.phase == PredictionPhase.READING ||
            engine.state.phase != InputPhase.IDLE || engine.state.pendingRomaji.isNotEmpty()) return false
        return handleTouch(BasicSkkAction.SetInputMode(mode))
    }

    private fun touchPageHeadAction(explicit: Boolean = true): BasicSkkAction {
        val candidate = view.registration?.innerCandidate ?: view.candidate
        val item = candidate?.pageItems?.firstOrNull()
        return if (candidate == null) BasicSkkAction.CommitPageHead
            else BasicSkkAction.SelectCandidate(item?.index ?: candidate.pageStart, item?.candidate, explicit)
    }

    private fun handleTouchReady(action: BasicSkkAction, forwardConfirmedEnter: Boolean, fromCandidateRow: Boolean): Boolean {
        if (!active || failed) return false
        if (protectedInput) return handleProtectedTouch(action)
        if (action is BasicSkkAction.Edit && !acceptsEmacsEdit()) return false
        val externalDeletion = when (action) {
            BasicSkkAction.Backspace -> EditCommand.BACKSPACE
            BasicSkkAction.Delete -> EditCommand.DELETE
            else -> null
        }
        if (externalDeletion != null && !hasComposition && !ownsInternalEditing()) {
            // 外部削除の連打は内部入力として版を進めず、遅延する選択通知の所有権を保ちます。
            submitExternal(externalDeletion)
            return true
        }
        val forwards = forwardConfirmedEnter && action == BasicSkkAction.Enter && shouldForwardConfirmedEnter()
        if (handleReady(action, fromCandidateRow = fromCandidateRow)) {
            if (forwards && active && !failed) dispatchEditorEnter()
            return true
        }
        val external = when (action) {
            BasicSkkAction.Left -> EditCommand.LEFT
            BasicSkkAction.Right -> EditCommand.RIGHT
            BasicSkkAction.Backspace -> EditCommand.BACKSPACE
            BasicSkkAction.Delete -> EditCommand.DELETE
            else -> null
        }
        if (external != null) {
            submitExternal(external)
            return true
        }
        if (action == BasicSkkAction.Enter && forwardConfirmedEnter) return dispatchEditorEnter()
        return false
    }

    private fun handleProtectedTouch(action: BasicSkkAction): Boolean = when (action) {
        is BasicSkkAction.Text -> connection.commitText(action.text, 1)
        is BasicSkkAction.TouchText -> connection.commitText(action.text, 1)
        // 保護欄では本文や遅延する選択通知を照合せず、入力先の現在の選択へ標準削除を送ります。
        BasicSkkAction.Backspace -> sendTouchNavigation(KeyEvent.KEYCODE_DEL)
        BasicSkkAction.Delete -> sendTouchNavigation(KeyEvent.KEYCODE_FORWARD_DEL)
        BasicSkkAction.Left -> sendTouchNavigation(KeyEvent.KEYCODE_DPAD_LEFT)
        BasicSkkAction.Right -> sendTouchNavigation(KeyEvent.KEYCODE_DPAD_RIGHT)
        BasicSkkAction.Enter -> dispatchEditorEnter()
        else -> false
    }

    private fun sendTouchNavigation(keyCode: Int): Boolean {
        val now = android.os.SystemClock.uptimeMillis()
        val down = connection.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
        val up = connection.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
        return down || up
    }

    private fun dispatchEditorEnter(): Boolean {
        clearScreenPrediction()
        return if (!touchEditorNoEnterAction &&
            touchEditorAction != android.view.inputmethod.EditorInfo.IME_ACTION_NONE &&
            touchEditorAction != android.view.inputmethod.EditorInfo.IME_ACTION_UNSPECIFIED) {
            connection.performEditorAction(touchEditorAction)
        } else if (!touchEditorMultiline) {
            sendTouchNavigation(KeyEvent.KEYCODE_ENTER)
        } else {
            if (!connection.commitText("\n", 1)) return false
            if (!protectedInput && !editPort.isNativeNavigation) {
                // 改行自身の選択通知も後続の合成を終了させないように記録します。
                expectReplacement(1, composing = false, finishesComposition = true)
                publishEditState()
            }
            true
        }
    }

    private fun shouldForwardConfirmedEnter(): Boolean {
        val state = engine.state
        if ((state.phase == InputPhase.SELECTING || state.completionCycling) && !isConversionScopeCurrent()) return false
        if (state.registrationDepth != 0 || state.registrationSaving || view.deletion != null) return false
        return if (state.phase == InputPhase.IDLE) state.pendingRomaji.isNotEmpty() else !confirmOnlyEnter
    }

    private fun isOrdinaryInput(action: BasicSkkAction): Boolean = when (action) {
        is BasicSkkAction.Text -> !engine.isCandidateTextCommand(action)
        is BasicSkkAction.TouchText, is BasicSkkAction.SetTouchPrediction -> true
        // 候補選択中の編集キーは、候補を閉じて復元した読みには適用しません。
        is BasicSkkAction.Edit, BasicSkkAction.Backspace, BasicSkkAction.Delete,
        BasicSkkAction.Left, BasicSkkAction.Right, BasicSkkAction.Home, BasicSkkAction.End ->
            engine.state.phase != InputPhase.SELECTING
        else -> false
    }

    private fun handleReady(action: BasicSkkAction, afterAcknowledgment: ((() -> Unit) -> Unit)? = null,
        fromCandidateRow: Boolean = false): Boolean {
        if (!isPredictionPublicationCurrent() || !isConversionScopeCurrent()) {
            val replay = isOrdinaryInput(action)
            val refreshed = refreshDictionaryState()
            if (refreshed && !replay || !active || failed) return true
        }
        if (view.prediction?.physical == true &&
            (action == BasicSkkAction.NextCandidatePage || action == BasicSkkAction.PreviousCandidatePage)) {
            // 画面の矢印でも、同じ予測結果を送ります。
            physicalSelection = null
            physicalPageSelection = null
            dispatchPhysicalPredictionPage(action)
            return true
        }
        if (managesPrediction && action !is BasicSkkAction.SetTouchPrediction &&
            action != BasicSkkAction.RefreshPrediction && predictionFromTouch != dispatchingTouch) {
            predictionFromTouch = dispatchingTouch
            clearScreenPrediction(refresh = false, invalidateContext = false)
        }
        if (managesPrediction && !protectedInput && checkInitialOpening) {
            checkInitialOpening = false
            val snapshot = runCatching { readEditorSnapshot(maxChars = 1) }.getOrNull()
            if (snapshot?.startOffset == 0 && snapshot.text.isEmpty() && snapshot.selectionStart == 0) {
                screenContext = ScreenPredictionContext(sentenceOpening = true)
            }
        }
        if (!dispatchingTouch) {
            val prediction = view.prediction?.takeIf { it.physical }
            val selected = selectedPhysicalPrediction()
            if (prediction != null) {
                when (action) {
                    BasicSkkAction.CompleteForward, BasicSkkAction.CompleteBackward -> {
                        if (prediction.items.isNotEmpty()) {
                            movePhysicalPrediction(prediction, selected?.index,
                                forward = action == BasicSkkAction.CompleteForward)
                            return true
                        }
                    }
                    BasicSkkAction.Cancel -> if (selected != null || prediction.phase != PredictionPhase.READING) {
                        val pending = idlePendingRomaji() != null
                        val anchor = continuationAnchor
                        clearScreenPrediction(refresh = false, invalidateContext = !pending)
                        if (pending) continuationAnchor = anchor
                        return true
                    }
                    BasicSkkAction.Enter, BasicSkkAction.Kana -> if (selected != null) {
                        handleReady(selected)
                        return true
                    }
                    is BasicSkkAction.Text, BasicSkkAction.StartReading, BasicSkkAction.StartAbbrev,
                    BasicSkkAction.StartSuffix -> if (selected != null && (action as? BasicSkkAction.Text)?.text != " ") {
                        handleReady(selected)
                        if (!active || failed) return true
                    }
                    else -> Unit
                }
            }
        }
        if (action != BasicSkkAction.Edit(EditCommand.KILL_LINE) && action != BasicSkkAction.RefreshPrediction) {
            editPort.breakKillChain()
        }
        if (action == BasicSkkAction.Edit(EditCommand.NEWLINE) && acceptsEmacsEdit()) {
            if (externalPending) {
                if (queuedExternalCommands.size < MAX_QUEUED_EXTERNAL_COMMANDS) {
                    queuedExternalCommands.addLast { handle(action) }
                }
                return true
            }
            if (handleHardwareEnter()) return true
            // 素通しの物理 Enter と同じキーを、C-m の修飾状態を引き継がず送ります。
            editPort.expectNativeNavigation()
            connection.clearMetaKeyStates(KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK or
                KeyEvent.META_SHIFT_MASK or KeyEvent.META_META_MASK)
            sendTouchNavigation(KeyEvent.KEYCODE_ENTER)
            return true
        }
        if (action is BasicSkkAction.Edit && !acceptsEmacsEdit()) return false
        if (action is BasicSkkAction.Edit && !hasComposition && !ownsInternalEditing()) {
            if (!emacsEnabled) return false
            if (externalPending) {
                // 事後確認中の連打は版を変えず、後続のタッチ入力と同じ順序で待機します。
                if (queuedExternalCommands.size < MAX_QUEUED_EXTERNAL_COMMANDS) {
                    queuedExternalCommands.addLast { handle(action) }
                }
            } else {
                submitExternal(action.command)
            }
            return true
        }
        val predictionPageAction = view.prediction != null &&
            (action == BasicSkkAction.NextCandidatePage || action == BasicSkkAction.PreviousCandidatePage)
        val screenTap = action as? BasicSkkAction.CommitPrediction
        var tappedPhase: PredictionPhase? = null
        var selectedPrediction = false
        val replacementLength = if (managesPrediction && screenTap != null) {
            val prediction = view.prediction ?: return true
            val item = prediction.items.getOrNull(screenTap.index)
            if (dispatchingTouch == prediction.physical || screenTap.expectedView !== prediction ||
                screenTap.expectedCandidate !== item ||
                (item != null && screenTap.index !in prediction.pageStart until prediction.pageStart + prediction.pageSize) ||
                (item == null && (screenTap.index != 0 || prediction.fallbackText == null))) return true
            tappedPhase = prediction.phase
            selectedPrediction = item != null
            if (prediction.replacesDirectInput) item?.replaceLength ?: return true else null
        } else null
        val actionStartsAt = if (composingStart >= 0) composingStart else selectionStart.takeIf { it == selectionEnd }
        val pendingBefore = idlePendingRomaji()
        val previousContinuation = continuationAnchor
        val backspace = action == BasicSkkAction.Backspace || action == BasicSkkAction.Edit(EditCommand.BACKSPACE)
        val kanaInput = action is BasicSkkAction.TouchText || action is BasicSkkAction.Text &&
            engine.state.mode in setOf(se.haya.skk.core.InputMode.HIRAGANA,
                se.haya.skk.core.InputMode.KATAKANA, se.haya.skk.core.InputMode.HALFWIDTH)
        if (managesPrediction && !predictionPageAction && action != BasicSkkAction.RefreshPrediction) {
            physicalSelection = null
            physicalPageSelection = null
        }
        if (managesPrediction && !predictionPageAction && screenTap == null && action != BasicSkkAction.RefreshPrediction &&
            action !is BasicSkkAction.SetTouchPrediction) {
            continuationAnchor = null
            configurePrediction()
        }
        if (action != BasicSkkAction.RefreshPrediction && !predictionPageAction) advancePredictionInputRevision()
        publishEditState(invalidate = true)
        val deleteCommittedCandidate = action == BasicSkkAction.Backspace &&
            engine.state.registrationDepth == 0 && view.candidate?.menu?.isEmpty() == true
        if (screenTap != null && !isPredictionPublicationCurrent()) return true
        val result = engine.dispatch(action)
        val handled = applyResult(result,
            afterAcknowledgment?.takeIf { result.commit == null || action is BasicSkkAction.Text },
            replacementLength, tappedPhase, pendingBefore)
        if (managesPrediction && active && !failed && handled && !predictionPageAction && !deleteCommittedCandidate) {
            val explicitSelection = selectedPrediction || fromCandidateRow ||
                !predictionFromTouch && result.predictionCommit?.katakana == false
            val punctuation = kanaInput && isPunctuationInput(action, result.commit) ||
                result.implicitCandidatePrefixLength > 0 && result.commit
                    ?.substring(result.implicitCandidatePrefixLength)?.let(::isPredictionPunctuation) == true
            val continuation = explicitSelection || punctuation || result.predictionCommit?.katakana == true
            updateScreenPrediction(result, kanaInput, actionStartsAt, replacementLength ?: 0, continuation, punctuation)
            if (directPredictionEnabled() && idlePendingRomaji() != null && hasEditorComposition &&
                composingStart >= 0 && (kanaInput || backspace)) {
                if (result.commit == null) continuationAnchor = previousContinuation
                updateIdlePrediction(ScreenPredictionQuery(screenContext, direct = true))
            } else if (directPredictionEnabled() && pendingBefore != null && backspace) {
                restorePredictionAfterPending(previousContinuation)
            }
        } else if (managesPrediction && !result.handled && view.prediction !== result.view.prediction) {
            view = view.copy(prediction = result.view.prediction)
        }
        if (handled && deleteCommittedCandidate && active && !failed) {
            clearScreenPrediction()
            result.commit?.let { committed ->
                val plan = se.haya.skk.core.editing.Editing.plan(
                    se.haya.skk.core.editing.EditSnapshot(committed, committed.length),
                    EditCommand.BACKSPACE) as? se.haya.skk.core.editing.EditResult.Ready
                val removed = plan?.plan?.deletedRange
                if (removed != null) {
                    // 確定した候補の末尾一書記素だけを、同じ接続で確定の直後に削除します。
                    // 非同期の本文取得へ依存せず、読み直しや再送もしません。
                    val length = removed.end - removed.start
                    if (selectionStart >= length) {
                        selectionStart -= length
                        selectionEnd = selectionStart
                        expectedSelections.addLast(Selection(selectionStart, selectionEnd, -1, -1))
                        trimExpectedSelections()
                    }
                    if (!connection.deleteSurroundingText(length, 0)) fail()
                }
            }
        }
        publishEditState()
        return handled
    }

    private fun acceptsEmacsEdit(): Boolean = emacsEnabled || internalEmacsEnabled && ownsInternalEditing()

    private fun ownsInternalEditing(): Boolean =
        (engine.state.phase != InputPhase.IDLE || engine.state.pendingRomaji.isNotEmpty() ||
            engine.state.registrationDepth > 0 || engine.state.registrationSaving ||
            view.registration != null || view.deletion != null)

    private fun advancePredictionInputRevision() {
        predictionRevision.updateAndGet { it.copy(input = it.input + 1) }
        predictionDictionary.invalidateRevision()
    }

    private fun selectedPhysicalPrediction(): BasicSkkAction.CommitPrediction? {
        val prediction = view.prediction?.takeIf { it.physical && it.pageSize > 0 } ?: return null
        val requestedPage = physicalPageSelection
        val index = if (requestedPage != null && requestedPage.first != prediction.pageStart) {
            if (requestedPage.second) prediction.pageStart else prediction.pageStart + prediction.pageSize - 1
        } else {
            val selection = physicalSelection ?: return null
            selection.index.takeIf {
                it in prediction.pageStart until prediction.pageStart + prediction.pageSize &&
                    prediction.items.getOrNull(it) == selection.expectedCandidate
            } ?: return null
        }
        return BasicSkkAction.CommitPrediction(index, prediction.items[index], prediction)
    }

    private fun movePhysicalPrediction(prediction: se.haya.skk.core.PredictionView, current: Int?, forward: Boolean) {
        if (prediction.pageSize == 0 || prediction.loadingMore) return
        val first = prediction.pageStart
        val last = first + prediction.pageSize - 1
        val next = if (forward) current?.plus(1) ?: first else current?.minus(1) ?: last
        if (next in first..last) {
            physicalPageSelection = null
            physicalSelection = BasicSkkAction.CommitPrediction(next, prediction.items[next], prediction)
        } else if (if (forward) prediction.canNextPage else prediction.canPreviousPage) {
            physicalSelection = null
            physicalPageSelection = first to forward
            val action = if (forward) BasicSkkAction.NextCandidatePage else BasicSkkAction.PreviousCandidatePage
            dispatchPhysicalPredictionPage(action)
        }
    }

    private fun dispatchPhysicalPredictionPage(action: BasicSkkAction) {
        view = engine.dispatch(action).view
        schedulePredictionFirstPageGrowth(notifyPublished = true)
    }

    private fun configurePrediction(idleQuery: ScreenPredictionQuery? = null) {
        val options = activePredictionOptions
        val context = screenContext.takeIf { options.enabled && (!predictionFromTouch || touchCandidatePresentation) }
        engine.configureScreenPrediction(context, idleQuery, legacyReading = touchCandidatePresentation && !options.enabled,
            options = options, physical = !predictionFromTouch && context != null)
    }

    private fun clearScreenPrediction(refresh: Boolean = true, invalidateContext: Boolean = true) {
        if (!managesPrediction) return
        if (invalidateContext) {
            directKana = null
            screenContext = ScreenPredictionContext()
            checkInitialOpening = false
        }
        continuationAnchor = null
        physicalSelection = null
        physicalPageSelection = null
        engine.configureScreenPrediction(null)
        advancePredictionInputRevision()
        engine.resetPredictionDemand()
        if (view.prediction != null) {
            if (refresh) refreshPredictionStateOnly() else view = view.copy(prediction = null)
        }
    }

    private fun directReplacementStart(length: Int): Int? {
        val tail = directKana ?: return null
        val suffix = tail.suffix
        if (length !in 1..suffix.text.length || !verifiedCommittedSuffix(suffix) || directKana !== tail) return null
        return suffix.end - length
    }

    private fun canAppendDirectPrediction(): Boolean {
        val tail = directKana ?: return false
        val context = screenContext
        if (!directPredictionEnabled() || !activePredictionOptions.supportsDirectContinuation) return false
        // 接続候補の根拠には、直入力の手前で確定した本文も含まれます。
        val suffix = tail.suffix.copy(text = context.verificationTail(0))
        return suffix.text.endsWith(tail.suffix.text) && verifiedCommittedSuffix(suffix) &&
            directKana === tail && screenContext === context && isPredictionPublicationCurrent()
    }

    private fun idlePendingRomaji(): String? = engine.state.run {
        pendingRomaji.takeIf { phase == InputPhase.IDLE && registrationDepth == 0 && it.isNotEmpty() }
    }

    private fun pendingReplacementStart(length: Int, pending: String): Int? {
        val start = composingStart
        val end = composingEnd
        val epoch = connectionEpoch
        val tail = directKana
        val continuation = continuationAnchor
        val suffix = tail?.suffix ?: continuation
        if (!hasEditorComposition || externalPending || start < 0 || end != selectionStart || end != selectionEnd ||
            end - start != pending.length || lastEditorText != pending || lastEditorMarkerLength != 0 ||
            length !in 0..(tail?.suffix?.text?.length ?: 0) ||
            suffix != null && (suffix.end != start || suffix.connectionEpoch != epoch)) return null
        val prefix = suffix?.text.orEmpty()
        val snapshot = runCatching {
            readEditorSnapshot(maxChars = prefix.length + pending.length, styled = true)
        }.getOrNull() ?: return null
        val localStart = start - snapshot.startOffset
        val localEnd = end - snapshot.startOffset
        // 候補の置換長は確定済みかなだけを数え、未確定ローマ字の範囲は別に照合します。
        if (epoch != connectionEpoch || start != composingStart || end != composingEnd ||
            end != selectionStart || end != selectionEnd || pending != lastEditorText ||
            tail !== directKana || continuation !== continuationAnchor ||
            snapshot.selectionStart != localEnd || snapshot.selectionEnd != localEnd ||
            !snapshotMatchesText(snapshot, start - prefix.length, prefix + pending) ||
            !composingSpansWithin(snapshot.text, allowed = localStart..localEnd)) return null
        return start - length
    }

    private fun restorePredictionAfterPending(previousContinuation: CommittedSuffix?) {
        val tail = directKana
        if (tail != null && verifiedCommittedSuffix(tail.suffix) && directKana === tail) {
            updateIdlePrediction(tail.query)
        } else if (previousContinuation != null && activePredictionOptions.continuation &&
            verifiedCommittedSuffix(previousContinuation)) {
            continuationAnchor = previousContinuation
            updateIdlePrediction(ScreenPredictionQuery(screenContext))
        } else if (tail != null || previousContinuation != null) {
            clearScreenPrediction()
        }
    }

    private fun verifiedCommittedSuffix(suffix: CommittedSuffix): Boolean {
        val snapshot = runCatching {
            readEditorSnapshot(maxChars = suffix.text.length, styled = true)
        }.getOrNull() ?: return false
        return matchesCommittedSuffix(suffix, snapshot)
    }

    private fun matchesCommittedSuffix(tail: CommittedSuffix, snapshot: ExtractedText): Boolean {
        if (hasComposition || hasEditorComposition || composingStart >= 0 || externalPending ||
            tail.connectionEpoch != connectionEpoch ||
            tail.end != selectionStart || tail.end != selectionEnd) return false
        val cursor = snapshot.selectionStart
        if (cursor != snapshot.selectionEnd || snapshot.startOffset + cursor != tail.end || cursor < tail.text.length ||
            !tail.text.contentEquals(snapshot.text.subSequence(cursor - tail.text.length, cursor))) return false
        return composingSpansWithin(snapshot.text, allowed = IntRange.EMPTY)
    }

    private fun composingSpansWithin(text: CharSequence, allowed: IntRange): Boolean {
        val spans = text as? android.text.Spanned ?: return true
        return spans.getSpans(0, spans.length, Any::class.java).none {
            spans.getSpanFlags(it) and android.text.Spanned.SPAN_COMPOSING != 0 &&
                (spans.getSpanStart(it) !in allowed || spans.getSpanEnd(it) !in allowed)
        }
    }

    private fun restoreScreenReadingRegion(): Boolean {
        val input = connection
        val epoch = connectionEpoch
        val start = composingStart
        val end = composingEnd
        val reading = lastEditorText
        if (!hasEditorComposition || start < 0 || selectionStart !in start..end || selectionStart != selectionEnd ||
            reading.length !in 1..MAX_REBIND_TEXT_CHARS || end - start != reading.length) return false
        val snapshot = runCatching {
            readEditorSnapshot(input, maxChars = reading.length, styled = true)
        }.getOrNull() ?: return false
        val localStart = start - snapshot.startOffset
        val localEnd = end - snapshot.startOffset
        if (input !== connection || epoch != connectionEpoch || start != composingStart || end != composingEnd ||
            reading != lastEditorText || snapshot.startOffset + snapshot.selectionStart != selectionStart ||
            snapshot.startOffset + snapshot.selectionEnd != selectionEnd ||
            localStart < 0 || localEnd > snapshot.text.length ||
            !reading.contentEquals(snapshot.text.subSequence(localStart, localEnd)) ||
            !composingSpansWithin(snapshot.text, allowed = localStart..localEnd)) return false
        return runCatching { input.setComposingRegion(start, end) }.getOrDefault(false)
    }

    private fun isPunctuationInput(action: BasicSkkAction, committed: String?): Boolean {
        val typed = when (action) {
            is BasicSkkAction.Text -> action.text
            is BasicSkkAction.TouchText -> action.text
            else -> return false
        }
        return isPredictionPunctuation(typed) && committed?.takeLast(1)?.let(::isPredictionPunctuation) == true
    }

    private fun updateScreenPrediction(result: BasicSkkResult, kanaInput: Boolean, start: Int?,
        replacedLength: Int, continuation: Boolean, punctuation: Boolean) {
        val options = activePredictionOptions
        val committed = result.commit ?: return
        val implicitLength = result.implicitCandidatePrefixLength
        val text = committed.substring(implicitLength)
        if (implicitLength != 0) {
            screenContext = ScreenPredictionContext()
            directKana = null
        }
        if (text.isEmpty()) return
        val implicitPunctuation = text.take(1).takeIf { implicitLength != 0 && isPredictionPunctuation(it) }
        val history = result.predictionCommit
        val historyEligible = canLearnPrediction(options)
        val presentation = options.enabled && (!predictionFromTouch || touchCandidatePresentation)
        val offerContinuation = presentation && continuation && options.continuation && !hasComposition &&
            !hasEditorComposition && start != null && start >= 0 && selectionStart == selectionEnd
        if (result.predictionOnlySourceCommit || history != null || punctuation || implicitPunctuation != null || offerContinuation) {
            val canRecord = !result.predictionOnlySourceCommit && historyEligible && (history?.katakana != true || options.katakana) &&
                (predictionHistoryRecorder != null || predictionLearner != null)
            var context = screenContext
            var erased = replacedLength
            val committedAt = start?.minus(replacedLength)
            val snapshot = if (canRecord && committedAt != null && committedAt >= 0) {
                runCatching { readEditorSnapshot() }.getOrNull()?.takeIf {
                    matchesPredictionCommit(it, committedAt, committed)
                }
            } else null
            if (canRecord && snapshot == null) {
                clearScreenPrediction()
                return
            }
            val tail = context.verificationTail(erased)
            if (snapshot != null && committedAt != null &&
                !snapshotMatchesText(snapshot, committedAt - tail.length, tail)) {
                context = ScreenPredictionContext()
                erased = 0
            }
            var trailing = text
            if (result.predictionOnlySourceCommit) {
                context = context.afterCommit(text, erased, historyEligible = false)
                trailing = ""
            } else if (implicitPunctuation != null) {
                if (snapshot != null) recordPrediction(PredictionHistoryEntry(implicitPunctuation, implicitPunctuation),
                    context, erased, options)
                context = context.afterCommit(implicitPunctuation, erased, historyEligible = historyEligible)
                trailing = text.substring(implicitPunctuation.length)
                erased = 0
            } else if (history != null && text.startsWith(history.surface)) {
                if (snapshot != null) recordPrediction(history, context, erased, options)
                context = context.afterCommit(history.surface, erased,
                    historyEligible = historyEligible && (!history.katakana || options.katakana))
                trailing = text.substring(history.surface.length)
                erased = 0
            }
            if (trailing.isNotEmpty()) {
                val mark = trailing.takeLast(1)
                val prefix = trailing.dropLast(1)
                if ((punctuation || history != null && prefix.isEmpty()) && isPredictionPunctuation(mark)) {
                    if (prefix.isNotEmpty()) {
                        context = if (isDirectKana(prefix)) {
                            context.afterDirectKana(prefix, historyEligible = historyEligible)
                        } else ScreenPredictionContext()
                    }
                    if (snapshot != null) recordPrediction(PredictionHistoryEntry(mark, mark), context, erased, options)
                    context = context.afterCommit(mark, erased, historyEligible = historyEligible)
                } else {
                    context = if (kanaInput && isDirectKana(trailing)) {
                        context.afterDirectKana(trailing, historyEligible = historyEligible)
                    } else ScreenPredictionContext()
                }
            }
            screenContext = context
            directKana = null
            if (offerContinuation) {
                val suffix = text.takeLast(PredictionHistoryEntry.MAX_WORD_CHARS).dropWhile(Char::isLowSurrogate)
                val anchor = if (suffix.length >= screenContext.continuationSuffix.length) suffix
                    else screenContext.continuationSuffix
                continuationAnchor = CommittedSuffix(anchor, selectionEnd, connectionEpoch)
                engine.resetPredictionDemand()
                updateIdlePrediction(ScreenPredictionQuery(screenContext))
            } else if (replacedLength > 0) {
                configurePrediction()
                engine.resetPredictionDemand()
                refreshPredictionStateOnly()
            }
            return
        }
        val direct = kanaInput && start != null && start >= 0 && isDirectKana(text)
        if (!direct) {
            directKana = null
            screenContext = ScreenPredictionContext()
            return
        }
        val previous = directKana?.suffix?.takeIf { it.end == start + implicitLength && it.connectionEpoch == connectionEpoch }
        if (directKana != null && previous == null) screenContext = ScreenPredictionContext()
        showDirectPrediction(previous?.text.orEmpty(), screenContext, text,
            offer = directPredictionEnabled() && !hasComposition && composingStart < 0)
    }

    private fun matchesPredictionCommit(snapshot: ExtractedText, start: Int, text: String): Boolean =
        snapshot.startOffset + snapshot.selectionStart == selectionStart &&
            snapshot.startOffset + snapshot.selectionEnd == selectionEnd && snapshotMatchesText(snapshot, start, text)

    private fun snapshotMatchesText(snapshot: ExtractedText, start: Int, text: String): Boolean {
        val local = start - snapshot.startOffset
        return text.isEmpty() || local >= 0 && local <= snapshot.text.length - text.length &&
            text.contentEquals(snapshot.text.subSequence(local, local + text.length))
    }

    private fun recordPrediction(entry: PredictionHistoryEntry, context: ScreenPredictionContext,
        replacedLength: Int, options: PredictionOptions) {
        if (entry.katakana && !options.katakana) return
        val previous = context.historyPreviousWord(replacedLength)
        val suffix = context.historySuffix(replacedLength)
        val opening = context.atOpening(replacedLength)
        val recorder = predictionHistoryRecorder
        if (recorder != null) recorder(entry, previous, suffix, opening)
        else predictionLearner?.invoke(entry, previous)
    }

    private fun isDirectKana(text: String): Boolean = se.haya.skk.core.TouchKana.canonical(text).all {
        it in 'ぁ'..'ゖ' || it == 'ー' || it in 'ｦ'..'ﾟ' || it in "\u3099\u309A"
    }

    private fun directPredictionEnabled(): Boolean =
        activePredictionOptions.direct && (!predictionFromTouch || touchCandidatePresentation)

    private fun canLearnPrediction(options: PredictionOptions): Boolean =
        options.learning && learningAllowed && !protectedInput

    private fun showDirectPrediction(previous: String, context: ScreenPredictionContext, text: String, offer: Boolean) {
        val tail = (previous + text).takeLast(PredictionHistoryEntry.MAX_WORD_CHARS)
        val historyEligible = canLearnPrediction(activePredictionOptions)
        val query = ScreenPredictionQuery(context, text, direct = true)
        val end = if (hasEditorComposition) composingStart else selectionEnd
        directKana = DirectKana(CommittedSuffix(tail, end, connectionEpoch),
            context.afterDirectKana(text.dropLast(1), historyEligible), query)
        screenContext = context.afterDirectKana(text, historyEligible)
        if (offer) updateIdlePrediction(query)
    }

    private fun updateIdlePrediction(query: ScreenPredictionQuery) {
        configurePrediction(query)
        refreshPredictionStateOnly()
        schedulePredictionFirstPageGrowth(notifyPublished = true)
    }

    internal fun refreshPredictionLayout() {
        if (!active || failed) return
        advancePredictionInputRevision()
        if (refreshPredictionStateOnly()) {
            onStateChanged()
            schedulePredictionFirstPageGrowth()
        }
    }

    /** 辞書公開版の変更後に、現在の読みだけを新しい版へ問い合わせ直します。 */
    fun refreshPredictionDictionary() {
        if (!active || failed) return
        dictionaryOperation { refreshDictionaryState() }
    }

    private fun refreshDictionaryState(): Boolean {
        if (!active || failed) return false
        val requestedScope = predictionDictionary.conversionScopePublication
        predictionPublication = predictionDictionary.predictionPublication
        predictionRevision.updateAndGet { it.copy(dictionary = it.dictionary + 1) }
        predictionDictionary.invalidateRevision()
        physicalSelection = null
        physicalPageSelection = null
        engine.resetPredictionDemand()
        val changedSelection = if (conversionScopePublication !== requestedScope) {
            val refreshed = engine.refreshConversionScope()
            conversionScopePublication = requestedScope
            applyResult(refreshed)
        } else false
        if (!changedSelection) refreshPredictionStateOnly()
        schedulePredictionFirstPageGrowth(notifyPublished = true)
        return changedSelection
    }

    private fun isPredictionPublicationCurrent() =
        predictionPublication === predictionDictionary.predictionPublication

    private fun isConversionScopeCurrent() =
        conversionScopePublication === predictionDictionary.conversionScopePublication

    private fun refreshPredictionIfCurrent(revision: AsyncPredictionRevision) {
        if (!active || failed || predictionRevision.get() != revision || !isPredictionPublicationCurrent()) return
        if (!refreshPredictionStateOnly()) return
        if (!isPredictionPublicationCurrent()) return
        onStateChanged()
        schedulePredictionFirstPageGrowth()
    }

    private fun refreshPredictionStateOnly(): Boolean {
        val result = engine.dispatch(BasicSkkAction.RefreshPrediction)
        if (!result.handled) return false
        view = result.view
        publishEditState()
        return true
    }

    // 辞書待ちの操作は再試行まで以前の読みを保持するため、後続入力まで処理してから広げます。
    private fun canGrowPredictionFirstPage() = active && !failed && !dictionaryReadPending &&
        isPredictionPublicationCurrent() && queuedDictionaryOperations.isEmpty() && engine.canExtendPredictionFirstPage()

    private fun schedulePredictionFirstPageGrowth(notifyPublished: Boolean = false) {
        if (predictionGrowthPosted || !canGrowPredictionFirstPage()) return
        predictionGrowthPosted = true
        // キャッシュに追加範囲がある場合も、先頭ページを公開してから取得を始めます。
        if (notifyPublished) onStateChanged()
        try {
            callbackExecutor.execute {
                predictionGrowthPosted = false
                if (!canGrowPredictionFirstPage()) return@execute
                val updated = engine.extendPredictionFirstPage()
                if (!isPredictionPublicationCurrent()) return@execute
                if (updated.prediction !== view.prediction) {
                    view = updated
                    publishEditState()
                    onStateChanged()
                }
                schedulePredictionFirstPageGrowth()
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            predictionGrowthPosted = false
        }
    }

    private fun submitExternal(command: EditCommand) {
        clearScreenPrediction()
        publishEditState()
        val revision = editState.get().revision
        val submittedConnectionEpoch = connectionEpoch
        externalPending = true
        editPort.submit(command) { result ->
            if (submittedConnectionEpoch != connectionEpoch) return@submit
            val contextRequest = editPort.isContextRequestPending
            editPort.finishContextRequest()
            if (contextRequest) {
                val observed = contextSelections.toList()
                contextSelections.clear()
                val known = result.expectedSelectionStart != null && result.expectedSelectionEnd != null
                if (known && observed.all { it.start == result.expectedSelectionStart &&
                        it.end == result.expectedSelectionEnd && it.composingStart == -1 && it.composingEnd == -1 }) {
                    // 要求中の通知が事後取得と一致した場合だけ、自分の編集として受け取ります。
                    selectionStart = result.expectedSelectionStart!!
                    selectionEnd = result.expectedSelectionEnd!!
                    if (observed.isNotEmpty()) synchronized(externalSelections) {
                        externalSelections.removeAll { it.revision == revision && it.target == selectionStart }
                    }
                    publishEditState()
                } else {
                    queuedExternalCommands.clear()
                    observed.forEach { onSelection(it.start, it.end, it.composingStart, it.composingEnd) }
                }
            }
            externalPending = false
            if (!active || failed) return@submit
            when (result.outcome) {
                EditorEditResult.Outcome.APPLIED, EditorEditResult.Outcome.NO_CHANGE -> {
                    if (editState.get().revision != revision) {
                        queuedExternalCommands.clear()
                        return@submit
                    }
                    notice = if (result.reason == EditorEditResult.Reason.END_OF_BUFFER) "End of buffer" else null
                    selectionStart = result.expectedSelectionStart ?: selectionStart
                    selectionEnd = result.expectedSelectionEnd ?: selectionEnd
                    publishEditState()
                    // 選択を確定した後で次の一件を新しく取得・検証します。変更要求は再送しません。
                    drainExternalCommands()
                }
                EditorEditResult.Outcome.NATIVE_ISSUED -> {
                    if (!contextRequest) synchronized(externalSelections) { externalSelections.clear() }
                    if (editState.get().revision != revision) {
                        queuedExternalCommands.clear()
                        return@submit
                    }
                    publishEditState()
                    drainExternalCommands()
                }
                else -> {
                    synchronized(externalSelections) { externalSelections.clear() }
                    val canContinue = result.outcome == EditorEditResult.Outcome.FAILED_OR_UNKNOWN &&
                        result.reason in setOf(EditorEditResult.Reason.POSTCHECK_MISMATCH,
                            EditorEditResult.Reason.API_REJECTED) && editState.get().revision == revision
                    if (!canContinue) queuedExternalCommands.clear()
                    if (!editNoticeShown) {
                        editNoticeShown = true
                        notice = "この入力欄ではこの編集操作を利用できません"
                    }
                    // 入力先の変換や遅延で直前の結果を確認できなくても、後続の明示的な要求は
                    // 新しく取得・照合します。直前の操作は再送せず、別入力で版が変われば破棄します。
                    if (canContinue) drainExternalCommands()
                }
            }
            onStateChanged()
        }
    }

    private fun drainExternalCommands() {
        while (active && !failed && !externalPending && queuedExternalCommands.isNotEmpty()) {
            queuedExternalCommands.removeFirst().invoke()
        }
    }

    private fun applyResult(result: BasicSkkResult, afterAcknowledgment: ((() -> Unit) -> Unit)? = null,
        directReplacementLength: Int? = null, tappedPhase: PredictionPhase? = null,
        pendingBefore: String? = null): Boolean {
        if (!result.handled) return false
        val registrationTap = tappedPhase == PredictionPhase.READING && view.registration != null &&
            result.view.registration != null && result.commit == null
        if (tappedPhase != null && result.commit == null && !registrationTap) return false
        if (registrationTap) {
            // 登録本文の確定は登録枠に吸収済みのため、入力先の未確定範囲には触れません。
            view = result.view
            notice = result.notice
            return true
        }
        clearTouchComposition()
        cachedConfigurationCheckpoint = null
        publishEditState(invalidate = true)
        connection.beginBatchEdit()
        try {
            if (tappedPhase == PredictionPhase.READING && !restoreScreenReadingRegion()) {
                preserveTextInternal(invalidateQueuedInput = true, removeMarker = false)
                return false
            }
            if (tappedPhase == PredictionPhase.CONTINUATION) {
                val anchor = continuationAnchor
                if (anchor == null || !verifiedCommittedSuffix(anchor) || continuationAnchor !== anchor) {
                    clearScreenPrediction()
                    return false
                }
            }
            if (directReplacementLength == 0 && pendingBefore == null) {
                if (!canAppendDirectPrediction()) {
                    clearScreenPrediction()
                    return false
                }
            } else if (directReplacementLength != null) {
                val start = if (pendingBefore == null) directReplacementStart(directReplacementLength)
                    else pendingReplacementStart(directReplacementLength, pendingBefore)
                if (start == null || !runCatching { connection.setComposingRegion(start, selectionStart) }.getOrDefault(false)) {
                    if (pendingBefore == null) clearScreenPrediction()
                    else {
                        updateSelectionFrom(runCatching { readEditorSnapshot() }.getOrNull())
                        preserveTextInternal(invalidateQueuedInput = true, removeMarker = false)
                    }
                    return false
                }
                composingStart = start
                composingEnd = selectionStart
                // 確定要求に失敗した場合も、設定済みの範囲を終了します。
                hasEditorComposition = true
            }
            view = result.view
            notice = result.notice
            result.commit?.let { text ->
                expectReplacement(text.length, composing = false)
                if (!connection.commitText(text, 1)) return fail()
                hasEditorComposition = false
                lastEditorText = ""
                lastEditorMarkerLength = 0
            }
            val prefix = marker()
            val text = prefix + displayedComposition
            if (text.isNotEmpty() || hasEditorComposition) {
                expectReplacement(text.length, composing = text.isNotEmpty())
                if (!connection.setComposingText(text, 1)) return fail()
                hasEditorComposition = text.isNotEmpty()
                lastEditorText = text
                lastEditorMarkerLength = prefix.length
                if (text.isEmpty()) {
                    connection.finishComposingText()
                } else {
                    val requested = if (view.candidate != null) text.length else
                        view.cursor?.plus(lastEditorMarkerLength) ?: text.length
                    if (!placeInternalCursor(text, requested)) return fail()
                    if (touchCandidatePresentation && !protectedInput && view.registration == null) {
                        val cursor = requested.takeIf { it == text.length || composingStart >= 0 }
                        previewComposition = TouchComposition(text, cursor)
                    }
                }
            }
        } finally {
            connection.endBatchEdit()
        }
        val canRefreshAfterAcknowledgment = if (result.commit == null) canCacheConfigurationCheckpoint()
            else !hasEditorComposition && !hasComposition
        if (afterAcknowledgment != null && result.effects.isEmpty() &&
            result.view.prediction?.hasMore != true && canRefreshAfterAcknowledgment) {
            // 本文の更新は済んでいます。構成変更用の取得と描画をキー応答の直後へ移します。
            // 効果や予測候補の追加がある場合は、通知より先に取得する順序を保ちます。
            afterAcknowledgment(::refreshConfigurationCheckpoint)
        } else {
            refreshConfigurationCheckpoint()
        }
        result.effects.forEach { effect ->
            when (effect) {
                is BasicSkkEffect.SaveRegistration -> {
                    registrationSaver?.invoke(effect.request) { outcome ->
                        if (active && !failed && effect.request.token.sessionGeneration == generation) {
                            advancePredictionInputRevision()
                            dictionaryOperation {
                                applyResult(engine.completeRegistration(RegistrationSaveCompletion(effect.request.token, outcome)))
                            }
                            onStateChanged()
                        }
                    }
                }
                is BasicSkkEffect.LearnCandidate -> {
                    if (result.commit != null && learningAllowed) {
                        var completed = false
                        candidateLearner?.invoke(effect.request) { outcome ->
                            if (!completed) {
                                completed = true
                                val intentionallySuppressed = outcome is RegistrationSaveOutcome.Failed &&
                                    outcome.reason == RegistrationSaveFailure.POLICY_REJECTED
                                if (active && !failed && outcome != RegistrationSaveOutcome.Applied && !intentionallySuppressed) {
                                    notice = when (outcome) {
                                        RegistrationSaveOutcome.SavedButNotApplied -> "学習は保存されましたが、検索辞書を更新できません。辞書を再読込してください"
                                        is RegistrationSaveOutcome.Failed -> "候補の学習を保存できませんでした。入力した文字は保持します"
                                        else -> null
                                    }
                                    onStateChanged()
                                }
                            }
                        }
                    }
                }
                is BasicSkkEffect.DeleteCandidate -> {
                    candidateDeleter?.invoke(effect.request) { outcome ->
                        if (active && !failed && effect.request.token.sessionGeneration == generation) {
                            advancePredictionInputRevision()
                            if (dictionaryOperation {
                                applyResult(engine.completeCandidateDeletion(
                                    CandidateDeletionCompletion(effect.request.token, outcome),
                                ))
                            }) onStateChanged()
                        }
                    }
                }
            }
        }
        publishEditState()
        schedulePredictionFirstPageGrowth(notifyPublished = true)
        return true
    }

    /** 将来の非同期検索も、この世代と読みが一致する場合だけ結果を採用します。 */
    fun acceptsResult(token: Long, reading: String): Boolean =
        active && !failed && token == generation && displayedComposition == reading

    fun onSelection(start: Int, end: Int, candidatesStart: Int, candidatesEnd: Int,
                    oldStart: Int = -1, oldEnd: Int = -1): Boolean {
        if (!active || failed) return false
        val observed = Selection(start, end, candidatesStart, candidatesEnd)
        val confirmedIndex = expectedSelections.indexOfFirst {
            it.confirmation != null && it.samePosition(observed)
        }
        if (confirmedIndex >= 0 && !hasComposition && candidatesStart == -1 && candidatesEnd == -1) {
            val confirmation = expectedSelections.elementAt(confirmedIndex).confirmation
            val current = readEditorSnapshot()
            val cursorStillCurrent = current != null &&
                current.startOffset + current.selectionStart == selectionStart &&
                current.startOffset + current.selectionEnd == selectionEnd
            val confirmedText = confirmation != null && current != null &&
                current.startOffset == confirmation.startOffset &&
                current.selectionStart == confirmation.selectionStart &&
                current.selectionEnd == confirmation.selectionEnd &&
                current.text.toString() == confirmation.text
            if (cursorStillCurrent && (confirmedText || start != selectionStart || end != selectionEnd)) {
                // 遅延通知で位置を戻さず、本文まで確認済みの場合だけ後続編集の版を維持します。
                repeat(confirmedIndex + 1) { expectedSelections.removeFirst() }
                publishEditState(invalidate = !confirmedText)
                return false
            }
        }
        if (editPort.isNativeNavigation && !hasComposition &&
            candidatesStart == -1 && candidatesEnd == -1) {
            // ネイティブ移動の通知は途中の位置へ遅れて届くことがあり、連打を取り消しません。
            // 続くネイティブ移動はこの位置から計画せず、入力先が保持する選択位置へ適用します。
            synchronized(externalSelections) { externalSelections.clear() }
            selectionStart = start
            selectionEnd = end
            publishEditState()
            editPort.acknowledgeNativeSelection()
            return false
        }
        synchronized(externalSelections) {
            val revision = editState.get().revision
            val index = if (candidatesStart == -1 && candidatesEnd == -1 && start == end)
                externalSelections.indexOfFirst { it.revision == revision && it.target == start } else -1
            if (index >= 0) {
                val hasNewerRequest = index < externalSelections.lastIndex
                repeat(index + 1) { externalSelections.removeFirst() }
                // 古い要求の通知で、より新しい要求が使う選択位置を巻き戻しません。
                if (!hasNewerRequest) {
                    selectionStart = start
                    selectionEnd = end
                    publishEditState()
                }
                return false
            }
        }
        if (externalPending && !hasComposition && start == selectionStart && end == selectionEnd) {
            val index = expectedSelections.indexOfFirst {
                it.finishesComposition && !it.blocksExternalEditing && it.samePosition(observed)
            }
            if (index >= 0) {
                // 後続編集は本文を照合するため、自前の同位置の終了通知で編集を打ち切りません。
                repeat(index + 1) { expectedSelections.removeFirst() }
                publishEditState()
                return false
            }
        }
        if (editPort.isContextRequestPending && !hasComposition && contextSelections.size < 64) {
            contextSelections.addLast(Selection(start, end, candidatesStart, candidatesEnd))
            return false
        }
        // 自分が発行した外部編集の通知でない限り、位置が同じでも待機中の編集計画を失効します。
        // 構成変更用スナップショットは本文の変化が判明した分岐だけで別途破棄します。
        publishEditState(invalidate = true)
        if (selectionStart < 0 && hasEditorComposition && candidatesStart >= 0 &&
            start == end && end in candidatesStart..candidatesEnd &&
            candidatesEnd - candidatesStart == lastEditorText.length) {
            cachedConfigurationCheckpoint = null
            selectionStart = start
            selectionEnd = end
            composingStart = candidatesStart
            composingEnd = candidatesEnd
            publishEditState()
            return false
        }
        // 終了済み span の外部移動が過去の自分の通知と同じ位置でも、実際の選択を優先します。
        val markerFinishedExternally = lastEditorMarkerLength > 0 && candidatesStart == -1 &&
            candidatesEnd == -1 && readEditorSnapshot()?.let {
                it.startOffset + it.selectionStart == start && it.startOffset + it.selectionEnd == end
            } == true
        var live: ExtractedText? = null
        val index = if (markerFinishedExternally) -1 else expectedSelections.indexOfFirst {
            it.samePosition(observed) && (!it.finishesComposition || matchesCompositionFinish(observed) { live = it })
        }
        if (index >= 0) {
            val hasNewerExpectedSelection = index < expectedSelections.lastIndex
            val expected = expectedSelections.elementAt(index)
            repeat(index + 1) { expectedSelections.removeFirst() }
            if (!hasNewerExpectedSelection && (expected.blocksExternalEditing ||
                    start == selectionStart && end == selectionEnd)) {
                selectionStart = start
                selectionEnd = end
                composingStart = candidatesStart
                composingEnd = candidatesEnd
            }
            publishEditState()
            return false
        }
        if (observed == Selection(selectionStart, selectionEnd, composingStart, composingEnd)) return false
        val checkpoint = configurationCheckpoint()
        // 抽出本文からは合成範囲を取得できません。同じ選択位置の通知には、以前の自前更新を示す
        // 旧選択と合成範囲の組も必要です。範囲だけが変わった通知は通常どおり反映します。
        val replacesOlderComposition = candidatesStart >= 0 && candidatesEnd > candidatesStart &&
            (start != selectionStart || end != selectionEnd ||
                (oldStart != start || oldEnd != end) && expectedSelections.any {
                    it.start == oldStart && it.end == oldEnd &&
                        it.composingStart == candidatesStart && it.composingEnd == candidatesEnd
                })
        // 連続入力中は自前更新の間に別の通知が挟まります。最後に照合した本文と選択が残る場合は、
        // 過去の通知で保持位置を戻したり合成を終了したりしません。
        if (checkpoint != null && replacesOlderComposition) {
            val current = configurationExtractedText(connection)
            if (current != null && matchesCheckpointSnapshot(checkpoint, current)) return false
            live = current
        }
        // 外部移動時は実際の本文を照合して表示記号だけを除き、本文と移動先を保持します。
        cachedConfigurationCheckpoint = null
        selectionStart = live?.let { it.startOffset + it.selectionStart } ?: start
        selectionEnd = live?.let { it.startOffset + it.selectionEnd } ?: end
        preserveText()
        publishEditState()
        return true
    }

    private fun matchesCompositionFinish(observed: Selection, useLiveSelection: (ExtractedText) -> Unit): Boolean {
        if (observed.start == selectionStart && observed.end == selectionEnd) {
            return !hasEditorComposition && composingStart < 0
        }
        // 終了通知の座標が古い場合は、現在の本文と選択を照合します。本文が変わっていれば実際の選択で終了します。
        if (hasEditorComposition) {
            if (!canCacheConfigurationCheckpoint()) return false
            val current = try {
                readEditorSnapshot(maxChars = MAX_REBIND_TEXT_CHARS)
            } catch (_: RuntimeException) {
                null
            } ?: return false
            useLiveSelection(current)
            configurationCheckpoint()?.let { return matchesCheckpointSnapshot(it, current) }
            // 保存した本文がなければ、現在の選択と合成文字列だけを照合できます。
            // 合成範囲外の変更は識別できないため、この判定は過去の終了通知にだけ使います。
            val offset = composingStart - current.startOffset
            return current.startOffset + current.selectionStart == selectionStart &&
                current.startOffset + current.selectionEnd == selectionEnd && offset >= 0 &&
                offset <= current.text.length - lastEditorText.length &&
                lastEditorText.regionMatches(0, current.text, offset, lastEditorText.length)
        }
        val current = readEditorSnapshot() ?: return false
        return current.startOffset + current.selectionStart == selectionStart &&
            current.startOffset + current.selectionEnd == selectionEnd
    }

    private fun matchesCheckpointSnapshot(checkpoint: ConfigurationCheckpoint, extracted: ExtractedText): Boolean =
        extracted.startOffset == checkpoint.snapshotStart && checkpoint.snapshotText.contentEquals(extracted.text) &&
            extracted.startOffset + extracted.selectionStart == checkpoint.selectionStart &&
            extracted.startOffset + extracted.selectionEnd == checkpoint.selectionEnd

    fun breakKillChain() = editPort.breakKillChain()

    fun preserveText() {
        preserveTextInternal(invalidateQueuedInput = true)
    }

    private fun preserveTextInternal(invalidateQueuedInput: Boolean, snapshot: ExtractedText? =
        if (expiredPhysicalKeyPassed || (invalidateQueuedInput && expiredPhysicalKeyAwaitingDictionary))
            configurationExtractedText(connection) else null, removeMarker: Boolean = true): Boolean {
        if (expiredPhysicalKeyPassed || (invalidateQueuedInput && expiredPhysicalKeyAwaitingDictionary)) {
            updateSelectionFrom(snapshot)
        }
        expiredPhysicalKeyPassed = false
        if (invalidateQueuedInput) invalidateDictionaryRead()
        if (!active) return false
        cachedConfigurationCheckpoint = null
        clearTouchComposition()
        publishEditState(invalidate = true)
        val finish = hasEditorComposition || composingStart >= 0
        val markerRemoved = if (removeMarker) removeCompositionMarker() else lastEditorMarkerLength == 0
        clearCoreComposition()
        if (!markerRemoved) notice = "入力先の変更を確認できないため、表示記号を除去できませんでした"
        expectedSelections.clear()
        composingStart = -1
        composingEnd = -1
        hasEditorComposition = false
        lastEditorText = ""
        lastEditorMarkerLength = 0
        val finished = if (finish) {
            val expected = if (!failed && selectionStart >= 0 && selectionEnd >= 0) {
                Selection(selectionStart, selectionEnd, -1, -1, blocksExternalEditing = false,
                    finishesComposition = true).also(expectedSelections::addLast)
            } else null
            connection.finishComposingText().also { if (!it && expected != null) expectedSelections.remove(expected) }
        } else true
        if (!finished) failed = true
        publishEditState()
        return finished
    }

    /** 終了済みの composing span へ本文を再挿入せず、照合できた表示記号だけを除きます。 */
    private fun removeCompositionMarker(): Boolean {
        if (lastEditorMarkerLength == 0) return true
        if (composingStart < 0) return false
        val snapshot = readEditorSnapshot() ?: return false
        val text = snapshot.text
        val relativeStart = composingStart - snapshot.startOffset
        if (relativeStart < 0 || relativeStart + lastEditorText.length > text.length ||
            !text.subSequence(relativeStart, relativeStart + lastEditorText.length).toString()
                .equals(lastEditorText)) return false
        val liveStart = snapshot.startOffset + snapshot.selectionStart
        val liveEnd = snapshot.startOffset + snapshot.selectionEnd
        val markerEnd = composingStart + lastEditorMarkerLength
        fun adjusted(position: Int): Int = when {
            position <= composingStart -> position
            position <= markerEnd -> composingStart
            else -> position - lastEditorMarkerLength
        }
        connection.beginBatchEdit()
        try {
            if (!connection.finishComposingText()) return false
            if (!connection.setSelection(composingStart, markerEnd)) return false
            if (!connection.commitText("", 1)) {
                connection.setSelection(liveStart, liveEnd)
                return false
            }
            selectionStart = adjusted(liveStart)
            selectionEnd = adjusted(liveEnd)
            return connection.setSelection(selectionStart, selectionEnd)
        } finally {
            connection.endBatchEdit()
        }
    }

    fun close() {
        if (!active) return
        preserveText()
        active = false
        predictionDictionary.close()
        publishEditState(invalidate = true)
        editPort.close()
    }

    private fun placeInternalCursor(text: String, requested: Int): Boolean {
        if (requested !in 0..text.length) return false
        if (requested == text.length || composingStart < 0 || composingEnd < composingStart) return true
        val absolute = composingStart + requested
        if (absolute !in composingStart..composingEnd) return false
        selectionStart = absolute
        selectionEnd = absolute
        expectedSelections.addLast(Selection(absolute, absolute, composingStart, composingEnd))
        trimExpectedSelections()
        return connection.setSelection(absolute, absolute)
    }

    private fun clearCoreComposition() {
        clearScreenPrediction()
        advancePredictionInputRevision()
        view = engine.resetComposition()
        notice = null
    }

    private fun expectReplacement(length: Int, composing: Boolean, finishesComposition: Boolean = false) {
        val start = if (composingStart >= 0) composingStart else minOf(selectionStart, selectionEnd)
        if (start >= 0) {
            selectionStart = start + length
            selectionEnd = selectionStart
            composingStart = if (composing) start else -1
            composingEnd = if (composing) selectionStart else -1
            expectedSelections.addLast(Selection(selectionStart, selectionEnd, composingStart, composingEnd,
                blocksExternalEditing = !finishesComposition, finishesComposition = finishesComposition))
            trimExpectedSelections()
        }
    }

    private fun trimExpectedSelections() {
        // 通知が来ない入力先でも無制限に履歴を保持しません。
        while (expectedSelections.size > 64) expectedSelections.removeFirst()
    }

    private fun fail(): Boolean {
        failed = true
        preserveText()
        // 一部の出力が成功した可能性があるため、同じキーを再配送しません。
        return true
    }

    companion object {
        private const val MAX_QUEUED_EXTERNAL_COMMANDS = 64
        private const val MAX_QUEUED_DICTIONARY_OPERATIONS = 1024
        private const val MAX_DICTIONARY_RETRIES = 64
        private const val MAX_REBIND_TEXT_CHARS = 16_384
        private val DICTIONARY_EXECUTOR = Executors.newSingleThreadExecutor { task ->
            Thread(task, "skk-dictionary-read").apply { isDaemon = true }
        }
    }
}
