package com.copydeep.deepkey.ime

import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import com.copydeep.deepkey.ime.chinese.PendingChineseEngine
import com.copydeep.deepkey.ime.chinese.PinyinTapHint
import com.copydeep.deepkey.ime.chinese.RimeAssets
import com.copydeep.deepkey.ime.chinese.T9PunctSet
import com.copydeep.deepkey.ime.chinese.T9PunctuationCycler
import com.copydeep.deepkey.ime.clipboard.ClipboardCoordinator
import com.copydeep.deepkey.ime.clipboard.ClipboardTab
import com.copydeep.deepkey.ime.emoji.EmojiData
import com.copydeep.deepkey.ime.emoji.EmojiHistoryStore
import com.copydeep.deepkey.ime.emoji.EmojiRepository
import com.copydeep.deepkey.ime.kaomoji.KaomojiHistoryStore
import com.copydeep.deepkey.ime.kaomoji.KaomojiRepository
import com.copydeep.deepkey.ime.prediction.AssetLexicon
import com.copydeep.deepkey.ime.prediction.ChineseAssetLexicon
import com.copydeep.deepkey.ime.prediction.ChineseLearningTracker
import com.copydeep.deepkey.ime.prediction.ChinesePredictor
import com.copydeep.deepkey.ime.prediction.EnglishPredictor
import com.copydeep.deepkey.ime.prediction.FileChineseUserHistory
import com.copydeep.deepkey.ime.prediction.FileUserHistory
import com.copydeep.deepkey.ime.prediction.SuggestionEligibility
import com.copydeep.deepkey.ime.telemetry.Telemetry
import com.copydeep.deepkey.ime.telemetry.TelemetryFieldClass
import com.copydeep.deepkey.keyboard.InputMode
import com.copydeep.deepkey.keyboard.KeyboardPage
import com.copydeep.deepkey.keyboard.KeyboardUiState
import com.copydeep.deepkey.keyboard.KeyboardView
import com.copydeep.deepkey.keyboard.clipboard.ClipboardCapsuleView
import com.copydeep.deepkey.keyboard.style.KeyboardSettings
import com.copydeep.deepkey.keyboard.theme.KeyboardTheme
import com.copydeep.deepkey.keyboard.tuning.KeyboardStrings
import com.copydeep.deepkey.keyboard.tuning.KeyboardTuning
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** 埋点用：退格时回读光标前文本的窗口长度。 */
private const val UNDO_CONTEXT = 8
// adb 注入节奏：模拟人手按键间隔，并给候选查询留出结算时间
private const val KEY_INTERVAL_MS = 60L
private const val SETTLE_MS = 150L
/** 注入时若需要切布局（26 键 ↔ T9），等视图重建与引擎换 schema 的时间。 */
private const val MODE_SWITCH_SETTLE_MS = 600L

class DeepKeyService : InputMethodService(), KeyboardView.Listener {

    private lateinit var keyboardView: KeyboardView
    private val tuning = KeyboardTuning.Default
    private val inputController by lazy { InputController(this) }
    private val composingSpan = ComposingSpanTracker()
    private val capsuleInsets = CapsuleInsetsCoordinator(
        isDestroyed = { destroyed },
        isKeyboardShown = { keyboardShown },
        isCapsuleSettingEnabled = { currentSettings.clipboardCapsuleEnabled },
        editorInfoProvider = { editorInfo },
        pendingCapsuleText = { if (::clipboard.isInitialized) clipboard.pendingCapsuleText() else null },
        consumePendingCapsule = { if (::clipboard.isInitialized) clipboard.consumePendingCapsule() },
    )
    private var editorInfo: EditorInfo? = null
    private var lastViewFieldKey: EditorFieldKey? = null

    private val handler = Handler(Looper.getMainLooper())
    private var background: ExecutorService? = null
    private var inputSession: InputSession? = null
    private lateinit var modeManager: InputModeManager
    private lateinit var chineseInput: ChineseInputController
    private lateinit var t9PunctCycler: T9PunctuationCycler
    private var t9PunctTimeout: Runnable? = null
    private lateinit var suggestions: SuggestionCoordinator
    private lateinit var navigation: NavigationStateController
    private lateinit var prediction: AsyncResourceLoader<EnglishPredictor>
    private lateinit var chinesePrediction: AsyncResourceLoader<ChinesePredictor>
    private var chinesePredictor: ChinesePredictor? = null
    private lateinit var englishHistory: FileUserHistory
    private lateinit var chineseHistory: FileChineseUserHistory
    private lateinit var chineseLearning: ChineseLearningTracker
    private lateinit var emoji: AsyncResourceLoader<EmojiData>
    private lateinit var emojiHistory: EmojiHistoryStore
    private lateinit var kaomojiHistory: KaomojiHistoryStore
    private lateinit var clipboard: ClipboardCoordinator
    private lateinit var rime: RimeController
    private lateinit var userDataBridge: UserDataServiceBridge
    private var kaomoji: List<String>? = null
    @Volatile
    private var destroyed = false
    private var keyboardShown = false
    private var appliedFuzzyPinyin: Boolean? = null
    private var appliedPinyinCorrection: Boolean? = null

    private val inputMode: InputMode get() = modeManager.inputMode
    private val currentSettings: KeyboardSettings get() = modeManager.currentSettings

    override fun onCreate() {
        super.onCreate()
        modeManager = InputModeManager(
            settingsStore = KeyboardSettingsStore(this),
            inputModeStore = InputModeStore(this),
            host = createModeManagerHost(),
        ).apply { register() }

        chineseInput = ChineseInputController(
            editor = inputController,
            viewProvider = { if (::keyboardView.isInitialized) keyboardView else null },
            sessionProvider = { inputSession },
            handler = handler,
            settleMs = tuning.input.configurationSettleMs,
            isChineseMode = { inputMode.isChinese },
            canCompose = { chineseEligible() },
            textBeforeCursor = { length ->
                currentInputConnection?.getTextBeforeCursor(length, 0)
            },
            onWordCommitted = { committed, contextBefore ->
                chineseLearning.onChineseCommitted(
                    committed = committed,
                    contextBeforeWord = contextBefore,
                    fromPrediction = false,
                    learningAllowed = allowsPersonalizedLearning(),
                )
            },
            isLearningAllowed = ::allowsPersonalizedLearning,
            onComposingSpanEnded = composingSpan::reset,
            onCommitRecorded = Telemetry::recordCommit,
        )
        t9PunctCycler = T9PunctuationCycler(
            host = createT9PunctCyclerHost(),
            timeoutMs = tuning.gestures.t9PunctCycleTimeoutMs,
        )
        suggestions = SuggestionCoordinator(
            viewProvider = { if (::keyboardView.isInitialized) keyboardView else null },
            sessionProvider = { inputSession },
            editorInfoProvider = { editorInfo },
            inputModeProvider = { inputMode },
            connectionProvider = { currentInputConnection },
            inputTuning = tuning.input,
            chinesePredictorProvider = { chinesePredictor },
        )
        navigation = NavigationStateController(
            host = object : NavigationStateController.Host {
                override fun currentFieldKey(): EditorFieldKey? =
                    editorInfo?.let(EditorFieldKey::from)

                override fun snapshotUiState(): KeyboardUiState? =
                    if (::keyboardView.isInitialized) keyboardView.snapshotUiState() else null

                override fun restoreUiState(state: KeyboardUiState) {
                    if (::keyboardView.isInitialized) keyboardView.restoreUiState(state)
                }

                override fun postDelayed(runnable: Runnable, delayMs: Long) {
                    handler.postDelayed(runnable, delayMs)
                }

                override fun removeCallbacks(runnable: Runnable) {
                    handler.removeCallbacks(runnable)
                }
            },
            settleMs = tuning.input.configurationSettleMs,
        )
        initAsyncStoresAndLoaders()
        // Warm up prebuilt extraction and librime right on service creation
        // when Chinese is enabled so the first Chinese switch is immediate.
        modeManager.syncFromStore(persistResolved = true, refreshView = false)
        // Create InputSession immediately with PendingChineseEngine so Chinese
        // typing buffers cleanly from the very first keystroke without waiting
        // for the 32k English lexicon to finish parsing.
        inputSession = InputSession(
            predictor = null,
            chinese = PendingChineseEngine(inputMode.chineseSchema),
        )
        if (currentSettings.chineseEnabled) {
            rime.ensureAssets()
            if (inputMode.isChinese) {
                rime.prepare(
                    inputMode.chineseSchema,
                    currentSettings.fuzzyPinyinEnabled,
                    currentSettings.pinyinCorrectionEnabled,
                )
                ensureChinesePredictor()
            }
        }
        userDataBridge = UserDataServiceBridge(
            englishHistory = englishHistory,
            chineseHistory = chineseHistory,
            emojiHistory = emojiHistory,
            kaomojiHistory = kaomojiHistory,
            clipboard = clipboard,
            rime = rime,
            host = createUserDataBridgeHost(),
        )
        UserDataManager.attach(userDataBridge)

        // 输入行为埋点：验证 H1–H4 用，日志落在外部 files/telemetry，可 adb pull。
        Telemetry.attach(
            dir = java.io.File(getExternalFilesDir(null) ?: filesDir, "telemetry"),
            appProvider = { editorInfo?.packageName.orEmpty() },
            fieldProvider = { TelemetryFieldClass.of(editorInfo) },
            layoutProvider = {
                when {
                    inputMode.isT9 -> "t9"
                    inputMode.isChinese -> "pinyin"
                    else -> "english"
                }
            },
            learningAllowed = ::allowsPersonalizedLearning,
        )

        // debug 包的 adb 注入入口；release 包没有接收器，这里只是个空挂载点。
        DebugInjection.attach(::debugInject)
    }

    /**
     * Debug 包专用：把 adb 广播来的输入喂进真实的输入链路。
     *
     * 与点击键盘等价——26 键逐字母 [ChineseInputController.inputChar]，T9 逐位
     * [ChineseInputController.inputT9Token]，可选先锁音节 [ChineseInputController.selectPinyin]，
     * 最后按 [DebugInjection.Request.selectIndex] 选候选（-1 表示空格选首选）。
     * 走同一条链路意味着候选、学习、埋点全部照常发生。
     */
    private fun debugInject(request: DebugInjection.Request): Boolean {
        val text = request.text
        if (text.isEmpty()) return false
        handler.post {
            if (destroyed) return@post
            Log.i(
                "DeepKeyDebug",
                "inject start p=$text sel=${request.selectIndex} t9=${request.t9} " +
                    "lock=${request.lockIndex} chinese=${inputMode.isChinese} " +
                    "mode=$inputMode schema=${inputSession?.chineseSchema} " +
                    "eligible=${chineseEligible()} session=${inputSession != null} " +
                    "shown=$keyboardShown gen=${editorInfo?.inputType}",
            )
            // 注入前把「中文布局设置」切到请求对应那套：T9 是设置项 chinese_layout 决定的，
            // 只改 InputModeStore 会被 resolveInputMode 立刻拉回 QWERTY。
            // 这是 debug 包才有的副作用，正式包没有注入入口。
            val wantLayout = if (request.t9) {
                com.copydeep.deepkey.keyboard.style.ChineseLayout.T9
            } else {
                com.copydeep.deepkey.keyboard.style.ChineseLayout.QWERTY
            }
            val settingsStore = KeyboardSettingsStore(this)
            val layoutChanged = settingsStore.load().chineseLayout != wantLayout
            if (layoutChanged) {
                settingsStore.saveChineseLayout(wantLayout)
            }
            val wantMode = if (request.t9) InputMode.CHINESE_T9 else InputMode.CHINESE_PINYIN
            val modeChanged = inputMode != wantMode
            if (modeChanged) {
                InputModeStore(this).save(wantMode)
                modeManager.syncFromStore(persistResolved = false, refreshView = true)
                // `resolveInputMode` 把「当前是 ENGLISH」恒映射回 ENGLISH（它只按布局
                // 归一中文侧），所以光存设置切不动语言。注入是调试路径，硬掰一次。
                if (inputMode != wantMode) modeManager.onLanguageSwitch()
            }
            // 上一条若没选候选（拼音打错、没候选），先清掉，避免两条串在一起
            inputSession?.resetChinese()
            // 按接近人手的节奏错峰注入：同一帧内连打会把候选查询挤掉，
            // 日志里就会得到 candCount=0 的假数据。切布局要先等视图与引擎就位。
            var delay = if (layoutChanged || modeChanged) MODE_SWITCH_SETTLE_MS else 0L
            for (ch in text) {
                handler.postDelayed({
                    if (destroyed) return@postDelayed
                    // 注入绕过按键层 onChar/onT9Token，这里补记，保证 keystrokes 列与真人一致
                    Telemetry.noteKeystroke()
                    if (request.t9) chineseInput.inputT9Token(ch) else chineseInput.inputChar(ch.toString())
                }, delay)
                delay += KEY_INTERVAL_MS
            }
            if (request.lockIndex >= 0) {
                handler.postDelayed({
                    // 原来写成 `if (!destroyed) return@postDelayed`，锁音节回调必然提前返回，
                    // 于是 selectPinyin 一次都没跑到（T9-0 探针正是靠"零日志"抓到的）。
                    if (destroyed) return@postDelayed
                    Telemetry.noteKeystroke()
                    Telemetry.noteSyllableEffort()
                    val locked = chineseInput.selectPinyin(request.lockIndex)
                    Log.i("RimeT9Probe", "lock fire idx=${request.lockIndex} locked=$locked")
                }, delay)
                delay += SETTLE_MS
            }
            handler.postDelayed({
                if (destroyed) return@postDelayed
                Telemetry.noteKeystroke()
                val ok = if (request.selectIndex >= 0) {
                    chineseInput.selectCandidate(request.selectIndex)
                } else {
                    chineseInput.space()
                }
                Log.i(
                    "DeepKeyDebug",
                    "inject commit p=$text sel=${request.selectIndex} ok=$ok " +
                        "composing=${inputSession?.chineseComposing}",
                )
            }, delay + SETTLE_MS)
        }
        return true
    }

    private fun initAsyncStoresAndLoaders() {
        englishHistory = FileUserHistory.loadAsync(
            file = StoragePaths.predictionHistoryFile(this),
            executor = HistorySaveScheduler::execute,
            onLoaded = {
                handler.post {
                    if (!destroyed && keyboardShown && inputSession != null && !inputMode.isChinese) {
                        suggestions.refresh(refreshAutoCaps = false)
                    }
                }
            },
        )
        prediction = AsyncResourceLoader(
            context = this,
            handler = handler,
            executor = ::backgroundExecutor,
            isActive = { !destroyed },
            logTag = "PredictionLoader",
            load = { app -> EnglishPredictor(AssetLexicon.load(app), englishHistory) },
        )
        chineseHistory = FileChineseUserHistory.loadAsync(
            file = StoragePaths.chinesePredictionHistoryFile(this),
            executor = HistorySaveScheduler::execute,
            onLoaded = {
                handler.post {
                    if (!destroyed && inputMode.isChinese && keyboardShown) {
                        suggestions.refresh(refreshAutoCaps = false)
                    }
                }
            },
        )
        chineseLearning = ChineseLearningTracker(
            history = chineseHistory,
            matchedHeadProvider = { before -> chinesePredictor?.matchedHead(before) },
        )
        chinesePrediction = AsyncResourceLoader(
            context = this,
            handler = handler,
            executor = ::backgroundExecutor,
            isActive = { !destroyed },
            logTag = "ChinesePredictionLoader",
            cacheResult = true,
            shouldCache = { it.isReady },
            load = { app -> ChinesePredictor(ChineseAssetLexicon.load(app), chineseHistory) },
        )
        emoji = AsyncResourceLoader(
            context = this,
            handler = handler,
            executor = ::backgroundExecutor,
            isActive = { !destroyed },
            logTag = "EmojiLoader",
            cacheResult = true,
            shouldCache = { it.sections.isNotEmpty() },
            load = EmojiRepository::load,
        )
        emojiHistory = EmojiHistoryStore.loadAsync(
            file = StoragePaths.emojiHistoryFile(this),
            executor = HistorySaveScheduler::execute,
            onLoaded = {
                handler.post {
                    if (!destroyed && ::keyboardView.isInitialized) {
                        keyboardView.setEmojiHistory(emojiHistory.sorted())
                    }
                }
            },
        )
        kaomojiHistory = KaomojiHistoryStore.loadAsync(
            file = StoragePaths.kaomojiHistoryFile(this),
            executor = HistorySaveScheduler::execute,
            onLoaded = {
                handler.post {
                    if (!destroyed) refreshKaomojiIfActive()
                }
            },
        )
        clipboard = ClipboardCoordinator(
            context = this,
            handler = handler,
            ioExecutor = HistorySaveScheduler::execute,
            viewProvider = { if (::keyboardView.isInitialized) keyboardView else null },
            isKeyboardShown = { keyboardShown },
            isCapsuleEnabled = { currentSettings.clipboardCapsuleEnabled },
            onNewClip = { text ->
                capsuleInsets.onNewClip(text, if (::keyboardView.isInitialized) keyboardView else null)
            },
            onCapsuleInvalidated = capsuleInsets::hide,
        ).apply { attach() }
        rime = RimeController(
            context = this,
            handler = handler,
            appVersionName = ::appVersionName,
            isActive = { !destroyed },
            onAsyncStateUpdated = { state ->
                if (!destroyed && keyboardShown && inputMode.isChinese && chineseInput.isComposing) {
                    chineseInput.onAsyncComposingUpdated(state)
                    suggestions.refresh(refreshAutoCaps = false)
                }
            },
            onReady = { engine ->
                val buffered = inputSession?.chineseComposing
                val targetSchema = if (inputMode.isChinese) inputMode.chineseSchema else engine.schema
                val schemaOk = engine.configure(
                    targetSchema,
                    currentSettings.fuzzyPinyinEnabled,
                    currentSettings.pinyinCorrectionEnabled,
                )
                inputSession?.replaceChineseEngine(engine)
                if (schemaOk) {
                    chineseInput.onEngineReady(buffered?.rawBuffer, buffered?.lockedPinyin)
                } else {
                    composingSpan.reset()
                    if (buffered != null) {
                        inputController.finishComposing()
                    }
                    chineseInput.reset()
                }
                if (keyboardShown) {
                    suggestions.refresh(refreshAutoCaps = false)
                }
            },
            onError = { error ->
                if (!destroyed && keyboardShown && inputMode.isChinese && ::keyboardView.isInitialized) {
                    keyboardView.showToast(rimeErrorText(error))
                    true
                } else {
                    false
                }
            },
        )
    }

    override fun onCreateInputView(): View {
        extendWindowIntoCutout()
        modeManager.syncForViewCreation()
        keyboardView = KeyboardView(this, tuning = tuning).apply {
            listener = this@DeepKeyService
            onBeforeShowToast = { capsuleInsets.onBeforeShowToast(isFullPageActive) }
            onMetricsUpdated = { capsuleInsets.updateLayout(this) }
            // Qualify: inside apply, an unqualified read would resolve to the
            // view's own inputMode and the restored mode would be dropped.
            setInputMode(this@DeepKeyService.inputMode)
            theme = KeyboardTheme.from(this@DeepKeyService)
            setSettings(currentSettings)
        }
        val capsuleView = ClipboardCapsuleView(this).apply {
            onPaste = ::onClipboardCapsulePaste
            onDismiss = ::onClipboardCapsuleDismiss
            onFeedback = { event -> keyboardView.feedback(event) }
            onTouchableBoundsChanged = capsuleInsets::requestRelayoutIfIdle
        }
        val container = ImeContainerLayout(this, keyboardView, capsuleView)
        capsuleInsets.attachViews(container, capsuleView)
        ensurePredictor()
        keyboardView.setEmojiHistory(emojiHistory.sorted())
        if (currentSettings.chineseEnabled && inputMode.isChinese) {
            rime.prepare(
                inputMode.chineseSchema,
                currentSettings.fuzzyPinyinEnabled,
                currentSettings.pinyinCorrectionEnabled,
            )
            ensureChinesePredictor()
        }
        return container
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        editorInfo = attribute
        // 每次进入输入框开一个新的埋点会话，离线统计按会话切分词对。
        Telemetry.startSession()
        if (attribute != null) {
            inputController.onSelectionChanged(attribute.initialSelStart, attribute.initialSelEnd)
        } else {
            inputController.resetSelection()
        }
    }

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        // Capture the old view before super/onEditorInfo resets or rebuilds it.
        val previousFieldKey = lastViewFieldKey
        val fieldKey = EditorFieldKey.from(info)
        val preResetState =
            if (::keyboardView.isInitialized) keyboardView.snapshotUiState() else null
        val restorePreReset = restarting && previousFieldKey == fieldKey

        super.onStartInputView(info, restarting)
        editorInfo = info
        lastViewFieldKey = fieldKey
        inputController.onSelectionChanged(info.initialSelStart, info.initialSelEnd)
        chineseLearning.reset()
        composingSpan.reset()
        keyboardShown = true
        t9PunctCycler.confirm()
        chineseInput.onStartInputView(fieldKey, restarting)

        // Resolve settings and any temporary English fallback before updating
        // editor policy, KeyboardView, and suggestion bar visibility so every
        // downstream step sees the final InputMode in a single pass.
        modeManager.syncForEditor(info, fieldKey)
        suggestions.onEditorInfoChanged(info)
        if (!::keyboardView.isInitialized) return
        keyboardView.exitKaomoji(notify = false)
        keyboardView.theme = KeyboardTheme.from(this)
        keyboardView.onEditorInfo(info)
        ensurePredictor()
        // Retry an earlier failed install/start on the next field focus.
        if (currentSettings.chineseEnabled && inputMode.isChinese) {
            rime.prepare(
                inputMode.chineseSchema,
                currentSettings.fuzzyPinyinEnabled,
                currentSettings.pinyinCorrectionEnabled,
            )
            ensureChinesePredictor()
        }
        // The rotation snapshot is applied after onEditorInfo() has reset the
        // new view; clipboard entries are reloaded first so a restored
        // clipboard page has its records.
        clipboard.syncEntriesToView()
        var restored = navigation.restore(fieldKey)
        if (restored == null && restorePreReset && preResetState != null) {
            // The service can see onStartInputView before onConfigurationChanged
            // (or the view may be rebuilt during super). Fall back to the
            // snapshot taken before this method reset anything.
            keyboardView.restoreUiState(preResetState)
            restored = preResetState
        }
        if (restored?.page == KeyboardPage.EMOJI) {
            emoji.ensureLoaded { data -> keyboardView.setEmojiData(data) }
        }
        suggestions.refresh()
        if (restored != null && restored.page == null) {
            // Shift and the kaomoji strip depend on the candidates that
            // suggestions.refresh() has just installed, so restore them after
            // it; auto-capitalization must not override the saved modifier.
            keyboardView.restoreShift(restored.shiftState, restored.shiftManual)
            if (restored.kaomojiActive &&
                inputMode.isChinese &&
                chineseEligible()
            ) {
                val list = kaomojiList()
                if (list.isNotEmpty()) keyboardView.setKaomojiCandidates(list)
            }
        }
        // Copies made while the keyboard was hidden may have been received by
        // the process-level listener; if the process was restarted, compare the
        // system clipboard with the stored history instead.
        clipboard.syncFromSystem(fromListener = false)
        capsuleInsets.syncVisibility(keyboardView, animate = false)
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int,
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        inputController.onSelectionChanged(newSelStart, newSelEnd)
        val hasLocalComposing = (::chineseInput.isInitialized && chineseInput.isComposing) ||
            (::t9PunctCycler.isInitialized && t9PunctCycler.isActive)
        if (composingSpan.onSelectionUpdate(hasLocalComposing, candidatesStart, candidatesEnd)) {
            if (::t9PunctCycler.isInitialized && t9PunctCycler.isActive) {
                t9PunctCycler.reset()
            }
            if (::chineseInput.isInitialized && chineseInput.isComposing) {
                chineseInput.reset()
                chineseLearning.reset()
            }
        }
        if (keyboardShown) {
            suggestions.refresh()
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        keyboardShown = false
        composingSpan.reset()
        t9PunctCycler.confirm()
        chineseInput.onFinishInputView()
        capsuleInsets.hide()
        if (::keyboardView.isInitialized) {
            keyboardView.dismissToast()
            keyboardView.exitKaomoji(notify = false)
            keyboardView.closeEmojiPage(notify = false)
            keyboardView.closeClipboardPage(notify = false)
            keyboardView.cancelTouch()
        }
        super.onFinishInputView(finishingInput)
    }

    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        capsuleInsets.computeInsets(
            outInsets = outInsets,
            view = if (::keyboardView.isInitialized) keyboardView else null,
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        // Capture rotation-sensitive state before the framework resets or
        // rebuilds the input view inside super.onConfigurationChanged().
        if (::t9PunctCycler.isInitialized) t9PunctCycler.confirm()
        if (::navigation.isInitialized) navigation.onConfigurationChanged()
        if (::chineseInput.isInitialized) chineseInput.onConfigurationChanged()
        super.onConfigurationChanged(newConfig)
        extendWindowIntoCutout()
        if (::keyboardView.isInitialized) {
            keyboardView.theme = KeyboardTheme.from(this)
            capsuleInsets.updateLayout(keyboardView)
        }
    }

    override fun onFinishInput() {
        editorInfo = null
        lastViewFieldKey = null
        inputController.resetSelection()
        composingSpan.reset()
        if (::t9PunctCycler.isInitialized) t9PunctCycler.reset()
        if (::chineseLearning.isInitialized) chineseLearning.reset()
        if (::chineseInput.isInitialized) chineseInput.onFinishInput()
        super.onFinishInput()
    }

    override fun onDestroy() {
        destroyed = true
        Telemetry.flush()
        DebugInjection.detach()
        if (::userDataBridge.isInitialized) UserDataManager.detach(userDataBridge)
        if (::modeManager.isInitialized) modeManager.unregister()
        if (::t9PunctCycler.isInitialized) t9PunctCycler.reset()
        if (::chineseInput.isInitialized) chineseInput.onDestroy()
        if (::navigation.isInitialized) navigation.reset()
        handler.removeCallbacksAndMessages(null)
        background?.shutdown()
        inputSession?.close()
        inputSession = null
        if (::englishHistory.isInitialized) englishHistory.close(async = true)
        if (::chineseHistory.isInitialized) chineseHistory.close(async = true)
        if (::emojiHistory.isInitialized) emojiHistory.close(async = true)
        if (::kaomojiHistory.isInitialized) kaomojiHistory.close(async = true)
        if (::clipboard.isInitialized) clipboard.close(async = true)
        if (::rime.isInitialized) rime.close()
        super.onDestroy()
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    /**
     * Let the IME window paint the keyboard background under the camera
     * cutout. The key content stays in its safe centered area; this only
     * removes the app-colored strip beside it in full-screen apps.
     */
    private fun extendWindowIntoCutout() {
        val wmWindow = window?.window ?: return
        wmWindow.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val attrs = wmWindow.attributes
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else {
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        if (attrs.layoutInDisplayCutoutMode != mode) {
            attrs.layoutInDisplayCutoutMode = mode
            wmWindow.attributes = attrs
        }
    }

    private enum class ChineseCommit { NONE, TYPED_LETTERS, PENDING_CANDIDATE }

    private fun finishTransientInput(
        exitKaomoji: Boolean = true,
        confirmT9Punct: Boolean = true,
        chineseCommit: ChineseCommit = ChineseCommit.NONE,
        resetLearning: Boolean = false,
    ): Boolean {
        if (exitKaomoji && ::keyboardView.isInitialized) {
            keyboardView.exitKaomoji(notify = false)
        }
        if (confirmT9Punct && ::t9PunctCycler.isInitialized) {
            t9PunctCycler.confirm()
        }
        val committed = when (chineseCommit) {
            ChineseCommit.NONE -> false
            ChineseCommit.TYPED_LETTERS -> chineseInput.commitTypedLetters()
            ChineseCommit.PENDING_CANDIDATE -> chineseInput.commitPending()
        }
        if (resetLearning && ::chineseLearning.isInitialized) {
            chineseLearning.reset()
        }
        return committed
    }

    private fun finishComposingForOverlay() {
        finishTransientInput(chineseCommit = ChineseCommit.TYPED_LETTERS)
        suggestions.refresh()
    }

    override fun onChar(text: String) = onChar(text, tapHint = null)

    override fun onChar(text: String, tapHint: PinyinTapHint?) {
        finishTransientInput()
        Telemetry.noteKeystroke()
        if (chineseInput.inputChar(text, tapHint)) {
            suggestions.refresh()
            return
        }
        chineseLearning.reset()
        inputController.commit(text)
        suggestions.refresh()
    }

    override fun onT9Token(token: Char) {
        finishTransientInput()
        Telemetry.noteKeystroke()
        if (chineseInput.inputT9Token(token)) {
            suggestions.refresh()
        }
    }

    override fun onT9PunctuationTap(keyId: String) {
        val set = T9PunctSet.forKeyId(keyId) ?: return
        Telemetry.noteKeystroke()
        val wasChineseComposing = chineseInput.isComposing
        finishTransientInput(
            confirmT9Punct = false,
            chineseCommit = ChineseCommit.PENDING_CANDIDATE,
            resetLearning = true,
        )
        val eligible = chineseEligible()
        t9PunctCycler.tap(set, allowComposing = eligible)
        if (!eligible || wasChineseComposing) {
            suggestions.refresh()
        }
    }

    override fun onT9PunctuationCandidateSelected(text: String) {
        chineseLearning.reset()
        if (!t9PunctCycler.selectCandidate(text)) {
            inputController.commit(text)
        }
        suggestions.refresh()
    }

    override fun onT9PunctuationConfirm() {
        if (t9PunctCycler.confirm()) {
            suggestions.refresh(refreshAutoCaps = false)
        }
    }

    override fun onT9PunctuationPanelExpandedChanged(expanded: Boolean) {
        t9PunctCycler.setPanelExpanded(expanded)
    }

    override fun onChinesePinyinSelected(index: Int) {
        if (!inputMode.isT9) return
        Telemetry.noteKeystroke()
        Telemetry.noteSyllableEffort()
        if (chineseInput.selectPinyin(index)) {
            inputSession?.chineseComposing?.let { state ->
                Telemetry.recordPinyinPick(
                    raw = state.rawBuffer,
                    lockedIndex = state.selectedPinyinIndex,
                    lockedSyllable = state.lockedPinyin.orEmpty(),
                    fromCycle = false,
                )
            }
            suggestions.refresh(refreshAutoCaps = false)
        }
    }

    override fun onChinesePinyinCycle() {
        if (!inputMode.isT9) return
        Telemetry.noteKeystroke()
        Telemetry.noteSyllableEffort()
        if (chineseInput.cyclePinyin()) {
            inputSession?.chineseComposing?.let { state ->
                Telemetry.recordPinyinPick(
                    raw = state.rawBuffer,
                    lockedIndex = state.selectedPinyinIndex,
                    lockedSyllable = state.lockedPinyin.orEmpty(),
                    fromCycle = true,
                )
            }
            suggestions.refresh(refreshAutoCaps = false)
        }
    }

    override fun onAccentChar(text: String) {
        // Tone-marked letters keep typed pinyin as literal text; punctuation
        // variants follow the standard "commit candidate first" rule.
        val commitMode = when {
            !inputMode.isChinese -> ChineseCommit.NONE
            text.any { it.isLetter() } -> ChineseCommit.TYPED_LETTERS
            else -> ChineseCommit.PENDING_CANDIDATE
        }
        finishTransientInput(chineseCommit = commitMode, resetLearning = true)
        inputController.commit(text)
        suggestions.refresh()
    }

    override fun onDelete(): Boolean = onDelete(isRepeat = false)

    override fun onDelete(isRepeat: Boolean): Boolean {
        keyboardView.exitKaomoji(notify = false)
        Telemetry.noteKeystroke()
        val lockedBefore = inputSession?.chineseComposing?.lockedPinyin
        if (t9PunctCycler.backspace()) {
            // 删的是标点循环面板，不是编辑器文本：记 composing，别污染 cjk 密度。
            if (!isRepeat) Telemetry.recordUndo("", "composing")
            suggestions.refresh()
            return true
        }
        if (chineseInput.delete(isRepeat = isRepeat)) {
            // 取消 T9 音节锁 vs 普通删拼音，分开记，负反馈才有区分度。
            if (!isRepeat) {
                val lockedAfter = inputSession?.chineseComposing?.lockedPinyin
                val kind = if (syllableCount(lockedAfter) < syllableCount(lockedBefore)) {
                    "syllable_unlock"
                } else {
                    "composing"
                }
                Telemetry.recordUndo("", kind)
            }
            suggestions.refresh()
            return true
        }
        chineseLearning.reset()
        // 埋点：抓退格实际删掉的文本，作为负反馈信号；连按只在第一下采样，避免刷盘。
        val beforeDelete = if (!isRepeat && allowsPersonalizedLearning()) {
            currentInputConnection?.getTextBeforeCursor(UNDO_CONTEXT, 0)?.toString()
        } else {
            null
        }
        val deleted = inputController.delete(editorInfo, isRepeat = isRepeat)
        if (deleted && beforeDelete != null) {
            val afterDelete = currentInputConnection?.getTextBeforeCursor(UNDO_CONTEXT, 0)?.toString().orEmpty()
            recordUndoFrom(beforeDelete, afterDelete)
        }
        suggestions.refresh()
        return deleted
    }

    /** T9 锁定音节数：`"mi'gao"` → 2，`"~mi"` → 1，null → 0。 */
    private fun syllableCount(spec: String?): Int {
        if (spec.isNullOrEmpty()) return 0
        return spec.count { it == '\'' } + 1
    }

    /**
     * 反推被删掉的片段：删前光标前文本 = 前缀 + 被删内容，删后 = 前缀。
     * 选区整段删除时前缀匹配不上，退化成只记最后一个字（不影响负反馈判读）。
     */
    private fun recordUndoFrom(beforeDelete: String, afterDelete: String) {
        val removed = when {
            beforeDelete.endsWith(afterDelete) && beforeDelete.length > afterDelete.length ->
                beforeDelete.substring(0, beforeDelete.length - afterDelete.length)
            beforeDelete.isNotEmpty() -> beforeDelete.takeLast(1)
            else -> return
        }
        if (removed.isBlank()) return
        val kind = when {
            removed.length > 4 -> "bulk"
            removed.any { it in '\u3400'..'\u4DBF' || it in '\u4E00'..'\u9FFF' } -> "cjk"
            else -> "backspace"
        }
        Telemetry.recordUndo(deleted = removed, kind = kind)
    }

    override fun onDeleteRepeatEnded() {
        if (destroyed || !keyboardShown) return
        chineseInput.finishDeleteRepeat()
        suggestions.refresh()
    }

    override fun onSpace() {
        finishTransientInput()
        Telemetry.noteKeystroke()
        if (chineseInput.space()) {
            suggestions.refresh()
            return
        }
        chineseLearning.reset()
        // Capture the word before the space so local learning sees it.
        if (inputMode == InputMode.ENGLISH && allowsPersonalizedLearning()) {
            inputSession?.recordWordBefore(
                currentInputConnection?.getTextBeforeCursor(
                    tuning.input.beforeContextChars,
                    0,
                ),
            )
        }
        inputController.space()
        suggestions.refresh()
    }

    override fun onReturn() {
        // Capture Chinese input state before commitTypedLetters() clears composing.
        val inChineseInputState = keyboardView.isChineseInputState()
        val committedPinyin = finishTransientInput(
            chineseCommit = ChineseCommit.TYPED_LETTERS,
            resetLearning = true,
        )
        // Chinese composing state (across letters, numbers, and symbols pages)
        // turns Return into iOS's 确认 key: commit only the typed letters with no
        // candidate, no editor action, and no newline, staying on the current page.
        if (inChineseInputState && committedPinyin) {
            suggestions.refresh()
            return
        }
        inputController.performReturn(editorInfo)
        suggestions.refresh()
    }

    override fun onLanguageSwitch() {
        modeManager.onLanguageSwitch()
    }

    override fun onEmojiMenuSelected() {
        // The emoji page has no composing/candidate UI; follow the 确认 rule.
        finishComposingForOverlay()
        capsuleInsets.hide()
        keyboardView.showEmojiPage()
        emoji.ensureLoaded { data -> keyboardView.setEmojiData(data) }
    }

    override fun onClipboardMenuSelected() {
        // The clipboard page has no composing UI; follow the 确认 rule.
        finishComposingForOverlay()
        capsuleInsets.hide()
        clipboard.syncEntriesToView()
        keyboardView.showClipboardPage()
    }

    override fun onHideKeyboardMenuSelected() {
        finishComposingForOverlay()
        capsuleInsets.hide()
        requestHideSelf(0)
    }

    override fun onEmoji(text: String) {
        Telemetry.noteKeystroke()
        chineseLearning.reset()
        if (allowsPersonalizedLearning()) {
            emojiHistory.record(text)
            keyboardView.setEmojiHistory(emojiHistory.sorted())
        }
        inputController.commit(text)
    }

    override fun onEmojiPageClosed() {
        suggestions.refresh()
        capsuleInsets.syncVisibility(
            if (::keyboardView.isInitialized) keyboardView else null,
            animate = true,
        )
    }

    override fun onClipboardEntry(text: String) {
        Telemetry.noteKeystroke()
        chineseLearning.reset()
        clipboard.consumePendingCapsuleIfMatches(text)
        // The page stays open so several records can be inserted in a row.
        inputController.commit(text)
    }

    override fun onClipboardClear(tab: ClipboardTab) {
        clipboard.clearTab(tab)
    }

    override fun onClipboardDelete(tab: ClipboardTab, text: String) {
        clipboard.deleteItem(tab, text)
    }

    override fun onClipboardFavorite(text: String) {
        clipboard.addFavorite(text)
    }

    override fun onClipboardMoveFavorite(text: String, delta: Int) {
        clipboard.moveFavorite(text, delta)
    }

    override fun onClipboardPageClosed() {
        suggestions.refresh()
        capsuleInsets.syncVisibility(
            if (::keyboardView.isInitialized) keyboardView else null,
            animate = true,
        )
    }

    private fun onClipboardCapsulePaste(text: String) {
        clipboard.consumePendingCapsule()
        capsuleInsets.hide()
        finishTransientInput(
            chineseCommit = ChineseCommit.PENDING_CANDIDATE,
            resetLearning = true,
        )
        inputController.commit(text)
        suggestions.refresh()
    }

    private fun onClipboardCapsuleDismiss() {
        clipboard.consumePendingCapsule()
        capsuleInsets.hide()
    }

    override fun onKaomoji() {
        if (!inputMode.isChinese || !chineseEligible()) return
        // Entering the picker follows the punctuation jump rule: commit the
        // first candidate if composing, with no editor action or newline.
        finishTransientInput(exitKaomoji = false, chineseCommit = ChineseCommit.PENDING_CANDIDATE)
        val list = kaomojiList()
        if (list.isEmpty()) return
        keyboardView.setKaomojiCandidates(list)
        suggestions.refresh()
    }

    override fun onKaomojiSelected(text: String) {
        Telemetry.noteKeystroke()
        chineseLearning.reset()
        if (allowsPersonalizedLearning() && ::kaomojiHistory.isInitialized) {
            kaomojiHistory.record(text)
        }
        inputController.commit(text)
        keyboardView.exitKaomoji(notify = false)
        suggestions.refresh()
    }

    override fun onKaomojiClosed() {
        suggestions.refresh()
    }

    override fun onMoveCursor(direction: Int) {
        val committedPinyin = finishTransientInput(
            chineseCommit = ChineseCommit.TYPED_LETTERS,
            resetLearning = true,
        )
        val moved = inputController.moveCursor(direction, editorInfo)
        if (committedPinyin || moved) {
            suggestions.refresh()
        }
    }

    override fun onTrackpadEnded() {
        if (destroyed || !keyboardShown) return
        suggestions.refresh()
    }

    override fun onSuggestion(index: Int) {
        if (inputMode != InputMode.ENGLISH) return
        val session = inputSession ?: return
        val suggestion = session.takeSuggestion(index) ?: return
        inputController.commitSuggestion(suggestion)
        suggestion.learnWord?.let { session.recordCommitted(it, suggestion.previousWord) }
        suggestions.refresh()
    }

    override fun onCandidate(index: Int) {
        // Clear editor-observed composing flag before prefix commit so any
        // transient candidatesStart = -1 callback on non-batching editors
        // cannot wipe the remaining composition.
        Telemetry.noteKeystroke()
        composingSpan.reset()
        if (!chineseInput.selectCandidate(index)) return
        suggestions.refresh()
    }

    override fun onChinesePredictionSelected(text: String) {
        if (!inputMode.isChinese) return
        Telemetry.noteKeystroke()
        finishTransientInput()
        val learningAllowed = allowsPersonalizedLearning()
        val before = if (learningAllowed) {
            currentInputConnection?.getTextBeforeCursor(
                ChinesePredictor.CONTEXT_CHARS,
                0,
            )
        } else {
            null
        }
        inputController.commit(text)
        chineseLearning.onChineseCommitted(
            committed = text,
            contextBeforeWord = before,
            fromPrediction = true,
            learningAllowed = learningAllowed,
        )
        // 联想词上屏：没有候选列表，selIndex 记 -1，便于单独统计"点联想"占比。
        Telemetry.recordCommit(
            Telemetry.CommitEvent(
                composing = "",
                candidates = emptyList(),
                selIndex = -1,
                committed = text,
                prefixCommit = false,
                fromPrediction = true,
            ),
        )
        suggestions.refresh()
    }

    override fun onPlaneChanged() {
        if (inputMode.isChinese) {
            suggestions.refresh(refreshAutoCaps = false)
        }
    }

    override fun onShiftStateChanged() {
        suggestions.refresh(refreshAutoCaps = false)
    }

    private fun createModeManagerHost(): InputModeManager.Host =
        object : InputModeManager.Host {
            override fun currentEditorInfo(): EditorInfo? = editorInfo

            override fun applySettingsToView(settings: KeyboardSettings) {
                if (::keyboardView.isInitialized) {
                    keyboardView.setSettings(settings)
                }
                val fuzzyChanged = appliedFuzzyPinyin != null &&
                    appliedFuzzyPinyin != settings.fuzzyPinyinEnabled
                appliedFuzzyPinyin = settings.fuzzyPinyinEnabled
                val correctionChanged = appliedPinyinCorrection != null &&
                    appliedPinyinCorrection != settings.pinyinCorrectionEnabled
                appliedPinyinCorrection = settings.pinyinCorrectionEnabled
                val activeSchemaAffected = fuzzyChanged || (correctionChanged && !inputMode.isT9)
                if (activeSchemaAffected && ::chineseInput.isInitialized && chineseInput.isComposing) {
                    finishTransientInput(chineseCommit = ChineseCommit.TYPED_LETTERS)
                }
                inputSession?.let { session ->
                    val targetSchema = if (inputMode.isChinese) inputMode.chineseSchema else session.chineseSchema
                    session.configureChinese(
                        targetSchema,
                        settings.fuzzyPinyinEnabled,
                        settings.pinyinCorrectionEnabled,
                    )
                }
                if (activeSchemaAffected && keyboardShown && inputMode.isChinese) {
                    suggestions.refresh(refreshAutoCaps = false)
                }
                if (::clipboard.isInitialized) {
                    clipboard.onCapsuleSettingChanged(settings.clipboardCapsuleEnabled)
                }
                capsuleInsets.onSettingChanged(settings.clipboardCapsuleEnabled)
            }

            override fun onChineseEnabledTurnedOn() {
                if (::rime.isInitialized) rime.ensureAssets()
            }

            override fun onModeResolvedSilently(mode: InputMode) {
                if (mode.isChinese) {
                    inputSession?.setChineseSchema(mode.chineseSchema)
                }
            }

            override fun onBeforeModeSwitch() {
                // Same rule as Return: typed letters go to the editor,
                // unselected candidate is discarded.
                finishTransientInput(
                    chineseCommit = if (::chineseInput.isInitialized) {
                        ChineseCommit.TYPED_LETTERS
                    } else {
                        ChineseCommit.NONE
                    },
                    resetLearning = true,
                )
                if (::chineseInput.isInitialized) {
                    chineseInput.reset()
                }
            }

            override fun onAfterModeSwitch(mode: InputMode, refreshSuggestions: Boolean) {
                if (::keyboardView.isInitialized) {
                    keyboardView.setInputMode(mode)
                }
                if (mode.isChinese) {
                    inputSession?.configureChinese(
                        mode.chineseSchema,
                        currentSettings.fuzzyPinyinEnabled,
                        currentSettings.pinyinCorrectionEnabled,
                    )
                    if (::rime.isInitialized) {
                        rime.clearError()
                        rime.prepare(
                            mode.chineseSchema,
                            currentSettings.fuzzyPinyinEnabled,
                            currentSettings.pinyinCorrectionEnabled,
                        )
                    }
                    ensureChinesePredictor()
                }
                if (refreshSuggestions && ::suggestions.isInitialized && ::keyboardView.isInitialized) {
                    suggestions.refresh()
                }
            }
        }

    private fun createUserDataBridgeHost(): UserDataServiceBridge.Host =
        object : UserDataServiceBridge.Host {
            override val isDestroyed: Boolean get() = destroyed
            override val isKeyboardShown: Boolean get() = keyboardShown
            override val inputMode: InputMode get() = this@DeepKeyService.inputMode
            override val fuzzyPinyinEnabled: Boolean get() = currentSettings.fuzzyPinyinEnabled
            override val pinyinCorrectionEnabled: Boolean get() = currentSettings.pinyinCorrectionEnabled

            override fun prepareChineseEngineReset() {
                chineseLearning.reset()
                chineseInput.commitTypedLetters()
                chineseInput.reset()
                composingSpan.reset()
                rime.cancelPending()
                inputSession?.replaceChineseEngine(PendingChineseEngine(inputMode.chineseSchema))
                suggestions.refresh(refreshAutoCaps = false)
            }

            override fun refreshSuggestions() {
                suggestions.refresh(refreshAutoCaps = false)
            }

            override fun clearEmojiHistoryInView() {
                if (::keyboardView.isInitialized) {
                    keyboardView.setEmojiHistory(emptyList())
                }
            }

            override fun refreshKaomojiIfActive() {
                this@DeepKeyService.refreshKaomojiIfActive()
            }
        }

    private fun createT9PunctCyclerHost(): T9PunctuationCycler.Host =
        object : T9PunctuationCycler.Host {
            override fun scheduleTimeout(delayMs: Long, action: () -> Unit) {
                cancelTimeout()
                val runnable = Runnable {
                    t9PunctTimeout = null
                    action()
                    if (!destroyed && keyboardShown && ::suggestions.isInitialized) {
                        suggestions.refresh(refreshAutoCaps = false)
                    }
                }
                t9PunctTimeout = runnable
                handler.postDelayed(runnable, delayMs)
            }

            override fun cancelTimeout() {
                t9PunctTimeout?.let(handler::removeCallbacks)
                t9PunctTimeout = null
            }

            override fun setComposingPunctuation(text: String) {
                inputController.setComposingText(text)
            }

            override fun commitReplacement(text: String) {
                composingSpan.reset()
                inputController.commit(text)
            }

            override fun finishComposingPunctuation() {
                composingSpan.reset()
                inputController.finishComposing()
            }

            override fun clearComposingPunctuation() {
                composingSpan.reset()
                inputController.clearComposing()
            }

            override fun onStateChanged(activeKeyId: String?, stripCandidates: List<String>?) {
                if (::keyboardView.isInitialized) {
                    keyboardView.setT9PunctuationState(activeKeyId, stripCandidates)
                }
            }
        }

    private fun refreshKaomojiIfActive() {
        if (::keyboardView.isInitialized && keyboardView.isKaomojiActive) {
            val list = kaomojiList()
            if (list.isNotEmpty()) keyboardView.setKaomojiCandidates(list)
        }
    }

    private fun ensureChinesePredictor() {
        if (destroyed || chinesePredictor != null) return
        chinesePrediction.ensureLoaded { predictor ->
            if (destroyed) return@ensureLoaded
            chinesePredictor = predictor
            if (inputMode.isChinese && keyboardShown) {
                suggestions.refresh(refreshAutoCaps = false)
            }
        }
    }

    private fun ensurePredictor() {
        val session = inputSession ?: return
        if (destroyed || session.hasEnglishPredictor) return
        prediction.ensureLoaded { predictor ->
            if (destroyed || !predictor.isReady) return@ensureLoaded
            val currentSession = inputSession ?: return@ensureLoaded
            currentSession.setPredictor(predictor)
            editorInfo?.let(currentSession::updateEditorPolicy)
            if (keyboardShown) {
                suggestions.refresh(refreshAutoCaps = false)
            }
        }
    }

    private fun rimeErrorText(error: RimeAssets.Error): String = when (error) {
        RimeAssets.Error.NO_SPACE -> KeyboardStrings.rimeNoSpace(RimeAssets.requiredSpaceMb(this))
        RimeAssets.Error.UNSUPPORTED -> KeyboardStrings.RIME_UNSUPPORTED
        RimeAssets.Error.VERSION_MISMATCH -> KeyboardStrings.RIME_VERSION_MISMATCH
        RimeAssets.Error.EXTRACT_FAILED -> KeyboardStrings.RIME_EXTRACT_FAILED
    }

    private fun backgroundExecutor(): ExecutorService {
        background?.let { return it }
        return ThreadPoolExecutor(
            1,
            1,
            30L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(),
        ) { runnable ->
            Thread(runnable, "engine-loader").apply { isDaemon = true }
        }.apply {
            allowCoreThreadTimeOut(true)
        }.also { background = it }
    }

    private fun appVersionName(): String =
        StoragePaths.appVersionName(this, fallback = "0")

    private fun chineseEligible(): Boolean =
        editorInfo?.let { SuggestionEligibility.allowsChinese(it.inputType, it.imeOptions) } == true

    private fun allowsPersonalizedLearning(): Boolean =
        editorInfo?.let {
            SuggestionEligibility.allowsPersonalizedLearning(it.inputType, it.imeOptions)
        } == true

    private fun kaomojiList(): List<String> {
        val catalog = kaomoji ?: KaomojiRepository.load(this).also { loaded ->
            if (loaded.isNotEmpty()) kaomoji = loaded
        }
        return if (::kaomojiHistory.isInitialized) {
            kaomojiHistory.orderCatalog(catalog)
        } else {
            catalog
        }
    }
}
