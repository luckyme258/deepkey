package com.copydeep.deepkey.keyboard.candidate

import android.view.MotionEvent
import com.copydeep.deepkey.keyboard.KeyboardView

/**
 * Facade coordinating touch, scroll, fling, and expand/collapse transitions
 * between [CollapsedStripController] (horizontal collapsed candidate strip)
 * and [ExpandedPanelController] (vertical expanded candidate grid panel).
 */
class CandidateTouchController(private val view: KeyboardView) {

    private val strip = CollapsedStripController(
        view = view,
        onExpandRequested = ::expandPanel,
    )

    private val panel = ExpandedPanelController(
        view = view,
        onSyncStripScrollOnCollapse = strip::setScrollPx,
        onClearExpandTouch = strip::clearExpandTouch,
    )

    val pressedSuggestion: Int get() = strip.pressedSuggestion
    val selectedChineseCandidate: Int get() = strip.selectedChineseCandidate
    val stripScrollPx: Float get() = strip.scrollPx
    val chineseExpandPressed: Boolean get() = strip.expandPressed

    val chinesePanelExpanded: Boolean get() = panel.expanded
    val chinesePanelScrollPx: Float get() = panel.scrollPx
    val chinesePanelPressedIndex: Int get() = panel.pressedIndex
    val chinesePanelChevronPressed: Boolean get() = panel.chevronPressed
    val chinesePanelProgress: Float get() = panel.progress
    val chinesePanelClosing: Boolean get() = panel.closing

    /** Invokes [action] for each active pointer ID owned by the strip or panel; returns true if [action] short-circuited. */
    internal fun forEachActivePointer(action: (Int) -> Boolean): Boolean =
        strip.forEachActivePointer(action) || panel.forEachActivePointer(action)

    /** Handles candidate-strip and expanded-panel touches; false means key territory. */
    fun onTouchEvent(event: MotionEvent): Boolean = when (event.actionMasked) {
        MotionEvent.ACTION_DOWN,
        MotionEvent.ACTION_POINTER_DOWN,
        -> handleDown(event)
        MotionEvent.ACTION_MOVE -> handleMove(event)
        MotionEvent.ACTION_UP,
        MotionEvent.ACTION_POINTER_UP,
        -> handleUp(event)
        else -> false
    }

    private fun handleDown(event: MotionEvent): Boolean {
        val index = event.actionIndex
        val pointerId = event.getPointerId(index)
        if (panel.expanded) {
            if (panel.closing) {
                panel.finishCollapse(syncStripScroll = true)
                return strip.handleDown(event, index, pointerId)
            }
            panel.handleDown(event, index, pointerId)
            return true
        }
        return strip.handleDown(event, index, pointerId)
    }

    private fun handleMove(event: MotionEvent): Boolean {
        if (panel.expanded) {
            panel.handleMove(event)
            return true
        }
        return strip.handleMove(event)
    }

    private fun handleUp(event: MotionEvent): Boolean {
        val pointerId = event.getPointerId(event.actionIndex)
        if (panel.expanded) {
            panel.handleUp(event, pointerId)
            return true
        }
        return strip.handleUp(event, pointerId)
    }

    /** Called after the view updates strip mode/suggestions. */
    fun onItemsChanged(
        selectFirst: Boolean,
        changed: Boolean,
        keepPanelExpanded: Boolean = false,
    ) {
        if (panel.expanded && changed) {
            if (keepPanelExpanded && view.suggestions.isNotEmpty()) {
                stopScrollAnimations()
                panel.refreshInPlaceForUpdatedItems()
            } else {
                collapsePanel()
            }
        }
        if (changed) {
            stopScrollAnimations()
        }
        if (strip.onItemsChanged(selectFirst = selectFirst, changed = changed)) {
            view.invalidate()
        }
    }

    fun resetForEditor() {
        stopScrollAnimations()
        collapsePanel()
        strip.resetTouch()
        strip.setScrollPx(0f)
    }

    fun onMetricsChanged() {
        stopScrollAnimations()
        panel.onMetricsChanged()
        strip.clampScrollIfScrollable()
        view.invalidate()
    }

    fun cancelTouch() {
        stopScrollAnimations()
        collapsePanel()
        strip.clampScrollIfScrollable()
        strip.clearExpandTouch()
        strip.resetTouch()
        view.invalidate()
    }

    fun onDetached() {
        stopScrollAnimations()
        panel.onDetached()
        strip.setScrollPx(0f)
        strip.clearExpandTouch()
        strip.resetTouch()
    }

    fun expandPanel() {
        if (!view.stripMode.isScrollable ||
            !view.suggestionBarVisible ||
            view.suggestions.isEmpty()
        ) {
            return
        }
        stopScrollAnimations()
        view.cancelCompetingGestures(KeyboardView.ModalGesture.CANDIDATE_PANEL)
        panel.expand()
    }

    fun collapsePanel(animated: Boolean = false, syncStripScroll: Boolean = true) {
        if (!panel.expanded) return
        stopScrollAnimations()
        panel.collapse(animated = animated, syncStripScroll = syncStripScroll)
    }

    fun stopScrollAnimations() {
        strip.stopFling()
        panel.stopFling()
    }

    /** 调试探针：第 [index] 个候选格在视图坐标系里的矩形（含当前 scroll）。 */
    internal fun stripCellRectOrNull(index: Int, barHeight: Float): android.graphics.RectF? =
        view.candidateLayouts.stripCellRect(
            index = index,
            barHeight = barHeight,
            scrollPx = stripScrollPx,
            metrics = view.metrics,
            stripMode = view.stripMode,
            suggestions = view.suggestions,
        )

    internal fun stripViewportPx(): Float =
        view.candidateLayouts.stripViewportWidth(view.metrics)

    internal fun maxStripScrollForLog(): Float =
        view.candidateLayouts.maxStripScroll(view.metrics, view.stripMode, view.suggestions)
}
