package com.moviebox.tv.ui.home

import android.app.Activity
import android.app.AlertDialog
import android.widget.LinearLayout
import android.widget.TextView
import com.moviebox.tv.core.model.MediaCard
import com.moviebox.tv.core.theme.AppTheme
import com.moviebox.tv.core.theme.ThemeViews

/**
 * Hold OK Quick Menu triggered by long-press OK/Enter on any poster:
 * - Header with title
 * - Favorite / Unfavorite (focused first)
 * - Remove from History
 * - Video Player (with active player badge)
 * - Download
 * - Check for Updates
 */
object HoldMenuDialog {
    fun show(
        activity: Activity,
        card: MediaCard,
        isFavorite: Boolean,
        activePlayerLabel: String,
        onToggleFavorite: () -> Unit,
        onRemoveFromHistory: () -> Unit,
        onChoosePlayer: () -> Unit,
        onDownload: () -> Unit,
        onCheckUpdates: () -> Unit
    ) {
        val spec = AppTheme.current
        val pad = ThemeViews.dp(activity, 16)
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val header = TextView(activity).apply {
            text = card.title
            setTextColor(spec.text)
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, ThemeViews.dp(activity, 12))
        }
        container.addView(header)

        lateinit var dlg: AlertDialog

        fun addAction(label: String, isFirst: Boolean = false, action: () -> Unit): TextView {
            val tv = TextView(activity).apply {
                text = label
                setTextColor(spec.text)
                textSize = 15f
                isFocusable = true
                isClickable = true
                background = ThemeViews.focusableCardBackground(activity, spec, radiusDp = 8)
                val hPad = ThemeViews.dp(activity, 14)
                val vPad = ThemeViews.dp(activity, 12)
                setPadding(hPad, vPad, hPad, vPad)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = ThemeViews.dp(activity, 8)
                }
                setOnClickListener {
                    dlg.dismiss()
                    action()
                }
            }
            container.addView(tv)
            if (isFirst) tv.post { tv.requestFocus() }
            return tv
        }

        addAction(if (isFavorite) "★ Remove from Favorites" else "☆ Add to Favorites", isFirst = true) {
            onToggleFavorite()
        }
        addAction("✕ Remove from History") { onRemoveFromHistory() }
        addAction("▶ Video Player  [$activePlayerLabel]") { onChoosePlayer() }
        addAction("⬇ Download") { onDownload() }
        addAction("↻ Check for Updates") { onCheckUpdates() }

        dlg = ThemeViews.showStyledDialog(
            activity,
            AlertDialog.Builder(activity).setView(container),
            spec
        )
    }
}
