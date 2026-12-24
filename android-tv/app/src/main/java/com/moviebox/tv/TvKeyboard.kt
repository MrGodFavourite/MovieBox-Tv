package com.moviebox.tv

import android.app.Activity
import android.content.Context
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout

/**
 * On-screen keyboard for TVs with no popup. An invisible text box holds keyboard focus
 * (Fire TV needs a real text box) and every edit is forwarded live to the terminal UI.
 */
class TvKeyboard(
    private val activity: Activity,
    parent: FrameLayout,
    private val send: (String) -> Unit,
    private val onClosedByBack: () -> Unit
) {
    // Filler text, so that Backspace still produces an edit when nothing new has been typed
    // and can delete text that was already in the app's search bar.
    private val filler = " ".repeat(8)
    private var last = filler
    private var resetting = false
    private var active = false

    private val field: EditText = object : EditText(activity) {
        override fun onKeyPreIme(keyCode: Int, event: KeyEvent?): Boolean {
            if (keyCode == KeyEvent.KEYCODE_BACK && event?.action == KeyEvent.ACTION_UP && active) {
                post {
                    this@TvKeyboard.hide()
                    onClosedByBack()
                }
            }
            return super.onKeyPreIme(keyCode, event)
        }
    }.apply {
        alpha = 0f
        background = null
        isCursorVisible = false
        setSingleLine(true)
        // "Visible password" stops the keyboard from autocorrecting or composing words.
        inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_ACTION_SEARCH or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_FULLSCREEN
        isFocusable = false
    }

    init {
        parent.addView(field, FrameLayout.LayoutParams(1, 1))
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (resetting) return
                val now = s?.toString() ?: ""
                val same = last.commonPrefixWith(now).length
                val out = "\u007f".repeat(last.length - same) + now.substring(same)
                last = now
                if (out.isNotEmpty()) send(out)
                if (now.length < filler.length) reset()
            }
        })
        field.setOnEditorActionListener { _, _, _ ->
            send("\r")
            true
        }
    }

    private fun reset() {
        resetting = true
        field.setText(filler)
        field.setSelection(filler.length)
        last = filler
        resetting = false
    }

    private fun imm() = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager

    fun show() {
        active = true
        field.isFocusable = true
        field.isFocusableInTouchMode = true
        reset()
        field.requestFocus()
        val open = Runnable {
            if (active && !activity.isFinishing && !activity.isDestroyed) {
                field.requestFocus()
                imm()?.showSoftInput(field, 0)
            }
        }
        field.post(open)
        field.postDelayed(open, 300)
    }

    fun hide() {
        active = false
        imm()?.hideSoftInputFromWindow(field.windowToken, 0)
        field.clearFocus()
        field.isFocusable = false
    }
}
