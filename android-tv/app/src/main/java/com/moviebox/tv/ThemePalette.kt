package com.moviebox.tv

import android.app.Activity
import android.app.AlertDialog
import android.graphics.drawable.GradientDrawable
import android.view.View

/** Holds the active UI palette (pure #000000 OLED or Catppuccin Mocha) and styles window/dialogs. */
class ThemePalette(private val activity: Activity) {

    var colBase: Int = 0xFF000000.toInt()
        private set
    var colMantle: Int = 0xFF000000.toInt()
        private set
    var colSurface: Int = 0xFF161616.toInt()
        private set
    var colText: Int = 0xFFFFFFFF.toInt()
        private set
    var colAccent: Int = 0xFF38BDF8.toInt()
        private set

    fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()

    fun apply(themeName: String, rootLayout: View?, terminalView: View?) {
        val isOled = themeName.equals("OLED", ignoreCase = true)
        if (isOled) {
            colBase = 0xFF000000.toInt()
            colMantle = 0xFF000000.toInt()
            colSurface = 0xFF161616.toInt()
            colText = 0xFFFFFFFF.toInt()
            colAccent = 0xFF38BDF8.toInt()
        } else {
            colBase = 0xFF1E1E2E.toInt()
            colMantle = 0xFF181825.toInt()
            colSurface = 0xFF313244.toInt()
            colText = 0xFFCDD6F4.toInt()
            colAccent = 0xFFCBA6F7.toInt()
        }
        activity.window.decorView.setBackgroundColor(colBase)
        activity.window.statusBarColor = colBase
        activity.window.navigationBarColor = colMantle
        rootLayout?.setBackgroundColor(colBase)
        terminalView?.setBackgroundColor(colBase)
    }

    fun styleDialogWindow(dlg: AlertDialog) {
        dlg.window?.setBackgroundDrawable(
            GradientDrawable().apply {
                setColor(colBase)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), colSurface)
            }
        )
    }

    fun showStyledDialog(builder: AlertDialog.Builder): AlertDialog {
        val dlg = builder.create()
        styleDialogWindow(dlg)
        dlg.show()
        return dlg
    }
}
