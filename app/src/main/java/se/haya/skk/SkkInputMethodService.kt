package se.haya.skk

import android.content.Intent
import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.hardware.input.InputManager
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.CursorAnchorInfo
import android.view.inputmethod.InputMethod
import android.view.inputmethod.InputMethodManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.TextView
import android.widget.FrameLayout
import se.haya.skk.settings.CustomizationRuntime
import se.haya.skk.settings.AppEmacsEditingRuntime
import se.haya.skk.settings.AppEmacsEditingStore
import se.haya.skk.settings.CustomizationStore
import se.haya.skk.settings.CustomizationStoreStatus
import se.haya.skk.settings.TouchKeyboardSettings
import se.haya.skk.settings.TouchKeyboardSettingsStore
import se.haya.skk.settings.PredictionSettingsStore
import se.haya.skk.input.EditorSession
import se.haya.skk.input.EditorInputProfile
import se.haya.skk.settings.ScreenKeyboardLayout
import se.haya.skk.input.HardwareKeyMapper
import se.haya.skk.input.KeyPressLedger
import se.haya.skk.input.QuoteNextKey
import se.haya.skk.input.HardwareKeyboardPresence
import se.haya.skk.input.TouchKeyboardCommand
import se.haya.skk.input.TouchKeyboardView
import se.haya.skk.core.InputMode
import se.haya.skk.core.BasicSkkAction
import se.haya.skk.dictionary.DictionaryRuntime
import se.haya.skk.dictionary.DictionaryManager
import se.haya.skk.dictionary.DictionaryManagerStatus
import se.haya.skk.dictionary.DictionaryManagerSubscription
import se.haya.skk.dictionary.DictionaryFreshness
import se.haya.skk.dictionary.PersonalWriteResult
import se.haya.skk.dictionary.PersonalWriteFailure
import se.haya.skk.core.RegistrationSaveOutcome
import se.haya.skk.core.RegistrationSaveFailure
import se.haya.skk.core.CandidateDeletionOutcome
import se.haya.skk.core.CandidateDeletionFailure
import se.haya.skk.core.CandidateView
import se.haya.skk.core.LabeledCandidate
import se.haya.skk.core.PredictionSearchFailure
import se.haya.skk.core.RegistrationView
import se.haya.skk.core.TouchCandidatePageMeasurement
import se.haya.skk.core.dictionary.SkkDictionaryCandidate
import se.haya.skk.dictionary.DictionaryInputWriteContext
import java.util.concurrent.Executors
import java.util.concurrent.Executor

class SkkInputMethodService : InputMethodService(), InputManager.InputDeviceListener {
    private class PhysicalHostView(context: Context) : View(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension(resolveSize(0, widthMeasureSpec), 0)
        }
    }

    private var generation = 0L
    private var keyDeliveryGeneration = 0L
    private var session: EditorSession? = null
    private var candidatePresentationEpoch = 0L
    private class CandidatePresentationBoundary(
        val session: EditorSession?,
        val view: se.haya.skk.core.BasicSkkView?,
        val generation: Long,
        val touch: Boolean,
        val targets: List<CandidateTapTarget>,
    ) {
        fun sameAs(other: CandidatePresentationBoundary): Boolean =
            session === other.session && view === other.view && generation == other.generation &&
                touch == other.touch && targets.size == other.targets.size &&
                targets.zip(other.targets).all { (first, second) ->
                    first.kind == second.kind && first.index == second.index &&
                        first.candidate === second.candidate && first.registrationDepth == second.registrationDepth
                }
    }
    private var candidatePresentationBoundary: CandidatePresentationBoundary? = null
    private class SessionWriteContext(var value: DictionaryInputWriteContext)
    private var sessionWriteContext: SessionWriteContext? = null
    private var dictionaryChangeNotice: String? = null
    private var appEmacsNotice: String? = null
    private var sessionCustomization: se.haya.skk.settings.CustomizationSettings? = null
    private val mapper = HardwareKeyMapper()
    private val presses = KeyPressLedger()
    private val quoteNext = QuoteNextKey()
    private class PhysicalKeyUpdate(
        val session: EditorSession,
        val generation: Long,
        val touch: Boolean,
        val refreshCheckpoint: () -> Unit,
    )
    private var pendingPhysicalKeyUpdate: PhysicalKeyUpdate? = null
    private val physicalKeyHandler = Handler(Looper.getMainLooper())
    private val completePhysicalKeyUpdate = Runnable(::finishPhysicalKeyUpdate)
    private var statusView: TextView? = null
    private var candidateStatusView: CandidateStatusView? = null
    private var touchKeyboardView: TouchKeyboardView? = null
    private var keyboardTouchWindowCallback: se.haya.skk.input.KeyboardTouchWindowCallback? = null
    private val tenKeyController = se.haya.skk.input.TenKeyController()
    private var sessionTouchSettings = TouchKeyboardSettings()
    private var sessionTouchOrientation: Int? = null
    private data class EditorIdentity(
        val packageName: String?, val fieldId: Int, val fieldName: String?,
        val inputType: Int, val imeOptions: Int, val bindingToken: IBinder?,
    )
    private var editorIdentity: EditorIdentity? = null
    private var lastDevice: Int? = null
    private var physicalHostAllowed = false
    private var physicalHostRequested = false
    private var changingPhysicalHost = false
    private var legacyPhysicalShowPending = false
    private var legacyPhysicalHidePending = false
    private var legacyPhysicalHideWhileUnshown = false
    private data class DeferredTouchShow(val connection: InputConnection, val editor: EditorInfo, val flags: Int)
    private var deferredTouchShow: DeferredTouchShow? = null
    private val legacyPhysicalVisibilityHandler = Handler(Looper.getMainLooper())
    private val completeLegacyPhysicalHide = Runnable(::finishLegacyPhysicalHide)
    private var inputHost: FrameLayout? = null
    private var touchCandidateOverlay: TouchCandidateOverlay? = null
    private var touchRegistrationModal: TouchRegistrationModal? = null
    private var touchRegistrationBackCallback: PhysicalBackCallback? = null
    private var touchRegistrationBackDown: Triple<Int, Long, RegistrationView>? = null
    private var inputWindowVisible = false
    private var physicalPopup: PhysicalInputPopup? = null
    private var physicalPopupHost: PhysicalPopupHostPort? = null
    private var physicalBackCallback: PhysicalBackCallback? = null
    private var physicalPopupHostFactory: (() -> PhysicalPopupHostPort) = {
        PhysicalPopupHost(this, ::renderPhysicalPopup)
    }
    private var physicalHostWindowToken: () -> IBinder? = { window?.window?.attributes?.token }
    private var cursorAnchor: CursorAnchorInfo? = null
    private var cursorMonitorGeneration: Long? = null
    private var cursorMonitorTouch = false
    private var renderedPresentation = CandidateStatusPresentation("")
    /** 描画した登録枠。遅れて届いたポップアップ操作を別の枠へ適用しないために使います。 */
    private var renderedRegistration: RegistrationView? = null
    private var renderedMode = ""
    private data class ConfigurationRestart(
        val identity: ConfigurationRestartIdentity,
        val session: EditorSession,
        val connection: InputConnection,
        val checkpoint: EditorSession.ConfigurationCheckpoint,
        var spanLoss: Boolean = false,
    )
    private var configurationRestart: ConfigurationRestart? = null
    private var changingConfiguration = false

    @android.annotation.TargetApi(33)
    private class PhysicalBackCallback(onBack: () -> Unit) {
        private val callback = OnBackInvokedCallback(onBack)
        private var dispatcher: OnBackInvokedDispatcher? = null

        fun register(next: OnBackInvokedDispatcher) {
            if (dispatcher === next) return
            unregister()
            next.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, callback)
            dispatcher = next
        }

        fun unregister() {
            dispatcher?.unregisterOnBackInvokedCallback(callback)
            dispatcher = null
        }
    }

    private lateinit var customization: CustomizationStore
    private lateinit var appEmacsSettings: AppEmacsEditingStore
    private lateinit var dictionaries: DictionaryManager
    private lateinit var clipboard: ClipboardManager
    private var dictionarySubscription: DictionaryManagerSubscription? = null
    private var inlineAnnotation: InlineCandidateAnnotationPopup? = null
    private data class AnnotationTarget(val generation: Long, val composition: String, val annotation: String)
    private var annotationTarget: AnnotationTarget? = null
    private var annotationConnection: InputConnection? = null
    private val annotationWorker = Executors.newSingleThreadExecutor()
    private val annotationMonitor = CursorAnchorMonitor(annotationWorker,
        Executor { Handler(Looper.getMainLooper()).post(it) })

    override fun getApplicationInfo(): ApplicationInfo {
        val info = super.getApplicationInfo()
        // Android 11 は窓の追加時にコンテキストのフラグから描画方式を選びます。
        // 親窓とポップアップの描画スレッドを初期化する間もキーに応答できるよう、CPU で描画します。
        return if (Build.VERSION.SDK_INT == Build.VERSION_CODES.R &&
            info.flags and ApplicationInfo.FLAG_HARDWARE_ACCELERATED != 0) {
            ApplicationInfo(info).apply { flags = flags and ApplicationInfo.FLAG_HARDWARE_ACCELERATED.inv() }
        } else info
    }

    override fun onCreate() {
        super.onCreate()
        // Android 8ではClipboardManagerの初期化に呼出し元のLooperが必要です。
        clipboard = getSystemService(ClipboardManager::class.java)
        dictionaries = DictionaryRuntime.get(this)
        customization = CustomizationRuntime.get(this)
        appEmacsSettings = AppEmacsEditingRuntime.get(this)
        dictionarySubscription = dictionaries.observe { onDictionaryStatusChanged() }
        getSystemService(InputManager::class.java).registerInputDeviceListener(this, Handler(Looper.getMainLooper()))
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        finishPhysicalKeyUpdate()
        deferredTouchShow = null
        touchCandidateOverlay?.dismiss()
        session?.clearTouchComposition()
        keyboardTouchWindowCallback?.reset()
        val pending = configurationRestart
        if (restarting && pending != null && pending.session === session &&
            pending.session.active && pending.identity.matches(attribute, currentInputBinding,
                window?.window?.attributes?.token, android.os.SystemClock.uptimeMillis())) {
            val connection = currentInputConnection
            if (connection === pending.connection || (connection != null &&
                    pending.session.rebindAfterConfiguration(pending.checkpoint, connection))) {
                if (connection !== pending.connection) configurationRestart = null
                super.onStartInput(attribute, restarting)
                pending.session.restoreTouchCompositionAfterConfiguration()
                clearInlineAnnotation()
                render()
                return
            }
        }
        configurationRestart = null
        val identity = attribute?.let {
            EditorIdentity(it.packageName, it.fieldId, it.fieldName, it.inputType, it.imeOptions,
                currentInputBinding?.connectionToken)
        }
        val sameEditor = restarting && identity != null && identity == editorIdentity && session != null
        val previousMode = session?.engine?.state?.mode?.takeIf { sameEditor }
        editorIdentity = identity
        val allowPhysicalHostForSession = physicalHostAllowedForStartedInput(restarting, physicalHostAllowed)
        physicalHostAllowed = false
        setPhysicalHostShown(false)
        if (physicalHostNeedsVisibilityRequest()) physicalPopup?.dismiss()
        clearInlineAnnotation()
        session?.close()
        session = null
        sessionWriteContext = null
        dictionaryChangeNotice = null
        advanceInputGeneration()
        mapper.reset()
        quoteNext.reset()
        lastDevice = null
        super.onStartInput(attribute, restarting)
        val connection = currentInputConnection
        val info = attribute
        if (connection == null || info == null) {
            clearStatusWindow()
            return
        }
        val requestedGeneration = generation
        if (customization.status is CustomizationStoreStatus.Loading) {
            // 設定の準備前には標準規則で処理せず、元のキーを入力先へ渡します。
            customization.loadAsync {
                if (generation == requestedGeneration) {
                    startEditorSession(connection, info, allowPhysicalHostForSession, sameEditor, previousMode)
                }
            }
        } else startEditorSession(connection, info, allowPhysicalHostForSession, sameEditor, previousMode)
    }

    private fun startEditorSession(
        connection: InputConnection,
        info: EditorInfo,
        allowPhysicalHost: Boolean,
        restarting: Boolean,
        previousMode: InputMode?,
    ) {
        val orientation = resources.configuration.orientation
        sessionTouchOrientation = orientation
        val profile = EditorInputProfile.from(info.inputType, info.imeOptions)
        if (!restarting || !profile.direct) {
            sessionTouchSettings = TouchKeyboardSettingsStore.read(this, orientation)
            if (profile.numeric) sessionTouchSettings = sessionTouchSettings.copy(layout = ScreenKeyboardLayout.TEN_KEY)
        }
        val writeContext = SessionWriteContext(dictionaries.captureInputWriteContext())
        sessionWriteContext = writeContext
        val global = customization.snapshot
        appEmacsNotice = null
        appEmacsSettings.migrateLegacy(global.internalEmacsEnabled)
        val custom = try {
            global.withEmacsEditingMode(appEmacsSettings.emacsEditingMode(info.packageName, global.emacsEditingMode))
        } catch (_: IllegalArgumentException) {
            appEmacsNotice = "編集キーが他の入力操作と重複するため、この入力欄ではEmacs編集を無効にしています。キー設定を確認してください。"
            global.withEmacsEditingMode(se.haya.skk.settings.EmacsEditingMode.DISABLED)
        }
        sessionCustomization = custom
        val protected = profile.protectedInput
        val learningAllowed = !protected && info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING == 0
        val completionConfig = se.haya.skk.core.CompletionConfig(
            dynamicEnabled = getSharedPreferences("settings", Context.MODE_PRIVATE)
                .getBoolean("dynamic_completion", false),
        )
        val basicPreferences = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val killedClipLabel = "削除したテキスト:${java.util.UUID.randomUUID()}"
        session = EditorSession(generation, connection, protected,
            learningAllowed,
            info.initialSelStart, info.initialSelEnd, dictionaries,
            registrationSaver = { request, complete ->
                dictionaries.savePersonalCandidate(request.readingKey,
                    SkkDictionaryCandidate(request.candidateText, okuriCondition = request.okuriCondition),
                    learningAllowed, writeContext.value,
                    explicitlyRegistered = true,
                    section = if (request.commonReading && request.okuriCondition == null)
                        se.haya.skk.core.dictionary.SkkDictionarySection.OKURI_NASI else null) { result ->
                    complete(when (result) {
                        PersonalWriteResult.Applied -> RegistrationSaveOutcome.Applied
                        PersonalWriteResult.SavedButNotApplied -> RegistrationSaveOutcome.SavedButNotApplied
                        is PersonalWriteResult.Failed -> RegistrationSaveOutcome.Failed(when (result.reason) {
                            PersonalWriteFailure.CAPACITY -> RegistrationSaveFailure.CAPACITY
                            PersonalWriteFailure.CONFLICT -> RegistrationSaveFailure.CONFLICT
                            PersonalWriteFailure.POLICY_REJECTED -> RegistrationSaveFailure.POLICY_REJECTED
                            PersonalWriteFailure.GENERAL -> RegistrationSaveFailure.GENERAL
                        })
                    })
                }
            }, onStateChanged = ::render,
            candidateLearner = { request, complete ->
                dictionaries.savePersonalCandidate(request.query.readingKey,
                    SkkDictionaryCandidate(request.candidate.text, request.candidate.annotation,
                        request.query.okuri ?: request.candidate.okuriCondition, request.candidate.annotationIsPersonal, request.candidate.dateExpression), learningAllowed,
                    writeContext.value, request.historyTarget, section = request.candidate.entrySection,
                    selection = request.candidate.selection) { result ->
                    complete(when (result) {
                        PersonalWriteResult.Applied -> RegistrationSaveOutcome.Applied
                        PersonalWriteResult.SavedButNotApplied -> RegistrationSaveOutcome.SavedButNotApplied
                        is PersonalWriteResult.Failed -> RegistrationSaveOutcome.Failed(when (result.reason) {
                            PersonalWriteFailure.CAPACITY -> RegistrationSaveFailure.CAPACITY
                            PersonalWriteFailure.CONFLICT -> RegistrationSaveFailure.CONFLICT
                            PersonalWriteFailure.POLICY_REJECTED -> RegistrationSaveFailure.POLICY_REJECTED
                            PersonalWriteFailure.GENERAL -> RegistrationSaveFailure.GENERAL
                        })
                    })
                }
            }, candidateDeleter = { request, complete ->
                dictionaries.deleteSelection(request.selection, learningAllowed, writeContext.value) { result ->
                    complete(when (result) {
                        PersonalWriteResult.Applied -> CandidateDeletionOutcome.Applied
                        PersonalWriteResult.SavedButNotApplied -> CandidateDeletionOutcome.SavedButNotApplied
                        is PersonalWriteResult.Failed -> CandidateDeletionOutcome.Failed(when (result.reason) {
                            PersonalWriteFailure.CAPACITY -> CandidateDeletionFailure.CAPACITY
                            PersonalWriteFailure.CONFLICT -> CandidateDeletionFailure.CONFLICT
                            PersonalWriteFailure.POLICY_REJECTED -> CandidateDeletionFailure.POLICY_REJECTED
                            PersonalWriteFailure.GENERAL -> CandidateDeletionFailure.GENERAL
                        })
                    })
                }
            }, completionConfig = completionConfig, romanRuleSet = custom.romanRuleSet,
            initialMode = previousMode?.takeIf { profile.direct }
                ?: if (profile.direct) InputMode.DIRECT else InputMode.HIRAGANA,
            screenPredictionEnabled = true,
            predictionQwerty = { sessionTouchSettings.layout == ScreenKeyboardLayout.QWERTY },
            touchPredictionOptions = PredictionSettingsStore.read(this, physical = false),
            physicalPredictionOptions = PredictionSettingsStore.read(this, physical = true),
            predictionHistoryRecorder = { entry, previousWord, suffix, opening ->
                dictionaries.recordPredictionHistory(entry.reading, entry.surface, previousWord,
                    entry.katakana, learningAllowed, writeContext.value, suffix = suffix, opening = opening) { }
            },
            emacsEnabled = custom.emacsEnabled,
            internalEmacsEnabled = custom.internalEmacsEnabled,
            touchEditorAction = info.imeOptions and EditorInfo.IME_MASK_ACTION,
            touchEditorNoEnterAction = info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0,
            touchEditorMultiline = info.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0,
            confirmOnlyEnter = basicPreferences.getBoolean("confirm_only_enter", false),
            copyKilledText = { text ->
                runCatching {
                    clipboard.setPrimaryClip(ClipData.newPlainText(killedClipLabel, text))
                }.isSuccess
            },
            ownsKilledText = { text ->
                runCatching {
                    val clip = clipboard.primaryClip
                    clip?.description?.label == killedClipLabel && clip.itemCount == 1 &&
                        clip.getItemAt(0).text?.toString() == text
                }.getOrDefault(false)
            },
            punctuationConfig = custom.punctuation, candidateDisplayConfig = custom.candidateDisplay,
            candidatePageCapacityProvider = { candidates, start ->
                val viewport = window?.window?.decorView?.let(PhysicalInputPopup::viewport)
                val width = viewport?.width() ?: resources.displayMetrics.widthPixels
                val presenter = candidateStatusView
                val entries = object : AbstractList<Pair<String, String?>>() {
                    override val size: Int get() = candidates.size
                    override fun get(index: Int): Pair<String, String?> =
                        candidates[index].let { it.text to it.annotation }
                }
                presenter?.physicalPageCapacity(entries, start, custom.candidateDisplay.labels.length,
                    availableWidthPx = width,
                    availableHeightPx = viewport?.height() ?: resources.displayMetrics.heightPixels,
                    reservedHeaderHeightPx = presenter.physicalHeaderHeight(renderedPresentation, width),
                ) ?: 1
            },
            touchCandidatePageCapacityProvider = { candidates, start, registering, pageControls ->
                val texts = object : AbstractList<String>() {
                    override val size: Int get() = candidates.size
                    override fun get(index: Int): String = candidates[index].text
                }
                candidateStatusView?.measureTouchPage(texts, start, pageControls, adaptiveRows = !registering)
                    ?: TouchCandidatePageMeasurement(1, false)
            },
            physicalPredictionPageCapacityProvider = { candidates, start ->
                if (shouldShowTouchCharacters()) candidateStatusView
                    ?.measureTouchPage(candidates.map { it.text }, start)
                    ?.let { it.count + if (it.canFitMore) 1 else 0 } else null
            },
            candidatePageSizeProvider = {
                custom.candidateDisplay.pageSize(
                    candidateStatusView?.availableContentWidthDp()
                        ?: resources.configuration.screenWidthDp.toFloat(),
                    resources.configuration.fontScale,
                ).coerceAtMost(candidateStatusView?.visibleMenuCapacity(physical = true) ?: 1)
            })
        physicalHostAllowed = allowPhysicalHost && info.inputType != InputType.TYPE_NULL
        tenKeyController.startEditorSession(info.inputType, restarting, info.imeOptions)
        touchKeyboardView?.resetForEditorSession()
        touchKeyboardView?.configure(sessionTouchSettings, orientation)
        updateTouchKeyboardVisibility()
        render()
    }

    override fun onFinishInput() {
        if (!changingConfiguration) editorIdentity = null
        finishPhysicalKeyUpdate()
        deferredTouchShow = null
        keyboardTouchWindowCallback?.reset()
        touchKeyboardView?.cancelInteractions()
        configurationRestart = null
        session?.close()
        session = null
        advanceInputGeneration()
        mapper.reset()
        quoteNext.reset()
        clearStatusWindow()
        super.onFinishInput()
    }

    override fun onUnbindInput() {
        if (!changingConfiguration) editorIdentity = null
        finishPhysicalKeyUpdate()
        deferredTouchShow = null
        keyboardTouchWindowCallback?.reset()
        touchKeyboardView?.cancelInteractions()
        configurationRestart = null
        session?.close()
        session = null
        advanceInputGeneration()
        mapper.reset()
        quoteNext.reset()
        clearStatusWindow()
        super.onUnbindInput()
    }

    override fun onEvaluateInputViewShown(): Boolean {
        super.onEvaluateInputViewShown()
        return shouldShowTouchCharacters() && !(physicalHostNeedsVisibilityRequest() &&
            (physicalHostRequested || legacyPhysicalShowPending || legacyPhysicalHidePending))
    }
    override fun onEvaluateFullscreenMode() = false

    override fun onShowInputRequested(flags: Int, configChange: Boolean): Boolean {
        val touch = shouldShowTouchCharacters()
        if (legacyPhysicalShowPending && !configChange) {
            if (touch && physicalHostRequested && !inputWindowVisible) setPhysicalHostShown(false)
            legacyPhysicalShowPending = false
            return physicalHostRequested && !touch
        }
        if (!physicalHostNeedsVisibilityRequest()) return touch
        if (!touch) return physicalHostRequested
        val physicalHostShown = physicalHostRequested && inputWindowVisible
        if ((legacyPhysicalHidePending || physicalHostShown) && !configChange && currentInputStarted) {
            // 物理候補の窓を閉じてから、同じ入力欄で受けた文字キーの表示要求を再送します。
            val connection = currentInputConnection
            val editor = currentInputEditorInfo
            if (connection != null && editor != null) {
                deferredTouchShow = DeferredTouchShow(connection, editor, flags)
                if (physicalHostShown) setPhysicalHostShown(false)
            }
        }
        return !legacyPhysicalHidePending && !physicalHostRequested
    }

    override fun onWindowHidden() {
        val isPhysicalHostHide = legacyPhysicalHidePending
        legacyPhysicalShowPending = false
        legacyPhysicalHideWhileUnshown = false
        touchCandidateOverlay?.dismiss()
        if (!changingConfiguration && !isPhysicalHostHide) session?.clearTouchComposition()
        dismissTouchRegistrationModal()
        inputWindowVisible = false
        keyboardTouchWindowCallback?.reset()
        touchKeyboardView?.cancelInteractions()
        candidateStatusView?.closeDetail()
        if (!changingConfiguration && !isPhysicalHostHide) configurationRestart = null
        if (!changingConfiguration && !changingPhysicalHost && !isPhysicalHostHide) {
            physicalHostAllowed = false
            physicalHostRequested = false
        }
        if (!isPhysicalHostHide) physicalPopup?.dismiss()
        unregisterPhysicalBackCallback()
        physicalPopupHost?.dismiss()
        clearInlineAnnotation()
        super.onWindowHidden()
        if (isPhysicalHostHide) {
            val decor = window?.window?.decorView
            if (decor?.isAttachedToWindow == true && decor.visibility == View.VISIBLE) {
                // 入力先から完了通知が来ないときも、次の候補を表示できるよう待機に上限を設けます。
                legacyPhysicalVisibilityHandler.postDelayed(completeLegacyPhysicalHide, LEGACY_PHYSICAL_HIDE_TIMEOUT_MS)
            } else completeLegacyPhysicalHide.run()
        }
    }

    override fun hideWindow() {
        super.hideWindow()
        // Android 11〜12L は未表示の窓でもここを呼びますが、onWindowHidden は呼びません。
        if (legacyPhysicalHideWhileUnshown && !changingConfiguration) finishLegacyPhysicalHide()
    }

    override fun requestHideSelf(flags: Int) {
        if (physicalHostNeedsVisibilityRequest() && flags == 0 && legacyPhysicalHidePending && !physicalHostRequested) {
            // Android 11〜12L は入力先で非表示が完了すると、このメソッドをもう一度呼びます。
            // 発行済みの非表示要求と重ねず、完了後の候補だけを再表示します。
            if (!inputWindowVisible && !legacyPhysicalHideWhileUnshown) {
                legacyPhysicalVisibilityHandler.post(completeLegacyPhysicalHide)
            }
            return
        }
        super.requestHideSelf(flags)
    }

    private fun finishLegacyPhysicalHide() {
        if (Build.VERSION.SDK_INT < 30 || Build.VERSION.SDK_INT > 32) return
        legacyPhysicalVisibilityHandler.removeCallbacks(completeLegacyPhysicalHide)
        if (!legacyPhysicalHidePending) return
        legacyPhysicalHidePending = false
        if (legacyPhysicalHideWhileUnshown) {
            legacyPhysicalHideWhileUnshown = false
            legacyPhysicalShowPending = false
        }
        val deferred = deferredTouchShow
        deferredTouchShow = null
        if (deferred != null && currentInputStarted && deferred.connection === currentInputConnection &&
            deferred.editor === currentInputEditorInfo && shouldShowTouchCharacters()) {
            // コールバックのフラグは InputMethod の定義なので、要求側の定義へ戻します。
            val flags = when {
                deferred.flags and InputMethod.SHOW_FORCED != 0 -> InputMethodManager.SHOW_FORCED
                deferred.flags and InputMethod.SHOW_EXPLICIT != 0 -> 0
                else -> InputMethodManager.SHOW_IMPLICIT
            }
            requestShowSelf(flags)
        } else if (!changingConfiguration) updatePhysicalHostVisibility()
    }

    override fun onWindowShown() {
        inputWindowVisible = true
        super.onWindowShown()
        updateStatus()
        installKeyboardTouchWindowCallback()
        // 構成変更中に IME のトークンがまだなければ、ホストの追加は失敗します。
        // 窓が表示された時点で再試行し、登録表示だけが失われる状態を避けます。
        if (Build.VERSION.SDK_INT >= 33 && physicalHostAllowed && !physicalHostRequested) {
            updatePhysicalHostVisibility()
        }
        updateInlineAnnotation()
        renderPhysicalPopup()
        if (physicalHostNeedsVisibilityRequest() && physicalHostRequested) {
            // onWindowShown は Android 11 では親窓の show より前に呼ばれます。
            window?.window?.decorView?.post(::renderPhysicalPopup)
        }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        // 入力欄だけ切り替わる場合は、IME 窓の表示通知が再び来るとは限りません。
        if (isInputViewShown) {
            inputWindowVisible = true
            renderTouchCandidates()
            renderTouchRegistrationModal()
            updateInlineAnnotation()
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        touchCandidateOverlay?.dismiss()
        if (!changingConfiguration) session?.clearTouchComposition()
        dismissTouchRegistrationModal()
        inputWindowVisible = false
        keyboardTouchWindowCallback?.reset()
        touchKeyboardView?.cancelInteractions()
        candidateStatusView?.closeDetail()
        clearInlineAnnotation()
        // 物理候補の親窓を閉じるだけなら、同じ入力欄で続く読みや候補を確定しません。
        if (!legacyPhysicalHidePending || finishingInput) super.onFinishInputView(finishingInput)
    }

    override fun onUpdateCursorAnchorInfo(cursorAnchorInfo: CursorAnchorInfo?) {
        finishPhysicalKeyUpdate()
        super.onUpdateCursorAnchorInfo(cursorAnchorInfo)
        val touch = shouldShowTouchCharacters()
        val current = session
        cursorAnchor = cursorAnchorInfo.takeIf {
            current?.active == true && cursorMonitorGeneration == current.generation &&
                cursorMonitorTouch == touch && annotationConnection != null &&
                annotationConnection === currentInputConnection &&
                (!touch || current.expectedCursorComposition != null) &&
                CursorAnchorAcceptance.matches(it, current.expectedCursorSelection, current.expectedCursorComposition)
        }
        if (!touch) {
            renderPhysicalPopup()
            return
        }
        renderTouchCandidates()
        val target = annotationTarget ?: return
        if (cursorAnchorInfo == null || target != currentAnnotationTarget()) {
            inlineAnnotation?.dismiss()
            return
        }
        val parent = window?.window?.decorView ?: return
        val popup = inlineAnnotation ?: InlineCandidateAnnotationPopup(this).also { inlineAnnotation = it }
        popup.show(parent, candidateStatusView, cursorAnchorInfo, target.composition, target.annotation)
    }

    override fun onCreateInputView(): View {
        touchCandidateOverlay?.dismiss()
        dismissTouchRegistrationModal()
        keyboardTouchWindowCallback?.reset()
        touchKeyboardView?.cancelInteractions()
        installKeyboardTouchWindowCallback()
        val orientation = sessionTouchOrientation ?: resources.configuration.orientation.also {
            sessionTouchOrientation = it
            sessionTouchSettings = TouchKeyboardSettingsStore.read(this, it)
        }
        val keys = TouchKeyboardView(this, tenKeyController, ::onTouchCommand).also { keyboard ->
            keyboard.onLayoutChanged = { layout ->
                if (touchKeyboardView === keyboard) {
                    sessionTouchSettings = sessionTouchSettings.copy(layout = layout)
                    session?.refreshPredictionLayout()
                }
            }
            keyboard.onGeometryChanged = { updated ->
                if (touchKeyboardView === keyboard) sessionTouchSettings = updated
            }
            keyboard.configure(sessionTouchSettings, orientation)
            touchKeyboardView = keyboard
            touchCandidateOverlay = TouchCandidateOverlay(this, keyboard.candidateStatusView) { height ->
                // 下端揃えの文字面を動かさず、実測した候補行の分だけ入力欄を押し上げます。
                inputHost?.setPadding(0, height, 0, 0)
            }
            candidateStatusView = keyboard.candidateStatusView
            statusView = keyboard.candidateStatusView.statusTextView
            keyboard.candidateStatusView.setOnCandidateTapListener(::onCandidateTapped)
            keyboard.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (touchKeyboardView === keyboard) {
                    renderTouchCandidates()
                    renderTouchRegistrationModal()
                }
            }
            keyboard.candidateStatusView.setOnPageListeners(
                { configurationRestart = null; session?.handleTouch(BasicSkkAction.PreviousCandidatePage); render() },
                { configurationRestart = null; session?.handleTouch(BasicSkkAction.NextCandidatePage); render() },
                { configurationRestart = null; session?.cancelTouchRegistration(); render() })
        }
        return FrameLayout(this).apply {
            inputHost = this
            setBackgroundColor(se.haya.skk.input.KeyboardColors.resolve(this@SkkInputMethodService).panelBackground)
            addView(keys, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                renderPhysicalPopup()
                renderTouchCandidates()
                renderTouchRegistrationModal()
            }
            updateTouchKeyboardVisibility()
            updateStatus()
        }
    }

    private fun installKeyboardTouchWindowCallback() {
        val target = window?.window ?: return
        if (keyboardTouchWindowCallback?.isInstalledOn(target) == true) return
        keyboardTouchWindowCallback?.dispose()
        keyboardTouchWindowCallback = se.haya.skk.input.KeyboardTouchWindowCallback.install(target) { x, y ->
            touchKeyboardView?.isCharacterAreaHit(x, y) == true
        }
    }

    override fun setInputView(view: View) {
        super.setInputView(view)
        // IME側の入力フレームが以前の高さを保っても、文字面の下端を窓の下端へ揃えます。
        (view.layoutParams as? FrameLayout.LayoutParams)?.let { params ->
            params.gravity = Gravity.BOTTOM
            view.layoutParams = params
        }
    }

    override fun onCreateCandidatesView(): View {
        ensureCandidatePresenter()
        // 物理ポップアップのトークンだけを保持し、入力先の下部を予約しません。
        return PhysicalHostView(this).apply {
            isFocusable = false
            isClickable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            minimumHeight = 0
        }
    }

    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
        outInsets.touchableRegion.setEmpty()
        val host = inputHost
        if (!shouldShowTouchCharacters()) {
            val height = window?.window?.decorView?.height ?: 0
            outInsets.contentTopInsets = height
            outInsets.visibleTopInsets = height
        } else if (host != null && host.isShown && host.height > 0) {
            val location = IntArray(2).also(host::getLocationInWindow)
            val top = location[1].coerceAtLeast(0)
            outInsets.contentTopInsets = top
            outInsets.visibleTopInsets = top
            // 候補行のタップは子窓が受け取り、親窓は文字面側だけを引き受けます。
            val keysTop = (location[1] + host.paddingTop).coerceAtLeast(0)
            outInsets.touchableRegion.set(location[0], keysTop, location[0] + host.width, location[1] + host.height)
        } else {
            outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_VISIBLE
        }
    }

    private fun renderTouchCandidates() {
        val overlay = touchCandidateOverlay ?: return
        val keyboard = touchKeyboardView
        val parent = keyboard?.rootView
        val current = session
        if (!inputWindowVisible || !shouldShowTouchCharacters() || current?.active != true ||
            current.protectedInput || keyboard == null ||
            !keyboard.isShown || parent?.windowToken == null) {
            overlay.dismiss()
            return
        }
        val area = overlay.available(parent, keyboard.candidateAnchor)
        if (area.width() > 0 && keyboard.candidateStatusView.setTouchViewportWidth(area.width()) &&
            current.repaginateTouchMenu()) {
            updateStatus()
            return
        }
        val validAnchor = cursorAnchor.takeIf {
            cursorMonitorTouch && annotationConnection != null &&
                annotationConnection === currentInputConnection &&
                current.expectedCursorComposition != null &&
                CursorAnchorAcceptance.matches(it, current.expectedCursorSelection, current.expectedCursorComposition)
        }
        if (renderedRegistration == null) {
            overlay.show(parent, area, renderedPresentation, current.touchComposition, validAnchor,
                predictionPending = !current.failed && current.view.prediction?.failure == PredictionSearchFailure.PENDING)
        } else overlay.dismiss()
    }

    private fun renderPhysicalPopup() {
        if (!physicalHostRequested || shouldShowTouchCharacters() || session?.active != true ||
            session?.protectedInput == true) {
            if (physicalHostRequested || !physicalHostNeedsVisibilityRequest()) physicalPopup?.dismiss()
            return
        }
        val parent = if (Build.VERSION.SDK_INT >= 33) physicalPopupHost?.view
            else window?.window?.decorView
        if (parent == null) return
        if (!parent.isShown || parent.windowToken == null) return
        val popup = physicalPopup ?: PhysicalInputPopup(this, onModeHidden = {
            if (physicalHostNeedsVisibilityRequest()) updatePhysicalHostVisibility()
        }, onCandidate = ::onCandidateTapped).also { physicalPopup = it }
        bindRegistrationCallbacks(popup.content, renderedRegistration)
        val current = session ?: return
        val validAnchor = cursorAnchor.takeIf {
            CursorAnchorAcceptance.matches(it, current.expectedCursorSelection, current.expectedCursorComposition)
        }
        popup.show(parent, renderedPresentation, renderedMode, validAnchor, hasPhysicalPopupContent())
    }

    private fun hasPhysicalPopupContent(): Boolean = renderedPresentation.menuItems.isNotEmpty() ||
        renderedPresentation.expandedStatus || renderedPresentation.text.isNotEmpty()

    private fun renderTouchRegistrationModal() {
        val current = session
        val keyboard = touchKeyboardView
        val parent = keyboard?.rootView
        if (!inputWindowVisible || !shouldShowTouchCharacters() || current?.active != true ||
            current.failed || current.protectedInput || renderedRegistration == null || keyboard == null ||
            parent == null || !keyboard.isShown || keyboard.height <= 0 || parent.windowToken == null) {
            dismissTouchRegistrationModal()
            return
        }
        val modal = touchRegistrationModal ?: TouchRegistrationModal(this, ::onCandidateTapped).also {
            touchRegistrationModal = it
            it.content.setOnPageListeners(
                { configurationRestart = null; session?.handleTouch(BasicSkkAction.PreviousCandidatePage); render() },
                { configurationRestart = null; session?.handleTouch(BasicSkkAction.NextCandidatePage); render() },
                { cancelTouchRegistrationModal(renderedRegistration) })
        }
        bindRegistrationCallbacks(modal.content, renderedRegistration)
        // 調整面を開いたまま登録しても、調整の操作欄は登録窓の外に残します。
        modal.show(parent, keyboard.candidateAnchor, renderedPresentation, renderedMode)
        if (Build.VERSION.SDK_INT >= 33 && modal.isShowing) {
            val callback = touchRegistrationBackCallback ?: PhysicalBackCallback {
                cancelTouchRegistrationModal(renderedRegistration)
            }.also { touchRegistrationBackCallback = it }
            parent.findOnBackInvokedDispatcher()?.let(callback::register)
        }
    }

    private fun dismissTouchRegistrationModal() {
        touchRegistrationModal?.dismiss()
        if (Build.VERSION.SDK_INT >= 33) touchRegistrationBackCallback?.unregister()
    }

    private fun cancelTouchRegistrationModal(expected: RegistrationView?) {
        val current = session ?: return
        if (touchRegistrationModal?.isShowing != true || !current.active || current.failed ||
            current.protectedInput || expected == null || current.view.registration !== expected || expected.saving) return
        configurationRestart = null
        current.cancelRegistration(expected)
        render()
    }

    private fun postPhysicalKeyUpdate(current: EditorSession, refreshCheckpoint: () -> Unit): Boolean {
        val touch = shouldShowTouchCharacters()
        // 表示切替は本文も更新し得るため、その場合は応答前に通常どおり描画します。
        if (session !== current || !canRenderAfterPhysicalKey(current, touch)) return false
        pendingPhysicalKeyUpdate = PhysicalKeyUpdate(current, generation, touch, refreshCheckpoint)
        if (physicalKeyHandler.postAtFrontOfQueue(completePhysicalKeyUpdate)) return true
        pendingPhysicalKeyUpdate = null
        return false
    }

    private fun finishPhysicalKeyUpdate() {
        val pending = pendingPhysicalKeyUpdate ?: return
        pendingPhysicalKeyUpdate = null
        physicalKeyHandler.removeCallbacks(completePhysicalKeyUpdate)
        val current = pending.session
        if (session !== current || generation != pending.generation || !current.active || current.failed) return
        pending.refreshCheckpoint()
        if (canRenderAfterPhysicalKey(current, pending.touch)) render(pending.touch)
    }

    private fun canRenderAfterPhysicalKey(current: EditorSession, touch: Boolean): Boolean =
        current.usesTouchCandidatePresentation(touch) &&
            // Android 10 以前は候補窓を閉じる処理が合成を同期的に終了する場合があります。
            (Build.VERSION.SDK_INT >= 30 || !physicalHostRequested || physicalHostVisibility())

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // Android が同じ配送中に続くキーを呼び出した場合も、直前の応答後に更新を済ませます。
        finishPhysicalKeyUpdate()
        val repeatable = keyCode != KeyEvent.KEYCODE_ENTER && keyCode != KeyEvent.KEYCODE_NUMPAD_ENTER &&
            keyCode != KeyEvent.KEYCODE_ESCAPE
        // 入力先は Android の応答期限を過ぎたキーを自分で処理できます。
        // 送信時刻は取得できないため、イベント時刻からの経過を応答期限の目安にします。
        if (keyCode != KeyEvent.KEYCODE_BACK && event.eventTime > 0 &&
            SystemClock.uptimeMillis() - event.eventTime >= IME_EVENT_TIMEOUT_MS) {
            val handled = presses.down(event.deviceId, keyCode, event.downTime, generation,
                event.repeatCount, repeatable, expired = true, deliveryGeneration = keyDeliveryGeneration,
                hasComposition = session?.hasComposition == true) {
                quoteNext.consumeDown(event)
                false
            }
            if (!handled && !KeyEvent.isModifierKey(keyCode) && !quoteNext.quotedDown(event)) {
                session?.noteExpiredPhysicalKey()
            }
            return handled
        }
        configurationRestart = null
        if (keyCode == KeyEvent.KEYCODE_BACK && touchRegistrationModal?.isShowing == true) {
            if (event.repeatCount == 0) renderedRegistration?.let {
                touchRegistrationBackDown = Triple(event.deviceId, event.downTime, it)
            }
            event.startTracking()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_BACK && physicalHostRequested &&
            !shouldShowTouchCharacters()) {
            // 予測型の戻るでも DOWN は IME へ届きます。UP より前に窓を閉じると、
            // 転送コールバックが解除され、入力先の終了処理へ切り替わります。
            event.startTracking()
            return true
        }
        val currentSession = session
        var refreshCheckpoint: (() -> Unit)? = null
        val afterAcknowledgment: ((() -> Unit) -> Unit)? = if (event.action == KeyEvent.ACTION_DOWN &&
            event.isFromSource(InputDevice.SOURCE_KEYBOARD) &&
            event.flags and (KeyEvent.FLAG_FROM_SYSTEM or KeyEvent.FLAG_SOFT_KEYBOARD) == KeyEvent.FLAG_FROM_SYSTEM) {
            { refreshCheckpoint = it }
        } else null
        if (keyCode != KeyEvent.KEYCODE_BACK && shouldRestorePhysicalHostForKey(shouldShowTouchCharacters(),
                currentSession?.active == true, currentSession?.protectedInput == true)) {
            // 戻る操作で閉じた物理表示は、次の実入力でだけ再開します。
            physicalHostAllowed = true
        }
        val handled = presses.down(event.deviceId, keyCode, event.downTime, generation,
            event.repeatCount, repeatable, deliveryGeneration = keyDeliveryGeneration,
            hasComposition = currentSession?.hasComposition == true) {
            if (keyCode == KeyEvent.KEYCODE_BACK && candidateStatusView?.annotationPopup?.isShowing == true) {
                candidateStatusView?.closeDetail()
                return@down true
            }
            if (quoteNext.consumeDown(event)) {
                session?.breakKillChain()
                return@down false
            }
            if (isImeSwitchGesture(event)) {
                session?.breakKillChain()
                showImePicker()
                return@down true
            }
            val current = session
            if (current == null || current.failed) {
                quoteNext.reset()
                false
            }
            else {
                if (current.protectedInput) return@down false
                if (candidateStatusView?.handleDetailPaging(event) == true) {
                    current.breakKillChain()
                    return@down true
                }
                if (!KeyEvent.isModifierKey(keyCode)) candidateStatusView?.closeDetail()
                if (lastDevice != null && lastDevice != event.deviceId) {
                    if (!current.finishCompositionAfterExpiredPhysicalKey(invalidateQueuedInput = true)) {
                        current.preserveText()
                    }
                    mapper.reset()
                    if (current.failed) return@down false
                }
                lastDevice = event.deviceId
                handleConfiguredKey(current, event, afterAcknowledgment = afterAcknowledgment)
            }
        }
        val refresh = refreshCheckpoint
        if (refresh == null || !handled || quoteNext.quotedDown(event) || currentSession == null ||
            !postPhysicalKeyUpdate(currentSession, refresh)) {
            refresh?.invoke()
            render()
        }
        if (quoteNext.quotedDown(event)) return false
        return handled || super.onKeyDown(keyCode, event)
    }

    private fun handleConfiguredKey(
        current: EditorSession,
        event: KeyEvent,
        replay: Boolean = false,
        afterAcknowledgment: ((() -> Unit) -> Unit)? = null,
    ): Boolean {
        if (current.finishCompositionAfterExpiredPhysicalKey()) {
            mapper.reset()
            if (current.failed) return false
        }
        val keyCode = event.keyCode
        val config = checkNotNull(sessionCustomization)
        if (current.dictionaryReadPending) {
            if (event.keyCode == KeyEvent.KEYCODE_ESCAPE && !event.isCtrlPressed && !event.isAltPressed) {
                current.handle(BasicSkkAction.Cancel)
                return true
            }
            val preview = mapper.previewConfigured(event, current.engine.state, current.view,
                config.keyBindings, config.emacsEnabled, config.romanRuleSet, config.internalEmacsEnabled)
            val stateDependentPass = preview == HardwareKeyMapper.Decoded.Pass &&
                !KeyEvent.isModifierKey(keyCode) && !event.isMetaPressed && !event.isCtrlPressed &&
                !event.isAltPressed && keyCode != KeyEvent.KEYCODE_BACK &&
                (event.unicodeChar != 0 || keyCode in setOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
                    KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                    KeyEvent.KEYCODE_MOVE_HOME, KeyEvent.KEYCODE_MOVE_END, KeyEvent.KEYCODE_FORWARD_DEL))
            if ((preview != HardwareKeyMapper.Decoded.Pass || stateDependentPass) &&
                preview != HardwareKeyMapper.Decoded.QuoteNext &&
                (preview as? HardwareKeyMapper.Decoded.Action)?.action != BasicSkkAction.Cancel) {
                return current.deferKey((preview as? HardwareKeyMapper.Decoded.Action)?.action) {
                    if (handleConfiguredKey(current, event, replay = true)) true else current.replayUnhandledKey(event)
                }
            }
        }
        return when (val decoded = mapper.decodeConfigured(event, current.engine.state, current.view,
            config.keyBindings, config.emacsEnabled, config.romanRuleSet, config.internalEmacsEnabled)) {
            HardwareKeyMapper.Decoded.QuoteNext -> {
                if (event.repeatCount == 0) {
                    current.preserveText()
                    quoteNext.begin(event)
                }
                true
            }
            HardwareKeyMapper.Decoded.Pass -> {
                if (!KeyEvent.isModifierKey(keyCode)) {
                    if (!replay) current.preserveText()
                    mapper.reset()
                }
                false
            }
            HardwareKeyMapper.Decoded.Wait -> {
                current.breakKillChain()
                true
            }
            is HardwareKeyMapper.Decoded.Action -> {
                val repeatableEdit = (decoded.action as? BasicSkkAction.Edit)?.command in setOf(
                    se.haya.skk.core.editing.EditCommand.HOME,
                    se.haya.skk.core.editing.EditCommand.END,
                    se.haya.skk.core.editing.EditCommand.LEFT,
                    se.haya.skk.core.editing.EditCommand.RIGHT,
                    se.haya.skk.core.editing.EditCommand.UP,
                    se.haya.skk.core.editing.EditCommand.DOWN,
                    se.haya.skk.core.editing.EditCommand.WORD_BACKWARD,
                    se.haya.skk.core.editing.EditCommand.WORD_FORWARD,
                    se.haya.skk.core.editing.EditCommand.PAGE_DOWN,
                    se.haya.skk.core.editing.EditCommand.PAGE_UP,
                    se.haya.skk.core.editing.EditCommand.BACKSPACE,
                    se.haya.skk.core.editing.EditCommand.DELETE,
                    se.haya.skk.core.editing.EditCommand.KILL_LINE,
                )
                val repeatableAction = repeatableEdit || decoded.action is BasicSkkAction.Text ||
                    decoded.action in setOf(BasicSkkAction.Backspace, BasicSkkAction.Delete,
                        BasicSkkAction.Left, BasicSkkAction.Right, BasicSkkAction.Home, BasicSkkAction.End,
                        BasicSkkAction.ConvertNext, BasicSkkAction.PreviousCandidate,
                        BasicSkkAction.CompleteForward, BasicSkkAction.CompleteBackward)
                if (event.repeatCount > 0 && !repeatableAction) true
                else if (decoded.action == BasicSkkAction.Enter &&
                    keyCode in setOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                    current.handleHardwareEnter()
                } else if (afterAcknowledgment != null) {
                    current.handlePhysicalKey(decoded.action, afterAcknowledgment)
                } else current.handle(decoded.action)
            }
        }
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        finishPhysicalKeyUpdate()
        val modalBack = touchRegistrationBackDown
        if (keyCode == KeyEvent.KEYCODE_BACK && modalBack != null &&
            modalBack.first == event.deviceId && modalBack.second == event.downTime) {
            touchRegistrationBackDown = null
            if (!event.isCanceled) cancelTouchRegistrationModal(modalBack.third)
            return true
        }

        if (keyCode == KeyEvent.KEYCODE_BACK && event.isTracking && physicalHostRequested &&
            !shouldShowTouchCharacters()) {
            if (!event.isCanceled) handlePhysicalHostBack()
            return true
        }
        val handled = presses.up(event.deviceId, keyCode, event.downTime, keyDeliveryGeneration)
        if (quoteNext.quotedUp(event)) return false
        return handled || super.onKeyUp(keyCode, event)
    }

    override fun onUpdateSelection(oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
                                   candidatesStart: Int, candidatesEnd: Int) {
        finishPhysicalKeyUpdate()
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        val pending = configurationRestart
        if (pending != null && pending.session === session && pending.identity.matches(
                currentInputEditorInfo, currentInputBinding, window?.window?.attributes?.token,
                android.os.SystemClock.uptimeMillis()) && pending.session.matchesConfigurationSpanLoss(
                pending.checkpoint, newSelStart, newSelEnd, candidatesStart, candidatesEnd)) {
            pending.spanLoss = true
            return
        }
        configurationRestart = null
        if (session?.onSelection(newSelStart, newSelEnd, candidatesStart, candidatesEnd,
                oldStart = oldSelStart, oldEnd = oldSelEnd) == true) {
            mapper.reset()
            quoteNext.reset()
            // 選択変更で長押しの再処理を止めても、同じ入力先への配送は保持します。
            generation++
        }
        render()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        finishPhysicalKeyUpdate()
        touchCandidateOverlay?.dismiss()
        clearInlineAnnotation()
        touchKeyboardView?.cancelInteractions()
        if (sessionTouchOrientation != newConfig.orientation) {
            val currentSettings = sessionTouchSettings
            val profile = TouchKeyboardSettingsStore.read(this, newConfig.orientation)
            // 調整値だけを切り替え、入力セッションで選択済みの配列と操作設定を保持します。
            sessionTouchSettings = if (sessionTouchOrientation == null) profile else profile.copy(
                layout = currentSettings.layout,
                operation = currentSettings.operation,
                holdMillis = currentSettings.holdMillis,
                vibrateOnBoundary = currentSettings.vibrateOnBoundary,
            )
            sessionTouchOrientation = newConfig.orientation
        }
        advanceInputGeneration()
        mapper.reset()
        quoteNext.reset()
        val current = session
        val checkpoint = current?.configurationCheckpoint()
        val connection = currentInputConnection
        val identity = ConfigurationRestartIdentity.capture(currentInputEditorInfo, currentInputBinding,
            window?.window?.attributes?.token, android.os.SystemClock.uptimeMillis())
        val pending = if (current != null && checkpoint != null && connection != null && identity != null)
            ConfigurationRestart(identity, current, connection, checkpoint) else null
        configurationRestart = pending
        if (pending != null) Handler(Looper.getMainLooper()).postDelayed({
            if (configurationRestart === pending) {
                configurationRestart = null
                // 再接続が来なければ、保留した構成消失を通常の外部編集として扱います。
                if (pending.spanLoss && session === pending.session) {
                    pending.session.onSelection(pending.checkpoint.selectionStart,
                        pending.checkpoint.selectionEnd, -1, -1)
                    render()
                }
            }
        }, ConfigurationRestartIdentity.MAX_AGE_MS)
        val restorePhysicalHost = physicalHostRequested
        if (Build.VERSION.SDK_INT >= 33) {
            physicalPopup?.dismiss()
            unregisterPhysicalBackCallback()
            physicalPopupHost?.dismiss()
        }
        changingConfiguration = true
        try {
            super.onConfigurationChanged(newConfig)
        } finally {
            // framework のビュー再生成で候補領域の可視状態も初期化されるため再要求します。
            if (restorePhysicalHost) physicalHostRequested = false
            changingConfiguration = false
        }
        candidateStatusView?.requestLayout()
        inputHost?.setBackgroundColor(se.haya.skk.input.KeyboardColors.resolve(this).panelBackground)
        touchKeyboardView?.configurationChanged(sessionTouchSettings, newConfig.orientation)
        updateTouchKeyboardVisibility()
        updatePhysicalHostVisibility()
    }

    override fun onInputDeviceAdded(deviceId: Int) {
        updateTouchKeyboardVisibility()
        render()
    }
    override fun onInputDeviceRemoved(deviceId: Int) {
        presses.removeDevice(deviceId)
        resetDevice(deviceId)
        updateTouchKeyboardVisibility()
        render()
    }
    override fun onInputDeviceChanged(deviceId: Int) {
        resetDevice(deviceId)
        updateTouchKeyboardVisibility()
        render()
    }

    private fun resetDevice(deviceId: Int) {
        if (lastDevice == deviceId) {
            advanceInputGeneration()
            mapper.reset()
            quoteNext.reset()
            lastDevice = null
            render()
        }
    }

    private fun advanceInputGeneration() {
        generation++
        keyDeliveryGeneration++
    }

    override fun onDestroy() {
        finishPhysicalKeyUpdate()
        deferredTouchShow = null
        touchCandidateOverlay?.dismiss()
        dismissTouchRegistrationModal()
        keyboardTouchWindowCallback?.dispose()
        keyboardTouchWindowCallback = null
        candidatePresentationBoundary = null
        physicalHostAllowed = false
        physicalHostRequested = false
        legacyPhysicalHidePending = false
        legacyPhysicalHideWhileUnshown = false
        legacyPhysicalVisibilityHandler.removeCallbacks(completeLegacyPhysicalHide)
        physicalPopup?.dismiss()
        physicalPopup = null
        unregisterPhysicalBackCallback()
        physicalPopupHost?.dismiss()
        physicalPopupHost = null
        clearInlineAnnotation()
        annotationWorker.shutdown()
        advanceInputGeneration()
        dictionarySubscription?.close()
        dictionarySubscription = null
        session?.close()
        session = null
        mapper.reset()
        quoteNext.reset()
        getSystemService(InputManager::class.java).unregisterInputDeviceListener(this)
        super.onDestroy()
    }

    /** 辞書の復元や予測履歴の消去前に始めた確認を終了してから、保存を再開します。本文は置換しません。 */
    private fun onDictionaryStatusChanged() {
        val context = sessionWriteContext
        val current = session
        if (context != null && current != null && !dictionaries.isInputWriteContextCurrent(context.value)) {
            current.preserveText()
            mapper.reset()
            quoteNext.reset()
            context.value = dictionaries.captureInputWriteContext()
            dictionaryChangeNotice = "辞書または予測履歴が更新されました。未確定の表示文字を残し、変換・登録・削除の確認を終了しました。"
        }
        current?.refreshPredictionDictionary()
        render()
    }

    private fun render() = render(shouldShowTouchCharacters())

    private fun render(touch: Boolean) {
        applyPresentationMode(touch)
        updateStatus()
        updateInlineAnnotation()
        updatePhysicalHostVisibility()
    }

    private fun updatePhysicalHostVisibility() {
        val hasNotice = renderedMode.isNotEmpty() && physicalPopup?.hasOrNeedsMode(renderedMode) != false
        setPhysicalHostShown(physicalHostVisibility() &&
            (!physicalHostNeedsVisibilityRequest() || hasPhysicalPopupContent() || hasNotice))
    }

    private var physicalHostVisibility: () -> Boolean = {
        val current = session
        physicalHostAllowed && !shouldShowTouchCharacters() && current?.active == true &&
            !current.protectedInput && currentInputEditorInfo?.inputType?.let {
                it != InputType.TYPE_NULL
            } == true
    }

    private fun setPhysicalHostShown(shown: Boolean) {
        if (shown && legacyPhysicalHidePending) return
        if (physicalHostRequested == shown) {
            if (shown) schedulePhysicalBackCallback()
            else unregisterPhysicalBackCallback()
            return
        }
        if (Build.VERSION.SDK_INT >= 33) {
            if (shown) {
                ensureCandidatePresenter()
                val host = physicalPopupHost ?: physicalPopupHostFactory().also { physicalPopupHost = it }
                physicalHostRequested = physicalHostWindowToken()?.let(host::show) == true
                if (physicalHostRequested) schedulePhysicalBackCallback()
                else unregisterPhysicalBackCallback()
                renderPhysicalPopup()
            } else {
                physicalHostRequested = false
                physicalPopup?.dismiss()
                unregisterPhysicalBackCallback()
                physicalPopupHost?.dismiss()
            }
            return
        }
        physicalHostRequested = shown
        if (physicalHostNeedsVisibilityRequest()) {
            if (shown) {
                // Android 11〜12L の候補専用モードでは、OS の Insets 制御で親窓が隠れます。
                // 親窓の表示を要求し、文字キーは onEvaluateInputViewShown で非表示にします。
                ensureCandidatePresenter()
                legacyPhysicalShowPending = true
                requestShowSelf(InputMethodManager.SHOW_IMPLICIT)
            } else {
                // 返答が来るまで次の表示を保留し、親窓を閉じるだけなら前回のモードを覚えておきます。
                legacyPhysicalHideWhileUnshown = !inputWindowVisible && legacyPhysicalShowPending && shouldShowTouchCharacters()
                legacyPhysicalHidePending = inputWindowVisible || legacyPhysicalHideWhileUnshown
                physicalPopup?.dismiss(resetMode = !physicalHostAllowed || shouldShowTouchCharacters())
                if (legacyPhysicalHideWhileUnshown) {
                    // OS が非表示の通知を省略したときも、次の表示要求を受け入れられるようにします。
                    legacyPhysicalVisibilityHandler.postDelayed(completeLegacyPhysicalHide, LEGACY_PHYSICAL_HIDE_TIMEOUT_MS)
                }
                super.requestHideSelf(0)
            }
            return
        }
        changingPhysicalHost = true
        try {
            setCandidatesViewShown(shown)
        } finally {
            changingPhysicalHost = false
        }
        if (!shown) physicalPopup?.dismiss()
    }

    private fun physicalHostNeedsVisibilityRequest(): Boolean = Build.VERSION.SDK_INT in 30..32

    @android.annotation.TargetApi(33)
    private fun schedulePhysicalBackCallback() {
        if (Build.VERSION.SDK_INT < 33) return
        Handler(Looper.getMainLooper()).post {
            if (!physicalHostRequested) return@post
            val dispatcher = window?.window?.onBackInvokedDispatcher ?: return@post
            val callback = physicalBackCallback ?: PhysicalBackCallback(::handlePhysicalHostBack)
                .also { physicalBackCallback = it }
            callback.register(dispatcher)
        }
    }

    private fun unregisterPhysicalBackCallback() {
        if (Build.VERSION.SDK_INT >= 33) physicalBackCallback?.unregister()
    }

    internal fun handlePhysicalHostBack() {
        if (!physicalHostRequested) return
        session?.dismissPhysicalPrediction()
        physicalHostAllowed = false
        setPhysicalHostShown(false)
    }

    private fun clearStatusWindow() {
        touchCandidateOverlay?.dismiss()
        dismissTouchRegistrationModal()
        candidatePresentationBoundary = null
        renderedPresentation = CandidateStatusPresentation("")
        renderedRegistration = null
        physicalHostAllowed = false
        setPhysicalHostShown(false)
        physicalPopup?.dismiss()
        clearInlineAnnotation()
        candidateStatusView?.show(CandidateStatusPresentation(""))
    }

    private fun ensureCandidatePresenter() {
        if (candidateStatusView != null) return
        CandidateStatusView(this).also {
            candidateStatusView = it
            statusView = it.statusTextView
        }
    }

    private fun currentAnnotationTarget(): AnnotationTarget? {
        val current = session?.takeIf { it.active && !it.failed && !it.protectedInput } ?: return null
        if (current.view.registration != null) return null
        val candidate = current.view.candidate?.takeIf { it.menu.isEmpty() } ?: return null
        val annotation = candidate.selected.annotation?.takeIf { it.isNotBlank() } ?: return null
        return AnnotationTarget(generation, current.displayedComposition, annotation)
    }

    private fun updateInlineAnnotation() {
        val touch = shouldShowTouchCharacters()
        val current = session?.takeIf { it.active && !it.failed && !it.protectedInput }
        val connection = currentInputConnection
        if (current == null || connection == null ||
            (touch && (!inputWindowVisible || renderedPresentation.menuItems.isEmpty() ||
                current.touchComposition == null))) {
            clearInlineAnnotation()
            return
        }
        if (touch) inlineAnnotation?.dismiss()
        if (annotationConnection !== connection || cursorMonitorGeneration != current.generation ||
            cursorMonitorTouch != touch) {
            clearInlineAnnotation()
            annotationConnection = connection
            cursorMonitorGeneration = current.generation
            cursorMonitorTouch = touch
            annotationMonitor.start(connection) { accepted ->
                if (!accepted && annotationConnection === connection) {
                    cursorAnchor = null
                    if (touch) renderTouchCandidates() else renderPhysicalPopup()
                }
            }
        }
    }

    private fun clearInlineAnnotation() {
        annotationTarget = null
        cursorMonitorGeneration = null
        cursorMonitorTouch = false
        cursorAnchor = null
        inlineAnnotation?.dismiss()
        annotationConnection = null
        annotationMonitor.stop()
    }

    private fun updateStatus() {
        val current = session
        val presentationEpoch = candidatePresentationEpoch
        val touch = shouldShowTouchCharacters()
        var presentation = when {
            current == null || current.protectedInput -> CandidateStatusPresentation("")
            current.failed -> CandidateStatusPresentation(getString(R.string.input_failed))
            else -> {
                val mode = getString(when (current.engine.state.mode) {
                    InputMode.HIRAGANA -> R.string.status_hiragana
                    InputMode.KATAKANA -> R.string.status_katakana
                    InputMode.HALFWIDTH -> R.string.status_halfwidth
                    InputMode.DIRECT -> R.string.status_ascii
                    InputMode.FULLWIDTH -> R.string.status_fullwidth
                })
                val registration = current.view.registration
                val candidate = if (registration == null) current.view.candidate else registration.innerCandidate
                val prediction = current.view.prediction?.takeIf { touch || it.physical }
                // 物理候補の menu はインライン選択を終えた後だけ作られます。
                // タッチ専用 pageItems を代用すると、まだ選べないラベルを表示してしまいます。
                val items = candidateItemsForPresentation(candidate, shouldShowTouchCharacters())
                var completionSuffixStart = -1
                var completionSuffixLength = 0
                val details = buildList<String> {
                    if (registration == null) {
                        appEmacsNotice?.let(::add)
                        when (val status = dictionaries.status) {
                            DictionaryManagerStatus.Loading -> add(getString(R.string.dictionary_loading_status))
                            is DictionaryManagerStatus.Unavailable -> add(getString(R.string.dictionary_failed_status))
                            is DictionaryManagerStatus.Ready -> when (status.freshness) {
                                DictionaryFreshness.REFRESHING -> add(getString(R.string.dictionary_refreshing_status))
                                DictionaryFreshness.STALE -> add(getString(R.string.dictionary_stale_status))
                                DictionaryFreshness.CURRENT -> Unit
                            }
                        }
                        current.view.deletion?.let { deletion ->
                            add("削除確認: ${preview(deletion.readingKey, 64)} → ${preview(deletion.candidateText)}")
                            add("個人候補 ${deletion.personalOriginCount} 件を削除し、システム由来 ${deletion.systemOriginCount} 件を非表示にします")
                            deletion.okuri?.let { add("送り: ${preview(it, 64)}") }
                            if (deletion.numericTemplate) add("元の数値テンプレートと、その展開候補すべてが対象です")
                            add(if (deletion.saving) "削除を保存しています" else "y: 削除する / n・Ctrl+g: 戻る")
                        }
                        dictionaryChangeNotice?.let { add(preview(it, 64)) }
                    }
                    current.view.completion?.takeIf { registration == null }?.let { completion ->
                        val prefix = preview(completion.prefix, 64)
                        val suffix = preview(completion.suffix, 64)
                        val line = "補完候補: $prefix【$suffix】"
                        completionSuffixStart = detailsLength(this) + "補完候補: $prefix【".length
                        completionSuffixLength = suffix.removeSuffix("…").length
                        add("$line\nRight: 受諾 / Tab: 通常補完")
                    }
                    current.view.deletion?.takeIf { registration != null }?.let { deletion ->
                        add(if (deletion.saving) "削除を保存しています" else
                            "削除確認: ${preview(deletion.readingKey, 64)} → ${preview(deletion.candidateText)}\ny: 削除する / n・Ctrl+g: 戻る")
                    }
                    current.notice?.let { add(preview(it, 64)) }
                }
                val text = details.joinToString("\n")
                val styled = if (completionSuffixStart >= 0) {
                    // mode と区切りの長さを加え、通常表示に残った範囲だけを強調します。
                    styledCompletionText(text, completionSuffixStart, completionSuffixLength)
                } else text
                val identity = candidate?.takeIf { it.menu.isNotEmpty() }?.let {
                    CandidateDetailIdentity(it.index, it.selected.text, it.selected.annotation)
                }
                val selectedMenuIndex = if (prediction?.physical == true) {
                    current.physicalPredictionSelectedIndex?.minus(prediction.pageStart)
                } else candidate?.takeIf { it.menu.isNotEmpty() }?.menu
                    ?.indexOfFirst { item -> item.candidate === candidate.selected }
                    ?.takeIf { it >= 0 }
                val selectedPreviewTruncated = candidate?.takeIf { selectedMenuIndex != null }?.let {
                    CandidateTextBounds.preview(it.committedText, 32).truncated ||
                        (it.selected.annotation?.let { annotation ->
                            CandidateTextBounds.preview(annotation, 24).truncated
                        } ?: false)
                } ?: false
                CandidateStatusPresentation(styled, identity, buildList {
                    candidate?.takeIf { it.menu.isNotEmpty() }?.let {
                        add(CandidateDetailSection("候補本文", it.committedText))
                        it.selected.annotation?.let { annotation ->
                            add(CandidateDetailSection("注釈", annotation))
                        }
                    }
                }, menuItems = if (prediction != null) {
                    prediction.items.drop(prediction.pageStart).take(prediction.pageSize).mapIndexed { offset, item ->
                        val index = prediction.pageStart + offset
                        CandidateMenuItem(' ', item.committedText, item.candidate.annotation,
                            CandidateTapTarget(current.generation, presentationEpoch, index, item,
                                registration?.depth ?: 0, CandidateTargetKind.PREDICTION))
                    }.ifEmpty {
                        prediction.fallbackText?.let { text -> listOf(CandidateMenuItem(' ', text, null,
                            CandidateTapTarget(current.generation, presentationEpoch, 0, prediction,
                                registration?.depth ?: 0, CandidateTargetKind.READING_FALLBACK))) }.orEmpty()
                    }
                } else items.map { item ->
                    CandidateMenuItem(item.label, item.committedText,
                        item.candidate.annotation,
                        CandidateTapTarget(current.generation, presentationEpoch, item.index,
                            item.candidate, registration?.depth ?: 0))
                }, expandedStatus = registration != null, selectedMenuIndex = selectedMenuIndex,
                    selectedPreviewTruncated = selectedPreviewTruncated,
                    canPreviousPage = prediction?.canPreviousPage ?: (candidate?.canPreviousPage == true),
                    canNextPage = prediction?.canNextPage ?: (candidate?.canNextPage == true),
                    showPageControls = prediction?.let {
                        touch && (it.canPreviousPage || it.canNextPage || it.loadingMore)
                    } ?: (candidate != null),
                    registration = registration?.let {
                        RegistrationPresentation.from(it, touch, current.view.completion)
                    })
            }
        }
        val boundary = CandidatePresentationBoundary(current, current?.view, generation, touch,
            presentation.menuItems.mapNotNull { it.target })
        if (candidatePresentationBoundary?.sameAs(boundary) != true) {
            candidatePresentationBoundary = boundary
            candidatePresentationEpoch++
            presentation = presentation.copy(menuItems = presentation.menuItems.map { item ->
                item.copy(target = item.target?.let { target ->
                    CandidateTapTarget(target.sessionGeneration, candidatePresentationEpoch, target.index,
                        target.candidate, target.registrationDepth, target.kind)
                })
            })
        }
        renderedPresentation = presentation
        renderedRegistration = current?.view?.registration
        renderedMode = current?.engine?.state?.mode?.let { mode -> when (mode) {
            InputMode.HIRAGANA -> "あ"
            InputMode.KATAKANA -> "ア"
            InputMode.HALFWIDTH -> "ｱ"
            InputMode.DIRECT -> "A"
            InputMode.FULLWIDTH -> "Ａ"
        } }.orEmpty()
        candidateStatusView?.let {
            bindRegistrationCallbacks(it, renderedRegistration)
            it.show(when {
                !touch -> presentation
                renderedRegistration != null -> CandidateStatusPresentation("")
                else -> presentation.copy(text = "")
            })
        } ?: run { statusView?.text = presentation.text }
        renderPhysicalPopup()
        renderTouchCandidates()
        renderTouchRegistrationModal()
        val statusEnabled = getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getBoolean("show_status", true)
        candidateStatusView?.visibility = if (touch) View.VISIBLE else if (current == null || current.protectedInput ||
            (!statusEnabled && !current.hasComposition && !current.failed && appEmacsNotice == null)) View.GONE else View.VISIBLE
        touchKeyboardView?.updateMode(current?.engine?.state?.mode,
            current != null && current.active && !current.failed && !current.protectedInput &&
                current.view.registration?.saving != true && current.view.deletion == null)
        touchKeyboardView?.updateReadingConversion(
            touchReadingConversionAvailable(current),
            touchReadingConversionTarget(current),
        )
        touchKeyboardView?.updateShiftPending(current?.engine?.state?.touchShiftPending == true)
        touchKeyboardView?.updateSpaceAction(current != null && !current.protectedInput && (
            current.view.prediction?.phase == se.haya.skk.core.PredictionPhase.READING || current.view.candidate != null ||
                current.view.registration?.innerCandidate != null || current.view.registration?.innerComposing != null ||
                current.engine.state.phase != se.haya.skk.core.InputPhase.IDLE))
        touchKeyboardView?.updatePrimaryAction(touchPrimaryActionLabel(current), enabled = touchPrimaryActionAvailable(current))
    }

    internal fun touchPrimaryActionLabel(current: EditorSession?, editorInfo: EditorInfo? = currentInputEditorInfo): String = when {
        current?.protectedInput != true && current?.view?.registration != null &&
            current.view.registration?.innerCandidate == null && current.view.registration?.innerComposing == null -> "登録"
        current?.touchPrimaryConfirmsComposition == true -> "確定"
        else -> primaryEditorActionLabel(editorInfo)
    }

    internal fun primaryEditorActionLabel(editorInfo: EditorInfo?): String {
        if (editorInfo == null || editorInfo.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0) return "⏎"
        return when (editorInfo.imeOptions and EditorInfo.IME_MASK_ACTION) {
            EditorInfo.IME_ACTION_SEARCH -> "検索"
            EditorInfo.IME_ACTION_SEND -> "送信"
            EditorInfo.IME_ACTION_DONE -> "完了"
            EditorInfo.IME_ACTION_GO -> "実行"
            EditorInfo.IME_ACTION_NEXT -> "次へ"
            else -> "⏎"
        }
    }

    private fun onCandidateTapped(target: CandidateTapTarget) {
        finishPhysicalKeyUpdate()
        configurationRestart = null
        val current = session ?: return
        if (!current.active || current.failed || current.protectedInput ||
            current.generation != target.sessionGeneration || target.presentationEpoch != candidatePresentationEpoch) return
        val registration = current.view.registration
        if ((registration?.depth ?: 0) != target.registrationDepth) return
        if (target.kind != CandidateTargetKind.CONVERSION) {
            val prediction = current.view.prediction ?: return
            val matches = when (target.kind) {
                CandidateTargetKind.PREDICTION -> prediction.items.getOrNull(target.index) === target.candidate
                CandidateTargetKind.READING_FALLBACK -> prediction === target.candidate && prediction.fallbackText != null
                else -> false
            }
            if (!matches || !prediction.physical && !shouldShowTouchCharacters()) return
            val action = BasicSkkAction.CommitPrediction(target.index,
                expectedCandidate = prediction.items.getOrNull(target.index), expectedView = prediction)
            if (prediction.physical) current.handle(action) else current.handleTouch(action)
            render()
            return
        }
        val candidate = if (registration == null) current.view.candidate else registration.innerCandidate
        val item = (candidate?.menu.orEmpty() + candidate?.pageItems.orEmpty())
            .firstOrNull { it.index == target.index } ?: return
        if (item.candidate !== target.candidate) return
        val action = BasicSkkAction.SelectCandidate(target.index, item.candidate)
        if (shouldShowTouchCharacters()) current.handleTouchCandidateRow(action) else current.handle(action)
        render()
    }

    /**
     * 登録操作は描画した枠そのものがまだ最前面である場合だけ受け付けます。
     * 非同期保存や再帰登録の復帰後に残ったポップアップの操作で、別の本文を保存しません。
     */
    private fun bindRegistrationCallbacks(surface: CandidateStatusView, expected: RegistrationView?) {
        surface.setRegistrationCallbacks(
            onRegister = {
                val current = session
                val registration = current?.view?.registration
                if (current != null && current.active && !current.failed && !current.protectedInput &&
                    registration === expected && registration != null && !registration.saving &&
                    registration.innerCandidate == null && registration.innerComposing == null) {
                    current.saveRegistration(registration)
                    render()
                }
            },
            onCancel = {
                val current = session
                if (current != null && current.active && !current.failed && !current.protectedInput &&
                    current.view.registration === expected && expected != null) {
                    current.cancelRegistration(expected)
                    render()
                }
            },
            onCaret = { direction ->
                val current = session
                if (current != null && current.active && !current.failed && !current.protectedInput &&
                    current.view.registration === expected && expected != null) {
                    current.moveRegistrationCursor(direction, expected)
                    render()
                }
            },
        )
    }

    private fun onTouchCommand(command: TouchKeyboardCommand) {
        val allowEditorEnter = command is TouchKeyboardCommand.Skk && command.action == BasicSkkAction.Enter &&
            session?.touchPrimaryConfirmsComposition != true
        dispatchTouchCommand(command, allowEditorEnter)
    }

    private fun dispatchTouchCommand(command: TouchKeyboardCommand, allowEditorEnter: Boolean) {
        finishPhysicalKeyUpdate()
        configurationRestart = null
        if (command == TouchKeyboardCommand.SwitchIme) {
            showImePicker()
            return
        }
        if (command == TouchKeyboardCommand.OpenSettings) {
            startActivity(Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        val current = session ?: return
        if (!current.active || current.failed) return
        if (current.expiredPhysicalKeyAwaitingDictionary && current.deferKey {
            if (session === current) dispatchTouchCommand(command, allowEditorEnter)
            true
        }) return
        if (current.finishCompositionAfterExpiredPhysicalKey()) {
            mapper.reset()
            if (current.failed) {
                render()
                return
            }
        }
        when (command) {
            is TouchKeyboardCommand.Skk -> when (val action = command.action) {
                is BasicSkkAction.Text -> current.handleTouchText(action.text)
                BasicSkkAction.Enter -> current.handleTouchPrimary(allowEditorEnter)
                BasicSkkAction.Backspace -> current.handleTouchBackspace()
                is BasicSkkAction.SetInputMode -> current.handleTouchSetInputMode(action.mode)
                else -> current.handleTouch(action)
            }
            is TouchKeyboardCommand.SpaceOrConvert -> current.handleTouchSpaceOrConvert(command.fullWidthSpace)
            is TouchKeyboardCommand.MoveCursor -> current.handleTouchMoveCursor(command.command)
            TouchKeyboardCommand.SwitchIme, TouchKeyboardCommand.OpenSettings -> return
        }
        render()
    }

    private fun shouldShowTouchCharacters(): Boolean {
        val hideForHardware = getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getBoolean("hide_touch_keyboard_with_hardware", true)
        return !hideForHardware || !HardwareKeyboardPresence.isAlphabeticKeyboardConnected()
    }

    private fun updateTouchKeyboardVisibility() = applyPresentationMode(shouldShowTouchCharacters())

    private fun applyPresentationMode(touch: Boolean) {
        if (touch && physicalHostNeedsVisibilityRequest() && physicalHostRequested) setPhysicalHostShown(false)
        val keyboard = touchKeyboardView
        val visibilityChanged = keyboard != null && (keyboard.visibility == View.VISIBLE) != touch
        if (visibilityChanged) {
            session?.clearTouchComposition()
        }
        session?.setTouchCandidatePresentation(touch)
        touchKeyboardView?.visibility = if (touch) View.VISIBLE else View.GONE
        touchKeyboardView?.setCharacterAreaVisible(touch)
        updateInputViewShown()
        if (!touch) {
            touchCandidateOverlay?.dismiss()
            dismissTouchRegistrationModal()
        } else physicalPopup?.dismiss()
        if (annotationConnection != null && cursorMonitorTouch != touch) clearInlineAnnotation()
        if (visibilityChanged) inputHost?.requestLayout()
    }

    private fun isImeSwitchGesture(event: KeyEvent): Boolean =
        event.keyCode == KeyEvent.KEYCODE_SPACE && event.isCtrlPressed && !event.isAltPressed &&
            !event.isMetaPressed && !event.isShiftPressed && event.repeatCount == 0

    private fun showImePicker() {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker()
    }

    private fun preview(value: String, clusters: Int = CandidateTextBounds.NORMAL_CLUSTERS): String {
        val bounded = CandidateTextBounds.preview(value, clusters)
        return bounded.text + if (bounded.truncated && bounded.text != CandidateTextBounds.LONG_GRAPHEME_PLACEHOLDER) "…" else ""
    }

    private fun previewAroundCursor(value: String, cursor: Int): String {
        val before = CandidateTextBounds.previewBeforeCursor(value, cursor, 48)
        val after = CandidateTextBounds.preview(value.substring(cursor), 48)
        return (if (before.truncated && before.text != CandidateTextBounds.LONG_GRAPHEME_PLACEHOLDER) "…" else "") +
            before.text + "│" + after.text +
            if (after.truncated && after.text != CandidateTextBounds.LONG_GRAPHEME_PLACEHOLDER) "…" else ""
    }

    private fun detailsLength(lines: List<String>): Int = lines.sumOf { it.length + 1 }

    companion object {
        private const val IME_EVENT_TIMEOUT_MS = 2_500L
        private const val LEGACY_PHYSICAL_HIDE_TIMEOUT_MS = 1_000L
    }
}

internal fun candidateItemsForPresentation(
    candidate: CandidateView?,
    touch: Boolean,
): List<LabeledCandidate> = if (touch) candidate?.pageItems.orEmpty() else candidate?.menu.orEmpty()

internal fun shouldRestorePhysicalHostForKey(
    touchCharacters: Boolean,
    active: Boolean,
    protectedInput: Boolean,
): Boolean = !touchCharacters && active && !protectedInput

internal fun physicalHostAllowedForStartedInput(
    restarting: Boolean,
    previouslyAllowed: Boolean,
): Boolean = !restarting || previouslyAllowed

/** 登録中も外側の表示ではなく、現在編集中の読みの状態で判定します。 */
internal fun touchReadingConversionAvailable(current: EditorSession?): Boolean =
    current != null && current.allowsTouchReadingConversion() &&
        current.engine.state.phase in setOf(se.haya.skk.core.InputPhase.READING,
            se.haya.skk.core.InputPhase.ABBREV, se.haya.skk.core.InputPhase.SELECTING)

/** 現在の読みを画面で文字種変換したときの確定先を返します。 */
internal fun touchReadingConversionTarget(current: EditorSession?): InputMode? =
    current?.takeIf { it.allowsTouchReadingConversion() }?.engine?.state?.touchReadingConversionTarget

private fun EditorSession.allowsTouchReadingConversion(): Boolean =
    active && !failed && !protectedInput && view.registration?.saving != true && view.deletion == null

/** 読みの確定は予測の検索結果に依存しません。保護入力では入力先の Enter を使います。 */
internal fun touchPrimaryActionAvailable(current: EditorSession?): Boolean =
    current != null && current.active && !current.failed &&
        (current.protectedInput || current.view.registration?.saving != true && current.view.deletion == null)
