package com.copydeep.deepkey.keyboard.candidate

import android.view.MotionEvent
import com.copydeep.deepkey.keyboard.KeyboardView
import com.copydeep.deepkey.keyboard.core.FlingScroller
import com.copydeep.deepkey.keyboard.gesture.GesturePolicy
import kotlin.math.abs

/**
 * Owns touch, horizontal scroll/fling, and expand-chevron interaction state for
 * the collapsed QuickType / Chinese candidate strip.
 */
internal class CollapsedStripController(
    private val view: KeyboardView,
    private val onExpandRequested: () -> Unit,
) {

    private var suggestionPointer = -1
    var pressedSuggestion = -1
        private set
    var selectedChineseCandidate = -1
        private set
    private var scrolled = false
    private var cancelledByVerticalDrag = false
    private var downX = 0f
    private var downY = 0f

    var scrollPx = 0f
        private set

    private var expandPointer = -1
    var expandPressed = false
        private set
    private var expandDownX = 0f
    private var expandDownY = 0f

    private val fling = FlingScroller(
        view = view,
        handler = view.handler,
        axis = FlingScroller.Axis.HORIZONTAL,
        fallbackFrameMs = view.tuning.animation.flingFrameMs,
        gestures = view.tuning.gestures,
        onScrollUpdate = { scroll ->
            scrollPx = scroll
            view.invalidate()
        },
    )

    private val layouts: CandidateLayoutStore get() = view.candidateLayouts

    fun forEachActivePointer(action: (Int) -> Boolean): Boolean {
        if (suggestionPointer >= 0 && action(suggestionPointer)) return true
        if (expandPointer >= 0 && action(expandPointer)) return true
        return false
    }

    fun handleDown(event: MotionEvent, index: Int, pointerId: Int): Boolean {
        if (view.hasExclusiveModalGesture() ||
            !GesturePolicy.allowsCandidateStrip(view.planeSwitch.mode)
        ) {
            return false
        }
        val stripTop = view.candidateStripTopPx
        val stripHeight = view.candidateStripHeightPx
        val localY = event.getY(index) - stripTop
        android.util.Log.i(
            "DeepKeyDebug",
            "stripDown x=${event.getX(index)} y=${event.getY(index)} stripTop=$stripTop h=$stripHeight localY=$localY bar=${view.suggestionBarVisible}",
        )
        if (!view.suggestionBarVisible || localY < 0f || localY >= stripHeight) {
            return false
        }
        if (suggestionPointer >= 0 || expandPointer >= 0) return true
        fling.stop()
        view.quickTypeFade.clearArm()

        val x = event.getX(index)
        val y = localY
        if (view.suggestions.isNotEmpty() && chevronHit(x, y)) {
            if (!GesturePolicy.allowsCandidatePanelExpand(view.planeSwitch.mode)) {
                if (view.stripMode.isScrollable) {
                    fling.springBackIfOverscrolled(scrollPx, maxScroll())
                }
                return true
            }
            expandPointer = pointerId
            expandPressed = true
            expandDownX = x
            expandDownY = y
            view.invalidate()
            return true
        }
        if (view.suggestions.isNotEmpty() &&
            view.planeSwitch.isActive &&
            pointerId != view.planeSwitch.activePointerId
        ) {
            view.planeSwitch.onChordInteraction()
        }
        suggestionPointer = pointerId
        scrolled = false
        cancelledByVerticalDrag = false
        downX = x
        downY = y
        if (view.stripMode.isScrollable) {
            fling.startTracking(event)
        } else {
            fling.recycleTracker()
        }
        val cell = if (view.stripMode.isScrollable) stripIndexAt(x) else quickTypeIndexAt(x)
        pressedSuggestion = if (cell in view.suggestions.indices) cell else -1
        view.invalidate()
        return true
    }

    fun handleMove(event: MotionEvent): Boolean {
        if (expandPointer >= 0) {
            val idx = event.findPointerIndex(expandPointer)
            if (idx >= 0) {
                val x = event.getX(idx)
                val y = event.getY(idx) - view.candidateStripTopPx
                val dx = x - expandDownX
                val dy = y - expandDownY
                val slop = view.moveSlopPx
                if (dy >= slop && dy > abs(dx)) {
                    // Continuing downward from the chevron is a second way to
                    // open the expanded candidate grid.
                    clearExpandTouch()
                    view.invalidate()
                    onExpandRequested()
                    return true
                }
                val pressed = chevronHit(x, y)
                if (pressed != expandPressed) {
                    expandPressed = pressed
                    view.invalidate()
                }
            }
            return true
        }
        if (suggestionPointer < 0) return false

        val idx = event.findPointerIndex(suggestionPointer)
        if (idx >= 0) {
            fling.addMovement(event)
            val x = event.getX(idx)
            var dirty = false
            if (view.stripMode.isScrollable) {
                if (cancelledByVerticalDrag) return true
                val y = event.getY(idx) - view.candidateStripTopPx
                val dx = x - downX
                val dy = y - downY
                val slop = view.moveSlopPx
                if (!scrolled) {
                    if (abs(dy) >= slop && abs(dy) > abs(dx)) {
                        cancelledByVerticalDrag = true
                        if (pressedSuggestion != -1) {
                            pressedSuggestion = -1
                            dirty = true
                        }
                    } else if (abs(dx) >= slop) {
                        scrolled = true
                        fling.beginDrag(
                            currentScrollPx = scrollPx,
                            downCoordPx = downX,
                            currentCoordPx = x,
                            slopPx = slop,
                            maxScrollPx = maxScroll(),
                            viewportSpanPx = layouts.stripViewportWidth(view.metrics),
                        )
                        if (pressedSuggestion != -1) {
                            pressedSuggestion = -1
                            dirty = true
                        }
                    }
                }
                if (scrolled) {
                    val nextScroll = fling.dragTo(
                        coordPx = x,
                        maxScrollPx = maxScroll(),
                        viewportSpanPx = layouts.stripViewportWidth(view.metrics),
                    )
                    if (nextScroll != scrollPx) {
                        scrollPx = nextScroll
                        dirty = true
                    }
                } else if (!cancelledByVerticalDrag) {
                    val cell = if (y >= 0f && y < view.candidateStripHeightPx) {
                        stripIndexAt(x)
                    } else {
                        -1
                    }
                    val next = if (cell in view.suggestions.indices) cell else -1
                    if (next != pressedSuggestion) {
                        pressedSuggestion = next
                        dirty = true
                    }
                }
            } else {
                val y = event.getY(idx) - view.candidateStripTopPx
                val cell = if (y >= 0f && y < view.candidateStripHeightPx) {
                    quickTypeIndexAt(x)
                } else {
                    -1
                }
                val next = if (cell in view.suggestions.indices) cell else -1
                if (next != pressedSuggestion) {
                    pressedSuggestion = next
                    dirty = true
                }
            }
            if (dirty) view.invalidate()
        }
        return true
    }

    fun handleUp(event: MotionEvent, pointerId: Int): Boolean {
        if (pointerId == expandPointer) {
            val expand = expandPressed
            clearExpandTouch()
            view.invalidate()
            if (expand) {
                onExpandRequested()
            } else if (view.stripMode.isScrollable) {
                fling.springBackIfOverscrolled(scrollPx, maxScroll())
            }
            return true
        }
        if (pointerId != suggestionPointer) return false

        val commitIndex = pressedSuggestion
        val mode = view.stripMode
        val wasScrolled = scrolled
        val wasCancelled = cancelledByVerticalDrag
        fling.addMovement(event)
        val velocity = fling.dominantAxisVelocity(pointerId)
        resetTouch()
        view.invalidate()
        if (!wasScrolled && !wasCancelled && commitIndex in view.suggestions.indices) {
            view.dispatchStripItemSelected(mode, commitIndex, view.suggestions[commitIndex])
        }
        if (wasScrolled) {
            android.util.Log.i(
                "DeepKeyDebug",
                "stripDrag end scroll=$scrollPx max=${maxScroll()} vp=${layouts.stripViewportWidth(view.metrics)}",
            )
            fling.endDrag(
                currentScrollPx = scrollPx,
                velocityPxPerSec = velocity,
                maxScrollPx = maxScroll(),
                viewportSpanPx = layouts.stripViewportWidth(view.metrics),
            )
        } else if (view.stripMode.isScrollable) {
            fling.springBackIfOverscrolled(scrollPx, maxScroll())
        }
        return true
    }

    fun onItemsChanged(selectFirst: Boolean, changed: Boolean): Boolean {
        var invalidateNeeded = false
        if (changed) {
            clearExpandTouch()
            resetTouch()
            scrollPx = 0f
            selectedChineseCandidate =
                if (selectFirst && view.suggestions.isNotEmpty()) 0 else -1
            invalidateNeeded = true
        }
        if (pressedSuggestion >= view.suggestions.size) {
            pressedSuggestion = -1
            invalidateNeeded = true
        }
        return invalidateNeeded
    }

    fun clampScrollIfScrollable() {
        if (view.stripMode.isScrollable) {
            scrollPx = scrollPx.coerceIn(0f, maxScroll())
        }
    }

    fun setScrollPx(next: Float) {
        scrollPx = next
    }

    fun stopFling() {
        fling.stop()
    }

    fun clearExpandTouch() {
        expandPointer = -1
        expandPressed = false
    }

    fun resetTouch() {
        suggestionPointer = -1
        pressedSuggestion = -1
        scrolled = false
        cancelledByVerticalDrag = false
        downX = 0f
        downY = 0f
        fling.recycleTracker()
    }

    private fun maxScroll(): Float =
        layouts.maxStripScroll(view.metrics, view.stripMode, view.suggestions)

    private fun stripIndexAt(x: Float): Int =
        layouts.stripIndexAt(
            x = x,
            scrollPx = scrollPx,
            metrics = view.metrics,
            suggestionBarVisible = view.suggestionBarVisible,
            stripMode = view.stripMode,
            suggestions = view.suggestions,
        )

    private fun quickTypeIndexAt(x: Float): Int =
        layouts.quickTypeIndexAt(
            x = x,
            viewWidth = view.width,
            metrics = view.metrics,
            suggestionBarVisible = view.suggestionBarVisible,
        )

    private fun chevronHit(x: Float, y: Float): Boolean =
        layouts.chevronHit(
            x = x,
            y = y,
            expanded = false,
            metrics = view.metrics,
            suggestionBarVisible = view.suggestionBarVisible,
            stripMode = view.stripMode,
            suggestions = view.suggestions,
            barHeightPx = view.candidateStripHeightPx,
        )
}
