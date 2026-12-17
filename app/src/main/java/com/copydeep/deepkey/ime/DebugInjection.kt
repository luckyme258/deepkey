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

    /** 一次注入请求。 */
    data class Request(
        /** 26 键：拼音字母串；T9：数字 token 串（2–9 与 `'`）。 */
        val text: String,
        /** 候选下标；-1 表示按空格选首选。 */
        val selectIndex: Int,
        /** true 走 T9 token 通道（[ChineseInputController.inputT9Token]）。 */
        val t9: Boolean,
        /** ≥0 时在选候选前先锁第一个音节的第 N 个拼音选项（T9「选拼音」）。 */
        val lockIndex: Int,
    )

    @Volatile
    private var sink: ((Request) -> Boolean)? = null

    fun attach(handler: (Request) -> Boolean) {
        this.sink = handler
    }

    fun detach() {
        sink = null
    }

    /** @return true 表示注入请求已被输入法接收（入队到主线程）。 */
    fun submit(request: Request): Boolean = sink?.invoke(request) ?: false
}
