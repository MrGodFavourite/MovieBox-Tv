package com.moviebox.tv

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.Manifest
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.text.format.Formatter
import android.os.SystemClock
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.LruCache
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import android.content.ComponentCallbacks2
import android.util.Log
import java.util.ArrayDeque
import java.util.concurrent.Executors
import android.os.FileObserver
import org.json.JSONObject
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import java.io.File

class MainActivity : Activity(), TerminalViewClient, TerminalSessionClient {

    companion object {
        private const val REQ_PLAY = 4242
    }

    private lateinit var terminalView: TerminalView
    private lateinit var posterOverlay: FrameLayout
    private var session: TerminalSession? = null
    private var sessionDone = false
    private var textPx = 28
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var playFile: File
    private lateinit var postersFile: File
    private lateinit var prefs: SharedPreferences
    private var isTvDevice = false
    private var kbdShown = false
    private var asked = false
    private var menuDialog: AlertDialog? = null
    private var tvInputDialog: AlertDialog? = null
    private var tvInputDismissedByApp = false
    private data class PosterSlot(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
        val path: String
    )

    private class ActivePoster(
        val view: ImageView,
        var slot: PosterSlot,
        var cacheKey: String? = null,
        var job: Future<*>? = null
    )

    private var posterRenderGen = 0L
    private val posterParseExecutor = Executors.newSingleThreadExecutor()
    private val posterDecodeExecutor = Executors.newFixedThreadPool(2)
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private var playObserver: FileObserver? = null
    @Volatile private var activePlaybackStatePath: String? = null
    private val activePosters = ArrayList<ActivePoster>()
    private val posterViewPool = ArrayDeque<ImageView>()
    private val bitmapCache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 1024 / 10).toInt().coerceIn(6 * 1024, 32 * 1024)
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    private var rootLayout: LinearLayout? = null
    private var pendingThemeMigration: String? = null

    // Dynamic palette: pure #000000 OLED (default on TV) or Catppuccin Mocha.
    private var colBase = 0xFF000000.toInt()
    private var colMantle = 0xFF000000.toInt()
    private var colSurface = 0xFF161616.toInt()
    private var colText = 0xFFFFFFFF.toInt()
    private var colAccent = 0xFF38BDF8.toInt()

    private fun applyThemePalette(themeName: String) {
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
        window.decorView.setBackgroundColor(colBase)
        window.statusBarColor = colBase
        window.navigationBarColor = colMantle
        rootLayout?.setBackgroundColor(colBase)
        if (::terminalView.isInitialized) {
            terminalView.setBackgroundColor(colBase)
        }
    }

    private fun styleDialogWindow(dlg: AlertDialog) {
        dlg.window?.setBackgroundDrawable(
            GradientDrawable().apply {
                setColor(colBase)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), colSurface)
            }
        )
    }

    private fun showStyledDialog(builder: AlertDialog.Builder): AlertDialog {
        val dlg = builder.create()
        styleDialogWindow(dlg)
        dlg.show()
        return dlg
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ---------- start ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getSharedPreferences("moviebox", MODE_PRIVATE)

        val isTv = packageManager.hasSystemFeature("android.software.leanback") ||
            packageManager.hasSystemFeature("amazon.hardware.fire_tv")
        isTvDevice = isTv
        terminalView = TerminalView(this, null)
        terminalView.setTerminalViewClient(this)
        val dm = resources.displayMetrics
        val shortSide = minOf(dm.widthPixels, dm.heightPixels)
        textPx = prefs.getInt("text_px", (shortSide / (if (isTv) 34 else 40)).coerceAtLeast(12))
        terminalView.setTextSize(textPx)
        terminalView.isFocusable = true
        // Remote-only UI: touch/mouse must never move focus or open the keyboard on a TV.
        if (isTv) terminalView.setOnTouchListener { _, _ -> true }
        terminalView.isFocusableInTouchMode = true

        if (isTv && !prefs.getBoolean("oled_default_migrated", false)) {
            pendingThemeMigration = "OLED"
            prefs.edit()
                .putBoolean("oled_default_migrated", true)
                .putString("ui_theme", "OLED")
                .apply()
        }
        val initialTheme = prefs.getString("ui_theme", if (isTv) "OLED" else "Mocha") ?: "OLED"
        applyThemePalette(initialTheme)

        val root = LinearLayout(this)
        rootLayout = root
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(colBase)
        if (isTv) {
            // 5% overscan-safe margins on every edge
            root.setPadding(
                (dm.widthPixels * 0.05f).toInt(), (dm.heightPixels * 0.05f).toInt(),
                (dm.widthPixels * 0.05f).toInt(), (dm.heightPixels * 0.05f).toInt()
            )
        }
        window.statusBarColor = colBase
        window.navigationBarColor = colMantle
        val termStack = FrameLayout(this)
        termStack.addView(
            terminalView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        posterOverlay = FrameLayout(this).apply {
            isFocusable = false
            isFocusableInTouchMode = false
            isClickable = false
        }
        termStack.addView(
            posterOverlay,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        root.addView(termStack, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        if (!isTv) {
            root.addView(
                buildKeyRow(),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }
        setContentView(root)

        playFile = File(filesDir, "play-request.txt")
        postersFile = File(filesDir, "posters.tsv")
        terminalView.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) {
                handler.post { updatePosters() }
            }
        }
        startPlayRequestObserver()
        ioExecutor.execute {
            writeOpenScript()
            restoreSettingsSync()
            handler.post {
                if (isFinishing || isDestroyed) return@post
                session = startSession()
                terminalView.attachSession(session)
                terminalView.requestFocus()
                terminalView.alpha = 0f
                terminalView.animate().alpha(1f).setDuration(350).start()
                consumePlayRequest()
            }
        }
        askStoragePermission()
        if (!prefs.getBoolean("hint_shown", false)) {
            prefs.edit().putBoolean("hint_shown", true).apply()
            Toast.makeText(this, "Press Menu for the quick menu.", Toast.LENGTH_LONG).show()
        }
    }

    // ---------- helpers ----------

    private fun send(s: String) {
        session?.write(s)
    }

    private fun showKeyboard() {
        terminalView.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(terminalView, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(terminalView.windowToken, 0)
    }

    private fun showTypeDialog() {
        val input = EditText(this).apply {
            hint = "Type text or /command"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_NORMAL
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("Type text")
            .setView(input)
            .setPositiveButton("Send") { _, _ ->
                val txt = input.text.toString()
                if (txt.isNotEmpty()) send(txt + "\r")
            }
            .setNegativeButton("Cancel", null)
            .create()
        input.setOnEditorActionListener { _, actionId, event ->
            val isEnter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE || isEnter) {
                val txt = input.text.toString()
                dlg.dismiss()
                if (txt.isNotEmpty()) send(txt + "\r")
                true
            } else {
                false
            }
        }
        styleDialogWindow(dlg)
        dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dlg.show()
        input.postDelayed({
            input.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(input, InputMethodManager.SHOW_FORCED)
        }, 120)
    }

    // Fire TV / Android TV native search dialog: Fire OS ignores showSoftInput on TerminalView,
    // so we open a real EditText dialog that reliably brings up the TV on-screen keypad.
    private fun showTvInputDialog() {
        if (tvInputDialog?.isShowing == true) return
        val input = EditText(this).apply {
            hint = "Search or type /command"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_NORMAL
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setTextColor(colText)
            setHintTextColor(0xFF9399B2.toInt())
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(colSurface)
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), colAccent)
            }
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(20), dp(12), dp(20), dp(8))
            addView(
                input,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        var submitted = false
        lateinit var dlg: AlertDialog
        fun submit() {
            if (submitted) return
            submitted = true
            val txt = input.text.toString()
            tvInputDismissedByApp = true
            dlg.dismiss()
            tvInputDialog = null
            kbdShown = false
            hideKeyboard()
            terminalView.requestFocus()
            if (txt.isNotEmpty()) send(txt + "\r") else send("\u001b")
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
        dlg = AlertDialog.Builder(this)
            .setTitle("Search")
            .setView(box)
            .setPositiveButton("Search") { _, _ -> submit() }
            .setNegativeButton("Cancel", null)
            .create()
        dlg.setOnDismissListener {
            tvInputDialog = null
            val byApp = tvInputDismissedByApp
            tvInputDismissedByApp = false
            if (!submitted && !byApp) {
                kbdShown = false
                hideKeyboard()
                terminalView.requestFocus()
                send("\u001b")
            }
        }
        tvInputDismissedByApp = false
        tvInputDialog = dlg
        styleDialogWindow(dlg)
        dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dlg.show()
        input.postDelayed({
            if (dlg.isShowing) {
                input.requestFocus()
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(input, InputMethodManager.SHOW_FORCED)
            }
        }, 120)
    }

    private fun dismissTvInputDialog() {
        val dlg = tvInputDialog ?: return
        tvInputDismissedByApp = true
        tvInputDialog = null
        if (dlg.isShowing) dlg.dismiss()
    }

    // ---------- native HD poster overlay ----------

    private fun quantizeDim(px: Int, maxPx: Int): Int {
        val clamped = px.coerceIn(64, maxPx.coerceAtLeast(64))
        return ((clamped + 31) / 32) * 32
    }

    private fun posterCacheKey(path: String, reqW: Int, reqH: Int): String {
        val dm = resources.displayMetrics
        val bw = quantizeDim(reqW, dm.widthPixels)
        val bh = quantizeDim(reqH, dm.heightPixels)
        return "$path@${bw}x$bh"
    }

    private fun decodeScaledBitmap(path: String, reqW: Int, reqH: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            val srcW = bounds.outWidth
            val srcH = bounds.outHeight
            if (srcW <= 0 || srcH <= 0) return null

            val dm = resources.displayMetrics
            val targetW = reqW.coerceIn(64, dm.widthPixels.coerceAtLeast(64))
            val targetH = reqH.coerceIn(64, dm.heightPixels.coerceAtLeast(64))

            var sample = 1
            while (srcW / (sample * 2) >= targetW && srcH / (sample * 2) >= targetH) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inScaled = false
            }
            val raw = BitmapFactory.decodeFile(path, opts) ?: return null
            val finalBmp = if (raw.width > targetW * 3 / 2 && raw.height > targetH * 3 / 2) {
                val scale = minOf(targetW.toFloat() / raw.width, targetH.toFloat() / raw.height)
                val sw = (raw.width * scale).toInt().coerceAtLeast(1)
                val sh = (raw.height * scale).toInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(raw, sw, sh, true)
                if (scaled !== raw) raw.recycle()
                scaled
            } else {
                raw
            }
            Log.d(
                "MovieBoxPosters",
                "file=${File(path).name} src=${srcW}x${srcH} sample=$sample dec=${finalBmp.width}x${finalBmp.height} view=${reqW}x${reqH}"
            )
            finalBmp
        } catch (_: Exception) {
            null
        }
    }

    private fun acquirePosterView(radiusPx: Float): ImageView {
        val recycled = posterViewPool.pollFirst()
        if (recycled != null) {
            recycled.setImageDrawable(null)
            return recycled
        }
        return ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            isFocusable = false
            isFocusableInTouchMode = false
            isClickable = false
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
                }
            }
        }
    }

    private fun clearAllPosters() {
        posterRenderGen++
        for (item in activePosters) {
            item.job?.cancel(true)
            item.view.setImageDrawable(null)
            posterOverlay.removeView(item.view)
            if (posterViewPool.size < 24) posterViewPool.addLast(item.view)
        }
        activePosters.clear()
    }

    private fun updatePosters() {
        val tw = terminalView.width
        val th = terminalView.height
        if (tw <= 0 || th <= 0) return
        val gen = ++posterRenderGen
        val file = postersFile

        posterParseExecutor.execute {
            val slots = parsePosterSlots(file, tw, th)
            handler.post {
                if (gen == posterRenderGen) {
                    applyPosterSlots(slots, gen)
                }
            }
        }
    }

    private fun parsePosterSlots(file: File, tw: Int, th: Int): List<PosterSlot> {
        if (!file.exists()) return emptyList()
        val lines = try {
            file.readLines()
        } catch (_: Exception) {
            return emptyList()
        }
        if (lines.size <= 1) return emptyList()
        val grid = lines[0].split("\t")
        val cols = grid.getOrNull(0)?.toIntOrNull() ?: 0
        val rows = grid.getOrNull(1)?.toIntOrNull() ?: 0
        if (cols <= 0 || rows <= 0) return emptyList()

        val cellW = tw.toFloat() / cols
        val cellH = th.toFloat() / rows
        val result = ArrayList<PosterSlot>(lines.size - 1)
        for (i in 1 until lines.size) {
            val parts = lines[i].split("\t", limit = 5)
            if (parts.size < 5) continue
            val x = parts[0].toIntOrNull() ?: continue
            val y = parts[1].toIntOrNull() ?: continue
            val w = parts[2].toIntOrNull() ?: continue
            val h = parts[3].toIntOrNull() ?: continue
            val path = parts[4]
            if (w <= 0 || h <= 0 || path.isEmpty()) continue
            result.add(
                PosterSlot(
                    left = (x * cellW).toInt(),
                    top = (y * cellH).toInt(),
                    width = (w * cellW).toInt().coerceAtLeast(1),
                    height = (h * cellH).toInt().coerceAtLeast(1),
                    path = path
                )
            )
        }
        return result
    }

    private fun applyPosterSlots(slots: List<PosterSlot>, gen: Long) {
        if (slots.isEmpty()) {
            clearAllPosters()
            return
        }
        val radiusPx = dp(6).toFloat()
        val reusableByPath = HashMap<String, ArrayDeque<ActivePoster>>()
        for (active in activePosters) {
            reusableByPath.getOrPut(active.slot.path) { ArrayDeque() }.addLast(active)
        }
        val nextActive = ArrayList<ActivePoster>(slots.size)

        for (slot in slots) {
            val key = posterCacheKey(slot.path, slot.width, slot.height)
            val existing = reusableByPath[slot.path]?.pollFirst()
            val item = if (existing != null) {
                val lp = existing.view.layoutParams as FrameLayout.LayoutParams
                if (lp.width != slot.width || lp.height != slot.height ||
                    lp.leftMargin != slot.left || lp.topMargin != slot.top
                ) {
                    lp.width = slot.width
                    lp.height = slot.height
                    lp.leftMargin = slot.left
                    lp.topMargin = slot.top
                    existing.view.layoutParams = lp
                }
                existing.slot = slot
                existing
            } else {
                val iv = acquirePosterView(radiusPx)
                val lp = FrameLayout.LayoutParams(slot.width, slot.height).apply {
                    leftMargin = slot.left
                    topMargin = slot.top
                }
                posterOverlay.addView(iv, lp)
                ActivePoster(iv, slot)
            }

            if (item.cacheKey != key) {
                item.job?.cancel(true)
                item.job = null
                val cached = bitmapCache.get(key)
                if (cached != null) {
                    item.cacheKey = key
                    item.view.setImageBitmap(cached)
                } else {
                    if (existing == null) item.view.setImageDrawable(null)
                    item.cacheKey = null
                    item.job = posterDecodeExecutor.submit {
                        if (Thread.currentThread().isInterrupted) return@submit
                        val bmp = decodeScaledBitmap(slot.path, slot.width, slot.height) ?: return@submit
                        bitmapCache.put(key, bmp)
                        handler.post {
                            if (gen == posterRenderGen && item.slot.path == slot.path) {
                                item.cacheKey = key
                                item.job = null
                                item.view.setImageBitmap(bmp)
                            }
                        }
                    }
                }
            }
            nextActive.add(item)
        }

        for (queue in reusableByPath.values) {
            while (queue.isNotEmpty()) {
                val stale = queue.removeFirst()
                stale.job?.cancel(true)
                stale.view.setImageDrawable(null)
                posterOverlay.removeView(stale.view)
                if (posterViewPool.size < 24) posterViewPool.addLast(stale.view)
            }
        }
        activePosters.clear()
        activePosters.addAll(nextActive)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> bitmapCache.evictAll()
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE ->
                bitmapCache.trimToSize(bitmapCache.maxSize() / 2)
        }
    }

    private fun buildKeyRow(): HorizontalScrollView {
        val scroll = HorizontalScrollView(this).apply {
            setBackgroundColor(colMantle)
            isHorizontalScrollBarEnabled = false
        }
        val row = LinearLayout(this).apply {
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
            "Kbd" to { showKeyboard() },
            "Type" to { showTypeDialog() },
            "Menu" to { showMenu() }
        )
        for ((label, action) in keys) {
            val bg = GradientDrawable().apply {
                setColor(colSurface)
                cornerRadius = dp(6).toFloat()
            }
            val ripple = RippleDrawable(ColorStateList.valueOf(colAccent), bg, null)
            val btn = Button(this).apply {
                text = label
                setTextColor(colText)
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

    // ---------- storage permission, so downloads can go to the public Download folder ----------

    private fun hasStorage(): Boolean =
        Build.VERSION.SDK_INT < 23 ||
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun askStoragePermission() {
        if (Build.VERSION.SDK_INT >= 23 && !hasStorage() && !asked) {
            asked = true
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE, Manifest.permission.READ_EXTERNAL_STORAGE), 77)
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code == 77 && hasStorage() &&
            (!prefs.getBoolean("restore_checked", false) || !prefs.contains("download_dir"))
        ) restartSession(true)
    }

    // ---------- backup of add-ons and settings in public storage (survives uninstall) ----------

    private val backupFiles = listOf(
        "config/addons_config.json",
        "config/config.json",
        "config/tv_config.json",
        "config/addons_seeded.json",
        "data/favorites.json",
        "data/history.json"
    )

    private fun backupDir(): File =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "MovieBox-backup")

    // Runs once per install (the flag is wiped by an uninstall). Copies the backup into the
    // app's private folders before the Rust app starts. Only possible once storage is granted.
    private fun restoreSettingsSync() {
        if (prefs.getBoolean("restore_checked", false) || !hasStorage()) return
        try {
            val src = backupDir()
            for (rel in backupFiles) {
                val f = File(src, File(rel).name)
                if (f.isFile && f.length() > 0) {
                    val dst = File(filesDir, rel)
                    dst.parentFile?.mkdirs()
                    f.copyTo(dst, overwrite = true)
                }
            }
        } catch (_: Exception) {
        }
        prefs.edit().putBoolean("restore_checked", true).apply()
    }

    private fun backupSettingsSync() {
        if (!hasStorage() || !prefs.getBoolean("restore_checked", false)) return
        try {
            val dst = backupDir()
            dst.mkdirs()
            for (rel in backupFiles) {
                val f = File(filesDir, rel)
                if (f.isFile && f.length() > 0) f.copyTo(File(dst, File(rel).name), overwrite = true)
            }
        } catch (_: Exception) {
        }
    }

    private fun backupSettingsAsync() {
        if (!ioExecutor.isShutdown) {
            ioExecutor.execute { backupSettingsSync() }
        }
    }

    override fun onStop() {
        backupSettingsAsync()
        super.onStop()
    }

    private fun restartSession(restore: Boolean = false) {
        clearAllPosters()
        postersFile.delete()
        session?.finishIfRunning()
        sessionDone = false
        if (restore) {
            ioExecutor.execute {
                restoreSettingsSync()
                handler.post {
                    if (isFinishing || isDestroyed) return@post
                    session = startSession()
                    terminalView.attachSession(session)
                    terminalView.requestFocus()
                }
            }
        } else {
            session = startSession()
            terminalView.attachSession(session)
            terminalView.requestFocus()
        }
    }

    private fun writeOpenScript() {
        // The Rust app calls this script with the video link as the last argument, and
        // passes MOVIEBOX_PLAYBACK_STATE_FILE in env for exact resume progress sync.
        val script = File(filesDir, "open.sh")
        script.writeText(
            "#!/system/bin/sh\n" +
                "for a; do U=\"\$a\"; done\n" +
                "printf '%s\\n%s\\n' \"\$U\" \"\${MOVIEBOX_PLAYBACK_STATE_FILE:-}\" > \"\$MOVIEBOX_FILES/play-request.tmp\"\n" +
                "mv \"\$MOVIEBOX_FILES/play-request.tmp\" \"\$MOVIEBOX_FILES/play-request.txt\"\n"
        )
        script.setExecutable(true, false)
    }

    private fun startSession(): TerminalSession {
        val env = HashMap<String, String>(System.getenv())
        env["TERM"] = "xterm-256color"
        env["COLORTERM"] = "truecolor"
        env["HOME"] = filesDir.absolutePath
        env["TMPDIR"] = cacheDir.absolutePath
        env["MOVIEBOX_FILES"] = filesDir.absolutePath
        env["MOVIEBOX_CONFIG_DIR"] = File(filesDir, "config").absolutePath
        env["MOVIEBOX_DATA_DIR"] = File(filesDir, "data").absolutePath
        env["MOVIEBOX_CACHE_DIR"] = File(cacheDir, "moviebox").absolutePath
        // Downloads go to the app's own storage folder on the device (no permission needed):
        // Android/data/<applicationId>/files/Download/MovieBox-TUI
        val appDl = (getExternalFilesDir("Download") ?: File(filesDir, "Download")).apply { mkdirs() }
        val publicDl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val chosen = prefs.getString("download_dir", null)
        env["MOVIEBOX_DOWNLOAD_DIR"] = (if (hasStorage()) publicDl else appDl).absolutePath
        if (chosen != null) env["MOVIEBOX_DOWNLOAD_DIR_FORCE"] = chosen
        env["MOVIEBOX_IMAGE_PROTOCOL"] = "halfblocks"
        env["MOVIEBOX_NATIVE_POSTERS"] = "1"
        if (isTvDevice) env["MOVIEBOX_DEFAULT_THEME"] = "OLED"
        pendingThemeMigration?.let {
            env["MOVIEBOX_MIGRATE_THEME"] = it
            pendingThemeMigration = null
        }
        env["MOVIEBOX_PLAYER"] = "android"
        env["MOVIEBOX_ANDROID_PLAYER_PATH"] = File(filesDir, "open.sh").absolutePath
        val envArray = env.map { "${it.key}=${it.value}" }.toTypedArray()

        val bin = File(applicationInfo.nativeLibraryDir, "libmoviebox.so").absolutePath
        return TerminalSession(bin, filesDir.absolutePath, arrayOf("moviebox-tui"), envArray, 2000, this)
    }

    // ---------- play videos: kernel inotify FileObserver (zero polling) ----------

    @Suppress("DEPRECATION")
    private fun startPlayRequestObserver() {
        playObserver?.stopWatching()
        val mask = FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE
        val observer = if (Build.VERSION.SDK_INT >= 29) {
            object : FileObserver(filesDir, mask) {
                override fun onEvent(event: Int, path: String?) {
                    if (path == playFile.name) consumePlayRequest()
                }
            }
        } else {
            object : FileObserver(filesDir.absolutePath, mask) {
                override fun onEvent(event: Int, path: String?) {
                    if (path == playFile.name) consumePlayRequest()
                }
            }
        }
        observer.startWatching()
        playObserver = observer
    }

    private fun consumePlayRequest() {
        if (ioExecutor.isShutdown) return
        ioExecutor.execute {
            try {
                if (!playFile.exists()) return@execute
                val lines = playFile.readLines()
                playFile.delete()
                val url = lines.getOrNull(0)?.trim().orEmpty()
                val statePath = lines.getOrNull(1)?.trim().orEmpty()
                if (url.isNotEmpty()) {
                    activePlaybackStatePath = statePath.ifEmpty { null }
                    handler.post { openVideo(url) }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun videoIntent(url: String): Intent =
        Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(url), "video/*")
            putExtra("return_result", true) // MX-style protocol (mpv-android, Nova)
            putExtra("title", "MovieBox")
        }

    private fun startKeepAlive() {
        try {
            val svc = Intent(this, KeepAliveService::class.java)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc) else startService(svc)
        } catch (_: Exception) {
        }
    }

    private fun stopKeepAlive() {
        try {
            stopService(Intent(this, KeepAliveService::class.java))
        } catch (_: Exception) {
        }
    }

    private fun launchPlayer(intent: Intent): Boolean {
        startKeepAlive()
        return try {
            startActivityForResult(intent, REQ_PLAY)
            true
        } catch (_: Exception) {
            stopKeepAlive()
            false
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PLAY) stopKeepAlive()
        if (requestCode != REQ_PLAY || data == null) return
        // mpv-android / Nova: position + duration in ms. VLC: extra_position / extra_duration.
        fun num(vararg keys: String): Long {
            for (k in keys) {
                val v = data.extras?.get(k)
                if (v is Number) return v.toLong()
            }
            return -1L
        }
        val pos = num("position", "extra_position")
        val dur = num("duration", "extra_duration")
        if (pos < 0) return
        val done = data.getStringExtra("end_by") == "playback_completion" ||
            (dur > 0 && pos >= dur * 0.9)
        syncProgress(pos, dur, done)
    }

    // Updates the explicit playback state JSON file off-thread using JSONObject, then wakes
    // the Rust app with a focus-in sequence so it reconciles watch history.
    private fun syncProgress(posMs: Long, durMs: Long, completed: Boolean) {
        val explicitPath = activePlaybackStatePath
        if (ioExecutor.isShutdown) return
        ioExecutor.execute {
            try {
                val target = explicitPath?.let { File(it) }?.takeIf { it.isFile }
                    ?: File(File(filesDir, "data"), "playback")
                        .listFiles { x -> x.name.endsWith(".json") }
                        ?.maxByOrNull { it.lastModified() }
                    ?: return@execute
                val obj = JSONObject(target.readText())
                obj.put("progress_seconds", posMs / 1000L)
                if (durMs > 0) obj.put("duration_seconds", durMs / 1000L)
                obj.put("timestamp", System.currentTimeMillis() / 1000L)
                obj.put("completed", completed)
                val tmp = File(target.parentFile, target.name + ".tmp")
                tmp.writeText(obj.toString())
                if (!tmp.renameTo(target)) {
                    target.writeText(obj.toString())
                    tmp.delete()
                }
                handler.post { send("\u001b[I") }
            } catch (_: Exception) {
            }
        }
    }

    private fun openVideo(url: String) {
        val saved = prefs.getString("player_pkg", null)
        if (saved != null) {
            if (launchPlayer(videoIntent(url).setPackage(saved))) return
            // player was uninstalled: forget it and ask again
            prefs.edit().remove("player_pkg").apply()
        }
        pickPlayer(url)
    }

    private fun pickPlayer(url: String?) {
        val probe = videoIntent(url ?: "http://example.com/video.mp4")
        val apps = packageManager.queryIntentActivities(probe, 0)
            .distinctBy { it.activityInfo.packageName }
        if (apps.isEmpty()) {
            Toast.makeText(this, "No video player found. Install MPV, VLC or Nova.", Toast.LENGTH_LONG).show()
            return
        }
        val labels = apps.map { it.loadLabel(packageManager).toString() }.toTypedArray()
        showStyledDialog(AlertDialog.Builder(this)
            .setTitle(if (url != null) "Play with" else "Choose default player")
            .setItems(labels) { _, i ->
                val pkg = apps[i].activityInfo.packageName
                if (url == null) {
                    prefs.edit().putString("player_pkg", pkg).apply()
                    Toast.makeText(this, "Default player: " + labels[i], Toast.LENGTH_SHORT).show()
                } else {
                    showStyledDialog(AlertDialog.Builder(this)
                        .setTitle("Use " + labels[i] + " every time?")
                        .setPositiveButton("Always") { _, _ ->
                            prefs.edit().putString("player_pkg", pkg).apply()
                            launchPlayer(videoIntent(url).setPackage(pkg))
                        }
                        .setNegativeButton("Just once") { _, _ ->
                            launchPlayer(videoIntent(url).setPackage(pkg))
                        })
                }
            }
            .setNeutralButton(if (url == null) "Ask every time" else "Cancel") { _, _ ->
                if (url == null) prefs.edit().remove("player_pkg").apply()
            })
    }

    // ---------- download folder (with StorageManager USB detection) ----------

    private data class DownloadChoice(
        val label: String,
        val primaryDir: File?,
        val fallbackAppDir: File? = null,
        val isRemovable: Boolean = false,
        val freeBytes: Long = -1L
    )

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
        if (bytes >= 0L) Formatter.formatShortFileSize(this, bytes) + " free" else "size unknown"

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

    private fun saveDownloadDir(path: String?, toastNote: String? = null) {
        if (path == null) {
            prefs.edit().remove("download_dir").apply()
        } else {
            prefs.edit().putString("download_dir", path).apply()
        }
        restartSession()
        val msg = toastNote ?: ("Downloads: " + (path ?: "default"))
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    private fun pickDownloadFolder() {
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

        val extAppDirs = getExternalFilesDirs(null).filterNotNull()
        extAppDirs.firstOrNull()?.let { internalApp ->
            val appDl = File(internalApp, "Download")
            val free = freeSpaceBytes(internalApp)
            choices.add(DownloadChoice("App storage (internal, ${formatFreeSpace(free)})", appDl, freeBytes = free))
        }

        val seenRoots = HashSet<String>()
        val sm = getSystemService(Context.STORAGE_SERVICE) as? StorageManager
        if (sm != null && Build.VERSION.SDK_INT >= 24) {
            for (vol in sm.storageVolumes) {
                if (!vol.isRemovable || vol.state != Environment.MEDIA_MOUNTED) continue
                val root = resolveVolumeRoot(vol) ?: continue
                val rootPath = root.absolutePath
                if (!seenRoots.add(rootPath)) continue
                val desc = vol.getDescription(this)?.takeIf { it.isNotBlank() } ?: root.name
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

        // Catch any removable external app dirs not surfaced by StorageManager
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
        showStyledDialog(AlertDialog.Builder(this)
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
                        showStyledDialog(AlertDialog.Builder(this)
                            .setTitle("USB download folder ready")
                            .setMessage(
                                "Saving to ${primary.absolutePath} ($freeNote).\n\n" +
                                    "Note: FAT32 USB drives cannot store single files larger than 4 GB. " +
                                    "If the drive is unplugged, downloads will pause instead of switching to internal storage."
                            )
                            .setPositiveButton("Use this folder") { _, _ ->
                                saveDownloadDir(primary.absolutePath)
                            }
                            .setNegativeButton("Cancel", null))
                    } else {
                        saveDownloadDir(primary.absolutePath)
                    }
                    return@setItems
                }

                val fallback = choice.fallbackAppDir
                if (fallback != null && probeWritable(fallback)) {
                    val freeNote = formatFreeSpace(choice.freeBytes)
                    showStyledDialog(AlertDialog.Builder(this)
                        .setTitle("Using app folder on USB drive")
                        .setMessage(
                            "Android blocked writing to the public MovieBox folder on this drive.\n\n" +
                                "Fallback folder: ${fallback.absolutePath} ($freeNote).\n\n" +
                                "Warning: Uninstalling MovieBox will delete files in this folder. " +
                                "FAT32 drives also have a 4 GB per-file limit."
                        )
                        .setPositiveButton("Use app folder") { _, _ ->
                            saveDownloadDir(fallback.absolutePath)
                        }
                        .setNegativeButton("Cancel", null))
                    return@setItems
                }

                showStyledDialog(AlertDialog.Builder(this)
                    .setTitle("Folder not writable")
                    .setMessage(
                        "MovieBox could not write to ${primary.absolutePath}. " +
                            "Check storage permissions or try another folder."
                    )
                    .setPositiveButton("OK", null))
            }
            )
    }

    // ---------- menu (Menu / Info key on the remote) ----------

    private fun setTextSize(px: Int) {
        textPx = px.coerceIn(10, 90)
        prefs.edit().putInt("text_px", textPx).apply()
        terminalView.setTextSize(textPx)
    }

    private fun showMenu() {
        if (menuDialog?.isShowing == true) return

        val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = GradientDrawable().apply {
                setColor(colBase)
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), colSurface)
            }
        }

        val scroll = android.widget.ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
        }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(list)
        root.addView(scroll)

        val dlg = AlertDialog.Builder(this)
            .setView(root)
            .setCancelable(true)
            .create()
        dlg.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        dlg.setOnDismissListener { menuDialog = null }
        menuDialog = dlg

        var firstBtn: Button? = null

        fun addSection(title: String) {
            val tv = android.widget.TextView(this).apply {
                text = title
                setTextColor(colAccent)
                textSize = 12f
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(10), dp(10), dp(10), dp(4))
            }
            list.addView(tv)
        }

        fun addAction(label: String, action: () -> Unit) {
            val bg = android.graphics.drawable.StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_focused),
                    GradientDrawable().apply {
                        setColor(colSurface)
                        cornerRadius = dp(8).toFloat()
                        setStroke(dp(2), colAccent)
                    }
                )
                addState(
                    intArrayOf(android.R.attr.state_pressed),
                    GradientDrawable().apply {
                        setColor(colSurface)
                        cornerRadius = dp(8).toFloat()
                    }
                )
                addState(
                    intArrayOf(),
                    GradientDrawable().apply {
                        setColor(colMantle)
                        cornerRadius = dp(8).toFloat()
                    }
                )
            }
            val btn = Button(this).apply {
                text = label
                isAllCaps = false
                setTextColor(colText)
                textSize = 15f
                gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(10), dp(14), dp(10))
                background = bg
                isFocusable = true
                isFocusableInTouchMode = false
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                lp.bottomMargin = dp(4)
                layoutParams = lp
                setOnClickListener {
                    dlg.dismiss()
                    action()
                }
            }
            if (firstBtn == null) firstBtn = btn
            list.addView(btn)
        }

        addSection("THIS TITLE")
        addAction("Favorite / Unfavorite") { toggleFavorite() }
        addAction("Download") { triggerDownload() }

        addSection("GO TO")
        addAction("Search") { send("/") }
        addAction("Browse") { send("/browse\r") }
        addAction("Watch history") { send("/history\r") }
        addAction("Favorites") { send("/favorites\r") }
        addAction("Addons / TV sources") { send("/config\r") }
        addAction("Live TV channels") { send("/list\r") }

        addSection("APP")
        addAction("Settings") { send("/settings\r") }
        addAction("Help") { send("/help\r") }
        addAction("Type text") { showTypeDialog() }
        addAction("Default video player") { pickPlayer(null) }
        addAction("Download folder") { pickDownloadFolder() }
        addAction("Text bigger") { setTextSize(textPx + 2) }
        addAction("Text smaller") { setTextSize(textPx - 2) }
        addAction("Exit app") { finish() }

        dlg.show()
        firstBtn?.requestFocus()
    }

    // Favorite / unfavorite the highlighted title (the app's own "f" key). Works on the
    // home list, Continue Watching, favorites and the details screen. Not while a text
    // box is open, because the key would be typed into it.
    private fun toggleFavorite() {
        if (kbdShown) {
            Toast.makeText(this, "Close the keyboard first.", Toast.LENGTH_SHORT).show()
            return
        }
        send("f")
    }

    private fun triggerDownload() {
        if (kbdShown) {
            Toast.makeText(this, "Close the keyboard first.", Toast.LENGTH_SHORT).show()
            return
        }
        send("d")
    }

    // Back = Esc: the app unwinds one layer per press and asks "Press Back again to
    // exit" at the root, so a single Back never closes the app.
    private fun handleBack() {
        if (sessionDone) {
            finish()
            return
        }
        send("\u001b")
    }

    // Back reaches here only when the on-screen keyboard did NOT take it
    // (an open keyboard closes itself on Back). Then Back acts as Esc in the app.
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        handleBack()
    }

    // The Rust process keeps running across onPause/onStop (playback and the proxy
    // stay alive while the external player is in front). It is stopped only when the
    // activity is really finishing, together with its proxy children.
    override fun onDestroy() {
        playObserver?.stopWatching()
        playObserver = null
        stopKeepAlive()
        if (isFinishing) {
            clearAllPosters()
            posterParseExecutor.shutdownNow()
            posterDecodeExecutor.shutdownNow()
            backupSettingsAsync()
            ioExecutor.shutdown()
            try {
                ioExecutor.awaitTermination(1500, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
            }
            session?.finishIfRunning()
            super.onDestroy()
            android.os.Process.killProcess(android.os.Process.myPid())
            return
        }
        super.onDestroy()
    }

    // ---------- D-pad: one handler, key-down only, no double triggers ----------

    private var lastKeyAt = 0L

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
        KeyEvent.KEYCODE_PROG_YELLOW -> if (kbdShown) null else "f"
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 ->
            if (kbdShown) null else ('0' + (keyCode - KeyEvent.KEYCODE_0)).toString()
        in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 ->
            if (kbdShown) null else ('0' + (keyCode - KeyEvent.KEYCODE_NUMPAD_0)).toString()
        else -> null
    }

    // Remote OK: a short press is Enter (sent when the button is released), holding it for
    // about half a second opens the Menu dialog instead (Favorite / Unfavorite is first).
    private var okDown = false
    private var okDownAt = 0L
    private var okLongHandled = false

    private fun handleRemoteOk(e: KeyEvent): Boolean {
        val now = SystemClock.uptimeMillis()
        if (e.action == KeyEvent.ACTION_DOWN) {
            if (e.repeatCount == 0) {
                okDown = true
                okDownAt = now
                okLongHandled = false
            } else if (okDown && !okLongHandled && now - okDownAt >= 450) {
                okLongHandled = true
                showMenu()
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
                showMenu()
            } else {
                lastKeyAt = now
                send("\r")
            }
        }
        return true
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val code = e.keyCode
        if (code == KeyEvent.KEYCODE_DPAD_CENTER && !kbdShown) return handleRemoteOk(e)
        val isBack = code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE
        val seq = sequenceFor(code)
        if (!isBack && seq == null) return super.dispatchKeyEvent(e)
        if (e.action != KeyEvent.ACTION_DOWN) return true // swallow key-up
        if (isBack) {
            if (e.repeatCount == 0) handleBack()
            return true
        }
        val now = SystemClock.uptimeMillis()
        if (e.repeatCount > 0) {
            // held key: accelerate scrolling smoothly while held,
            // and never repeat OK / Play-Pause
            val minGapMs = when {
                e.repeatCount >= 18 -> 20L
                e.repeatCount >= 8 -> 35L
                else -> 75L
            }
            if (seq == "\r" || seq == " " || now - lastKeyAt < minGapMs) return true
        }
        lastKeyAt = now
        send(seq!!)
        return true
    }

    // ---------- TerminalViewClient ----------

    // Pinch with two fingers to make the text bigger or smaller.
    override fun onScale(scale: Float): Float {
        if (scale < 0.9f || scale > 1.1f) {
            setTextSize(textPx + (if (scale > 1f) 2 else -2))
            return 1.0f
        }
        return scale
    }
    override fun onSingleTapUp(e: MotionEvent?) {
        if (!isTvDevice) showKeyboard()
    }
    override fun shouldBackButtonBeMappedToEscape(): Boolean = false
    override fun shouldEnforceCharBasedInput(): Boolean = false
    override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
    override fun isTerminalViewSelected(): Boolean = true
    override fun copyModeChanged(copyMode: Boolean) {}

    override fun onKeyDown(keyCode: Int, e: KeyEvent?, session: TerminalSession?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_INFO) {
            showMenu()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_SEARCH || keyCode == KeyEvent.KEYCODE_PROG_RED) {
            showTypeDialog()
            return true
        }
        return false
    }

    override fun onKeyUp(keyCode: Int, e: KeyEvent?): Boolean = false
    override fun onLongPress(event: MotionEvent?): Boolean = false
    override fun readControlKey(): Boolean = false
    override fun readAltKey(): Boolean = false
    override fun readShiftKey(): Boolean = false
    override fun readFnKey(): Boolean = false
    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession?): Boolean = false
    override fun onEmulatorSet() {}

    // ---------- TerminalSessionClient ----------

    override fun onTextChanged(changedSession: TerminalSession) {
        terminalView.onScreenUpdated()
    }

    // The Rust app sets the terminal title to mb:kbd:on / mb:kbd:off while a text box
    // has focus, so the soft keyboard opens for typing and closes on Enter / Back.
    override fun onTitleChanged(changedSession: TerminalSession) {
        val title = changedSession.title ?: return
        when {
            title == "mb:kbd:on" -> handler.post {
                kbdShown = true
                if (isTvDevice) showTvInputDialog() else showKeyboard()
            }
            title == "mb:kbd:off" -> handler.post {
                kbdShown = false
                dismissTvInputDialog()
                hideKeyboard()
                terminalView.requestFocus()
            }
            title.startsWith("mb:posters:") -> handler.post { updatePosters() }
            title.startsWith("mb:theme:") -> {
                val themeName = title.removePrefix("mb:theme:").trim()
                if (themeName.isNotEmpty()) {
                    handler.post {
                        prefs.edit().putString("ui_theme", themeName).apply()
                        applyThemePalette(themeName)
                    }
                }
            }
        }
    }
    override fun onSessionFinished(finishedSession: TerminalSession) {
        // Keep the screen open so any error message stays readable. Press Back to leave.
        clearAllPosters()
        sessionDone = true
        if (finishedSession.exitStatus == 0) {
            finish() // normal exit after "Press Back again to exit"
            return
        }
        Toast.makeText(this, "MovieBox stopped (code " + finishedSession.exitStatus + "). Press Back to close.", Toast.LENGTH_LONG).show()
    }

    override fun onCopyTextToClipboard(session: TerminalSession, text: String?) {}
    override fun onPasteTextFromClipboard(session: TerminalSession?) {}
    override fun onBell(session: TerminalSession) {}
    override fun onColorsChanged(session: TerminalSession) {}
    override fun onTerminalCursorStateChange(state: Boolean) {}
    override fun getTerminalCursorStyle(): Int? = 0

    // ---------- logging (shared by both interfaces) ----------

    override fun logError(tag: String?, message: String?) {}
    override fun logWarn(tag: String?, message: String?) {}
    override fun logInfo(tag: String?, message: String?) {}
    override fun logDebug(tag: String?, message: String?) {}
    override fun logVerbose(tag: String?, message: String?) {}
    override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {}
    override fun logStackTrace(tag: String?, e: Exception?) {}
}
