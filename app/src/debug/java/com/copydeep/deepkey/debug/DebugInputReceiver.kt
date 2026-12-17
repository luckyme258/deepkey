package com.copydeep.deepkey.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.copydeep.deepkey.ime.DebugInjection

/**
 * Debug 专用：接收 adb 注入的拼音串，交给输入法真实链路处理。
 *
 * ```
 * adb shell am broadcast -a com.copydeep.deepkey.DEBUG_INPUT \
 *   -n com.copydeep.deepkey/.debug.DebugInputReceiver --es text nihao --ei select 0
 * ```
 *
 * `select` 为候选下标，`-1` 表示按空格选首选。
 */
class DebugInputReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val pinyin = intent.getStringExtra(EXTRA_TEXT).orEmpty()
        val select = intent.getIntExtra(EXTRA_SELECT, 0)
        if (pinyin.isEmpty()) {
            Log.w(TAG, "忽略空注入")
            return
        }
        val accepted = DebugInjection.submit(pinyin, select)
        Log.i(TAG, "inject pinyin=$pinyin select=$select accepted=$accepted")
    }

    private companion object {
        const val TAG = "DeepKeyDebug"
        const val ACTION = "com.copydeep.deepkey.DEBUG_INPUT"
        const val EXTRA_TEXT = "text"
        const val EXTRA_SELECT = "select"
    }
}
