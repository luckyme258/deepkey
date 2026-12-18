package com.copydeep.deepkey.ime

import android.os.Handler
import com.copydeep.deepkey.ime.chinese.ComposingState
import com.copydeep.deepkey.ime.chinese.PinyinTapHint
import com.copydeep.deepkey.ime.prediction.ChineseLearningTracker
import com.copydeep.deepkey.ime.prediction.ChinesePredictor
import com.copydeep.deepkey.ime.telemetry.Telemetry
import com.copydeep.deepkey.keyboard.KeyboardView

/**
 * Owns Chinese composing: input, candidate selection, commit rules, and the
 * snapshot used to survive an input-view recreation during rotation.
 *
 * The service keeps lifecycle/prediction wiring; this controller keeps every
 * branch that differs between English and Chinese in one testable place.
 */
class ChineseInputController(
    private val editor: InputController,
    private val viewProvider: () -> KeyboardView?,
    private val sessionProvider: () -> InputSession?,
    private val handler: Handler,
    private val settleMs: Long,
    private val isChineseMode: () -> Boolean,
    private val canCompose: () -> Boolean,
    private val textBeforeCursor: (Int) -> CharSequence?,
    private val onWordCommitted: (committed: String, contextBeforeWord: CharSequence?) -> Unit = { _, _ -> },
    private val isLearningAllowed: () -> Boolean = { true },
    private val onComposingSpanEnded: () -> Unit = {},
    private val onCommitRecorded: (Telemetry.CommitEvent) -> Unit = {},
) {

    private var currentFieldKey: EditorFieldKey? = null
    private var pendingComposition: ComposingState? = null
    private var pendingFieldKey: EditorFieldKey? = null
    private var lastComposingText: String? = null
    private var configurationChangeInProgress = false

    /**
     * 前缀上屏（T9 锁音节最常见）累计的片段：只用于后续拼成完整词，
     * **绝不**单独进学习层。上限 [MAX_PARTIAL_CHARS] 字，超出丢弃以防串词。
     */
    private var pendingPartial: String = ""

    private val clearConfigurationChange = Runnable {
        configurationChangeInProgress = false
    }

    private val clearPendingComposition = Runnable {
        clearPending()
    }

    val isComposing: Boolean
        get() = sessionProvider()?.chineseComposing != null

    /**
     * Handles a lowercase letter while composing; returns false for uppercase
     * letters, punctuation, and numbers.
     */
    fun inputChar(text: String, tapHint: PinyinTapHint? = null): Boolean {
        if (!isChineseMode() || !canCompose()) return false
        val session = sessionProvider() ?: return false
        return when (classifyInput(text)) {
            InputAction.PINYIN_LETTER -> {
                updateComposing(session.inputChinese(text[0], tapHint))
                true
            }
            InputAction.UPPERCASE_LITERAL -> {
                // Uppercase letters commit directly as literal Latin characters;
                // keep any pending pinyin letters intact (e.g. "iOS", "macOS")
                // rather than replacing them with a Chinese candidate.
                commitTypedLetters()
                false
            }
            InputAction.NON_LETTER -> {
                // Punctuation and numbers commit the pending candidate first.
                commitPending()
                false
            }
        }
    }

    /** T9-0 探针：JVM 单测里 android.util.Log 是会抛的桩，吞掉避免测试红。 */
    private fun probe(message: String) {
        try {
            android.util.Log.i("RimeT9Probe", message)
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Handles a T9 composing token (`2`–`9` key tap, exact `a`–`z` flick/long-press,
     * or `'` syllable delimiter). Kept separate from [inputChar] so literal digits
     * and apostrophes on numbers/symbols pages never enter T9 composing.
     */
    fun inputT9Token(token: Char): Boolean {
        if (!isChineseMode() || !canCompose()) return false
        val session = sessionProvider() ?: return false
        updateComposing(session.inputChinese(token))
        return true
    }

    /** Toggles locking the T9 first-syllable pinyin option at [index]. */
    fun selectPinyin(index: Int): Boolean {
        // T9-0 探针：锁音节到底是哪一道守卫挡掉的，必须让程序自己说。
        val chinese = isChineseMode()
        val can = canCompose()
        val session = sessionProvider()
        probe("selectPinyin idx=$index chinese=$chinese canCompose=$can session=${session != null} " +
            "composing=${session?.chineseComposing != null}")
        if (!chinese || !can) return false
        if (session == null) return false
        if (session.chineseComposing == null) return false
        updateComposing(session.selectChinesePinyin(index))
        return true
    }

    /** Cycles T9 first-syllable pinyin options via「选拼音」. */
    fun cyclePinyin(): Boolean {
        if (!isChineseMode() || !canCompose()) return false
        val session = sessionProvider() ?: return false
        if (session.chineseComposing == null) return false
        updateComposing(session.cycleChinesePinyin())
        return true
    }

    /** Returns true when the backspace was consumed by the pinyin buffer. */
    fun delete(isRepeat: Boolean = false): Boolean {
        if (!isChineseMode()) return false
        val session = sessionProvider() ?: return false
        if (session.chineseComposing == null) return false
        updateComposing(session.deleteChinese(deferQuery = isRepeat))
        return true
    }

    /** Triggers the deferred post-repeat candidate refresh on Delete release. */
    fun finishDeleteRepeat(): Boolean {
        if (!isChineseMode()) return false
        val session = sessionProvider() ?: return false
        if (session.chineseComposing == null) return false
        updateComposing(session.flushChineseDelete())
        return true
    }

    /** Commits the current candidate (Space). */
    fun space(): Boolean = commitPending()

    /**
     * Ends composing with the typed letters kept as literal text, without
     * committing a candidate. This matches the editor's focus-loss behaviour
     * and is used by Return, the language switch and accent selection.
     */
    fun commitTypedLetters(): Boolean {
        if (!isChineseMode()) return false
        val session = sessionProvider() ?: return false
        val literal = session.chineseLiteralText() ?: return false
        if (literal.isEmpty()) return false
        if (literal != lastComposingText) {
            editor.setComposingText(literal)
        }
        // finishComposingText keeps the marked pinyin in the editor and ends
        // the composition; resetting the engine drops its unused candidates.
        onComposingSpanEnded()
        lastComposingText = null
        pendingPartial = ""
        editor.finishComposing()
        session.resetChinese()
        clearPending()
        return true
    }

    fun selectCandidate(index: Int): Boolean {
        if (!isChineseMode()) return false
        val session = sessionProvider() ?: return false
        val composingBefore = session.chineseComposing
        val selection = session.selectChineseCandidate(index) ?: return false
        val state = selection.state
        val hasRemaining = state != null && state.text.isNotEmpty()
        onComposingSpanEnded()
        if (selection.committed.isNotEmpty() && hasRemaining) {
            // Keep prefix commit + remaining composing span inside one batch
            // edit so the editor emits a single selection update instead of a
            // transient candidatesStart = -1 callback.
            editor.batchEdit {
                editor.commit(selection.committed)
                editor.setComposingText(state!!.text)
            }
            lastComposingText = state!!.text
            remember(state)
            // 前缀上屏不是词边界：只累计，等剩余部分选完再学整词。
            notifyPartial(selection.committed)
        } else {
            if (selection.committed.isNotEmpty()) {
                editor.commit(selection.committed)
                notifyCommitted(selection.committed)
            }
            if (hasRemaining) {
                editor.setComposingText(state!!.text)
                lastComposingText = state.text
                remember(state)
            } else {
                // commit() already terminated the composing span; only clear if nothing was committed.
                if (selection.committed.isEmpty()) editor.clearComposing()
                lastComposingText = null
                clearPending()
            }
        }
        recordCommit(
            composing = composingBefore,
            selIndex = index,
            committed = selection.committed,
            prefixCommit = hasRemaining,
            fromPrediction = false,
        )
        return true
    }

    /** Commits the current default candidate (Space, punctuation/symbol jump keys, `^_^`). */
    fun commitPending(): Boolean {
        if (!isChineseMode()) return false
        val session = sessionProvider() ?: return false
        val composingBefore = session.chineseComposing ?: return false
        val text = session.commitChinese() ?: return false
        onComposingSpanEnded()
        lastComposingText = null
        editor.commit(text)
        clearPending()
        notifyCommitted(text)
        // 空格上屏等价于选第 1 个候选
        recordCommit(
            composing = composingBefore,
            selIndex = 0,
            committed = text,
            prefixCommit = false,
            fromPrediction = false,
        )
        return true
    }

    /** 埋点：把一次上屏的上下文交给服务层落盘（隐私判定在服务层统一做）。 */
    private fun recordCommit(
        composing: ComposingState?,
        selIndex: Int,
        committed: String,
        prefixCommit: Boolean,
        fromPrediction: Boolean,
    ) {
        if (committed.isEmpty()) return
        onCommitRecorded(
            Telemetry.CommitEvent(
                composing = composing?.text.orEmpty(),
                candidates = composing?.candidates.orEmpty(),
                selIndex = selIndex,
                committed = committed,
                prefixCommit = prefixCommit,
                fromPrediction = fromPrediction,
            ),
        )
    }

    private fun notifyCommitted(committed: String, trailingComposing: String = "") {
        if (!isLearningAllowed()) {
            pendingPartial = ""
            return
        }
        // 把之前的前缀片段拼回整词再学，避免 T9 锁音节产生 1 字碎片。
        val merged = pendingPartial + committed
        pendingPartial = ""
        if (merged.isEmpty()) return
        val after = textBeforeCursor(
            merged.length + trailingComposing.length + ChinesePredictor.CONTEXT_CHARS,
        )
        val before = extractContextBeforeCommit(after, merged, trailingComposing) ?: return
        onWordCommitted(merged, before)
    }

    /** 前缀上屏：只累计片段，不产生学习事件。 */
    private fun notifyPartial(committed: String) {
        if (!isLearningAllowed() || committed.isEmpty()) return
        pendingPartial = (pendingPartial + committed).take(MAX_PARTIAL_CHARS)
    }

    fun onStartInputView(fieldKey: EditorFieldKey, restarting: Boolean = false) {
        val session = sessionProvider()
        val sessionState = session?.chineseComposing
        val pending = pendingComposition?.takeIf { pendingFieldKey == fieldKey }
        val isRotationOrRestart = configurationChangeInProgress || restarting
        val preserve = isRotationOrRestart &&
            fieldKey == currentFieldKey &&
            (sessionState != null || pending != null)

        if (!preserve) {
            session?.resetChinese()
            lastComposingText = null
            pendingPartial = ""
            clearPending()
        }
        currentFieldKey = fieldKey

        if (isChineseMode() && preserve) {
            restore(fieldKey, sessionState, pending)
        }
    }

    fun onConfigurationChanged() {
        configurationChangeInProgress = true
        handler.removeCallbacks(clearPendingComposition)
        handler.removeCallbacks(clearConfigurationChange)
        handler.postDelayed(clearConfigurationChange, settleMs)
        sessionProvider()?.chineseComposing?.let { state ->
            pendingComposition = state
            pendingFieldKey = currentFieldKey
        }
    }

    fun onFinishInputView() {
        // A rotation recreates the input view; keep the marked text so the
        // next start can show the same candidates instead of committing pinyin.
        if (configurationChangeInProgress) return
        onComposingSpanEnded()
        lastComposingText = null
        pendingPartial = ""
        editor.finishComposing()
        sessionProvider()?.resetChinese()
        if (isChineseMode()) showCandidates(emptyList())
        schedulePendingClear()
    }

    fun onFinishInput() {
        if (!configurationChangeInProgress) schedulePendingClear()
    }

    /**
     * Rime became ready; seamlessly restore any pinyin buffered while the
     * placeholder engine was active so the user gets real candidates without
     * losing typed letters.
     */
    fun onEngineReady(bufferedPinyin: String?, lockedPinyin: String? = null) {
        val session = sessionProvider()
        if (!bufferedPinyin.isNullOrEmpty() && isChineseMode() && canCompose() && session != null) {
            val restored = session.restoreChinese(bufferedPinyin, lockedPinyin)
            if (restored != null && restored.text.isNotEmpty()) {
                editor.setComposingText(restored.text)
                lastComposingText = restored.text
                remember(restored)
            }
        }
    }

    /**
     * Syncs the editor composing span and rotation snapshot when an async Rime
     * query completes on the main thread. Skips redundant `setComposingText`
     * IPCs when the visible composing text is unchanged (the common QWERTY case).
     */
    fun onAsyncComposingUpdated(state: ComposingState) {
        if (!isChineseMode() || !isComposing || state.text.isEmpty()) return
        if (state.text != lastComposingText) {
            editor.setComposingText(state.text)
            lastComposingText = state.text
        }
        remember(state)
    }

    /** Language switch or a full keyboard reset. */
    fun reset() {
        configurationChangeInProgress = false
        handler.removeCallbacks(clearConfigurationChange)
        sessionProvider()?.resetChinese()
        lastComposingText = null
        pendingPartial = ""
        clearPending()
    }

    fun onDestroy() {
        handler.removeCallbacks(clearConfigurationChange)
        handler.removeCallbacks(clearPendingComposition)
        pendingPartial = ""
        clearPending()
    }

    private fun updateComposing(state: ComposingState?) {
        if (state == null || state.text.isEmpty()) {
            onComposingSpanEnded()
            lastComposingText = null
            pendingPartial = ""
            editor.clearComposing()
            clearPending()
        } else {
            if (state.text != lastComposingText) {
                editor.setComposingText(state.text)
                lastComposingText = state.text
            }
            remember(state)
        }
    }

    private fun remember(state: ComposingState?) {
        if (state != null && state.text.isNotEmpty()) {
            pendingComposition = state
            pendingFieldKey = currentFieldKey
            handler.removeCallbacks(clearPendingComposition)
        } else {
            clearPending()
        }
    }

    private fun clearPending() {
        pendingComposition = null
        pendingFieldKey = null
        handler.removeCallbacks(clearPendingComposition)
    }

    /** Keeps the snapshot briefly so a rotation that starts with a finish works. */
    private fun schedulePendingClear() {
        handler.removeCallbacks(clearPendingComposition)
        handler.postDelayed(clearPendingComposition, settleMs)
    }

    /**
     * Re-attaches the last Chinese composition after an orientation change.
     * The Rime session normally survives, but [InputSession.restoreChinese]
     * rebuilds it if the system recreated the input view.
     */
    private fun restore(
        fieldKey: EditorFieldKey,
        sessionState: ComposingState?,
        pending: ComposingState?,
    ) {
        val session = sessionProvider() ?: return
        val state = sessionState ?: pending?.let {
            session.restoreChinese(it.rawBuffer, it.lockedPinyin)
        }
        if (state == null || state.text.isEmpty()) {
            lastComposingText = null
            clearPending()
            return
        }
        val before = textBeforeCursor(state.text.length)?.toString()
        if (before != state.text) {
            // The field/cursor changed while rotating; do not resurrect text.
            session.resetChinese()
            lastComposingText = null
            clearPending()
            return
        }
        editor.replaceWithComposing(state.text)
        lastComposingText = state.text
        pendingComposition = state
        pendingFieldKey = fieldKey
        configurationChangeInProgress = true
        handler.removeCallbacks(clearPendingComposition)
        handler.removeCallbacks(clearConfigurationChange)
        handler.postDelayed(clearConfigurationChange, settleMs)
    }

    private fun showCandidates(candidates: List<String>) {
        viewProvider()?.setChineseCandidates(candidates)
    }

    internal enum class InputAction {
        PINYIN_LETTER,
        UPPERCASE_LITERAL,
        NON_LETTER,
    }

    internal companion object {
        /** 前缀片段上限：超过 4 字说明不是"锁一个音节"，丢弃以免串词。 */
        private const val MAX_PARTIAL_CHARS = 4
        fun extractContextBeforeCommit(
            after: CharSequence?,
            committed: String,
            trailingComposing: String = "",
        ): CharSequence? {
            val afterCommitted = if (trailingComposing.isEmpty()) {
                after
            } else {
                ChineseLearningTracker.stripCommittedSuffix(after, trailingComposing) ?: return null
            }
            return ChineseLearningTracker.stripCommittedSuffix(afterCommitted, committed)
        }

        fun classifyInput(text: String): InputAction {
            val ch = text.singleOrNull() ?: return InputAction.NON_LETTER
            return when (ch) {
                in 'a'..'z' -> InputAction.PINYIN_LETTER
                in 'A'..'Z' -> InputAction.UPPERCASE_LITERAL
                else -> InputAction.NON_LETTER
            }
        }
    }
}
