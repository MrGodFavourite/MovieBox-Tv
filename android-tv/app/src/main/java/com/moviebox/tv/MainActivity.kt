package com.moviebox.tv

import android.Manifest
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ComposeView
import coil.Coil
import coil.ImageLoader
import coil.memory.MemoryCache
import com.moviebox.tv.livetv.AppDohDns
import com.moviebox.tv.livetv.clearMemoryCaches
import com.moviebox.tv.nativeui.NativeUi
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity(), TerminalViewClient, TerminalSessionClient {

    companion object {
        @Volatile
        private var activeInstances = 0
    }

    private lateinit var terminalView: TerminalView
    private lateinit var rootLayout: LinearLayout
    private lateinit var prefs: SharedPreferences
    private lateinit var palette: ThemePalette
    private lateinit var posterOverlay: FrameLayout
    private val postersLazy = lazy {
        PosterManager(this, posterOverlay, postersFile, handler, palette::dp, ::applyAmbientBackdrop)
    }
    private val posters: PosterManager by postersLazy
    private lateinit var backup: BackupManager
    private lateinit var player: PlayerBridge
    private lateinit var input: InputController
    private lateinit var dialogs: DialogManager
    private lateinit var updater: UpdateManager
    private lateinit var postersFile: File

    private val handler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    /** Screen updates have their own thread so slow jobs can never freeze the TV UI. */
    private val uiExecutor = Executors.newSingleThreadExecutor()
    private val netExecutor = Executors.newSingleThreadExecutor()
    /** Covers the terminal until the native screens have their first state. */
    private var splash: View? = null
    private val hideSplashTask = Runnable { hideSplash() }
    private var session: TerminalSession? = null
    private var sessionDone = false
    private var textPx = 28
    private var isTvDevice = false
    private var kbdShown = false
    private var tvKeyboard: TvKeyboard? = null
    private var asked = false
    private var pendingThemeMigration: String? = null
    private var activeProvider: String = "MovieBox"
    private lateinit var ambientBackdrop: View
    /** Native screens; TV only, and off when the classic layout is chosen. */
    private var nativeUi: NativeUi? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activeInstances++
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getSharedPreferences("moviebox", MODE_PRIVATE)
        palette = ThemePalette(this)
        setUpImageLoader()

        val isTv = packageManager.hasSystemFeature("android.software.leanback") ||
            packageManager.hasSystemFeature("amazon.hardware.fire_tv")
        isTvDevice = isTv

        if (isTv && !prefs.getBoolean("oled_default_migrated", false)) {
            pendingThemeMigration = "OLED"
            prefs.edit()
                .putBoolean("oled_default_migrated", true)
                .putString("ui_theme", "OLED")
                .apply()
        }

        terminalView = TerminalView(this, null)
        terminalView.setTerminalViewClient(this)
        val dm = resources.displayMetrics
        val shortSide = minOf(dm.widthPixels, dm.heightPixels)
        textPx = prefs.getInt("text_px", (shortSide / (if (isTv) 34 else 40)).coerceAtLeast(12))
        terminalView.setTextSize(textPx)
        terminalView.isFocusable = true
        if (isTv) terminalView.setOnTouchListener { _, _ -> true }
        terminalView.isFocusableInTouchMode = true

        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            if (isTv) {
                setPadding(
                    (dm.widthPixels * 0.05f).toInt(), (dm.heightPixels * 0.05f).toInt(),
                    (dm.widthPixels * 0.05f).toInt(), (dm.heightPixels * 0.05f).toInt()
                )
            }
        }
        val initialTheme = prefs.getString("ui_theme", if (isTv) "OLED" else "Mocha") ?: "OLED"
        palette.apply(initialTheme, rootLayout, terminalView)

        val termStack = FrameLayout(this)
        termStack.addView(
            terminalView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        ambientBackdrop = View(this).apply {
            isFocusable = false
            isFocusableInTouchMode = false
            isClickable = false
            visibility = View.GONE
        }
        termStack.addView(
            ambientBackdrop,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (dm.heightPixels * 0.36f).toInt().coerceAtLeast(palette.dp(140))
            )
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
        if (isTv) tvKeyboard = TvKeyboard(this, termStack, ::send) {
            kbdShown = false
            terminalView.requestFocus()
        }
        rootLayout.addView(termStack, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        postersFile = File(filesDir, "posters.tsv")
        backup = BackupManager(filesDir, prefs, ::hasStorage, ioExecutor)
        player = PlayerBridge(this, filesDir, prefs, palette, handler, ioExecutor, ::send)
        updater = UpdateManager(this, prefs, palette, handler, netExecutor)
        dialogs = DialogManager(
            activity = this,
            prefs = prefs,
            palette = palette,
            isTvDevice = isTv,
            getActiveProvider = { activeProvider },
            onSwitchProvider = { prov ->
                activeProvider = prov
                sendFromMenu("/provider $prov\r")
            },
            hasStorage = ::hasStorage,
            isKeyboardShown = { kbdShown },
            setKeyboardShown = { kbdShown = it },
            hideKeyboard = ::hideKeyboard,
            refocusTerminal = { terminalView.requestFocus() },
            send = ::sendFromMenu,
            onPickPlayer = { player.pickPlayer(null) },
            onAdjustTextSize = { delta -> setTextSize(textPx + delta) },
            onRestartSession = { restartSession() },
            onOpenLiveTv = ::openLiveTv,
            onCheckUpdates = { updater.checkForUpdates(manual = true) },
            onRunSelfTest = ::runMovieBoxSelfTest,
            onExportDiagnostics = ::exportDiagnostics,
            onExitApp = { finish() },
            onToggleLayout = {
                prefs.edit().putBoolean("classic_ui", !prefs.getBoolean("classic_ui", false)).apply()
                recreateApp()
            }
        )
        input = InputController(
            context = this,
            palette = palette,
            isKeyboardShown = { kbdShown },
            send = ::send,
            onBack = ::handleBack,
            onShowMenu = { dialogs.showMenu() },
            onShowKeyboard = ::showKeyboard,
            onShowTypeDialog = { dialogs.showTypeDialog() },
            onOpenLiveTv = ::openLiveTv
        )

        if (!isTv) {
            rootLayout.addView(
                input.buildTouchKeyRow(),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }
        val frame = FrameLayout(this)
        frame.addView(rootLayout, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        if (isTv && !prefs.getBoolean("classic_ui", false)) {
            val compose = ComposeView(this)
            frame.addView(compose, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            nativeUi = NativeUi(
                activity = this,
                view = compose,
                handler = handler,
                io = uiExecutor,
                onReady = ::hideSplash,
                sendToTerminal = ::send,
                onVisibility = ::onNativeVisibility,
                onLiveTv = ::openLiveTv,
                onSettings = { dialogs.showMenu() },
                onExit = ::confirmExit
            )
            val cover = TextView(this).apply {
                text = "MOVIEBOX\n\nStarting\u2026"
                gravity = Gravity.CENTER
                textSize = 24f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.BLACK)
                visibility = View.GONE
            }
            frame.addView(cover, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            splash = cover
            showSplash()
        }
        setContentView(frame)

        terminalView.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) {
                handler.post {
                    if (nativeUi?.visible != true && postersLazy.isInitialized()) {
                        posters.update(terminalView.width, terminalView.height)
                    }
                }
            }
        }

        player.startObserver()
        ioExecutor.execute {
            File(filesDir, "ui.json").delete()
            File(filesDir, "ui-cmd.txt").delete()
            File(filesDir, "ui-cmds").deleteRecursively()
            player.writeOpenScript()
            backup.restoreSync()
            handler.post {
                if (isFinishing || isDestroyed) return@post
                session = startSession()
                terminalView.attachSession(session)
                terminalView.requestFocus()
                terminalView.alpha = 0f
                terminalView.animate().alpha(1f).setDuration(350).start()
                player.consumePlayRequest()
            }
        }

        askStoragePermission()
        handler.postDelayed({
            if (!isFinishing && !isDestroyed) updater.checkForUpdates(manual = false)
        }, 3000L)
        if (!prefs.getBoolean("hint_shown", false)) {
            prefs.edit().putBoolean("hint_shown", true).apply()
            Toast.makeText(this, "Press Menu for the quick menu.", Toast.LENGTH_LONG).show()
        }
    }

    /** A smaller poster cache than Coil's default, to suit low-memory TV boxes. */
    private fun setUpImageLoader() {
        val app = applicationContext
        Coil.setImageLoader(
            ImageLoader.Builder(app)
                .okHttpClient { AppDohDns.sharedHttpClient }
                .memoryCache { MemoryCache.Builder(app).maxSizePercent(0.15).build() }
                .allowRgb565(true)
                .respectCacheHeaders(false)
                .build()
        )
    }

    private fun applyAmbientBackdrop(rgbColor: Int?) {
        if (!::ambientBackdrop.isInitialized) return
        if (rgbColor == null) {
            ambientBackdrop.visibility = View.GONE
            ambientBackdrop.background = null
            return
        }
        val topTint = Color.argb(66, Color.red(rgbColor), Color.green(rgbColor), Color.blue(rgbColor))
        ambientBackdrop.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(topTint, Color.TRANSPARENT)
        )
        ambientBackdrop.visibility = View.VISIBLE
    }

    private fun showSplash() {
        val cover = splash ?: return
        cover.visibility = View.VISIBLE
        handler.removeCallbacks(hideSplashTask)
        // Fallback: if no state ever arrives, reveal the terminal so errors can be read.
        handler.postDelayed(hideSplashTask, 10_000L)
    }

    private fun hideSplash() {
        handler.removeCallbacks(hideSplashTask)
        splash?.visibility = View.GONE
    }

    /** The terminal keeps focus underneath; alpha 0 means it is not painted. */
    private fun onNativeVisibility(visible: Boolean) {
        rootLayout.alpha = if (visible) 0f else 1f
        if (visible) {
            if (postersLazy.isInitialized()) posters.clearAll()
        } else {
            posters.update(terminalView.width, terminalView.height)
        }
        terminalView.requestFocus()
    }

    private fun confirmExit() {
        palette.showStyledDialog(
            AlertDialog.Builder(this)
                .setTitle("Exit MovieBox?")
                .setPositiveButton("Exit") { _, _ -> finish() }
                .setNegativeButton("Cancel", null)
        )
    }

    /** The core reads the layout choice at start, so relaunch cleanly. */
    private fun recreateApp() {
        Toast.makeText(this, "Layout changed. Open MovieBox again.", Toast.LENGTH_LONG).show()
        finish()
    }

    private fun send(s: String) {
        session?.write(s)
    }

    /**
     * Menu entries and the Type box send whole lines. With the native screens they
     * go through the command file: typed into the terminal they would flash it,
     * or run as single-key shortcuts.
     */
    private fun sendFromMenu(s: String) {
        val native = nativeUi
        val isLine = s.length > 1 && s.endsWith("\r") && !s.startsWith("\u001b")
        if (native != null && isLine && (s.startsWith("/") || native.visible)) {
            native.command("search " + s.dropLast(1))
        } else {
            send(s)
        }
    }

    private fun openLiveTv() {
        startActivity(Intent(this, LiveTvActivity::class.java))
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

    private fun setTextSize(px: Int) {
        textPx = px.coerceIn(10, 90)
        prefs.edit().putInt("text_px", textPx).apply()
        terminalView.setTextSize(textPx)
    }

    private fun hasStorage(): Boolean =
        Build.VERSION.SDK_INT < 23 ||
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun askStoragePermission() {
        if (Build.VERSION.SDK_INT >= 23 && !hasStorage() && !asked) {
            asked = true
            requestPermissions(
                arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE, Manifest.permission.READ_EXTERNAL_STORAGE),
                77
            )
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code == 77 && hasStorage() &&
            (!prefs.getBoolean("restore_checked", false) || !prefs.contains("download_dir"))
        ) restartSession(true)
    }

    override fun onResume() {
        super.onResume()
        if (::updater.isInitialized) updater.onResume()
        if (::player.isInitialized) player.onActivityResumed()
    }

    override fun onStop() {
        backup.backupAsync()
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (postersLazy.isInitialized()) posters.onTrimMemory(level)
        // Frees poster and Live TV caches for the video player; disk caches reload them.
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            Coil.imageLoader(this).memoryCache?.clear()
            clearMemoryCaches()
        }
    }

    private fun restartSession(restore: Boolean = false) {
        if (postersLazy.isInitialized()) posters.clearAll()
        postersFile.delete()
        nativeUi?.hide()
        showSplash()
        File(filesDir, "ui.json").delete()
        File(filesDir, "ui-cmd.txt").delete()
        File(filesDir, "ui-cmds").deleteRecursively()
        // Clear first, so the old session's exit is not treated as a crash.
        val old = session
        session = null
        old?.finishIfRunning()
        sessionDone = false
        if (restore) {
            ioExecutor.execute {
                backup.restoreSync()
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
        val appDl = (getExternalFilesDir("Download") ?: File(filesDir, "Download")).apply { mkdirs() }
        val publicDl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val chosen = prefs.getString("download_dir", null)
        env["MOVIEBOX_DOWNLOAD_DIR"] = (if (hasStorage()) publicDl else appDl).absolutePath
        if (chosen != null) env["MOVIEBOX_DOWNLOAD_DIR_FORCE"] = chosen
        env["MOVIEBOX_IMAGE_PROTOCOL"] = "halfblocks"
        env["MOVIEBOX_NATIVE_POSTERS"] = "1"
        if (nativeUi != null) env["MOVIEBOX_NATIVE_UI"] = "1"
        if (isTvDevice) env["MOVIEBOX_DEFAULT_THEME"] = "OLED"
        pendingThemeMigration?.let {
            env["MOVIEBOX_MIGRATE_THEME"] = it
            pendingThemeMigration = null
        }
        val memInfo = ActivityManager.MemoryInfo()
        (getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.getMemoryInfo(memInfo)
        val totalRamMb = memInfo.totalMem / (1024L * 1024L)
        env["MOVIEBOX_PROXY_MAX_CACHE_MB"] = when {
            totalRamMb in 1..1536 -> "16"
            totalRamMb in 1537..2560 -> "32"
            else -> "64"
        }
        env["MOVIEBOX_PLAYER"] = "android"
        env["MOVIEBOX_ANDROID_PLAYER_PATH"] = File(filesDir, "open.sh").absolutePath
        val envArray = env.map { "${it.key}=${it.value}" }.toTypedArray()

        val bin = File(applicationInfo.nativeLibraryDir, "libmoviebox.so").absolutePath
        return TerminalSession(bin, filesDir.absolutePath, arrayOf("moviebox-tui"), envArray, 2000, this)
    }

    private fun runMovieBoxSelfTest() {
        Toast.makeText(this, "Running MovieBox self-test...", Toast.LENGTH_SHORT).show()
        kotlin.concurrent.thread {
            val bin = File(applicationInfo.nativeLibraryDir, "libmoviebox.so").absolutePath
            val output = try {
                val pb = ProcessBuilder(bin, "--moviebox-self-test")
                val env = pb.environment()
                env["HOME"] = filesDir.absolutePath
                env["TMPDIR"] = cacheDir.absolutePath
                env["MOVIEBOX_FILES"] = filesDir.absolutePath
                env["MOVIEBOX_CONFIG_DIR"] = File(filesDir, "config").absolutePath
                env["MOVIEBOX_DATA_DIR"] = File(filesDir, "data").absolutePath
                env["MOVIEBOX_CACHE_DIR"] = File(cacheDir, "moviebox").absolutePath
                pb.redirectErrorStream(true)
                val proc = pb.start()
                var timedOut = false
                val killer = Runnable {
                    timedOut = true
                    proc.destroy()
                }
                handler.postDelayed(killer, 45_000L)
                // Read while the process runs: a full pipe would otherwise block it forever.
                val collected = StringBuilder()
                try {
                    proc.inputStream.bufferedReader().forEachLine { collected.appendLine(it) }
                } catch (_: Exception) {
                }
                proc.waitFor()
                handler.removeCallbacks(killer)
                val text = collected.toString().trim()
                if (timedOut) {
                    (if (text.isNotEmpty()) "$text\n\n" else "") + "Timed out after 45 seconds."
                } else if (text.isNotEmpty()) {
                    text
                } else {
                    "Self-test exited with code ${proc.exitValue()} (no output)."
                }
            } catch (e: Exception) {
                "Self-test failed to start: ${e.message}"
            }
            try {
                val logDir = File(filesDir, "data/logs").apply { mkdirs() }
                File(logDir, "moviebox_selftest.txt").writeText(output + "\n")
            } catch (_: Exception) {
            }
            handler.post {
                if (isFinishing || isDestroyed) return@post
                palette.showStyledDialog(
                    AlertDialog.Builder(this)
                        .setTitle("MovieBox self-test")
                        .setMessage(output)
                        .setPositiveButton("Export diagnostics") { _, _ -> exportDiagnostics() }
                        .setNegativeButton("Close", null)
                )
            }
        }
    }

    private fun exportDiagnostics() {
        ioExecutor.execute {
            val result = try {
                val appDl = (getExternalFilesDir("Download") ?: File(filesDir, "Download")).apply { mkdirs() }
                val publicDl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val targetDir = if (hasStorage() && (publicDl.exists() || publicDl.mkdirs())) publicDl else appDl
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                val outFile = File(targetDir, "moviebox-diagnostics-$stamp.txt")
                val logDir = File(filesDir, "data/logs")
                val sb = StringBuilder()
                sb.append("MovieBox TV Diagnostics (").append(stamp).append(")\n")
                sb.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                    .append(" (Android ").append(Build.VERSION.RELEASE).append(")\n\n")

                fun appendFileTail(title: String, file: File, maxBytes: Int) {
                    sb.append("=== ").append(title).append(" ===\n")
                    if (!file.isFile) {
                        sb.append("(not found)\n\n")
                        return
                    }
                    val slice = RandomAccessFile(file, "r").use { raf ->
                        val len = raf.length()
                        val toRead = minOf(len, maxBytes.toLong()).toInt()
                        if (len > toRead) raf.seek(len - toRead)
                        val buf = ByteArray(toRead)
                        raf.readFully(buf)
                        buf
                    }
                    sb.append(String(slice, Charsets.UTF_8)).append("\n\n")
                }

                appendFileTail("Self-test", File(logDir, "moviebox_selftest.txt"), 32 * 1024)
                appendFileTail("App log", File(logDir, "moviebox-tui_rCURRENT.log"), 128 * 1024)
                appendFileTail("Proxy log", File(logDir, "proxy.log"), 64 * 1024)
                outFile.writeText(sb.toString())
                "Saved diagnostics to:\n${outFile.absolutePath}"
            } catch (e: Exception) {
                "Failed to export diagnostics: ${e.message}"
            }
            handler.post {
                if (isFinishing || isDestroyed) return@post
                palette.showStyledDialog(
                    AlertDialog.Builder(this)
                        .setTitle("Export diagnostics")
                        .setMessage(result)
                        .setPositiveButton("OK", null)
                )
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        player.onActivityResult(requestCode, data)
    }

    private fun handleBack() {
        if (sessionDone) {
            finish()
            return
        }
        send("\u001b")
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        handleBack()
    }

    private fun swallowDuringSplash(e: KeyEvent): Boolean =
        splash?.visibility == View.VISIBLE &&
            (e.keyCode == KeyEvent.KEYCODE_ENTER || e.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER ||
                e.keyCode in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_CENTER)

    override fun dispatchKeyEvent(e: KeyEvent): Boolean =
        if (swallowDuringSplash(e)) true
        else if (nativeUi?.onKey(e) == true) true
        else if (::input.isInitialized && input.dispatchKeyEvent(e)) true else super.dispatchKeyEvent(e)

    override fun onDestroy() {
        activeInstances = (activeInstances - 1).coerceAtLeast(0)
        handler.removeCallbacksAndMessages(null)
        if (::dialogs.isInitialized) {
            dialogs.dismissAll()
        }
        if (::updater.isInitialized) {
            updater.cancel()
        }
        if (::player.isInitialized) {
            player.stopObserver()
            player.stopKeepAlive()
        }
        if (postersLazy.isInitialized()) posters.shutdown()
        uiExecutor.shutdownNow()
        netExecutor.shutdownNow()
        if (isFinishing) {
            if (::backup.isInitialized) backup.backupAsync()
            ioExecutor.shutdown()
            val runningSession = session
            runningSession?.write("q")
            super.onDestroy()
            kotlin.concurrent.thread(name = "moviebox-shutdown") {
                try {
                    ioExecutor.awaitTermination(3000, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                }
                val deadline = System.currentTimeMillis() + 350L
                while (runningSession != null && runningSession.isRunning && System.currentTimeMillis() < deadline) {
                    try {
                        Thread.sleep(25L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
                runningSession?.finishIfRunning()
                if (activeInstances == 0) {
                    android.os.Process.killProcess(android.os.Process.myPid())
                }
            }
            return
        }
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    // ---------- TerminalViewClient ----------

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
            dialogs.showMenu()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_SEARCH || keyCode == KeyEvent.KEYCODE_PROG_RED) {
            dialogs.showTypeDialog()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_TV || keyCode == KeyEvent.KEYCODE_GUIDE || keyCode == KeyEvent.KEYCODE_PROG_GREEN) {
            openLiveTv()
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

    override fun onTitleChanged(changedSession: TerminalSession) {
        val title = changedSession.title ?: return
        when {
            title == "mb:livetv" -> handler.post {
                openLiveTv()
            }
            title == "mb:kbd:on" -> handler.post {
                kbdShown = true
                if (isTvDevice) tvKeyboard?.show() else showKeyboard()
            }
            title == "mb:kbd:off" -> handler.post {
                kbdShown = false
                tvKeyboard?.hide()
                hideKeyboard()
                terminalView.requestFocus()
            }
            title.startsWith("mb:ui:") -> {
                val seq = title.removePrefix("mb:ui:").toLongOrNull() ?: 0L
                handler.post { nativeUi?.refresh(seq) }
            }
            title.startsWith("mb:posters:") -> handler.post {
                if (nativeUi?.visible != true) posters.update(terminalView.width, terminalView.height)
            }
            title.startsWith("mb:toast:") -> {
                val msg = title.removePrefix("mb:toast:").trim()
                if (msg.isNotEmpty()) {
                    handler.post {
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            title.startsWith("mb:provider:") -> {
                val prov = title.removePrefix("mb:provider:").trim()
                if (prov.isNotEmpty()) {
                    handler.post { activeProvider = prov }
                }
            }
            title.startsWith("mb:theme:") -> {
                val themeName = title.removePrefix("mb:theme:").trim()
                if (themeName.isNotEmpty()) {
                    handler.post {
                        prefs.edit().putString("ui_theme", themeName).apply()
                        palette.apply(themeName, rootLayout, terminalView)
                    }
                }
            }
        }
    }

    override fun onSessionFinished(finishedSession: TerminalSession) {
        if (finishedSession !== session) return
        nativeUi?.hide()
        hideSplash()
        if (postersLazy.isInitialized()) posters.clearAll()
        sessionDone = true
        if (finishedSession.exitStatus == 0) {
            finish()
            return
        }
        Toast.makeText(
            this,
            "MovieBox stopped (code " + finishedSession.exitStatus + "). Press Back to close.",
            Toast.LENGTH_LONG
        ).show()
    }

    override fun onCopyTextToClipboard(session: TerminalSession, text: String?) {}
    override fun onPasteTextFromClipboard(session: TerminalSession?) {}
    override fun onBell(session: TerminalSession) {}
    override fun onColorsChanged(session: TerminalSession) {}
    override fun onTerminalCursorStateChange(state: Boolean) {}
    override fun getTerminalCursorStyle(): Int? = 0

    override fun logError(tag: String?, message: String?) {}
    override fun logWarn(tag: String?, message: String?) {}
    override fun logInfo(tag: String?, message: String?) {}
    override fun logDebug(tag: String?, message: String?) {}
    override fun logVerbose(tag: String?, message: String?) {}
    override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {}
    override fun logStackTrace(tag: String?, e: Exception?) {}
}
