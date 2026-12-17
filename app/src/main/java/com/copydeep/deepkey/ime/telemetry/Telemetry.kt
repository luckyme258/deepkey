package com.copydeep.deepkey.ime.telemetry

import android.text.InputType
import android.util.Log
import android.view.inputmethod.EditorInfo
import java.io.File
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * 输入行为埋点：只记录"上屏"和"删除"两类事件，供 `tools/telemetry` 离线统计。
 *
 * 设计约束：
 * - 写入落在 `getExternalFilesDir(null)/telemetry/`，不 root 也能 `adb pull`；
 * - 每次事件一次追加写，走单线程守护线程，绝不阻塞主线程；
 * - 隐私开关跟随 [learningAllowed]（密码框、NO_PERSONALIZED_LEARNING 直接丢弃）；
 * - 只保留最近 [RETENTION_DAYS] 天，避免长期占用空间。
 *
 * 文件格式见 `tools/telemetry/README.md`。
 */
object Telemetry {

    private const val LOG_TAG = "DeepKeyDebug"
    private const val CAND_SEP = '\u001F'
    private const val MAX_CANDS = 12
    private const val RETENTION_DAYS = 7L

    private val executor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "deepkey-telemetry").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }
    private val dateFormat = DateTimeFormatter.ofPattern("yyyyMMdd")

    private const val COMMIT_HEADER =
        "# ts\tsession\tapp\tfield\tmode\tcomposing\tcandCount\tcands\tselIndex\tcommitted\tprefixFlag\tfromPrediction"
    private const val UNDO_HEADER = "# ts\tsession\tdeleted\tkind"

    @Volatile private var dir: File? = null
    @Volatile private var appProvider: () -> String = { "" }
    @Volatile private var fieldProvider: () -> String = { "" }
    @Volatile private var modeProvider: () -> String = { "" }
    @Volatile private var learningAllowed: () -> Boolean = { false }
    @Volatile private var sessionId: String = "s0"

    /** 一次上屏事件的原始上下文，由 ChineseInputController 采集。 */
    data class CommitEvent(
        val composing: String,
        val candidates: List<String>,
        val selIndex: Int,
        val committed: String,
        val prefixCommit: Boolean,
        val fromPrediction: Boolean,
    )

    fun attach(
        dir: File,
        appProvider: () -> String,
        fieldProvider: () -> String,
        modeProvider: () -> String,
        learningAllowed: () -> Boolean,
    ) {
        this.dir = dir.also { if (!it.exists()) it.mkdirs() }
        this.appProvider = appProvider
        this.fieldProvider = fieldProvider
        this.modeProvider = modeProvider
        this.learningAllowed = learningAllowed
        prune()
    }

    /** 每次输入会话开始调用，便于离线按会话切分（与输入法自身会话无关，仅作分组用）。 */
    fun startSession() {
        sessionId = java.lang.Long.toHexString(System.currentTimeMillis())
    }

    fun recordCommit(event: CommitEvent) {
        if (!learningAllowed()) return
        val target = dir ?: return
        val cands = event.candidates.take(MAX_CANDS)
        val line = buildString {
            append(System.currentTimeMillis())
            append('\t').append(sessionId)
            append('\t').append(clean(appProvider()))
            append('\t').append(clean(fieldProvider()))
            append('\t').append(clean(modeProvider()))
            append('\t').append(clean(event.composing))
            append('\t').append(cands.size)
            append('\t').append(cands.joinToString(CAND_SEP.toString()) { clean(it) })
            append('\t').append(event.selIndex)
            append('\t').append(clean(event.committed))
            append('\t').append(if (event.prefixCommit) 1 else 0)
            append('\t').append(if (event.fromPrediction) 1 else 0)
        }
        append(File(target, "commit-${today()}.tsv"), COMMIT_HEADER, line)
    }

    fun recordUndo(deleted: String, kind: String) {
        if (!learningAllowed()) return
        val target = dir ?: return
        val cleaned = clean(deleted)
        if (cleaned.isEmpty()) return
        val line = buildString {
            append(System.currentTimeMillis())
            append('\t').append(sessionId)
            append('\t').append(cleaned)
            append('\t').append(clean(kind))
        }
        append(File(target, "undo-${today()}.tsv"), UNDO_HEADER, line)
    }

    /** 丢弃全部埋点日志（用户清除个人数据时调用）。 */
    fun clearAll() {
        val target = dir ?: return
        executor.execute {
            runCatching { target.listFiles()?.forEach { it.delete() } }
        }
    }

    /** 供 `onDestroy` 用：确保已入队的事件写盘。 */
    fun flush() {
        executor.execute { /* barrier */ }
    }

    private fun append(file: File, header: String, line: String) {
        executor.execute {
            runCatching {
                val isNew = !file.exists()
                file.appendText(buildString {
                    if (isNew) append(header).append('\n')
                    append(line).append('\n')
                })
                Log.i(LOG_TAG, "wrote ${file.name} isNew=$isNew")
            }.onFailure {
                Log.w(LOG_TAG, "write failed ${file.absolutePath}: $it")
            }
        }
    }

    private fun today(): String = LocalDate.now().format(dateFormat)

    private fun prune() {
        val target = dir ?: return
        val cutoff = LocalDate.now().minusDays(RETENTION_DAYS).format(dateFormat)
        executor.execute {
            runCatching {
                target.listFiles()?.forEach { f ->
                    val name = f.name
                    val date = name.substringAfter('-', "").substringBefore('.').takeIf { it.length == 8 } ?: return@forEach
                    if (date < cutoff) f.delete()
                }
            }
        }
    }

    /** 字段清洗：TSV 的列分隔、行分隔、候选分隔符一律换成空格。 */
    private fun clean(value: String): String =
        value.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').replace(CAND_SEP, ' ').trim()
}

/** 把 EditorInfo 归一成可与 `commit-*.tsv` 的 field 列对照的短标签。 */
object TelemetryFieldClass {

    fun of(info: EditorInfo?): String {
        if (info == null) return "none"
        val inputType = info.inputType
        return when (inputType and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_TEXT -> when {
                inputType and InputType.TYPE_TEXT_VARIATION_PASSWORD != 0 -> "password"
                inputType and InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD != 0 -> "password"
                inputType and InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD != 0 -> "password"
                inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0 -> "textMulti"
                else -> "text"
            }
            InputType.TYPE_CLASS_NUMBER -> "number"
            InputType.TYPE_CLASS_PHONE -> "phone"
            InputType.TYPE_CLASS_DATETIME -> "datetime"
            else -> "other"
        }
    }
}
