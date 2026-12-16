package com.moviebox.tv

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : Activity(), TerminalViewClient, TerminalSessionClient {

    private lateinit var terminalView: TerminalView
    private lateinit var rootLayout: LinearLayout
    private lateinit var prefs: SharedPreferences
    private lateinit var palette: ThemePalette
    private lateinit var posters: PosterManager
    private lateinit var backup: BackupManager
    private lateinit var player: PlayerBridge
    private lateinit var input: InputController
    private lateinit var dialogs: DialogManager
    private lateinit var updater: UpdateManager
    private lateinit var postersFile: File

    private val handler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private var session: TerminalSession? = null
    private var sessionDone = false
    private var textPx = 28
    private var isTvDevice = false
    private var kbdShown = false
    private var asked = false
    private var pendingThemeMigration: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getSharedPreferences("moviebox", MODE_PRIVATE)
        palette = ThemePalette(this)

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
        val posterOverlay = FrameLayout(this).apply {
            isFocusable = false
            isFocusableInTouchMode = false
            isClickable = false
        }
        termStack.addView(
            posterOverlay,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        rootLayout.addView(termStack, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        postersFile = File(filesDir, "posters.tsv")
        posters = PosterManager(this, posterOverlay, postersFile, handler, palette::dp)
        backup = BackupManager(filesDir, prefs, ::hasStorage, ioExecutor)
        player = PlayerBridge(this, filesDir, prefs, palette, handler, ioExecutor, ::send)
        updater = UpdateManager(this, prefs, palette, handler, ioExecutor)
        dialogs = DialogManager(
            activity = this,
            prefs = prefs,
            palette = palette,
            hasStorage = ::hasStorage,
            isKeyboardShown = { kbdShown },
            setKeyboardShown = { kbdShown = it },
            hideKeyboard = ::hideKeyboard,
            refocusTerminal = { terminalView.requestFocus() },
            send = ::send,
            onPickPlayer = { player.pickPlayer(null) },
            onAdjustTextSize = { delta -> setTextSize(textPx + delta) },
            onRestartSession = { restartSession() },
            onOpenLiveTv = ::openLiveTv,
            onCheckUpdates = { updater.checkForUpdates(manual = true) },
            onExitApp = { finish() }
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
        setContentView(rootLayout)

        terminalView.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) {
                handler.post { posters.update(terminalView.width, terminalView.height) }
            }
        }

        player.startObserver()
        ioExecutor.execute {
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

    private fun send(s: String) {
        session?.write(s)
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

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code == 77 && hasStorage() &&
            (!prefs.getBoolean("restore_checked", false) || !prefs.contains("download_dir"))
        ) restartSession(true)
    }

    override fun onResume() {
        super.onResume()
        if (::updater.isInitialized) updater.onResume()
    }

    override fun onStop() {
        backup.backupAsync()
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::posters.isInitialized) posters.onTrimMemory(level)
    }

    private fun restartSession(restore: Boolean = false) {
        posters.clearAll()
        postersFile.delete()
        session?.finishIfRunning()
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
        if (isTvDevice) env["MOVIEBOX_DEFAULT_THEME"] = "OLED"
        pendingThemeMigration?.let {
            env["MOVIEBOX_MIGRATE_THEME"] = it
            pendingThemeMigration = null
        }
        val deviceCountry = java.util.Locale.getDefault().country.trim().uppercase(java.util.Locale.US)
        if (deviceCountry.length == 2 && deviceCountry.all { it in 'A'..'Z' }) {
            env["MOVIEBOX_REGION"] = deviceCountry
        }
        env["MOVIEBOX_PLAYER"] = "android"
        env["MOVIEBOX_ANDROID_PLAYER_PATH"] = File(filesDir, "open.sh").absolutePath
        val envArray = env.map { "${it.key}=${it.value}" }.toTypedArray()

        val bin = File(applicationInfo.nativeLibraryDir, "libmoviebox.so").absolutePath
        return TerminalSession(bin, filesDir.absolutePath, arrayOf("moviebox-tui"), envArray, 2000, this)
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

    override fun dispatchKeyEvent(e: KeyEvent): Boolean =
        if (::input.isInitialized && input.dispatchKeyEvent(e)) true else super.dispatchKeyEvent(e)

    override fun onDestroy() {
        if (::updater.isInitialized) {
            updater.cancel()
        }
        if (::player.isInitialized) {
            player.stopObserver()
            player.stopKeepAlive()
        }
        if (isFinishing) {
            if (::posters.isInitialized) posters.shutdown()
            if (::backup.isInitialized) backup.backupAsync()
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
                if (isTvDevice) dialogs.showTvInputDialog() else showKeyboard()
            }
            title == "mb:kbd:off" -> handler.post {
                kbdShown = false
                dialogs.dismissTvInputDialog()
                hideKeyboard()
                terminalView.requestFocus()
            }
            title.startsWith("mb:posters:") -> handler.post {
                posters.update(terminalView.width, terminalView.height)
            }
            title.startsWith("mb:toast:") -> {
                val msg = title.removePrefix("mb:toast:").trim()
                if (msg.isNotEmpty()) {
                    handler.post {
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    }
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
        posters.clearAll()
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
