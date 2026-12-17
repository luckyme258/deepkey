package com.copydeep.deepkey.ime

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.copydeep.deepkey.ime.clipboard.ClipboardEntry
import com.copydeep.deepkey.ime.clipboard.ClipboardHistoryStore
import com.copydeep.deepkey.ime.emoji.EmojiHistoryStore
import com.copydeep.deepkey.ime.kaomoji.KaomojiHistoryStore
import com.copydeep.deepkey.ime.prediction.ChineseHistorySnapshot
import com.copydeep.deepkey.ime.prediction.EnglishHistorySnapshot
import com.copydeep.deepkey.ime.prediction.FileChineseUserHistory
import com.copydeep.deepkey.ime.prediction.FileUserHistory
import com.copydeep.deepkey.ime.telemetry.Telemetry
import java.io.File

/** Snapshot of all on-device user-learned and historical keyboard data. */
data class UserDataSummary(
    val english: EnglishHistorySnapshot,
    val chineseUserDbBytes: Long,
    val chineseHistory: ChineseHistorySnapshot = ChineseHistorySnapshot.Empty,
    val emoji: List<Pair<String, Int>>,
    val kaomoji: List<Pair<String, Int>> = emptyList(),
    val clipboard: List<ClipboardEntry>,
) {
    val hasAnyData: Boolean
        get() = !english.isEmpty ||
            chineseUserDbBytes > 0L ||
            !chineseHistory.isEmpty ||
            emoji.isNotEmpty() ||
            kaomoji.isNotEmpty() ||
            clipboard.isNotEmpty()
}

/**
 * Coordinates inspection and reset of all local user data between the Settings
 * UI and a live [DeepKeyService] instance (if running in the same process).
 *
 * All clear operations are consistently asynchronous and run disk I/O off the
 * main thread, invoking their completion callback on the main looper.
 */
object UserDataManager {

    /**
     * Registered by [DeepKeyService] while alive so resets keep in-memory
     * stores and Rime sessions in sync with on-disk files.
     */
    internal interface LiveServiceHook {
        fun englishSnapshot(): EnglishHistorySnapshot?
        fun chineseHistorySnapshot(): ChineseHistorySnapshot?
        fun emojiSnapshot(): List<Pair<String, Int>>
        fun kaomojiSnapshot(): List<Pair<String, Int>>
        fun clipboardSnapshot(): List<ClipboardEntry>
        fun clearEnglish(onComplete: (Boolean) -> Unit)
        fun clearChinese(userDbDir: File, onComplete: (Boolean) -> Unit)
        fun clearEmoji(onComplete: (Boolean) -> Unit)
        fun clearKaomoji(onComplete: (Boolean) -> Unit)
        fun clearClipboard(onComplete: (Boolean) -> Unit)
        fun clearAll(userDbDir: File, onComplete: (Boolean) -> Unit)
    }

    @Volatile
    private var liveHook: LiveServiceHook? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    internal fun attach(hook: LiveServiceHook) {
        liveHook = hook
    }

    internal fun detach(hook: LiveServiceHook) {
        if (liveHook === hook) {
            liveHook = null
        }
    }

    /**
     * Executes a disk cleanup task on the shared auto-expiring
     * [HistorySaveScheduler] thread (serializing cleanly with history reads
     * and debounced saves) and posts the result to the main looper.
     */
    internal fun postMain(action: () -> Unit) {
        mainHandler.post(action)
    }

    internal fun runIo(task: () -> Boolean, onComplete: (Boolean) -> Unit) {
        HistorySaveScheduler.execute {
            val ok = task()
            mainHandler.post { onComplete(ok) }
        }
    }

    fun inspect(context: Context): UserDataSummary {
        val app = context.applicationContext
        val hook = liveHook
        val english = hook?.englishSnapshot()
            ?: FileUserHistory.readSnapshot(StoragePaths.predictionHistoryFile(app))
        val chineseHistory = hook?.chineseHistorySnapshot()
            ?: FileChineseUserHistory.readSnapshot(StoragePaths.chinesePredictionHistoryFile(app))
        val emoji = hook?.emojiSnapshot()
            ?: EmojiHistoryStore.readSnapshot(StoragePaths.emojiHistoryFile(app))
        val kaomoji = hook?.kaomojiSnapshot()
            ?: KaomojiHistoryStore.readSnapshot(StoragePaths.kaomojiHistoryFile(app))
        val clipboard = hook?.clipboardSnapshot()
            ?: ClipboardHistoryStore.readEntries(StoragePaths.clipboardHistoryFile(app))
        val chineseBytes = StoragePaths.directorySizeBytes(StoragePaths.chineseUserDbDir(app))
        return UserDataSummary(
            english = english,
            chineseUserDbBytes = chineseBytes,
            chineseHistory = chineseHistory,
            emoji = emoji,
            kaomoji = kaomoji,
            clipboard = clipboard,
        )
    }

    /** Runs [inspect] on the shared history I/O thread and posts the result on the main thread. */
    fun inspectAsync(context: Context, onReady: (UserDataSummary) -> Unit) {
        val app = context.applicationContext
        HistorySaveScheduler.execute {
            val summary = inspect(app)
            mainHandler.post { onReady(summary) }
        }
    }

    fun clearEnglish(context: Context, onComplete: (Boolean) -> Unit) {
        val app = context.applicationContext
        val hook = liveHook
        if (hook != null) {
            hook.clearEnglish(onComplete)
            return
        }
        runIo({ StoragePaths.deleteFileAndTemp(StoragePaths.predictionHistoryFile(app)) }, onComplete)
    }

    fun clearChinese(context: Context, onComplete: (Boolean) -> Unit) {
        val app = context.applicationContext
        val dir = StoragePaths.chineseUserDbDir(app)
        val hook = liveHook
        if (hook != null) {
            hook.clearChinese(dir, onComplete)
            return
        }
        runIo(
            task = {
                val historyOk = StoragePaths.deleteFileAndTemp(
                    StoragePaths.chinesePredictionHistoryFile(app),
                )
                val rimeOk = !dir.exists() || dir.deleteRecursively()
                historyOk && rimeOk
            },
            onComplete = onComplete,
        )
    }

    fun clearEmoji(context: Context, onComplete: (Boolean) -> Unit) {
        val app = context.applicationContext
        val hook = liveHook
        if (hook != null) {
            hook.clearEmoji(onComplete)
            return
        }
        runIo({ StoragePaths.deleteFileAndTemp(StoragePaths.emojiHistoryFile(app)) }, onComplete)
    }

    fun clearKaomoji(context: Context, onComplete: (Boolean) -> Unit) {
        val app = context.applicationContext
        val hook = liveHook
        if (hook != null) {
            hook.clearKaomoji(onComplete)
            return
        }
        runIo({ StoragePaths.deleteFileAndTemp(StoragePaths.kaomojiHistoryFile(app)) }, onComplete)
    }

    fun clearClipboard(context: Context, onComplete: (Boolean) -> Unit) {
        val app = context.applicationContext
        val hook = liveHook
        if (hook != null) {
            hook.clearClipboard(onComplete)
            return
        }
        runIo({ StoragePaths.deleteFileAndTemp(StoragePaths.clipboardHistoryFile(app)) }, onComplete)
    }

    fun clearAll(context: Context, onComplete: (Boolean) -> Unit) {
        val app = context.applicationContext
        val dir = StoragePaths.chineseUserDbDir(app)
        // 埋点日志也属于个人数据，一并清掉。
        Telemetry.clearAll()
        val hook = liveHook
        if (hook != null) {
            hook.clearAll(dir, onComplete)
            return
        }
        runIo(
            task = {
                val englishOk = StoragePaths.deleteFileAndTemp(StoragePaths.predictionHistoryFile(app))
                val chineseHistoryOk = StoragePaths.deleteFileAndTemp(
                    StoragePaths.chinesePredictionHistoryFile(app),
                )
                val emojiOk = StoragePaths.deleteFileAndTemp(StoragePaths.emojiHistoryFile(app))
                val kaomojiOk = StoragePaths.deleteFileAndTemp(StoragePaths.kaomojiHistoryFile(app))
                val clipboardOk = StoragePaths.deleteFileAndTemp(StoragePaths.clipboardHistoryFile(app))
                val chineseOk = !dir.exists() || dir.deleteRecursively()
                englishOk && chineseHistoryOk && emojiOk && kaomojiOk && clipboardOk && chineseOk
            },
            onComplete = onComplete,
        )
    }
}
