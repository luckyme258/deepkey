package com.copydeep.deepkey.ime

/**
 * Debug 包注入通道的汇流点。
 *
 * 只有 `app/src/debug` 里的广播接收器会调用 [submit]，release 包没有任何注册者，
 * 因此这条通道在正式包里恒为 false——不会对外暴露任何可被第三方触发的入口。
 *
 * 注入走的是和真人点击完全相同的路径（`ChineseInputController` → 候选 → 上屏 → 学习 → 埋点），
 * 只是把"手指"换成了 adb 广播，所以日志数据不是伪造的。
 */
object DebugInjection {

    @Volatile
    private var sink: ((pinyin: String, selectIndex: Int) -> Boolean)? = null

    fun attach(sink: (pinyin: String, selectIndex: Int) -> Boolean) {
        this.sink = sink
    }

    fun detach() {
        sink = null
    }

    /** @return true 表示注入请求已被输入法接收（入队到主线程）。 */
    fun submit(pinyin: String, selectIndex: Int): Boolean =
        sink?.invoke(pinyin, selectIndex) ?: false
}
