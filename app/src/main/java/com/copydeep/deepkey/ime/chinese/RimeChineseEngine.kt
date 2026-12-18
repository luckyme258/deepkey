package com.copydeep.deepkey.ime.chinese

import android.content.Context
import android.util.Log
import com.copydeep.deepkey.ime.StoragePaths
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * librime-backed Chinese engine supporting both full-pinyin (`rime_ice`) and
 * 9-key (`t9`) schemas over the same shared dictionary and user database.
 * The native library and prebuilt tree are prepared on a dedicated background
 * executor; until [prepare] succeeds the service uses [PendingChineseEngine]
 * so typing never blocks.
 *
 * When constructed with [queryExecutor] + [mainExecutor] (production path,
 * reusing [com.copydeep.deepkey.ime.RimeController]'s single-thread
 * `rime-engine` executor), heavy `nativeSetInput + nativeMenu` queries run off
 * the UI thread:
 * - Queued intermediate tasks coalesce before starting (`seq != querySeq`),
 *   while already-completed forward queries still deliver progressively
 *   (`seq > displayedSeq && liveQuery.startsWith(queryAtIssue)`) to prevent UI
 *   starvation when long random T9 queries exceed typing cadence.
 * - Press-and-hold delete repeat uses [backspace]`(deferQuery = true)` to keep
 *   candidates frozen with zero native queries until [flushDeferredQuery] runs
 *   on release (matching iOS 18's two-update contract).
 * - [select] and [commit] enforce a sync barrier that reuses the latest
 *   in-flight result under [nativeLock] whenever it matches the target buffer.
 *
 * Mutable buffers (`qwertyBuffer`, `t9Buffer`), visible [state], and selection
 * arrays remain strictly main-thread confined.
 *
 * Per-instance [close] only destroys this session. Process-global
 * [RimeNative.nativeStart] / [RimeNative.nativeStop] lifecycle is serialized
 * by [com.copydeep.deepkey.ime.RimeController].
 *
 * Rime counts candidate ends in UTF-8 bytes. Both QWERTY pinyin and T9 queries
 * are pure ASCII, so the spans map directly to character offsets.
 */
class RimeChineseEngine internal constructor(
    private val session: Long,
    initialSchema: ChineseSchema = ChineseSchema.QWERTY,
    initialFuzzyPinyin: Boolean = true,
    initialPinyinCorrection: Boolean = true,
    private val queryExecutor: Executor? = null,
    private val mainExecutor: Executor? = null,
    private val onAsyncStateUpdated: ((ComposingState) -> Unit)? = null,
    private val bridge: NativeBridge = RealNativeBridge,
) : ChineseEngine {

    internal interface NativeBridge {
        fun selectSchema(session: Long, schemaId: String): Boolean
        fun setOption(session: Long, option: String, value: Boolean)
        fun setInput(session: Long, input: String): Boolean
        fun menu(session: Long, limit: Int, spans: IntArray, comments: Array<String?>?): Array<String>?
        fun select(session: Long, index: Int): String?
        fun clear(session: Long)
        fun destroySession(session: Long)
    }

    private object RealNativeBridge : NativeBridge {
        override fun selectSchema(session: Long, schemaId: String): Boolean =
            RimeNative.nativeSelectSchema(session, schemaId)

        override fun setOption(session: Long, option: String, value: Boolean) =
            RimeNative.nativeSetOption(session, option, value)

        override fun setInput(session: Long, input: String): Boolean =
            RimeNative.nativeSetInput(session, input)

        override fun menu(
            session: Long,
            limit: Int,
            spans: IntArray,
            comments: Array<String?>?,
        ): Array<String>? = RimeNative.nativeMenu(session, limit, spans, comments)

        override fun select(session: Long, index: Int): String? =
            RimeNative.nativeSelect(session, index)

        override fun clear(session: Long) = RimeNative.nativeClear(session)

        override fun destroySession(session: Long) = RimeNative.nativeDestroySession(session)
    }

    private data class QueryResult(
        val texts: List<String>,
        val originalIndices: IntArray,
        val ends: IntArray,
        val firstComment: String?,
        val firstEnd: Int,
        val correctionQuery: String? = null,
        val isCorrectionFlags: BooleanArray? = null,
    )

    private sealed interface EditHint {
        data class Input(val ch: Char) : EditHint
        data class Backspace(val rawShrank: Boolean) : EditHint
        data object PinyinChange : EditHint
        data object Flush : EditHint
        data object PrefixRemaining : EditHint
    }

    // Main-thread confined state.
    private var activeSchema: ChineseSchema = initialSchema
    private var fuzzyPinyinEnabled: Boolean = initialFuzzyPinyin
    private var pinyinCorrectionEnabled: Boolean = initialPinyinCorrection
    private var qwertyBuffer = ""
    private val qwertyTapHints = ArrayList<PinyinTapHint>()
    private val t9Buffer = T9InputBuffer()
    private var state: ComposingState? = null
    private var lastTexts: List<String> = emptyList()
    private var lastEnds = IntArray(0)
    private var lastOriginalIndices = IntArray(0)
    private var lastCorrectionQuery: String? = null
    private var lastIsCorrectionFlags: BooleanArray? = null
    private var learningEnabled = true
    private var syncedSeq = 0L
    private var displayedSeq = 0L
    private var deferredQueryPending = false
    private var pendingReuseSession = false
    private var t9PendingEcho = ""

    // Cross-thread coordination (sequence numbers + native scratch lock).
    private val querySeq = AtomicLong(0L)
    private val resetEpochSeq = AtomicLong(0L)
    private val pendingQueryCount = AtomicInteger(0)
    private val closing = AtomicBoolean(false)
    private val sessionDestroyed = AtomicBoolean(false)
    private val nativeLock = Any()
    private val nativeMenuSpans = IntArray(MENU_LIMIT + 1)
    private val nativeMenuComments = arrayOfNulls<String>(MENU_COMMENT_LIMIT)
    private var lastCompletedSeq = 0L
    private var lastCompletedResult: QueryResult? = null
    private var nativeSessionQuery: String? = null

    private val isAsync: Boolean
        get() = queryExecutor != null && mainExecutor != null

    override val schema: ChineseSchema
        get() = activeSchema

    override val composing: ComposingState?
        get() = if (closing.get()) null else state

    override fun literalText(): String? {
        if (closing.get()) return null
        val current = state ?: return null
        return if (isT9 && t9PendingEcho.isNotEmpty()) {
            current.text + t9PendingEcho
        } else {
            current.text
        }
    }

    private val isT9: Boolean
        get() = activeSchema == ChineseSchema.T9

    override fun setSchema(schema: ChineseSchema): Boolean =
        configure(schema, fuzzyPinyinEnabled, pinyinCorrectionEnabled)

    override fun setFuzzyPinyinEnabled(enabled: Boolean): Boolean =
        configure(activeSchema, enabled, pinyinCorrectionEnabled)

    override fun setPinyinCorrectionEnabled(enabled: Boolean): Boolean =
        configure(activeSchema, fuzzyPinyinEnabled, enabled)

    override fun configure(
        schema: ChineseSchema,
        fuzzyPinyin: Boolean,
        pinyinCorrection: Boolean,
    ): Boolean {
        if (closing.get() || session == 0L) return false
        if (activeSchema == schema &&
            fuzzyPinyinEnabled == fuzzyPinyin &&
            pinyinCorrectionEnabled == pinyinCorrection
        ) {
            return true
        }
        val prevSchemaId = activeSchema.resolveSchemaId(fuzzyPinyinEnabled, pinyinCorrectionEnabled)
        val nextSchemaId = schema.resolveSchemaId(fuzzyPinyin, pinyinCorrection)
        if (prevSchemaId == nextSchemaId) {
            activeSchema = schema
            fuzzyPinyinEnabled = fuzzyPinyin
            pinyinCorrectionEnabled = pinyinCorrection
            return true
        }
        val ok = selectCompiledSchema(nextSchemaId)
        if (ok) {
            activeSchema = schema
            fuzzyPinyinEnabled = fuzzyPinyin
            pinyinCorrectionEnabled = pinyinCorrection
        }
        return ok
    }

    private fun selectCompiledSchema(schemaId: String): Boolean {
        val seq = querySeq.incrementAndGet()
        resetEpochSeq.set(seq)
        clearLocalState()
        return synchronized(nativeLock) {
            invalidateNativeCacheLocked()
            bridge.clear(session)
            if (!bridge.selectSchema(session, schemaId)) return false
            bridge.setOption(session, "ascii_mode", false)
            true
        }
    }

    override fun setLearningEnabled(enabled: Boolean) {
        learningEnabled = enabled
    }

    override fun input(letter: Char): ComposingState? = input(letter, tapHint = null)

    override fun input(letter: Char, tapHint: PinyinTapHint?): ComposingState? {
        if (closing.get()) return null
        deferredQueryPending = false
        if (isT9) {
            val appended = t9Buffer.append(letter)
            probeLog(
                "input ch=$letter schema=$activeSchema isT9=$isT9 appended=$appended " +
                    "raw=${t9Buffer.rawInput} rime=${t9Buffer.rimeInput}",
            )
            if (!appended) return state
            return refreshAfterEdit(EditHint.Input(letter.lowercaseChar()))
        }
        val lower = letter.lowercaseChar()
        if (lower !in 'a'..'z' || qwertyBuffer.length >= ChineseEngine.MAX_BUFFER) return state
        qwertyBuffer += lower
        qwertyTapHints.add(
            tapHint?.takeIf { it.primaryChar == lower } ?: PinyinTapHint(lower),
        )
        return refreshAfterEdit(EditHint.Input(lower))
    }

    override fun backspace(): ComposingState? = backspace(deferQuery = false)

    override fun backspace(deferQuery: Boolean): ComposingState? {
        if (closing.get()) return null
        val rawShrank: Boolean
        if (isT9) {
            val beforeLen = t9Buffer.rawInput.length
            if (!t9Buffer.backspace()) return null
            rawShrank = t9Buffer.rawInput.length < beforeLen
        } else {
            if (qwertyBuffer.isEmpty()) return null
            qwertyBuffer = qwertyBuffer.dropLast(1)
            if (qwertyTapHints.isNotEmpty()) qwertyTapHints.removeAt(qwertyTapHints.lastIndex)
            rawShrank = true
        }
        val hint = EditHint.Backspace(rawShrank)
        if (currentQuery().isEmpty()) {
            val seq = querySeq.incrementAndGet()
            resetEpochSeq.set(seq)
            clearLocalState()
            clearNative(seq)
            return null
        }
        if (deferQuery) {
            // iOS 18 repeat-delete contract: freeze candidates and skip native
            // queries until finger release, while shrinking visible text per tick.
            querySeq.incrementAndGet()
            deferredQueryPending = true
            val provisional = buildProvisionalState(state, hint)
            state = provisional
            return provisional
        }
        deferredQueryPending = false
        return refreshAfterEdit(hint)
    }

    override fun flushDeferredQuery(): ComposingState? {
        if (closing.get()) return null
        if (!deferredQueryPending) return state
        deferredQueryPending = false
        if (currentQuery().isEmpty()) return null
        return refreshAfterEdit(EditHint.Flush)
    }

    override fun selectPinyin(index: Int): ComposingState? {
        if (closing.get()) return null
        if (!isT9) {
            probeLog("selectPinyin idx=$index ignored: not T9 (schema=$activeSchema)")
            return state
        }
        val locked = t9Buffer.selectPinyin(index)
        probeLog(
            "selectPinyin idx=$index locked=$locked opts=${t9Buffer.pinyinOptions} " +
                "raw=${t9Buffer.rawInput} rime=${t9Buffer.rimeInput}",
        )
        if (!locked) return state
        deferredQueryPending = false
        return refreshAfterEdit(EditHint.PinyinChange)
    }

    override fun cyclePinyin(): ComposingState? {
        if (closing.get()) return null
        if (!isT9) return state
        if (!t9Buffer.cyclePinyin()) return state
        deferredQueryPending = false
        return refreshAfterEdit(EditHint.PinyinChange)
    }

    override fun select(index: Int): CandidateSelection? =
        selectInternal(index, allowAsyncRemaining = isAsync)

    private fun selectInternal(index: Int, allowAsyncRemaining: Boolean): CandidateSelection? {
        if (closing.get()) return null
        val query = currentQuery()
        if (query.isEmpty()) return null
        // Barrier + native select execute under the same nativeLock critical
        // section so a superseded worker task can never overwrite the Rime
        // session between the barrier query and bridge.select().
        val targetSeq = querySeq.get()
        val needsSync = syncedSeq != targetSeq || deferredQueryPending
        val hintsSnapshot = snapshotTapHints()
        val correctionEnabled = pinyinCorrectionEnabled
        val fuzzyEnabled = fuzzyPinyinEnabled
        val selected: String
        val consumed: Int
        val selectedWasCorrection: Boolean
        var syncResult: QueryResult? = null
        var syncSeq = targetSeq
        synchronized(nativeLock) {
            if (closing.get()) return null
            if (needsSync) {
                val cached = lastCompletedResult
                if (!deferredQueryPending && lastCompletedSeq == targetSeq && cached != null) {
                    syncResult = cached
                    syncSeq = targetSeq
                } else {
                    syncSeq = querySeq.incrementAndGet()
                    val correctionPlan = computeCorrectionPlan(
                        query = query,
                        t9 = isT9,
                        tapHints = hintsSnapshot,
                        correctionEnabled = correctionEnabled,
                        fuzzyEnabled = fuzzyEnabled,
                    )
                    syncResult = runNativeQueryLocked(
                        seq = syncSeq,
                        query = query,
                        t9 = isT9,
                        reuseSession = pendingReuseSession && !deferredQueryPending,
                        correctionPlan = correctionPlan,
                    )
                }
            }
            val texts = syncResult?.texts ?: lastTexts
            val origIndices = syncResult?.originalIndices ?: lastOriginalIndices
            val ends = syncResult?.ends ?: lastEnds
            val isCorrectionFlags = syncResult?.isCorrectionFlags ?: lastIsCorrectionFlags
            val correctionQuery = syncResult?.correctionQuery ?: lastCorrectionQuery
            selected = texts.getOrNull(index) ?: run {
                syncResult?.let { applyExactQueryResult(syncSeq, it) }
                deferredQueryPending = false
                pendingReuseSession = false
                return null
            }
            val originalIndex = origIndices[index]
            val rawEnd = ends[index]
            selectedWasCorrection = isCorrectionFlags?.getOrNull(index) == true && correctionQuery != null
            consumed = if (rawEnd <= 0) query.length else rawEnd.coerceAtMost(query.length)
            if (learningEnabled) {
                // Rime's own commit text is not used: the keyboard writes the chosen
                // candidate itself, so a later whole-phrase commit cannot duplicate
                // the prefix that was already written. Private/incognito fields skip
                // nativeSelect -> CommitComposition so userdb is never touched.
                val targetQuery = if (selectedWasCorrection) correctionQuery!! else query
                if (nativeSessionQuery != targetQuery) {
                    bridge.setInput(session, targetQuery)
                    bridge.menu(session, (originalIndex + 1).coerceAtMost(MENU_LIMIT), nativeMenuSpans, null)
                    nativeSessionQuery = targetQuery
                }
                invalidateNativeCacheLocked()
                if (bridge.select(session, originalIndex) == null) {
                    syncResult?.let { applyExactQueryResult(syncSeq, it) }
                    deferredQueryPending = false
                    pendingReuseSession = false
                    return null
                }
            }
        }
        syncResult?.let { applyExactQueryResult(syncSeq, it) }
        deferredQueryPending = false
        pendingReuseSession = false
        if (isT9) {
            t9Buffer.consumeRimePrefix(consumed)
        } else {
            qwertyBuffer = qwertyBuffer.substring(consumed)
            val dropHints = consumed.coerceAtMost(qwertyTapHints.size)
            if (dropHints > 0) qwertyTapHints.subList(0, dropHints).clear()
        }
        val remaining = currentQuery()
        if (remaining.isEmpty()) {
            val seq = querySeq.incrementAndGet()
            resetEpochSeq.set(seq)
            clearLocalState()
            clearNative(seq)
            return CandidateSelection(selected, null)
        }
        // When learning is active, keep Rime's confirmed prefix and ask for the
        // menu of the rest; resetting here would drop the in-progress composition.
        // In T9 mode, only reuse the session tail when it still matches the
        // buffer's remaining query verbatim (stripping a delimiter `'` or
        // dropping a partial pinyin lock alters the tail and requires set_input).
        // Never reuse a shadow-corrected session for remaining raw input.
        val canReuseSession = learningEnabled &&
            !selectedWasCorrection &&
            (!isT9 || query.substring(consumed) == remaining)
        val next = if (allowAsyncRemaining) {
            refreshAsync(
                reuseSession = canReuseSession,
                hint = EditHint.PrefixRemaining,
                bumpResetEpoch = true,
            )
        } else {
            refreshSync(reuseSession = canReuseSession, bumpResetEpoch = true)
        }
        return CandidateSelection(selected, next)
    }

    override fun commit(): String? {
        if (closing.get() || currentQuery().isEmpty()) return null
        val out = StringBuilder()
        var guard = 0
        while (guard++ < MAX_COMMIT_STEPS) {
            val selection = selectInternal(0, allowAsyncRemaining = false) ?: break
            out.append(selection.committed)
            if (selection.state == null || selection.state.text.isEmpty()) {
                return out.toString().ifEmpty { null }
            }
        }
        // No candidate finished the input (or there were none): commit the
        // remaining reading too.
        out.append(state?.text.orEmpty())
        reset()
        return out.toString().ifEmpty { null }
    }

    override fun restore(buffer: String, lockedPinyin: String?): ComposingState? {
        if (closing.get()) return null
        val seq = querySeq.incrementAndGet()
        resetEpochSeq.set(seq)
        clearLocalState()
        if (isT9) {
            if (!t9Buffer.restore(buffer, lockedPinyin)) {
                clearNative(seq)
                return null
            }
            return refreshSync(reuseSession = false, bumpResetEpoch = true)
        }
        val sanitized = ChineseEngine.sanitizePinyinBuffer(buffer)
        if (sanitized.isEmpty()) {
            clearNative(seq)
            return null
        }
        qwertyBuffer = sanitized
        qwertyTapHints.clear()
        for (ch in sanitized) qwertyTapHints.add(PinyinTapHint(ch))
        return refreshSync(reuseSession = false, bumpResetEpoch = true)
    }

    override fun reset() {
        val seq = querySeq.incrementAndGet()
        resetEpochSeq.set(seq)
        clearLocalState()
        if (!closing.get() && session != 0L) {
            clearNative(seq)
        }
    }

    /**
     * Immediately stops accepting new queries or delivering in-flight results
     * from the main thread before [close] executes on the Rime executor.
     */
    internal fun markClosing() {
        closing.set(true)
        val seq = querySeq.incrementAndGet()
        resetEpochSeq.set(seq)
        clearLocalState()
    }

    override fun close() {
        closing.set(true)
        val seq = querySeq.incrementAndGet()
        resetEpochSeq.set(seq)
        if (sessionDestroyed.compareAndSet(false, true) && session != 0L) {
            synchronized(nativeLock) {
                invalidateNativeCacheLocked()
                bridge.destroySession(session)
            }
        }
        // Main-thread state is already cleared by markClosing() and hidden by
        // `closing.get()` in composing/literalText; avoid unsynchronized writes
        // to main-thread buffers when close() executes on the Rime worker thread.
    }

    /**
     * Marks this wrapper closed without calling `nativeDestroySession`, used
     * when a generation-bumping `nativeStop()` already finalized the runtime
     * that owned [session].
     */
    internal fun markClosedLocally() {
        closing.set(true)
        sessionDestroyed.set(true)
        val seq = querySeq.incrementAndGet()
        resetEpochSeq.set(seq)
        clearLocalState()
    }

    /**
     * T9-0 diagnostic trail. Uses `android.util.Log` on device, but swallows the
     * "not mocked" RuntimeException that local unit tests raise for stub Android
     * methods, so probe logging can never break the JVM test suite.
     */
    private fun probeLog(message: String) {
        try {
            Log.i("RimeT9Probe", message)
        } catch (ignored: Throwable) {
            // Unit-test JVM: android.util.Log is a throwing stub.
        }
    }

    private fun currentQuery(): String =
        if (isT9) t9Buffer.rimeInput else qwertyBuffer

    private fun refreshAfterEdit(hint: EditHint): ComposingState? =
        if (isAsync) {
            refreshAsync(reuseSession = false, hint = hint, bumpResetEpoch = false)
        } else {
            refreshSync(reuseSession = false, bumpResetEpoch = false)
        }

    private fun refreshAsync(
        reuseSession: Boolean,
        hint: EditHint,
        bumpResetEpoch: Boolean,
    ): ComposingState? {
        if (closing.get()) return null
        val query = currentQuery()
        val seq = querySeq.incrementAndGet()
        if (bumpResetEpoch) resetEpochSeq.set(seq - 1L)
        if (query.isEmpty()) {
            resetEpochSeq.set(seq)
            clearLocalState()
            clearNative(seq)
            return null
        }
        val previous = if (hint == EditHint.PrefixRemaining) null else state
        val provisional = buildProvisionalState(previous, hint)
        state = provisional
        pendingReuseSession = reuseSession

        val worker = queryExecutor ?: return refreshSync(reuseSession, bumpResetEpoch)
        val main = mainExecutor ?: return refreshSync(reuseSession, bumpResetEpoch)
        val t9 = isT9
        val hintsSnapshot = snapshotTapHints()
        val correctionEnabled = pinyinCorrectionEnabled
        val fuzzyEnabled = fuzzyPinyinEnabled
        pendingQueryCount.incrementAndGet()
        try {
            worker.execute {
                try {
                    if (closing.get() || seq != querySeq.get()) return@execute
                    // Compute pure-Kotlin correction plan outside nativeLock so
                    // main-thread select/commit barriers never wait on planner DP.
                    val correctionPlan = computeCorrectionPlan(
                        query = query,
                        t9 = t9,
                        tapHints = hintsSnapshot,
                        correctionEnabled = correctionEnabled,
                        fuzzyEnabled = fuzzyEnabled,
                    )
                    // Coalesce while queued and re-verify inside nativeLock so a
                    // superseded task can never overwrite the session after a
                    // main-thread sync barrier or schema switch.
                    val result = synchronized(nativeLock) {
                        if (closing.get() || seq != querySeq.get()) return@synchronized null
                        runNativeQueryLocked(
                            seq = seq,
                            query = query,
                            t9 = t9,
                            reuseSession = reuseSession,
                            correctionPlan = correctionPlan,
                        )
                    } ?: return@execute
                    // Do not drop already-completed work on newer edits so continuous
                    // mashing still gets progressive updates; only drop on close/reset.
                    if (closing.get() || seq <= resetEpochSeq.get()) return@execute
                    main.execute {
                        deliverAsyncResult(seq, query, result)
                    }
                } finally {
                    pendingQueryCount.decrementAndGet()
                }
            }
        } catch (_: RejectedExecutionException) {
            pendingQueryCount.decrementAndGet()
            // Executor was shut down during service teardown; keep local buffer inert.
        }
        return provisional
    }

    private fun buildProvisionalState(previous: ComposingState?, hint: EditHint): ComposingState {
        val keptCandidates = previous?.candidates.orEmpty()
        if (!isT9) {
            return ComposingState(qwertyBuffer, keptCandidates)
        }
        val prevText = previous?.text?.takeIf { it.isNotEmpty() }
        val displayText = when (hint) {
            is EditHint.Input -> when {
                prevText == null -> {
                    t9PendingEcho = ""
                    t9Buffer.formatDisplayText(firstComment = null, firstEnd = 0)
                }
                // When a slow query is already in flight (e.g. long random mashing),
                // echo both any held first-burst char and the new char immediately so
                // neither the editor nor Return (确认) ever loses a keystroke; on the
                // fast idle path (< 2 ms) keep prevText to avoid raw-digit flash.
                pendingQueryCount.get() > 0 -> {
                    val echoed = "$prevText$t9PendingEcho${hint.ch}"
                    t9PendingEcho = ""
                    echoed
                }
                else -> {
                    t9PendingEcho += hint.ch
                    prevText
                }
            }
            is EditHint.Backspace -> when {
                t9PendingEcho.isNotEmpty() && hint.rawShrank -> {
                    t9PendingEcho = t9PendingEcho.dropLast(1)
                    prevText ?: t9Buffer.formatDisplayText(firstComment = null, firstEnd = 0)
                }
                prevText == null -> {
                    t9PendingEcho = ""
                    t9Buffer.formatDisplayText(firstComment = null, firstEnd = 0)
                }
                hint.rawShrank -> trimLastVisibleChar(prevText, fallback = t9Buffer.rimeInput)
                else -> prevText
            }
            EditHint.PinyinChange, EditHint.Flush -> {
                t9PendingEcho = ""
                prevText ?: t9Buffer.formatDisplayText(firstComment = null, firstEnd = 0)
            }
            EditHint.PrefixRemaining -> {
                t9PendingEcho = ""
                t9Buffer.formatDisplayText(firstComment = null, firstEnd = 0)
            }
        }
        return ComposingState(
            text = displayText,
            candidates = keptCandidates,
            pinyinOptions = t9Buffer.pinyinOptions,
            selectedPinyinIndex = t9Buffer.selectedPinyinIndex,
            rawBuffer = t9Buffer.rawInput,
            lockedPinyin = t9Buffer.lockedPinyinSpec,
        )
    }

    private fun deliverAsyncResult(seq: Long, queryAtIssue: String, result: QueryResult) {
        if (closing.get() || state == null || deferredQueryPending) return
        if (seq <= resetEpochSeq.get() || seq <= displayedSeq) return
        val currentSeq = querySeq.get()
        if (seq == currentSeq) {
            val next = applyExactQueryResult(seq, result)
            onAsyncStateUpdated?.invoke(next)
            return
        }
        // Progressive intermediate update while typing forward: only accept
        // monotonic prefix extensions so a stale longer query can never
        // resurrect deleted characters or clobber a pinyin lock.
        val liveQuery = currentQuery()
        if (!liveQuery.startsWith(queryAtIssue)) return
        displayedSeq = seq
        t9PendingEcho = ""
        val next = if (isT9) {
            val composed = t9Buffer.formatDisplayText(result.firstComment, result.firstEnd)
            // 候选栏/组字区到底拿到什么注释，让程序自己打出来（截图在本机渲染不出来）。
            probeLog(
                "state t9 text=\"$composed\" cand0=${result.texts.firstOrNull()} " +
                    "comment=\"${result.firstComment}\" end=${result.firstEnd}",
            )
            ComposingState(
                text = composed,
                candidates = result.texts,
                pinyinOptions = t9Buffer.pinyinOptions,
                selectedPinyinIndex = t9Buffer.selectedPinyinIndex,
                rawBuffer = t9Buffer.rawInput,
                lockedPinyin = t9Buffer.lockedPinyinSpec,
            )
        } else {
            ComposingState(qwertyBuffer, result.texts)
        }
        state = next
        onAsyncStateUpdated?.invoke(next)
    }

    private fun refreshSync(reuseSession: Boolean, bumpResetEpoch: Boolean): ComposingState? {
        if (closing.get()) return null
        val query = currentQuery()
        val seq = querySeq.incrementAndGet()
        if (bumpResetEpoch) resetEpochSeq.set(seq - 1L)
        if (query.isEmpty()) {
            resetEpochSeq.set(seq)
            clearLocalState()
            synchronized(nativeLock) {
                invalidateNativeCacheLocked()
                bridge.clear(session)
            }
            return null
        }
        val correctionPlan = computeCorrectionPlan(
            query = query,
            t9 = isT9,
            tapHints = snapshotTapHints(),
            correctionEnabled = pinyinCorrectionEnabled,
            fuzzyEnabled = fuzzyPinyinEnabled,
        )
        val result = synchronized(nativeLock) {
            runNativeQueryLocked(
                seq = seq,
                query = query,
                t9 = isT9,
                reuseSession = reuseSession,
                correctionPlan = correctionPlan,
            )
        }
        return applyExactQueryResult(seq, result)
    }

    private fun snapshotTapHints(): List<PinyinTapHint> =
        if (!isT9 && pinyinCorrectionEnabled && qwertyTapHints.isNotEmpty()) {
            ArrayList(qwertyTapHints)
        } else {
            emptyList()
        }

    private fun computeCorrectionPlan(
        query: String,
        t9: Boolean,
        tapHints: List<PinyinTapHint>,
        correctionEnabled: Boolean,
        fuzzyEnabled: Boolean,
    ): PinyinCorrectionPlanner.Plan? =
        if (!t9 && correctionEnabled) {
            PinyinCorrectionPlanner.plan(
                raw = query,
                tapHints = tapHints,
                fuzzyPinyin = fuzzyEnabled,
            )
        } else {
            null
        }

    private fun runNativeQueryLocked(
        seq: Long,
        query: String,
        t9: Boolean,
        reuseSession: Boolean,
        correctionPlan: PinyinCorrectionPlanner.Plan?,
    ): QueryResult {
        val commentsArg = if (t9) nativeMenuComments else null
        if (!reuseSession) bridge.setInput(session, query)
        var texts = bridge.menu(session, MENU_LIMIT, nativeMenuSpans, commentsArg)
        if (reuseSession && texts.isNullOrEmpty()) {
            // Some sessions only answer after a fresh set_input; fall back
            // without losing the buffer.
            bridge.setInput(session, query)
            texts = bridge.menu(session, MENU_LIMIT, nativeMenuSpans, commentsArg)
        }
        nativeSessionQuery = query
        val raw = texts ?: emptyArray()
        probeLog(
            "query t9=$t9 schema=$activeSchema q=\"$query\" cands=${raw.size} " +
                "comments=${commentsArg?.size ?: -1} reuse=$reuseSession " +
                "first=${raw.firstOrNull()?.let { "\"$it\"" } ?: "null"}",
        )
        if (t9 && raw.size < nativeMenuComments.size) {
            nativeMenuComments.fill(null, raw.size, nativeMenuComments.size)
        }
        val start = nativeMenuSpans[0]
        // Guard against stray pure-English entries (e.g. custom_phrase.txt
        // samples). Chinese mode keeps Chinese and mixed cn_en phrases; keep
        // the original indices so selecting a filtered candidate still selects
        // in Rime.
        val items = ArrayList<String>(raw.size)
        val originalIndices = IntArray(raw.size)
        val ends = IntArray(raw.size)
        var outIndex = 0
        var firstComment: String? = null
        var firstEnd = 0
        for (i in raw.indices) {
            if (outIndex >= MENU_LIMIT) break
            val candidate = raw[i]
            if (!isEnglishCandidate(candidate)) {
                val endOffset = (nativeMenuSpans[i + 1] - start).coerceAtLeast(0)
                if (outIndex == 0 && t9) {
                    firstComment = if (i < nativeMenuComments.size) nativeMenuComments[i] else null
                    firstEnd = endOffset
                }
                items.add(candidate)
                originalIndices[outIndex] = i
                ends[outIndex] = endOffset
                outIndex++
            }
        }
        val rawResult = QueryResult(
            texts = items,
            originalIndices = if (outIndex == originalIndices.size) originalIndices else originalIndices.copyOf(outIndex),
            ends = if (outIndex == ends.size) ends else ends.copyOf(outIndex),
            firstComment = firstComment,
            firstEnd = firstEnd,
        )
        val finalResult = if (correctionPlan != null) {
            runShadowCorrectionLocked(query, rawResult, correctionPlan)
        } else {
            rawResult
        }
        lastCompletedSeq = seq
        lastCompletedResult = finalResult
        return finalResult
    }

    private fun runShadowCorrectionLocked(
        rawQuery: String,
        rawResult: QueryResult,
        plan: PinyinCorrectionPlanner.Plan,
    ): QueryResult {
        val tailLength = plan.correctedQuery.length - plan.fullPrefixLength
        // When preserving a multi-char incomplete trailing prefix (e.g.
        // wusonhzhon -> wusong + zhon), query only the complete syllable prefix
        // so Rime cannot split the unfinished tail into noisy abbrev gibberish
        // (e.g. zh+o+n) ahead of the clean prefix phrase. Keep 1-char tails
        // (e.g. nihaom -> 你好吗) intact so single-initial completions still rank.
        val shadowQuery = if (tailLength >= 2) {
            plan.correctedQuery.substring(0, plan.fullPrefixLength)
        } else {
            plan.correctedQuery
        }
        bridge.setInput(session, shadowQuery)
        nativeSessionQuery = shadowQuery
        val shadowRaw = bridge.menu(session, SHADOW_MENU_LIMIT, nativeMenuSpans, null) ?: return rawResult
        if (shadowRaw.isEmpty()) return rawResult

        val shadowStart = nativeMenuSpans[0]
        val maxShadows = when (plan.placement) {
            PinyinCorrectionPlanner.Placement.TOP -> MAX_TOP_CORRECTIONS
            PinyinCorrectionPlanner.Placement.SECOND -> MAX_SECOND_CORRECTIONS
        }
        val shadowTexts = ArrayList<String>(maxShadows)
        val shadowOrigIndices = IntArray(maxShadows)
        val shadowEnds = IntArray(maxShadows)
        var shadowCount = 0
        fun collectShadowMatches(minEnd: Int) {
            for (i in shadowRaw.indices) {
                if (shadowCount >= maxShadows) break
                val candidate = shadowRaw[i]
                if (isEnglishCandidate(candidate)) continue
                val endOffset = (nativeMenuSpans[i + 1] - shadowStart).coerceAtLeast(0)
                if (endOffset < minEnd) continue
                if (candidate in shadowTexts) continue
                shadowTexts.add(candidate)
                shadowOrigIndices[shadowCount] = i
                shadowEnds[shadowCount] = plan.mapConsumedToRaw(endOffset, rawQuery.length)
                shadowCount++
            }
        }
        // Prefer candidates covering the full shadow query; when keeping a
        // 1-char trailing initial (e.g. nihsom -> nihaom), also accept
        // candidates covering the complete corrected syllable prefix.
        collectShadowMatches(shadowQuery.length)
        if (shadowCount < maxShadows && plan.fullPrefixLength < shadowQuery.length) {
            collectShadowMatches(plan.fullPrefixLength)
        }
        if (shadowCount == 0) return rawResult

        val capacity = (rawResult.texts.size + shadowCount).coerceAtMost(MENU_LIMIT)
        val mergedTexts = ArrayList<String>(capacity)
        val mergedOrig = IntArray(capacity)
        val mergedEnds = IntArray(capacity)
        val mergedFlags = BooleanArray(capacity)
        val seen = HashSet<String>(capacity * 2)
        var out = 0

        fun addRaw(rawIdx: Int) {
            if (out >= capacity) return
            val text = rawResult.texts[rawIdx]
            if (!seen.add(text)) return
            mergedTexts.add(text)
            mergedOrig[out] = rawResult.originalIndices[rawIdx]
            mergedEnds[out] = rawResult.ends[rawIdx]
            mergedFlags[out] = false
            out++
        }

        fun addShadow(sIdx: Int) {
            if (out >= capacity) return
            val text = shadowTexts[sIdx]
            if (!seen.add(text)) return
            mergedTexts.add(text)
            mergedOrig[out] = shadowOrigIndices[sIdx]
            mergedEnds[out] = shadowEnds[sIdx]
            mergedFlags[out] = true
            out++
        }

        when (plan.placement) {
            PinyinCorrectionPlanner.Placement.TOP -> {
                for (s in 0 until shadowCount) addShadow(s)
                for (r in rawResult.texts.indices) addRaw(r)
            }
            PinyinCorrectionPlanner.Placement.SECOND -> {
                if (rawResult.texts.isNotEmpty()) addRaw(0)
                for (s in 0 until shadowCount) addShadow(s)
                for (r in 1 until rawResult.texts.size) addRaw(r)
            }
        }

        return QueryResult(
            texts = mergedTexts,
            originalIndices = if (out == mergedOrig.size) mergedOrig else mergedOrig.copyOf(out),
            ends = if (out == mergedEnds.size) mergedEnds else mergedEnds.copyOf(out),
            firstComment = null,
            firstEnd = 0,
            correctionQuery = shadowQuery,
            isCorrectionFlags = if (out == mergedFlags.size) mergedFlags else mergedFlags.copyOf(out),
        )
    }

    private fun invalidateNativeCacheLocked() {
        lastCompletedSeq = 0L
        lastCompletedResult = null
        nativeSessionQuery = null
    }

    private fun applyExactQueryResult(seq: Long, result: QueryResult): ComposingState {
        lastTexts = result.texts
        lastOriginalIndices = result.originalIndices
        lastEnds = result.ends
        lastCorrectionQuery = result.correctionQuery
        lastIsCorrectionFlags = result.isCorrectionFlags
        syncedSeq = seq
        displayedSeq = seq
        pendingReuseSession = false
        t9PendingEcho = ""
        val next = if (isT9) {
            val composed = t9Buffer.formatDisplayText(result.firstComment, result.firstEnd)
            // 候选栏/组字区到底拿到什么注释，让程序自己打出来（截图在本机渲染不出来）。
            probeLog(
                "state t9 text=\"$composed\" cand0=${result.texts.firstOrNull()} " +
                    "comment=\"${result.firstComment}\" end=${result.firstEnd}",
            )
            ComposingState(
                text = composed,
                candidates = result.texts,
                pinyinOptions = t9Buffer.pinyinOptions,
                selectedPinyinIndex = t9Buffer.selectedPinyinIndex,
                rawBuffer = t9Buffer.rawInput,
                lockedPinyin = t9Buffer.lockedPinyinSpec,
            )
        } else {
            ComposingState(qwertyBuffer, result.texts)
        }
        state = next
        return next
    }

    private fun clearNative(seq: Long) {
        val worker = queryExecutor
        if (worker != null) {
            try {
                worker.execute {
                    if (closing.get() || seq != querySeq.get()) return@execute
                    synchronized(nativeLock) {
                        invalidateNativeCacheLocked()
                        bridge.clear(session)
                    }
                }
            } catch (_: RejectedExecutionException) {
                // Service is tearing down; nativeStop will clear all sessions.
            }
        } else {
            synchronized(nativeLock) {
                invalidateNativeCacheLocked()
                bridge.clear(session)
            }
        }
    }

    private fun clearLocalState() {
        qwertyBuffer = ""
        qwertyTapHints.clear()
        t9Buffer.clear()
        state = null
        lastTexts = emptyList()
        lastEnds = IntArray(0)
        lastOriginalIndices = IntArray(0)
        lastCorrectionQuery = null
        lastIsCorrectionFlags = null
        syncedSeq = 0L
        displayedSeq = 0L
        deferredQueryPending = false
        pendingReuseSession = false
        t9PendingEcho = ""
    }

    companion object {
        private const val TAG = "RimeChineseEngine"
        private const val MENU_LIMIT = 100
        private const val MENU_COMMENT_LIMIT = 8
        private const val SHADOW_MENU_LIMIT = 8
        private const val MAX_TOP_CORRECTIONS = 3
        private const val MAX_SECOND_CORRECTIONS = 1
        private const val MAX_COMMIT_STEPS = 16

        /**
         * Drops one trailing visible character (and any dangling whitespace or
         * syllable delimiter left behind) for smooth provisional T9 deletion;
         * falls back to [fallback] so non-empty buffers never render blank.
         */
        internal fun trimLastVisibleChar(text: String, fallback: String): String {
            var end = text.length
            while (end > 0 && (text[end - 1] == ' ' || text[end - 1] == '\'')) {
                end--
            }
            if (end > 0) end--
            while (end > 0 && (text[end - 1] == ' ' || text[end - 1] == '\'')) {
                end--
            }
            return if (end > 0) text.substring(0, end) else fallback
        }

        /**
         * Installs the prebuilt rime-ice tree if needed, then starts librime and
         * creates a session. [RimeAssets] owns extraction; the native start runs
         * on [executor]. Extraction errors arrive on the main thread.
         */
        internal fun prepare(
            context: Context,
            version: String,
            executor: Executor,
            mainExecutor: Executor? = null,
            initialSchema: ChineseSchema = ChineseSchema.QWERTY,
            initialFuzzyPinyin: Boolean = true,
            initialPinyinCorrection: Boolean = true,
            shouldContinue: () -> Boolean = { true },
            onAsyncStateUpdated: ((ComposingState) -> Unit)? = null,
            onReady: (RimeChineseEngine) -> Unit,
            onError: (RimeAssets.Error) -> Unit,
        ) {
            if (!RimeNative.available) {
                onError(RimeAssets.Error.UNSUPPORTED)
                return
            }
            val app = context.applicationContext
            RimeAssets.ensure(
                app,
                onReady = {
                    if (!shouldContinue()) return@ensure
                    try {
                        executor.execute {
                            if (!shouldContinue()) return@execute
                            try {
                                val shared = StoragePaths.rimeSharedDir(app)
                                val user = StoragePaths.rimeUserDir(app)
                                user.mkdirs()

                                if (!RimeNative.nativeStart(shared.path, user.path, version)) {
                                    onError(RimeAssets.Error.EXTRACT_FAILED)
                                    return@execute
                                }
                                val session = RimeNative.nativeCreateSession()
                                if (session == 0L) {
                                    RimeNative.nativeStop()
                                    onError(RimeAssets.Error.EXTRACT_FAILED)
                                    return@execute
                                }
                                if (!RimeNative.nativeSelectSchema(
                                        session,
                                        initialSchema.resolveSchemaId(initialFuzzyPinyin, initialPinyinCorrection),
                                    )
                                ) {
                                    RimeNative.nativeDestroySession(session)
                                    RimeNative.nativeStop()
                                    onError(RimeAssets.Error.EXTRACT_FAILED)
                                    return@execute
                                }
                                RimeNative.nativeSetOption(session, "ascii_mode", false)
                                onReady(
                                    RimeChineseEngine(
                                        session = session,
                                        initialSchema = initialSchema,
                                        initialFuzzyPinyin = initialFuzzyPinyin,
                                        initialPinyinCorrection = initialPinyinCorrection,
                                        queryExecutor = if (mainExecutor != null) executor else null,
                                        mainExecutor = mainExecutor,
                                        onAsyncStateUpdated = onAsyncStateUpdated,
                                    ),
                                )
                            } catch (error: Throwable) {
                                Log.w(TAG, "prepare failed", error)
                                RimeNative.nativeStop()
                                onError(RimeAssets.Error.EXTRACT_FAILED)
                            }
                        }
                    } catch (_: RejectedExecutionException) {
                        // The service was destroyed while extraction was running.
                        onError(RimeAssets.Error.EXTRACT_FAILED)
                    }
                },
                onError = onError,
            )
        }

        /**
         * Defensive filter keeping Chinese mode free of pure-English entries
         * (such as sample rows in upstream custom_phrase.txt). Short raw pinyin
         * ("pa", "p o") and mixed Chinese-English phrases containing Han
         * ideographs (such as cn_en's "Dock栏", "macOS版", "Cinity厅") stay;
         * anything starting with three ASCII letters and no Han characters is
         * treated as an English word. Kept internal for the unit test.
         */
        internal fun isEnglishCandidate(text: String): Boolean {
            if (text.length < 3) return false
            if (!isAsciiLetter(text[0]) ||
                !isAsciiLetter(text[1]) ||
                !isAsciiLetter(text[2])
            ) {
                return false
            }
            return !containsHan(text)
        }

        private fun isAsciiLetter(character: Char): Boolean =
            character in 'a'..'z' || character in 'A'..'Z'

        private fun containsHan(text: String): Boolean {
            var index = 0
            while (index < text.length) {
                val codePoint = Character.codePointAt(text, index)
                if (Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN) {
                    return true
                }
                index += Character.charCount(codePoint)
            }
            return false
        }
    }
}
