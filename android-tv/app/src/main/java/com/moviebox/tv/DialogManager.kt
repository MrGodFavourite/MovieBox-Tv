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
import android.text.TextUtils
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
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File

/**
 * Owns the unified native TV Quick Menu side-drawer (Suggestion 3),
 * the native Search + Provider Pill Bar + Dark TV Keyboard dialog (Suggestion 3),
 * and the StorageManager USB download folder picker.
 */
class DialogManager(
    private val activity: Activity,
    private val prefs: SharedPreferences,
    private val palette: ThemePalette,
    private val isTvDevice: Boolean,
    private val getActiveProvider: () -> String,
    private val getProviders: () -> List<String>,
    private val onSwitchProvider: (String) -> Unit,
    private val hasStorage: () -> Boolean,
    private val send: (String) -> Unit,
    private val onPickPlayer: () -> Unit,
    private val onDownloadDirChanged: (String?) -> Unit,
    private val onOpenIptv: () -> Unit,
    private val onOpenAnyFilm: () -> Unit,
    private val onCheckUpdates: () -> Unit,
    private val onRunSelfTest: () -> Unit,
    private val onExportDiagnostics: () -> Unit,
    private val onExitApp: () -> Unit
) {
    private var menuDialog: Dialog? = null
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
        showUnifiedSearchDialog(hintText = "Search movies, shows, genres...")
    }

    private fun rounded(fill: Int, stroke: Int, strokeDp: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = palette.dp(radiusDp).toFloat()
        if (strokeDp > 0) setStroke(palette.dp(strokeDp), stroke)
    }

    /**
     * Suggestion 3: Unified Native Search Dialog with top crimson-accented Provider Pill Bar,
     * sleek pill search input, and an inline dark rounded 10-column TV keyboard.
     */
    private fun showUnifiedSearchDialog(hintText: String) {
        if (tvInputDialog?.isShowing == true) return
        val dp = palette::dp
        var submitted = false
        var selectedProvider = getActiveProvider()

        val dlg = Dialog(activity, android.R.style.Theme_Material_Dialog_NoActionBar)
        val input = EditText(activity).apply {
            id = View.generateViewId()
            hint = hintText
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_NORMAL
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            textSize = 17f
            setTextColor(palette.colText)
            setHintTextColor(0xFF8B92A5.toInt())
            background = null
            setPadding(dp(10), dp(12), dp(10), dp(12))
            if (isTvDevice) {
                showSoftInputOnFocus = false
            }
        }

        fun submit() {
            if (submitted) return
            submitted = true
            val txt = input.text.toString().trim()
            tvInputDismissedByApp = true
            dlg.dismiss()
            tvInputDialog = null
            if (txt.isNotEmpty()) {
                send(txt + "\r")
            }
        }

        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }

        // 1) Provider Switcher Pill Bar
        val providers = getProviders().ifEmpty {
            listOf("MovieBox", "4KHDHub", "Dramachi", "MX Player", "AniFam", "Addons")
        }
        val providerButtons = ArrayList<Button>(providers.size)
        val providerBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(5), dp(6), dp(5))
            background = rounded(palette.colDrawerBg, palette.colDrawerBorder, 1, 24)
        }

        fun refreshProviderPills() {
            for (btn in providerButtons) {
                val label = btn.text.toString()
                val isActive = label.equals(selectedProvider, ignoreCase = true)
                btn.setTextColor(
                    ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
                        intArrayOf(Color.WHITE, if (isActive) Color.WHITE else palette.colTextDim)
                    )
                )
                btn.typeface = if (isActive) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                btn.background = StateListDrawable().apply {
                    addState(
                        intArrayOf(android.R.attr.state_focused),
                        rounded(
                            if (isActive) palette.colCrimson else palette.colCardBg,
                            palette.colCrimson,
                            2,
                            20
                        )
                    )
                    addState(
                        intArrayOf(),
                        if (isActive) {
                            rounded(palette.colCrimson, palette.colCrimson, 0, 20)
                        } else {
                            ColorDrawable(Color.TRANSPARENT)
                        }
                    )
                }
            }
        }

        for (prov in providers) {
            val btn = Button(activity).apply {
                id = View.generateViewId()
                text = prov
                isAllCaps = false
                textSize = 14f
                stateListAnimator = null
                minHeight = dp(36)
                minimumHeight = dp(36)
                minWidth = 0
                minimumWidth = 0
                setPadding(dp(18), dp(6), dp(18), dp(6))
                isFocusable = true
                setOnClickListener {
                    selectedProvider = prov
                    refreshProviderPills()
                    onSwitchProvider(prov)
                }
            }
            providerButtons.add(btn)
            providerBar.addView(
                btn,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(4) }
            )
        }
        refreshProviderPills()
        outer.addView(
            providerBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        )

        // 2) Pill Search Input Box
        val searchBox = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(2), dp(14), dp(2))
            background = rounded(palette.colCardBg, 0xFF3A3A48.toInt(), 1, 26)
        }
        val searchIcon = ImageView(activity).apply {
            setImageDrawable(MenuIcons.create(MenuIcons.Kind.SEARCH, dp(20), palette.colIconMuted))
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8) }
        }
        searchBox.addView(searchIcon)
        searchBox.addView(
            input,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        input.setOnFocusChangeListener { _, hasFocus ->
            searchBox.background = rounded(
                palette.colCardBg,
                if (hasFocus) palette.colCrimson else 0xFF3A3A48.toInt(),
                if (hasFocus) 2 else 1,
                26
            )
        }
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
        outer.addView(
            searchBox,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        )

        // 3) Inline Dark Rounded 10-Column TV Keyboard (Suggestion 3)
        var initialFocusView: View = input
        if (isTvDevice) {
            val kbdCard = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = rounded(palette.colDrawerBg, palette.colDrawerBorder, 1, 14)
            }

            val rows = listOf(
                listOf("A", "B", "C", "D", "E", "F", "G", "H", "I", "J"),
                listOf("K", "L", "M", "N", "O", "P", "Q", "R", "S", "T"),
                listOf("U", "V", "W", "X", "Y", "Z", "1", "2", "3", "4"),
                listOf("5", "6", "7", "8", "9", "0", "Space", "⌫", "Clear", "Go")
            )

            fun makeKeyBg(isGo: Boolean) = StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_focused),
                    rounded(palette.colCrimson, palette.colCrimson, 0, 8)
                )
                addState(
                    intArrayOf(android.R.attr.state_pressed),
                    rounded(palette.colCrimson, palette.colCrimson, 0, 8)
                )
                addState(
                    intArrayOf(),
                    rounded(
                        if (isGo) 0xFF231619.toInt() else palette.colCardBg,
                        if (isGo) palette.colCrimson else palette.colCardBorder,
                        1,
                        8
                    )
                )
            }

            for ((rowIdx, keys) in rows.withIndex()) {
                val rowLayout = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                }
                for ((colIdx, label) in keys.withIndex()) {
                    val isSpecial = label.length > 1 || label == "⌫"
                    val isGo = label == "Go"
                    val keyBtn = Button(activity).apply {
                        id = View.generateViewId()
                        text = if (isGo) "🔍" else label
                        isAllCaps = false
                        textSize = when {
                            label == "Space" || label == "Clear" -> 12f
                            else -> 15f
                        }
                        typeface = Typeface.DEFAULT_BOLD
                        stateListAnimator = null
                        minWidth = 0
                        minimumWidth = 0
                        minHeight = dp(42)
                        minimumHeight = dp(42)
                        setPadding(dp(4), 0, dp(4), 0)
                        setTextColor(
                            ColorStateList(
                                arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
                                intArrayOf(
                                    Color.WHITE,
                                    if (isSpecial && !isGo) palette.colTextDim else Color.WHITE
                                )
                            )
                        )
                        background = makeKeyBg(isGo)
                        isFocusable = true
                        setOnClickListener {
                            when (label) {
                                "Space" -> input.append(" ")
                                "⌫" -> {
                                    val cur = input.text
                                    if (cur.isNotEmpty()) cur.delete(cur.length - 1, cur.length)
                                }
                                "Clear" -> input.setText("")
                                "Go" -> submit()
                                else -> input.append(label.lowercase())
                            }
                        }
                    }
                    if (rowIdx == 0 && colIdx == 0) {
                        initialFocusView = keyBtn
                    }
                    rowLayout.addView(
                        keyBtn,
                        LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                            setMargins(dp(3), dp(3), dp(3), dp(3))
                        }
                    )
                }
                kbdCard.addView(
                    rowLayout,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
            }

            outer.addView(
                kbdCard,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            )

            outer.addView(
                TextView(activity).apply {
                    text = "Trending: Sci-Fi, Action, Thriller, New Releases"
                    textSize = 12f
                    setTextColor(0xFF7A8294.toInt())
                    gravity = Gravity.CENTER
                }
            )
        } else {
            val cancel = buildDialogButton("Cancel") { dlg.dismiss() }
            val action = buildDialogButton("Search", ::submit)
            val buttons = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                addView(cancel)
                addView(
                    action,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dp(12) }
                )
            }
            outer.addView(
                buttons,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }

        if (isTvDevice) {
            // OK on the text box opens the system keyboard, which phone-remote keyboards type into.
            input.setOnClickListener { showSoftKeyboard(input) }
            // A wireless keyboard can type while the focus is still on the on-screen keys.
            dlg.setOnKeyListener { _, keyCode, event ->
                val char = event.unicodeChar
                val printable = char != 0 && !Character.isISOControl(char)
                val delete = keyCode == KeyEvent.KEYCODE_DEL
                if (input.hasFocus() || event.action != KeyEvent.ACTION_DOWN || !(printable || delete)) {
                    false
                } else {
                    input.requestFocus()
                    input.setSelection(input.text.length)
                    if (printable) {
                        input.append(String(Character.toChars(char)))
                    } else if (input.text.isNotEmpty()) {
                        input.text.delete(input.text.length - 1, input.text.length)
                    }
                    true
                }
            }
        }

        dlg.setContentView(outer)
        dlg.setOnDismissListener {
            tvInputDialog = null
            val byApp = tvInputDismissedByApp
            tvInputDismissedByApp = false

        }
        tvInputDismissedByApp = false
        tvInputDialog = dlg

        dlg.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.76f)
            setGravity(Gravity.CENTER)
            if (!isTvDevice) {
                setSoftInputMode(
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                        WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
                )
            }
        }
        dlg.show()
        val screenWidth = activity.resources.displayMetrics.widthPixels
        dlg.window?.setLayout(
            minOf(screenWidth - dp(40), dp(620)),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        initialFocusView.requestFocus()
        if (!isTvDevice) {
            input.postDelayed({
                if (!activity.isFinishing && !activity.isDestroyed && dlg.isShowing) {
                    input.requestFocus()
                    showSoftKeyboard(input)
                }
            }, 180)
        }
    }

    /** Button with a crimson highlight when the remote's D-pad focus is on it. */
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
                intArrayOf(Color.WHITE, palette.colText)
            )
        )
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), rounded(palette.colCrimson, palette.colCrimson, 0, 10))
            addState(intArrayOf(), rounded(palette.colCardBg, palette.colCardBorder, 1, 10))
        }
        setOnClickListener { onClick() }
    }

    private fun showSoftKeyboard(input: EditText) {
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(input, 0)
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
        onDownloadDirChanged(path)
        Toast.makeText(activity, "Downloads: " + (path ?: "default"), Toast.LENGTH_LONG).show()
    }

    fun showDownloadFolderPicker() = pickDownloadFolder()

    fun showPhoneAddonInstaller() = showPhoneAddonWebDialog()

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

    /**
     * Suggestion 3: Floating Left Side-Drawer Quick Menu with vertical crimson accent bar,
     * crisp vector icons, and rounded crimson-red focus pills.
     */
    fun showMenu() {
        if (menuDialog?.isShowing == true) return
        val dp = palette::dp
        val dlg = Dialog(activity, android.R.style.Theme_Material_Dialog_NoActionBar)

        val drawer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(20), dp(18), dp(18))
            background = rounded(palette.colDrawerBg, palette.colDrawerBorder, 1, 14)
        }

        // Brand Header: vertical crimson accent bar + bold white MOVIEBOX
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), dp(14))
        }
        val accentBar = View(activity).apply {
            background = rounded(palette.colCrimson, palette.colCrimson, 0, 2)
            layoutParams = LinearLayout.LayoutParams(dp(4), dp(24)).apply { marginEnd = dp(12) }
        }
        val brandTv = TextView(activity).apply {
            text = "MOVIEBOX"
            textSize = 20f
            letterSpacing = 0.06f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.WHITE)
        }
        header.addView(accentBar)
        header.addView(brandTv)
        drawer.addView(header)

        // Hairline divider
        drawer.addView(
            View(activity).apply {
                setBackgroundColor(palette.colDrawerBorder)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(1).coerceAtLeast(1)
                ).apply { bottomMargin = dp(12) }
            }
        )

        val scroll = ScrollView(activity).apply { isVerticalScrollBarEnabled = false }
        val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(list)
        drawer.addView(
            scroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        var firstRow: View? = null

        fun addDivider(sectionLabel: String) {
            list.addView(
                View(activity).apply {
                    setBackgroundColor(palette.colDrawerBorder)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(1).coerceAtLeast(1)
                    ).apply {
                        topMargin = dp(8)
                        bottomMargin = dp(8)
                    }
                }
            )
            list.addView(
                TextView(activity).apply {
                    text = sectionLabel
                    textSize = 11f
                    letterSpacing = 0.08f
                    setTypeface(Typeface.DEFAULT_BOLD)
                    setTextColor(0xFF7A8294.toInt())
                    setPadding(dp(12), dp(2), dp(12), dp(6))
                }
            )
        }

        fun addAction(icon: MenuIcons.Kind, label: String, action: () -> Unit) {
            val iconSize = dp(19)
            val iconNormal = MenuIcons.create(icon, iconSize, palette.colIconMuted)
            val iconFocused = MenuIcons.create(icon, iconSize, Color.WHITE)

            val iconView = ImageView(activity).apply {
                setImageDrawable(iconNormal)
                layoutParams = LinearLayout.LayoutParams(iconSize, iconSize).apply {
                    marginEnd = dp(14)
                }
            }
            val labelView = TextView(activity).apply {
                text = label
                textSize = 15f
                setTextColor(palette.colTextDim)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(11), dp(14), dp(11))
                isFocusable = true
                isFocusableInTouchMode = false
                isClickable = true
                background = StateListDrawable().apply {
                    addState(
                        intArrayOf(android.R.attr.state_focused),
                        rounded(palette.colCrimson, palette.colCrimson, 0, 10)
                    )
                    addState(
                        intArrayOf(android.R.attr.state_pressed),
                        rounded(palette.colCrimson, palette.colCrimson, 0, 10)
                    )
                    addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(4) }

                setOnFocusChangeListener { _, hasFocus ->
                    iconView.setImageDrawable(if (hasFocus) iconFocused else iconNormal)
                    labelView.setTextColor(if (hasFocus) Color.WHITE else palette.colTextDim)
                    labelView.typeface = if (hasFocus) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                }
                setOnClickListener {
                    dlg.dismiss()
                    action()
                }
            }
            row.addView(iconView)
            row.addView(labelView)
            if (firstRow == null) firstRow = row
            list.addView(row)
        }

        fun sendShortcut(key: String) {
            send(key)
        }

        // Primary items matching Suggestion 3 order
        addAction(MenuIcons.Kind.SEARCH, "Search") { showTypeDialog() }
        addAction(MenuIcons.Kind.BROWSE, "Browse") { send("/browse\r") }
        addAction(MenuIcons.Kind.FAVORITE, "Favorite / Unfavorite") { sendShortcut("f") }
        addAction(MenuIcons.Kind.DOWNLOAD, "Download") { sendShortcut("d") }
        addAction(MenuIcons.Kind.HISTORY, "Watch History") { send("/history\r") }
        addAction(MenuIcons.Kind.LIVE_TV, "IPTV") { onOpenIptv() }
        addAction(MenuIcons.Kind.LIVE_TV, "AnyFilm TV") { onOpenAnyFilm() }
        addAction(MenuIcons.Kind.ADDONS, "Addons & Sources") { send("/config\r") }
        addAction(MenuIcons.Kind.SETTINGS, "Settings") { send("/settings\r") }

        addDivider("TOOLS")
        addAction(MenuIcons.Kind.FAVORITE, "Favorites") { send("/favorites\r") }
        addAction(MenuIcons.Kind.FILTER, "Cycle stream badge filter") { sendShortcut("b") }
        addAction(MenuIcons.Kind.PHONE, "Addons from phone (Web)") { showPhoneAddonWebDialog() }
        addAction(MenuIcons.Kind.BROWSE, "Movies & Shows (Streaming Mode)") { send("/stream\r") }

        addDivider("APP")
        addAction(MenuIcons.Kind.PLAYER, "Default video player") { onPickPlayer() }
        addAction(MenuIcons.Kind.FOLDER, "Download folder") { pickDownloadFolder() }
        addAction(MenuIcons.Kind.DIAGNOSTICS, "MovieBox self-test") { onRunSelfTest() }
        addAction(MenuIcons.Kind.DIAGNOSTICS, "Export diagnostics") { onExportDiagnostics() }
        addAction(MenuIcons.Kind.UPDATE, "Check for updates") { onCheckUpdates() }
        addAction(MenuIcons.Kind.HELP, "Help") { send("/help\r") }
        addAction(MenuIcons.Kind.EXIT, "Exit app") { onExitApp() }

        dlg.setContentView(drawer)
        dlg.setCancelable(true)
        dlg.setOnDismissListener {
            menuDialog = null
        }
        menuDialog = dlg

        val dm = activity.resources.displayMetrics
        dlg.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.68f)
            setGravity(Gravity.START or Gravity.CENTER_VERTICAL)
            attributes = attributes.apply {
                x = dp(24)
            }
            setLayout(
                minOf(dp(300), (dm.widthPixels * 0.42f).toInt().coerceAtLeast(dp(240))),
                minOf((dm.heightPixels * 0.86f).toInt(), dp(540))
            )
        }
        dlg.show()
        firstRow?.requestFocus()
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
            val safeUrl = url.trim()
            if (safeUrl.isEmpty() || safeUrl.any { it == '\r' || it == '\n' || it.code < 32 || it.code == 127 }) {
                statusTv.text = "Rejected invalid addon URL."
                return@AddonWebServer
            }
            send("/config add $safeUrl\r")
            statusTv.text = "Sent to MovieBox-Tv: $safeUrl"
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
            background = rounded(palette.colDrawerBg, palette.colDrawerBorder, 1, 14)
        }
        val titleTv = TextView(activity).apply {
            text = "Add Addons from Phone"
            setTextColor(Color.WHITE)
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
        }
        val hintTv = TextView(activity).apply {
            text = "Open this link on your phone (same Wi-Fi) and paste any Stremio / AIOStreams manifest URL:"
            setTextColor(palette.colTextDim)
            textSize = 14f
            setPadding(0, dp(10), 0, dp(10))
        }
        val urlTv = TextView(activity).apply {
            text = url
            setTextColor(palette.colCyan)
            textSize = 20f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(palette.colCardBg, palette.colCardBorder, 1, 8)
        }
        lateinit var dlg: AlertDialog
        val closeBtn = buildDialogButton("Close") { dlg.dismiss() }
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
        }
        dlg.show()
        closeBtn.requestFocus()
    }
}
