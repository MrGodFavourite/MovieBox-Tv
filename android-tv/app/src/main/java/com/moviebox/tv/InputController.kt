package com.moviebox.tv

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.SystemClock
import android.view.KeyEvent
import android.view.ViewGroup
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout

/** Handles TV D-pad acceleration, OK short/long-press menu trigger, and touch key bar. */
class InputController(
    private val context: Context,
    private val palette: ThemePalette,
    private val isKeyboardShown: () -> Boolean,
    private val send: (String) -> Unit,
    private val onBack: () -> Unit,
    private val onShowMenu: () -> Unit,
    private val onShowKeyboard: () -> Unit,
    private val onShowTypeDialog: () -> Unit,
    private val onOpenLiveTv: () -> Unit
) {
    private var lastKeyAt = 0L
    private var okDown = false
    private var okDownAt = 0L
    private var okLongHandled = false

    private fun sequenceFor(keyCode: Int): String? = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_UP -> "\u001b[A"
        KeyEvent.KEYCODE_DPAD_DOWN -> "\u001b[B"
        KeyEvent.KEYCODE_DPAD_RIGHT -> "\u001b[C"
        KeyEvent.KEYCODE_DPAD_LEFT -> "\u001b[D"
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> "\r"
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> " "
        KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_CHANNEL_UP -> "\u001b[5~"
        KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> "\u001b[6~"
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_TAB -> "\t"
        KeyEvent.KEYCODE_MEDIA_REWIND -> "\u001b[Z"
        KeyEvent.KEYCODE_PROG_YELLOW -> if (isKeyboardShown()) null else "f"
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 ->
            if (isKeyboardShown()) null else ('0' + (keyCode - KeyEvent.KEYCODE_0)).toString()
        in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 ->
            if (isKeyboardShown()) null else ('0' + (keyCode - KeyEvent.KEYCODE_NUMPAD_0)).toString()
        else -> null
    }

    private fun handleRemoteOk(e: KeyEvent): Boolean {
        val now = SystemClock.uptimeMillis()
        if (e.action == KeyEvent.ACTION_DOWN) {
            if (e.repeatCount == 0) {
                okDown = true
                okDownAt = now
                okLongHandled = false
            } else if (okDown && !okLongHandled && now - okDownAt >= 450) {
                okLongHandled = true
                onShowMenu()
            }
            return true
        }
        if (e.action == KeyEvent.ACTION_UP) {
            val wasDown = okDown
            val handled = okLongHandled
            val heldMs = now - okDownAt
            okDown = false
            okLongHandled = false
            if (!wasDown || handled) return true
            if (heldMs >= 600) {
                onShowMenu()
            } else {
                lastKeyAt = now
                send("\r")
            }
        }
        return true
    }

    fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val code = e.keyCode
        if (code == KeyEvent.KEYCODE_DPAD_CENTER && !isKeyboardShown()) return handleRemoteOk(e)
        val isBack = code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE
        val seq = sequenceFor(code)
        if (!isBack && seq == null) return false
        if (e.action != KeyEvent.ACTION_DOWN) return true
        if (isBack) {
            if (e.repeatCount == 0) onBack()
            return true
        }
        val now = SystemClock.uptimeMillis()
        if (e.repeatCount > 0) {
            val minGapMs = when {
                e.repeatCount >= 18 -> 60L
                e.repeatCount >= 8 -> 80L
                else -> 110L
            }
            if (seq == "\r" || seq == " " || now - lastKeyAt < minGapMs) return true
        }
        lastKeyAt = now
        send(seq!!)
        return true
    }

    fun buildTouchKeyRow(): HorizontalScrollView {
        val dp = palette::dp
        val scroll = HorizontalScrollView(context).apply {
            setBackgroundColor(palette.colMantle)
            isHorizontalScrollBarEnabled = false
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(6), dp(4), dp(6), dp(4))
        }
        val keys = listOf(
            "Esc" to { send("\u001b") },
            "Tab" to { send("\t") },
            "↑" to { send("\u001b[A") },
            "↓" to { send("\u001b[B") },
            "←" to { send("\u001b[D") },
            "→" to { send("\u001b[C") },
            "Enter" to { send("\r") },
            "/" to { send("/") },
            "Kbd" to onShowKeyboard,
            "Type" to onShowTypeDialog,
            "Live TV" to onOpenLiveTv,
            "Menu" to onShowMenu
        )
        for ((label, action) in keys) {
            val bg = GradientDrawable().apply {
                setColor(palette.colSurface)
                cornerRadius = dp(6).toFloat()
            }
            val ripple = RippleDrawable(ColorStateList.valueOf(palette.colAccent), bg, null)
            val btn = Button(context).apply {
                text = label
                setTextColor(palette.colText)
                textSize = 12f
                typeface = Typeface.MONOSPACE
                isAllCaps = false
                background = ripple
                setPadding(dp(10), dp(4), dp(10), dp(4))
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setOnClickListener { action() }
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(dp(3), 0, dp(3), 0)
            }
            row.addView(btn, lp)
        }
        scroll.addView(row)
        return scroll
    }
}
