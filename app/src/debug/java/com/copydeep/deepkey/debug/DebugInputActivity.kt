package com.copydeep.deepkey.debug

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Debug 专用：提供一个自动聚焦的输入框，保证 DeepKey 的输入法窗口挂载，
 * 这样 [DebugInputReceiver] 的注入才有 InputConnection 可以上屏。
 *
 * 仅存在于 debug 包，release 包里没有这个 Activity。
 */
class DebugInputActivity : Activity() {

    private lateinit var field: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            gravity = Gravity.TOP or Gravity.START
            hint = "DeepKey 注入测试输入框"
        }
        val hintView = TextView(this).apply {
            text = "adb: am broadcast -a com.copydeep.deepkey.DEBUG_INPUT " +
                "-n com.copydeep.deepkey/.debug.DebugInputReceiver --es text nihao --ei select 0"
            textSize = 11f
            setPadding(0, 0, 0, 24)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 120, 48, 48)
            addView(hintView)
            addView(field, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        setContentView(root)

        field.post {
            field.requestFocus()
            getSystemService(InputMethodManager::class.java)
                ?.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    override fun onResume() {
        super.onResume()
        field.post {
            field.requestFocus()
            getSystemService(InputMethodManager::class.java)
                ?.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
        }
    }
}
