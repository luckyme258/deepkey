package com.copydeep.deepkey.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.copydeep.deepkey.ime.DebugInjection

/**
 * Debug 专用：接收 adb 注入的输入，交给输入法真实链路处理。
 *
 * ```
 * # 26 键拼音
 * adb shell am broadcast -a com.copydeep.deepkey.DEBUG_INPUT \
 *   -n com.copydeep.deepkey/.debug.DebugInputReceiver --es text nihao --ei select 0
 *
 * # T9 数字键（t9=true），先锁第一个音节第 0 个拼音选项（lock=0）再空格上屏
 * adb shell am broadcast -a com.copydeep.deepkey.DEBUG_INPUT \
 *   -n com.copydeep.deepkey/.debug.DebugInputReceiver --es text 426 --ei select -1 --ez t9 true --ei lock 0
 * ```
 *
 * `select` 为候选下标，`-1` 表示按空格选首选；`lock` 缺省 -1 表示不锁音节。
 */
class DebugInputReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
        if (text.isEmpty()) {
            Log.w(TAG, "忽略空注入")
            return
        }
        val request = DebugInjection.Request(
            text = text,
            selectIndex = intent.getIntExtra(EXTRA_SELECT, 0),
            t9 = intent.getBooleanExtra(EXTRA_T9, false),
            lockIndex = intent.getIntExtra(EXTRA_LOCK, -1),
        )
        val accepted = DebugInjection.submit(request)
        Log.i(
            TAG,
            "inject text=${request.text} select=${request.selectIndex} " +
                "t9=${request.t9} lock=${request.lockIndex} accepted=$accepted",
        )
    }

    private companion object {
        const val TAG = "DeepKeyDebug"
        const val ACTION = "com.copydeep.deepkey.DEBUG_INPUT"
        const val EXTRA_TEXT = "text"
        const val EXTRA_SELECT = "select"
        const val EXTRA_T9 = "t9"
        const val EXTRA_LOCK = "lock"
    }
}
