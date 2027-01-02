package com.moviebox.tv

import android.Manifest
import android.app.AlertDialog
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ComposeView
import coil.Coil
import coil.ImageLoader
import okhttp3.Dispatcher
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.moviebox.tv.livetv.AppDohDns
import com.moviebox.tv.livetv.clearMemoryCaches
import com.moviebox.tv.nativeui.NativeBridge
import com.moviebox.tv.nativeui.NativeUi
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var palette: ThemePalette
    private lateinit var backup: BackupManager
    private lateinit var player: PlayerBridge
    private lateinit var dialogs: DialogManager
    private lateinit var updater: UpdateManager
    private lateinit var nativeUi: NativeUi
    private lateinit var rootFrame: FrameLayout

    private val handler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val uiExecutor = Executors.newFixedThreadPool(3)
    private val netExecutor = Executors.newSingleThreadExecutor()

    private var splash: View? = null
    private val hideSplashTask = Runnable { hideSplash() }
    private var isTvDevice = false
    private var asked = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getSharedPreferences("moviebox", MODE_PRIVATE)
        palette = ThemePalette(this)
        setUpImageLoader()

        isTvDevice = packageManager.hasSystemFeature("android.software.leanback") ||
            packageManager.hasSystemFeature("amazon.hardware.fire_tv")

        if (isTvDevice && !prefs.getBoolean("oled_default_migrated", false)) {
            prefs.edit()
                .putBoolean("oled_default_migrated", true)
                .putString("ui_theme", "OLED")
                .apply()
        }

        val initialTheme = prefs.getString("ui_theme", if (isTvDevice) "OLED" else "Mocha") ?: "OLED"

        backup = BackupManager(filesDir, prefs, ::hasStorage, ioExecutor)
        updater = UpdateManager(this, prefs, palette, handler, netExecutor)
        player = PlayerBridge(
            activity = this,
            prefs = prefs,
            palette = palette,
            ioExecutor = ioExecutor,
            onHistoryUpdated = { handler.post { if (::nativeUi.isInitialized) nativeUi.refreshHome() } }
        )

        rootFrame = FrameLayout(this)
        palette.apply(initialTheme, rootFrame)

        val compose = ComposeView(this)
        rootFrame.addView(
            compose,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        dialogs = DialogManager(
            activity = this,
            prefs = prefs,
            palette = palette,
            isTvDevice = isTvDevice,
            getActiveProvider = { if (::nativeUi.isInitialized) nativeUi.state.provider else "MovieBox" },
            getProviders = { if (::nativeUi.isInitialized) nativeUi.state.providers else listOf("MovieBox") },
            onSwitchProvider = { prov -> if (::nativeUi.isInitialized) nativeUi.switchProvider(prov) },
            hasStorage = ::hasStorage,
            send = { line -> if (::nativeUi.isInitialized) nativeUi.handleCommandLine(line) },
            onPickPlayer = { player.pickPlayer(null) },
            onRemoveFromHistory = { if (::nativeUi.isInitialized) nativeUi.removeFocusedHistoryItem() },
            onDownloadDirChanged = { dir ->
                ioExecutor.execute { NativeBridge.settingsAction("set_download_dir", dir.orEmpty()) }
            },
            onOpenIptv = { openLiveTv(LiveTvActivity.SECTION_IPTV) },
            onOpenAnyFilm = { openLiveTv(LiveTvActivity.SECTION_ANYFILM) },
            onCheckUpdates = { updater.checkForUpdates(manual = true) },
            onRunSelfTest = ::runMovieBoxSelfTest,
            onExportDiagnostics = ::exportDiagnostics,
            onExitApp = { finish() },
            onStremioUpdated = { reopen ->
                if (::nativeUi.isInitialized) nativeUi.onStremioUpdated(reopen)
            }
        )

        nativeUi = NativeUi(
            activity = this,
            view = compose,
            prefs = prefs,
            handler = handler,
            io = uiExecutor,
            onReady = ::hideSplash,
            onPlay = { playback -> player.play(playback) },
            onLiveTv = { openLiveTv() },
            onPlayFavoriteChannel = { key ->
                startActivity(
                    Intent(this, LiveTvActivity::class.java).putExtra(LiveTvActivity.EXTRA_FAVORITE_KEY, key)
                )
            },
            onOpenMenuDrawer = {
                val title = if (::nativeUi.isInitialized) nativeUi.focusedTitle() else null
                val canDelete = if (::nativeUi.isInitialized) nativeUi.canRemoveFocusedFromHistory() else false
                val playerLabel = PlayerBridge.displayLabel(prefs.getString("player_pkg", null))
                dialogs.showMenu(title, canDelete, playerLabel)
            },
            onPickPlayer = { player.pickPlayer(null) },
            onPickDownloadFolder = { dialogs.showDownloadFolderPicker() },
            onOpenStremioInstaller = { dialogs.showStremioAddonInstaller() },
            onCheckUpdates = { updater.checkForUpdates(manual = true) },
            onThemeChanged = { theme -> palette.apply(theme, rootFrame) },
            onRunSelfTest = ::runMovieBoxSelfTest,
            onExit = ::confirmExit
        )

        val cover = TextView(this).apply {
            text = "MOVIEBOX\n\nStarting\u2026"
            gravity = Gravity.CENTER
            textSize = 24f
            setTextColor(palette.colText)
            setBackgroundColor(palette.colBase)
            visibility = View.VISIBLE
        }
        rootFrame.addView(
            cover,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        splash = cover
        handler.postDelayed(hideSplashTask, 8_000L)

        setContentView(rootFrame)

        // Only on a fresh launch, so a recreated activity does not jump to Live TV again.
        val startInLiveTv = savedInstanceState == null && prefs.getBoolean("start_live_tv", false)

        ioExecutor.execute {
            // Clean up any leftover legacy terminal IPC files from older installs.
            File(filesDir, "ui.json").delete()
            File(filesDir, "ui-cmd.txt").delete()
            File(filesDir, "ui-cmds").deleteRecursively()
            File(filesDir, "open.sh").delete()
            File(filesDir, "play-request.txt").delete()
            File(filesDir, "posters.tsv").delete()

            backup.restoreSync()
            val ok = NativeBridge.init(this)
            handler.post {
                if (isFinishing || isDestroyed) return@post
                if (!ok) {
                    hideSplash()
                    Toast.makeText(this, "Failed to initialize native MovieBox library.", Toast.LENGTH_LONG).show()
                } else {
                    nativeUi.loadHome()
                }
                // Home stays underneath, so Back from Live TV returns to Streaming.
                if (startInLiveTv) openLiveTv()
            }
        }

        askStoragePermission()
        handler.postDelayed({
            if (!isFinishing && !isDestroyed) updater.checkForUpdates(manual = false)
        }, 3000L)
        if (!prefs.getBoolean("hint_shown", false)) {
            prefs.edit().putBoolean("hint_shown", true).apply()
            Toast.makeText(this, "Press Menu or hold OK for Quick Menu.", Toast.LENGTH_LONG).show()
        }
    }

    private fun setUpImageLoader() {
        val app = applicationContext
        Coil.setImageLoader(
            ImageLoader.Builder(app)
                .okHttpClient {
                    // Higher concurrency for smooth poster & logo grid prefetching.
                    AppDohDns.sharedHttpClient.newBuilder()
                        .dispatcher(Dispatcher().apply {
                            maxRequests = 64
                            maxRequestsPerHost = 16
                        })
                        .build()
                }
                .memoryCache { MemoryCache.Builder(app).maxSizePercent(0.25).build() }
                .diskCache {
                    DiskCache.Builder()
                        .directory(File(app.cacheDir, "image_cache"))
                        .maxSizeBytes(50L * 1024L * 1024L)
                        .build()
                }
                .crossfade(false)
                .allowRgb565(true)
                .respectCacheHeaders(false)
                .build()
        )
    }

    private fun hideSplash() {
        handler.removeCallbacks(hideSplashTask)
        splash?.visibility = View.GONE
    }

    private fun confirmExit() {
        palette.showStyledDialog(
            AlertDialog.Builder(this)
                .setTitle("Exit MovieBox?")
                .setPositiveButton("Exit") { _, _ -> finish() }
                .setNegativeButton("Cancel", null)
        )
    }

    private fun openLiveTv(section: String? = null) {
        startActivity(
            Intent(this, LiveTvActivity::class.java).putExtra(LiveTvActivity.EXTRA_SECTION, section)
        )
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!::nativeUi.isInitialized) return
        when (intent.getStringExtra("open")) {
            "search" -> nativeUi.openSearch()
            "settings" -> nativeUi.openSettings()
            "favorites" -> nativeUi.openFavorites()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::nativeUi.isInitialized) nativeUi.onWindowFocus()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::nativeUi.isInitialized && nativeUi.onKey(event)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (::player.isInitialized) {
            player.onActivityResult(requestCode, data)
        }
    }

    override fun onResume() {
        super.onResume()
        if (::nativeUi.isInitialized) nativeUi.refreshLiveFavorites()
        if (::updater.isInitialized) updater.onResume()
        if (::player.isInitialized) player.onActivityResumed()
    }

    override fun onStop() {
        backup.backupAsync()
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            Coil.imageLoader(this).memoryCache?.clear()
            clearMemoryCaches()
            NativeBridge.clearMemoryCaches()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (::dialogs.isInitialized) dialogs.dismissAll()
        if (::nativeUi.isInitialized) nativeUi.destroy()
        if (::player.isInitialized) player.stopKeepAlive()
        if (isFinishing && !ioExecutor.isShutdown) {
            ioExecutor.execute { NativeBridge.shutdown() }
        }
        ioExecutor.shutdown()
        uiExecutor.shutdown()
        netExecutor.shutdown()
        try {
            ioExecutor.awaitTermination(500L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
        }
        super.onDestroy()
    }

    private fun runMovieBoxSelfTest() {
        Toast.makeText(this, "Running MovieBox self-test\u2026", Toast.LENGTH_SHORT).show()
        ioExecutor.execute {
            val res = NativeBridge.runSelfTest()
            val text = res.report.ifBlank { res.error ?: "Self-test finished." }
            handler.post {
                if (isFinishing || isDestroyed) return@post
                palette.showStyledDialog(
                    AlertDialog.Builder(this)
                        .setTitle(if (res.passed) "MovieBox Self-Test (Passed)" else "MovieBox Self-Test")
                        .setMessage(text)
                        .setPositiveButton("OK", null)
                )
            }
        }
    }

    private fun exportDiagnostics() {
        ioExecutor.execute {
            val logDir = File(filesDir, "data/logs")
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val outDir = getExternalFilesDir("Download") ?: File(filesDir, "Download")
            outDir.mkdirs()
            val outFile = File(outDir, "moviebox-diagnostics-$stamp.txt")
            val sb = StringBuilder()
            sb.appendLine("MovieBox TV ${BuildConfig.VERSION_NAME} (run ${BuildConfig.RELEASE_RUN_NUMBER})")
            sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (SDK ${Build.VERSION.SDK_INT})")
            sb.appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString()}")
            sb.appendLine()
            logDir.listFiles()?.sortedByDescending { it.lastModified() }?.take(3)?.forEach { f ->
                sb.appendLine("=== ${f.name} ===")
                runCatching {
                    val text = f.readText()
                    sb.appendLine(if (text.length > 32_000) text.takeLast(32_000) else text)
                }
            }
            val saved = runCatching {
                outFile.writeText(sb.toString())
                outFile.absolutePath
            }.getOrNull()
            handler.post {
                Toast.makeText(
                    this,
                    if (saved != null) "Diagnostics saved to $saved" else "Failed to export diagnostics.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }
}
