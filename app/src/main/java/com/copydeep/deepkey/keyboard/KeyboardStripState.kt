package com.copydeep.deepkey.keyboard

import com.copydeep.deepkey.keyboard.t9.T9Page
import com.copydeep.deepkey.keyboard.tuning.KeyboardStrings

/**
 * Owns the candidate strip mode/ownership state, Return key label/action
 * override state, Chinese composing flag, and strip-item dispatch for
 * [KeyboardView].
 */
internal class KeyboardStripState(
    private val view: KeyboardView,
) {
    private enum class StripOwner { NONE, KAOMOJI, T9_PUNCTUATION }

    var returnLabel: String? = null
        private set
    var returnActive: Boolean = false
        private set

    /** Field-level Return state before the Chinese composing 确认 override. */
    private var baseReturnLabel: String? = null
    private var baseReturnActive: Boolean = false

    var suggestionBarVisible: Boolean = false
        private set
    var suggestions: List<String> = emptyList()
        private set
    var stripMode: KeyboardView.StripMode = KeyboardView.StripMode.QUICKTYPE
        private set

    private var stripOwner: StripOwner = StripOwner.NONE
    val kaomojiActive: Boolean get() = stripOwner == StripOwner.KAOMOJI
    val t9PunctuationStripActive: Boolean get() = stripOwner == StripOwner.T9_PUNCTUATION

    var t9ActivePunctKeyId: String? = null
        private set

    /** True while the Chinese engine has an active pinyin composition. */
    var chineseComposingActive: Boolean = false
        private set

    var preserveExpandedPanelOnNextUpdate: Boolean = false

    fun resetForEditor() {
        chineseComposingActive = false
        stripOwner = StripOwner.NONE
        t9ActivePunctKeyId = null
        preserveExpandedPanelOnNextUpdate = false
        view.t9PinyinBar.setOptions(emptyList(), -1, null)
        suggestions = emptyList()
        stripMode = if (view.inputMode.isChinese) {
            KeyboardView.StripMode.CHINESE
        } else {
            KeyboardView.StripMode.QUICKTYPE
        }
        view.candidateLayouts.invalidate()
        view.candidates.onItemsChanged(selectFirst = false, changed = true)
        view.t9LandscapePanel.onCandidatesChanged()
    }

    fun resetForInputMode() {
        chineseComposingActive = false
        stripOwner = StripOwner.NONE
        t9ActivePunctKeyId = null
        preserveExpandedPanelOnNextUpdate = false
        view.t9PinyinBar.setOptions(emptyList(), -1, null)
        resetReturnKey()
        suggestions = emptyList()
        stripMode = if (view.inputMode.isChinese) {
            KeyboardView.StripMode.CHINESE
        } else {
            KeyboardView.StripMode.QUICKTYPE
        }
        view.candidateLayouts.invalidate()
        view.candidates.onItemsChanged(selectFirst = false, changed = true)
        view.t9LandscapePanel.onCandidatesChanged()
    }

    fun setReturnKey(label: String, active: Boolean) {
        if (baseReturnLabel == label && baseReturnActive == active) return
        baseReturnLabel = label
        baseReturnActive = active
        applyReturnState()
    }

    fun resetReturnKey() {
        baseReturnLabel = KeyboardStrings.returnLabel(view.inputMode.isChinese)
        baseReturnActive = false
        applyReturnState()
    }

    /**
     * Chinese composing input state (across letters, numbers, and symbols
     * pages) replaces the field's Return label with 确认 in the normal,
     * non-highlighted colour. The field's action label and colour come back
     * once composing ends.
     */
    fun applyReturnState() {
        val inputState = isChineseInputState()
        val label = if (inputState) KeyboardStrings.CONFIRM_ZH else baseReturnLabel
        val active = !inputState && baseReturnActive
        if (returnLabel == label && returnActive == active) return
        returnLabel = label
        returnActive = active
        view.invalidate()
    }

    /** True while the Chinese engine has an active pinyin composition on any plane/page. */
    fun isChineseInputState(): Boolean =
        view.inputMode.isChinese && chineseComposingActive

    /** True when idle Chinese next-word predictions should populate the candidate strip. */
    fun showsChinesePredictions(): Boolean =
        if (view.inputMode.isT9) view.t9Page.isGridPage else view.plane == Plane.LETTERS

    fun setT9PinyinOptions(options: List<String>, selectedIndex: Int) {
        if (view.isFullPageActive) return
        val optionsChanged = view.t9PinyinBar.options != options
        view.t9PinyinBar.setOptions(options, selectedIndex, if (view.isPortraitT9) view.t9Metrics else null)
        view.t9LandscapePanel.onPinyinOptionsChanged(
            optionsChanged = optionsChanged,
            selectedIndex = selectedIndex,
            optionCount = options.size,
            panel = view.t9Metrics?.landscapePanel,
        )
    }

    fun setT9PunctuationState(activeKeyId: String?, candidates: List<String>?) {
        t9ActivePunctKeyId = activeKeyId
        if (candidates != null && !view.isFullPageActive) {
            stripOwner = StripOwner.T9_PUNCTUATION
            setStripItems(KeyboardView.StripMode.T9_PUNCTUATION, candidates)
        } else {
            val wasActive = stripOwner == StripOwner.T9_PUNCTUATION
            if (wasActive) stripOwner = StripOwner.NONE
            if (wasActive && stripMode == KeyboardView.StripMode.T9_PUNCTUATION) {
                setStripItems(
                    if (view.inputMode.isChinese) {
                        KeyboardView.StripMode.CHINESE_PREDICTION
                    } else {
                        KeyboardView.StripMode.QUICKTYPE
                    },
                    emptyList(),
                )
            }
        }
        view.invalidate()
    }

    fun onCandidatePanelExpandedChanged(expanded: Boolean) {
        if (!expanded) {
            preserveExpandedPanelOnNextUpdate = false
        }
        if (t9PunctuationStripActive) {
            view.listener?.onT9PunctuationPanelExpandedChanged(expanded)
        }
    }

    fun setSuggestionBarVisible(visible: Boolean) {
        if (suggestionBarVisible == visible) return
        if (view.isFullPageActive) {
            // Keep the field current; closing the picker recomputes the normal
            // metrics when returning to the regular keyboard.
            suggestionBarVisible = visible
            return
        }
        view.candidates.stopScrollAnimations()
        if (!visible) {
            view.candidates.cancelTouch()
            view.t9PinyinBar.cancel()
            view.quickTypeFade.reset()
            view.candidates.collapsePanel(syncStripScroll = false)
        }
        suggestionBarVisible = visible
        if (view.isLandscapeT9) {
            // Landscape T9 has no top suggestion strip; eligibility only toggles
            // left-panel content without resizing the constant 521px frame.
            if (!visible) view.t9LandscapePanel.cancel()
            view.t9LandscapePanel.onCandidatesChanged()
            view.invalidate()
            return
        }
        view.geometry.recomputeMetrics(rebuildKeys = true)
        view.requestLayout()
        view.invalidate()
    }

    fun setKaomojiCandidates(list: List<String>) {
        if (view.isFullPageActive) return
        if (!suggestionBarVisible) setSuggestionBarVisible(true)
        stripOwner = StripOwner.KAOMOJI
        t9ActivePunctKeyId = null
        setStripItems(KeyboardView.StripMode.KAOMOJI, list)
    }

    fun exitKaomoji(notify: Boolean = true) {
        if (stripOwner != StripOwner.KAOMOJI) return
        stripOwner = StripOwner.NONE
        setStripItems(
            if (view.inputMode.isChinese) {
                KeyboardView.StripMode.CHINESE
            } else {
                KeyboardView.StripMode.QUICKTYPE
            },
            emptyList(),
        )
        if (notify) view.listener?.onKaomojiClosed()
    }

    fun setChineseComposing(active: Boolean) {
        val next = active && view.inputMode.isChinese
        if (chineseComposingActive == next) return
        chineseComposingActive = next
        view.geometry.rebuildKeys()
        applyReturnState()
        view.invalidate()
    }

    fun setStripItems(mode: KeyboardView.StripMode, list: List<String>) {
        if (view.isFullPageActive) return
        // While the kaomoji picker or T9 punctuation cycle owns the strip,
        // normal candidate updates must not replace it.
        if (stripOwner == StripOwner.KAOMOJI && mode != KeyboardView.StripMode.KAOMOJI) return
        if (stripOwner == StripOwner.T9_PUNCTUATION && mode != KeyboardView.StripMode.T9_PUNCTUATION) return
        if (mode == KeyboardView.StripMode.KAOMOJI) stripOwner = StripOwner.KAOMOJI
        val changed = stripMode != mode || suggestions != list
        val keepPanel = preserveExpandedPanelOnNextUpdate && mode == KeyboardView.StripMode.CHINESE
        if (changed || mode != KeyboardView.StripMode.CHINESE) {
            preserveExpandedPanelOnNextUpdate = false
        }
        if (changed) {
            val previousMode = stripMode
            val previousList = suggestions
            // Collapse against the old list before replacing it (unless updating
            // candidates live from a portrait T9 pinyin-bar selection).
            if (!keepPanel) view.candidates.collapsePanel(syncStripScroll = false)
            stripMode = mode
            suggestions = list
            view.candidateLayouts.invalidate()
            view.t9LandscapePanel.onCandidatesChanged()
            if (mode == KeyboardView.StripMode.QUICKTYPE &&
                previousMode == KeyboardView.StripMode.QUICKTYPE &&
                suggestionBarVisible
            ) {
                view.quickTypeFade.onSuggestionsChanged(previousList, list)
            } else {
                view.quickTypeFade.reset()
            }
        } else {
            view.quickTypeFade.clearArm()
            if (mode == KeyboardView.StripMode.QUICKTYPE && suggestionBarVisible) {
                view.quickTypeFade.consumeSuppression()
            }
        }
        view.candidates.onItemsChanged(
            selectFirst = mode == KeyboardView.StripMode.CHINESE,
            changed = changed,
            keepPanelExpanded = keepPanel,
        )
        // 探针：候选栏能不能翻到第 N 条，只能靠数字证明，不靠眼睛量像素。
        // 打 mode/条数/是否可滚/可滚距离/第 0 与第 12 格的矩形，供真机用 adb 精确点击。
        // TODO 收进 BuildConfig.DEBUG（当前工程没开 buildConfig 开关）。
        if (changed) {
            val m = view.metrics
            // T9 布局的候选条不一定贴在视图顶部，真实位置只认几何层给的这两个数。
            val barH = if (view.candidateStripHeightPx > 0f) view.candidateStripHeightPx else m.suggestionBarHeightPx
            val top = view.candidateStripTopPx
            val r0 = view.candidates.stripCellRectOrNull(0, barH)
            val r12 = view.candidates.stripCellRectOrNull(12, barH)
            android.util.Log.i(
                "DeepKeyDebug",
                "strip mode=$mode n=${list.size} scrollable=${mode.isScrollable} " +
                    "stripTop=$top barH=$barH plan=${view.planeSwitch.mode} " +
                    "vw=${view.candidates.stripViewportPx()} " +
                    "maxScroll=${view.candidates.maxStripScrollForLog()} " +
                    "scroll=${view.candidates.stripScrollPx} " +
                    "c0=$r0 c12=$r12 viewH=${view.height}",
            )
        }
    }

    fun dispatchQuickTypeSuggestion(index: Int) {
        view.quickTypeFade.armSelection(index, suggestions)
        view.listener?.onSuggestion(index)
    }

    fun dispatchStripItemSelected(mode: KeyboardView.StripMode, index: Int, text: String) {
        // 探针：真手点到了第几条、什么词，用日志证明，不靠截图认字。
        android.util.Log.i(
            "DeepKeyDebug",
            "stripPick mode=$mode index=$index text=$text n=${suggestions.size} scroll=${view.candidates.stripScrollPx}",
        )
        when (mode) {
            KeyboardView.StripMode.KAOMOJI -> view.listener?.onKaomojiSelected(text)
            KeyboardView.StripMode.CHINESE_PREDICTION -> view.listener?.onChinesePredictionSelected(text)
            KeyboardView.StripMode.T9_PUNCTUATION -> view.listener?.onT9PunctuationCandidateSelected(text)
            KeyboardView.StripMode.QUICKTYPE -> dispatchQuickTypeSuggestion(index)
            KeyboardView.StripMode.CHINESE -> view.listener?.onCandidate(index)
        }
    }

    fun dispatchT9LandscapeCandidate(index: Int) {
        if (index !in suggestions.indices) return
        dispatchStripItemSelected(stripMode, index, suggestions[index])
    }
}
