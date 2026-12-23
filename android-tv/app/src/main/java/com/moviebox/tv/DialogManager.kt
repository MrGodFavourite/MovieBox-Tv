package com.moviebox.tv

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.text.InputType
import android.text.format.Formatter
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File

/** Owns the TV search dialog, type dialog, quick menu, and StorageManager USB download folder picker. */
class DialogManager(
    private val activity: Activity,
    private val prefs: SharedPreferences,
    private val palette: ThemePalette,
    private val hasStorage: () -> Boolean,
    private val isKeyboardShown: () -> Boolean,
    private val setKeyboardShown: (Boolean) -> Unit,
    private val hideKeyboard: () -> Unit,
    private val refocusTerminal: () -> Unit,
    private val send: (String) -> Unit,
    private val onPickPlayer: () -> Unit,
    private val onAdjustTextSize: (Int) -> Unit,
    private val onRestartSession: () -> Unit,
    private val onOpenLiveTv: () -> Unit,
    private val onCheckUpdates: () -> Unit,
    private val onRunSelfTest: () -> Unit,
    private val onExportDiagnostics: () -> Unit,
    private val onExitApp: () -> Unit
) {
    private var menuDialog: AlertDialog? = null
    private var tvInputDialog: Dialog? = null
    private var tvInputDismissedByApp = false

    private data class DownloadChoice(
        val label: String,
        val primaryDir: File?,
        val fallbackAppDir: File? = null,
        val isRemovable: Boolean = false,
        val freeBytes: Long = -1L
    )

    fun showTypeDialog() {
        lateinit var dlg: Dialog
        val input = buildSearchInput("Type text or /command")
        fun submit() {
            if (!dlg.isShowing) return
            val txt = input.text.toString()
            dlg.dismiss()
            if (txt.isNotEmpty()) send(txt + "\r")
        }
        dlg = buildSearchDialog("Type text", "Send", input, ::submit)
        showWithKeyboard(dlg, input)
    }

    fun showTvInputDialog() {
        if (tvInputDialog?.isShowing == true) return
        val input = buildSearchInput("Search or type /command")
        var submitted = false
        lateinit var dlg: Dialog
        fun submit() {
            if (submitted) return
            submitted = true
            val txt = input.text.toString()
            tvInputDismissedByApp = true
            dlg.dismiss()
            tvInputDialog = null
            setKeyboardShown(false)
            hideKeyboard()
            refocusTerminal()
            if (txt.isNotEmpty()) send(txt + "\r") else send("\u001b")
        }
        dlg = buildSearchDialog("Search", "Search", input, ::submit)
        dlg.setOnDismissListener {
            tvInputDialog = null
            val byApp = tvInputDismissedByApp
            tvInputDismissedByApp = false
            if (!submitted && !byApp) {
                setKeyboardShown(false)
                hideKeyboard()
                refocusTerminal()
                send("\u001b")
            }
        }
        tvInputDismissedByApp = false
        tvInputDialog = dlg
        showWithKeyboard(dlg, input)
    }

    private fun rounded(fill: Int, stroke: Int, strokeDp: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = palette.dp(radiusDp).toFloat()
        setStroke(palette.dp(strokeDp), stroke)
    }

    private fun buildSearchInput(hintText: String) = EditText(activity).apply {
        val dp = palette::dp
        id = View.generateViewId()
        hint = hintText
        setSingleLine(true)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_NORMAL
        imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        textSize = 18f
        setTextColor(palette.colText)
        setHintTextColor(0xFF9399B2.toInt())
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = rounded(palette.colSurface, palette.colAccent, 2, 8)
    }

    /** Button with a solid highlight when the remote's D-pad focus is on it. */
    private fun buildDialogButton(label: String, onClick: () -> Unit) = Button(activity).apply {
        val dp = palette::dp
        id = View.generateViewId()
        text = label
        isAllCaps = false
        textSize = 15f
        stateListAnimator = null
        minHeight = dp(40)
        minimumHeight = dp(40)
        setPadding(dp(20), 0, dp(20), 0)
        setTextColor(
            ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
                intArrayOf(palette.colBase, palette.colText)
            )
        )
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), rounded(palette.colAccent, palette.colAccent, 1, 8))
            addState(intArrayOf(), rounded(palette.colSurface, palette.colSurface, 1, 8))
        }
        setOnClickListener { onClick() }
    }

    /**
     * A single self-drawn card pinned to the top of the screen. It does not use AlertDialog,
     * whose vendor-themed panels drew a second frame on some TVs, and it leaves the lower
     * part of the screen free for the Android TV / Fire TV on-screen keyboard.
     */
    private fun buildSearchDialog(
        title: String,
        actionLabel: String,
        input: EditText,
        submit: () -> Unit
    ): Dialog {
        val dp = palette::dp
        val dlg = Dialog(activity, android.R.style.Theme_Material_Dialog_NoActionBar)
        val cancel = buildDialogButton("Cancel") { dlg.dismiss() }
        val action = buildDialogButton(actionLabel, submit)

        val buttons = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(12), 0, 0)
            addView(cancel)
            addView(
                action,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(12) }
            )
        }
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(16))
            background = rounded(palette.colBase, palette.colSurface, 1, 12)
            addView(
                TextView(activity).apply {
                    text = title
                    textSize = 20f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(palette.colText)
                    setPadding(0, 0, 0, dp(10))
                }
            )
            addView(
                input,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            addView(buttons)
        }

        input.nextFocusDownId = action.id
        cancel.nextFocusUpId = input.id
        action.nextFocusUpId = input.id
        // Remote OK on the field re-opens the keyboard after it has been closed with Back.
        input.setOnClickListener { showSoftKeyboard(input) }
        input.setOnEditorActionListener { _, actionId, event ->
            val isEnter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_GO ||
                isEnter
            ) {
                submit()
                true
            } else {
                false
            }
        }

        dlg.setContentView(card)
        return dlg
    }

    private fun showSoftKeyboard(input: EditText) {
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        // Flag 0 (explicit request): TVs have no touchscreen and may ignore SHOW_IMPLICIT.
        imm?.showSoftInput(input, 0)
    }

    private fun showWithKeyboard(dlg: Dialog, input: EditText) {
        dlg.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            attributes = attributes.apply { y = palette.dp(27) }
            setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            )
        }
        dlg.show()
        val screenWidth = activity.resources.displayMetrics.widthPixels
        dlg.window?.setLayout(
            minOf(screenWidth - palette.dp(32), palette.dp(560)),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        input.requestFocus()
        input.postDelayed({
            if (!activity.isFinishing && !activity.isDestroyed && dlg.isShowing) {
                input.requestFocus()
                showSoftKeyboard(input)
            }
        }, 200)
    }

    fun dismissTvInputDialog() {
        val dlg = tvInputDialog ?: return
        tvInputDismissedByApp = true
        tvInputDialog = null
        try {
            if (dlg.isShowing) dlg.dismiss()
        } catch (_: Exception) {
        }
    }

    fun dismissAll() {
        dismissTvInputDialog()
        val menu = menuDialog
        menuDialog = null
        try {
            if (menu?.isShowing == true) menu.dismiss()
        } catch (_: Exception) {
        }
    }

    private fun resolveVolumeRoot(vol: StorageVolume): File? {
        if (Build.VERSION.SDK_INT >= 30) {
            return vol.directory
        }
        return try {
            val m = vol.javaClass.getMethod("getPathFile")
            m.invoke(vol) as? File
        } catch (_: Exception) {
            try {
                val m = vol.javaClass.getMethod("getPath")
                (m.invoke(vol) as? String)?.let { File(it) }
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun freeSpaceBytes(dir: File): Long {
        var cur: File? = dir
        while (cur != null && !cur.exists()) {
            cur = cur.parentFile
        }
        val target = cur ?: return -1L
        return try {
            StatFs(target.absolutePath).availableBytes
        } catch (_: Exception) {
            -1L
        }
    }

    private fun formatFreeSpace(bytes: Long): String =
        if (bytes >= 0L) Formatter.formatShortFileSize(activity, bytes) + " free" else "size unknown"

    private fun probeWritable(dir: File): Boolean {
        return try {
            if (!dir.exists() && !dir.mkdirs()) return false
            val probe = File(dir, ".mb_write_probe_${System.currentTimeMillis()}")
            probe.writeText("ok")
            val ok = probe.isFile && probe.length() > 0
            probe.delete()
            ok
        } catch (_: Exception) {
            false
        }
    }

    private fun saveDownloadDir(path: String?) {
        if (path == null) {
            prefs.edit().remove("download_dir").apply()
        } else {
            prefs.edit().putString("download_dir", path).apply()
        }
        onRestartSession()
        Toast.makeText(activity, "Downloads: " + (path ?: "default"), Toast.LENGTH_LONG).show()
    }

    fun pickDownloadFolder() {
        val choices = ArrayList<DownloadChoice>()
        choices.add(DownloadChoice("Default (reset)", null))

        if (hasStorage()) {
            val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val dlFree = freeSpaceBytes(dl)
            choices.add(DownloadChoice("Downloads folder (${formatFreeSpace(dlFree)})", dl, freeBytes = dlFree))

            val mv = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
            val mvFree = freeSpaceBytes(mv)
            choices.add(DownloadChoice("Movies folder (${formatFreeSpace(mvFree)})", mv, freeBytes = mvFree))
        }

        val extAppDirs = activity.getExternalFilesDirs(null).filterNotNull()
        extAppDirs.firstOrNull()?.let { internalApp ->
            val appDl = File(internalApp, "Download")
            val free = freeSpaceBytes(internalApp)
            choices.add(DownloadChoice("App storage (internal, ${formatFreeSpace(free)})", appDl, freeBytes = free))
        }

        val seenRoots = HashSet<String>()
        val sm = activity.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
        if (sm != null && Build.VERSION.SDK_INT >= 24) {
            for (vol in sm.storageVolumes) {
                if (!vol.isRemovable || vol.state != Environment.MEDIA_MOUNTED) continue
                val root = resolveVolumeRoot(vol) ?: continue
                val rootPath = root.absolutePath
                if (!seenRoots.add(rootPath)) continue
                val desc = vol.getDescription(activity)?.takeIf { it.isNotBlank() } ?: root.name
                val free = freeSpaceBytes(root)
                val publicDir = File(root, "MovieBox")
                val matchingAppDir = extAppDirs.drop(1)
                    .firstOrNull { it.absolutePath.startsWith(rootPath) }
                    ?.let { File(it, "Download") }
                choices.add(
                    DownloadChoice(
                        label = "USB: $desc (${formatFreeSpace(free)})",
                        primaryDir = publicDir,
                        fallbackAppDir = matchingAppDir,
                        isRemovable = true,
                        freeBytes = free
                    )
                )
            }
        }

        for (d in extAppDirs.drop(1)) {
            val rootPath = d.absolutePath.substringBefore("/Android")
            if (rootPath.isNotEmpty() && !seenRoots.add(rootPath)) continue
            val free = freeSpaceBytes(d)
            val publicDir = File(rootPath, "MovieBox")
            choices.add(
                DownloadChoice(
                    label = "USB / SD: ${File(rootPath).name} (${formatFreeSpace(free)})",
                    primaryDir = publicDir,
                    fallbackAppDir = File(d, "Download"),
                    isRemovable = true,
                    freeBytes = free
                )
            )
        }

        val labels = choices.map { it.label }.toTypedArray()
        palette.showStyledDialog(
            AlertDialog.Builder(activity)
                .setTitle("Download folder")
                .setItems(labels) { _, i ->
                    val choice = choices[i]
                    val primary = choice.primaryDir
                    if (primary == null) {
                        saveDownloadDir(null)
                        return@setItems
                    }
                    if (probeWritable(primary)) {
                        if (choice.isRemovable) {
                            val freeNote = formatFreeSpace(choice.freeBytes)
                            palette.showStyledDialog(
                                AlertDialog.Builder(activity)
                                    .setTitle("USB download folder ready")
                                    .setMessage(
                                        "Saving to ${primary.absolutePath} ($freeNote).\n\n" +
                                            "Note: FAT32 USB drives cannot store single files larger than 4 GB. " +
                                            "If the drive is unplugged, downloads will pause instead of switching to internal storage."
                                    )
                                    .setPositiveButton("Use this folder") { _, _ -> saveDownloadDir(primary.absolutePath) }
                                    .setNegativeButton("Cancel", null)
                            )
                        } else {
                            saveDownloadDir(primary.absolutePath)
                        }
                        return@setItems
                    }

                    val fallback = choice.fallbackAppDir
                    if (fallback != null && probeWritable(fallback)) {
                        val freeNote = formatFreeSpace(choice.freeBytes)
                        palette.showStyledDialog(
                            AlertDialog.Builder(activity)
                                .setTitle("Using app folder on USB drive")
                                .setMessage(
                                    "Android blocked writing to the public MovieBox folder on this drive.\n\n" +
                                        "Fallback folder: ${fallback.absolutePath} ($freeNote).\n\n" +
                                        "Warning: Uninstalling MovieBox will delete files in this folder. " +
                                        "FAT32 drives also have a 4 GB per-file limit."
                                )
                                .setPositiveButton("Use app folder") { _, _ -> saveDownloadDir(fallback.absolutePath) }
                                .setNegativeButton("Cancel", null)
                        )
                        return@setItems
                    }

                    palette.showStyledDialog(
                        AlertDialog.Builder(activity)
                            .setTitle("Folder not writable")
                            .setMessage(
                                "MovieBox could not write to ${primary.absolutePath}. " +
                                    "Check storage permissions or try another folder."
                            )
                            .setPositiveButton("OK", null)
                    )
                }
        )
    }

    fun showMenu() {
        if (menuDialog?.isShowing == true) return
        val dp = palette::dp
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = GradientDrawable().apply {
                setColor(palette.colBase)
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), palette.colSurface)
            }
        }
        val scroll = ScrollView(activity).apply { isVerticalScrollBarEnabled = false }
        val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(list)
        root.addView(scroll)

        val dlg = AlertDialog.Builder(activity)
            .setView(root)
            .setCancelable(true)
            .create()
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.setOnDismissListener { menuDialog = null }
        menuDialog = dlg

        var firstBtn: Button? = null

        fun addSection(title: String) {
            val tv = TextView(activity).apply {
                text = title
                setTextColor(palette.colAccent)
                textSize = 12f
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(10), dp(10), dp(10), dp(4))
            }
            list.addView(tv)
        }

        fun addAction(label: String, action: () -> Unit) {
            val bg = StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_focused),
                    GradientDrawable().apply {
                        setColor(palette.colSurface)
                        cornerRadius = dp(8).toFloat()
                        setStroke(dp(2), palette.colAccent)
                    }
                )
                addState(
                    intArrayOf(android.R.attr.state_pressed),
                    GradientDrawable().apply {
                        setColor(palette.colSurface)
                        cornerRadius = dp(8).toFloat()
                    }
                )
                addState(
                    intArrayOf(),
                    GradientDrawable().apply {
                        setColor(palette.colMantle)
                        cornerRadius = dp(8).toFloat()
                    }
                )
            }
            val btn = Button(activity).apply {
                text = label
                isAllCaps = false
                setTextColor(palette.colText)
                textSize = 15f
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(10), dp(14), dp(10))
                background = bg
                isFocusable = true
                isFocusableInTouchMode = false
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(4) }
                setOnClickListener {
                    dlg.dismiss()
                    action()
                }
            }
            if (firstBtn == null) firstBtn = btn
            list.addView(btn)
        }

        fun sendShortcut(key: String) {
            if (isKeyboardShown()) {
                Toast.makeText(activity, "Close the keyboard first.", Toast.LENGTH_SHORT).show()
                return
            }
            send(key)
        }

        addSection("THIS TITLE")
        addAction("Cycle stream badge filter") { sendShortcut("b") }
        addAction("Favorite / Unfavorite") { sendShortcut("f") }
        addAction("Download") { sendShortcut("d") }

        addSection("GO TO")
        addAction("Search") { send("/") }
        addAction("Browse") { send("/browse\r") }
        addAction("Watch history") { send("/history\r") }
        addAction("Favorites") { send("/favorites\r") }
        addAction("Addons") { send("/config\r") }
        addAction("Addons from phone (Web)") { showPhoneAddonWebDialog() }
        addAction("Live TV (AnyFilm)") { onOpenLiveTv() }
        addAction("Live TV (IPTV / M3U)") { send("/list\r") }
        addAction("IPTV sources") { send("/list sources\r") }
        addAction("Refresh IPTV channels") { send("/list refresh\r") }

        addSection("APP")
        addAction("Settings") { send("/settings\r") }
        addAction("Help") { send("/help\r") }
        addAction("Type text") { showTypeDialog() }
        addAction("Default video player") { onPickPlayer() }
        addAction("Download folder") { pickDownloadFolder() }
        addAction("Text bigger") { onAdjustTextSize(2) }
        addAction("Text smaller") { onAdjustTextSize(-2) }
        addAction("MovieBox self-test") { onRunSelfTest() }
        addAction("Export diagnostics") { onExportDiagnostics() }
        addAction("Check for updates") { onCheckUpdates() }
        addAction("Exit app") { onExitApp() }

        dlg.show()
        firstBtn?.requestFocus()
    }

    private fun showPhoneAddonWebDialog() {
        val dp = palette::dp
        val statusTv = TextView(activity).apply {
            text = "Waiting for URL from your phone browser..."
            setTextColor(palette.colText)
            alpha = 0.75f
            textSize = 14f
            setPadding(0, dp(10), 0, dp(12))
        }
        val server = AddonWebServer { url ->
            send("/config add $url\r")
            statusTv.text = "Sent to MovieBox-Tv: $url"
            Toast.makeText(activity, "Installing addon from phone...", Toast.LENGTH_SHORT).show()
        }
        val url = server.start()
        if (url == null) {
            Toast.makeText(activity, "Could not start local web server.", Toast.LENGTH_SHORT).show()
            return
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(20), dp(22), dp(18))
            background = GradientDrawable().apply {
                setColor(palette.colBase)
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), palette.colSurface)
            }
        }
        val titleTv = TextView(activity).apply {
            text = "Add Addons from Phone"
            setTextColor(palette.colAccent)
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
        }
        val hintTv = TextView(activity).apply {
            text = "Open this link on your phone (same Wi-Fi) and paste any Stremio / AIOStreams / Nuvio URL:"
            setTextColor(palette.colText)
            textSize = 14f
            setPadding(0, dp(10), 0, dp(10))
        }
        val urlTv = TextView(activity).apply {
            text = url
            setTextColor(palette.colAccent)
            textSize = 20f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(palette.colMantle)
                cornerRadius = dp(8).toFloat()
            }
        }
        lateinit var dlg: AlertDialog
        val closeBtn = Button(activity).apply {
            text = "Close"
            isAllCaps = false
            setTextColor(palette.colText)
            setBackgroundColor(palette.colSurface)
            isFocusable = true
            setOnClickListener { dlg.dismiss() }
        }
        root.addView(titleTv)
        root.addView(hintTv)
        root.addView(urlTv)
        root.addView(statusTv)
        root.addView(closeBtn)

        dlg = AlertDialog.Builder(activity)
            .setView(root)
            .setCancelable(true)
            .create()
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.setOnDismissListener {
            server.stop()
            refocusTerminal()
        }
        dlg.show()
        closeBtn.requestFocus()
    }
}
