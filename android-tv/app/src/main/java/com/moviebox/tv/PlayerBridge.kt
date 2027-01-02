package com.moviebox.tv

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import com.moviebox.tv.nativeui.NativeBridge
import com.moviebox.tv.nativeui.NativePlaybackResponse
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ExecutorService

/**
 * Launches either the Built-in Media3 ExoPlayer or external Android video players
 * (mpv, mpvNova, MX Player, VLC, Just Player) and syncs resume progress.
 * Torrent/magnet and external-only streams are strictly routed to external apps.
 */
class PlayerBridge(
    private val activity: Activity,
    private val prefs: SharedPreferences,
    private val palette: ThemePalette,
    private val ioExecutor: ExecutorService,
    private val onHistoryUpdated: () -> Unit
) {
    companion object {
        const val REQ_PLAY = 4242
        const val BUILTIN_PLAYER_PKG = "__builtin_media3__"
        const val BUILTIN_PLAYER_LABEL = "Built-in Player (Media3)"

        fun displayLabel(savedPkg: String?): String = when {
            savedPkg.isNullOrBlank() -> "Ask"
            savedPkg == BUILTIN_PLAYER_PKG -> "Built-in Player"
            else -> savedPkg.substringAfterLast('.').ifBlank { savedPkg }
        }
    }

    @Volatile
    private var activePlayback: NativePlaybackResponse? = null

    @Volatile
    private var keepAliveActive = false

    @Volatile
    private var lastLaunchAtMs = 0L

    fun play(playback: NativePlaybackResponse) {
        if (!playback.ok || playback.url.isBlank()) {
            Toast.makeText(activity, playback.error ?: "Unable to play stream.", Toast.LENGTH_LONG).show()
            return
        }
        // Torrent / magnet streams must NEVER be sent to BuiltInPlayerActivity.
        if (playback.isTorrent || playback.url.startsWith("magnet:", ignoreCase = true)) {
            openTorrent(playback)
            return
        }
        // External-only links (e.g. Stremio externalUrl / ytId) must NEVER be sent to BuiltInPlayerActivity.
        if (playback.isExternal) {
            openExternal(playback)
            return
        }
        activePlayback = playback
        saveSession(playback)
        val headers = buildList {
            addAll(playback.headers)
            if (!playback.subtitleUrl.isNullOrBlank()) {
                add("X-Subtitle-Url" to playback.subtitleUrl)
            }
        }
        openVideo(playback.url, headers, playback.title.ifBlank { "MovieBox" })
    }

    private fun openTorrent(playback: NativePlaybackResponse) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(playback.url)).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra("title", playback.title.ifBlank { "MovieBox" })
            if (playback.fileIdx != null) {
                putExtra("fileIdx", playback.fileIdx)
            }
        }
        val apps = activity.packageManager.queryIntentActivities(intent, 0)
            .distinctBy { it.activityInfo.packageName }
            .filter { it.activityInfo.packageName != activity.packageName }

        if (apps.isEmpty()) {
            palette.showStyledDialog(
                AlertDialog.Builder(activity)
                    .setTitle("Torrent engine or player required")
                    .setMessage(
                        "No local TorrServe server (127.0.0.1:8090) or magnet player app was detected on this TV. " +
                            "Install TorrServe to stream torrents directly in Built-in Player / mpv / VLC, or install a magnet player app."
                    )
                    .setPositiveButton("OK", null)
            )
            return
        }

        if (playback.series || playback.fileIdx != null) {
            Toast.makeText(activity, "If your torrent player asks, pick the episode file.", Toast.LENGTH_LONG).show()
        }

        if (apps.size == 1) {
            val pkg = apps.first().activityInfo.packageName
            runCatching {
                activity.startActivity(Intent(intent).setPackage(pkg))
            }.onFailure {
                Toast.makeText(activity, "Could not open torrent app.", Toast.LENGTH_LONG).show()
            }
            return
        }

        val entries = apps.map { it.activityInfo.packageName to it.loadLabel(activity.packageManager).toString() }
        val labels = entries.map { it.second }.toTypedArray()
        palette.showStyledDialog(
            AlertDialog.Builder(activity)
                .setTitle("Open torrent with")
                .setItems(labels) { _, i ->
                    val pkg = entries[i].first
                    runCatching {
                        activity.startActivity(Intent(intent).setPackage(pkg))
                    }.onFailure {
                        Toast.makeText(activity, "Could not open ${entries[i].second}.", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("Cancel", null)
        )
    }

    private fun openExternal(playback: NativePlaybackResponse) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(playback.url))
        val apps = activity.packageManager.queryIntentActivities(intent, 0)
            .distinctBy { it.activityInfo.packageName }
            .filter { it.activityInfo.packageName != activity.packageName }

        if (apps.isEmpty()) {
            Toast.makeText(activity, "No installed app can open this external link.", Toast.LENGTH_LONG).show()
            return
        }

        if (apps.size == 1) {
            val pkg = apps.first().activityInfo.packageName
            runCatching {
                activity.startActivity(Intent(intent).setPackage(pkg))
            }.onFailure {
                Toast.makeText(activity, "Could not open external link.", Toast.LENGTH_LONG).show()
            }
            return
        }

        val entries = apps.map { it.activityInfo.packageName to it.loadLabel(activity.packageManager).toString() }
        val labels = entries.map { it.second }.toTypedArray()
        palette.showStyledDialog(
            AlertDialog.Builder(activity)
                .setTitle("Open link with")
                .setItems(labels) { _, i ->
                    val pkg = entries[i].first
                    runCatching {
                        activity.startActivity(Intent(intent).setPackage(pkg))
                    }.onFailure {
                        Toast.makeText(activity, "Could not open ${entries[i].second}.", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("Cancel", null)
        )
    }

    private fun builtInIntent(
        url: String,
        headers: List<Pair<String, String>>,
        title: String
    ): Intent {
        val headersObj = JSONObject()
        var subtitleUrl: String? = activePlayback?.subtitleUrl
        for ((k, v) in headers) {
            if (k.equals("X-Subtitle-Url", ignoreCase = true)) {
                if (subtitleUrl.isNullOrBlank()) subtitleUrl = v
            } else {
                headersObj.put(k, v)
            }
        }
        return Intent(activity, BuiltInPlayerActivity::class.java).apply {
            putExtra(BuiltInPlayerActivity.EXTRA_URL, url)
            putExtra(BuiltInPlayerActivity.EXTRA_TITLE, title)
            putExtra(BuiltInPlayerActivity.EXTRA_HEADERS_JSON, headersObj.toString())
            if (!subtitleUrl.isNullOrBlank()) {
                putExtra(BuiltInPlayerActivity.EXTRA_SUBTITLE_URL, subtitleUrl)
            }
            val resumeMs = (activePlayback?.resumeSecs ?: 0L) * 1000L
            if (resumeMs > 0L) {
                putExtra(BuiltInPlayerActivity.EXTRA_RESUME_MS, resumeMs)
            }
        }
    }

    private fun videoIntent(
        url: String,
        headers: List<Pair<String, String>> = emptyList(),
        title: String = "MovieBox"
    ): Intent =
        Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(url), mimeTypeFor(url))
            putExtra("return_result", true)
            putExtra("title", title)
            if (headers.isNotEmpty()) {
                val flatPairs = ArrayList<String>(headers.size * 2)
                val colonLines = ArrayList<String>(headers.size)
                for ((k, v) in headers) {
                    if (k.equals("X-Subtitle-Url", ignoreCase = true)) {
                        val subUri = resolveSubtitleUri(v)
                        if (subUri != null) {
                            val subs = arrayOf<android.os.Parcelable>(subUri)
                            putExtra("subs", subs)
                            putExtra("subs.enable", subs)
                            if (subUri.scheme == "content") {
                                clipData = ClipData.newRawUri("subtitle", subUri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                        }
                        continue
                    }
                    flatPairs.add(k)
                    flatPairs.add(v)
                    colonLines.add("$k: $v")
                    if (k.equals("User-Agent", ignoreCase = true)) {
                        putExtra("user_agent", v)
                    } else if (k.equals("Referer", ignoreCase = true)) {
                        putExtra("referer", v)
                    }
                }
                putExtra("headers", flatPairs.toTypedArray())
                putExtra("http_headers", colonLines.toTypedArray())
            }
        }

    private fun mimeTypeFor(url: String): String {
        val path = Uri.parse(url).path.orEmpty().lowercase()
        return when {
            path.endsWith(".m3u8") -> "application/x-mpegURL"
            path.endsWith(".mpd") -> "application/dash+xml"
            else -> "video/*"
        }
    }

    private fun resolveSubtitleUri(raw: String): Uri? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("content://", ignoreCase = true)
        ) {
            return Uri.parse(trimmed)
        }
        val file = File(trimmed)
        if (!file.isFile) return null
        return try {
            FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
        } catch (e: IllegalArgumentException) {
            Log.w("PlayerBridge", "subtitle is outside the FileProvider paths", e)
            null
        }
    }

    private fun startKeepAlive() {
        keepAliveActive = true
        try {
            val svc = Intent(activity, KeepAliveService::class.java)
            if (Build.VERSION.SDK_INT >= 26) activity.startForegroundService(svc) else activity.startService(svc)
        } catch (_: Exception) {
            keepAliveActive = false
        }
    }

    fun stopKeepAlive() {
        keepAliveActive = false
        try {
            activity.stopService(Intent(activity, KeepAliveService::class.java))
        } catch (_: Exception) {
        }
    }

    private fun stopNativePlaybackAsync() {
        if (!ioExecutor.isShutdown) {
            ioExecutor.execute { NativeBridge.stopPlayback() }
        }
    }

    fun onActivityResumed() {
        if (keepAliveActive && System.currentTimeMillis() - lastLaunchAtMs > 1500L) {
            stopKeepAlive()
            activePlayback = null
            stopNativePlaybackAsync()
        }
    }

    private fun addResumePosition(intent: Intent) {
        val ms = (activePlayback?.resumeSecs ?: 0L) * 1000L
        if (ms <= 0L) return
        if (intent.`package`?.startsWith("org.videolan") == true) {
            intent.putExtra("position", ms)
            intent.putExtra("from_start", false)
        } else {
            intent.putExtra("position", ms.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        }
    }

    private fun saveSession(p: NativePlaybackResponse) {
        val json = JSONObject()
            .put("provider", p.provider).put("subjectId", p.subjectId)
            .put("title", p.title).put("year", p.year).put("series", p.series)
            .put("season", p.season).put("episode", p.episode).put("coverUrl", p.coverUrl)
        prefs.edit().putString("play_session", json.toString()).apply()
    }

    private fun savedSession(): NativePlaybackResponse? = runCatching {
        val o = JSONObject(prefs.getString("play_session", null)!!)
        NativePlaybackResponse(
            ok = true,
            provider = o.getString("provider"),
            subjectId = o.getString("subjectId"),
            title = o.getString("title"),
            year = o.getString("year"),
            series = o.getBoolean("series"),
            season = o.getInt("season"),
            episode = o.getInt("episode"),
            coverUrl = o.getString("coverUrl")
        )
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun launchBuiltIn(
        url: String,
        headers: List<Pair<String, String>>,
        title: String
    ): Boolean {
        lastLaunchAtMs = System.currentTimeMillis()
        return try {
            activity.startActivityForResult(builtInIntent(url, headers, title), REQ_PLAY)
            true
        } catch (_: Exception) {
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun launchPlayer(intent: Intent): Boolean {
        lastLaunchAtMs = System.currentTimeMillis()
        addResumePosition(intent)
        startKeepAlive()
        fun start(): Boolean = try {
            activity.startActivityForResult(intent, REQ_PLAY)
            true
        } catch (_: Exception) {
            false
        }
        if (start()) return true
        val data = intent.data
        if (data != null && intent.type != "video/*") {
            intent.setDataAndType(data, "video/*")
            if (start()) return true
        }
        stopKeepAlive()
        return false
    }

    fun onActivityResult(requestCode: Int, data: Intent?) {
        if (requestCode != REQ_PLAY) return
        val elapsed = System.currentTimeMillis() - lastLaunchAtMs
        val genuinelyReturned = data != null || elapsed > 1500L
        if (genuinelyReturned) {
            stopKeepAlive()
        }
        val meta = activePlayback ?: savedSession()
        if (genuinelyReturned) {
            activePlayback = null
        }
        if (data == null || meta == null) {
            if (genuinelyReturned) stopNativePlaybackAsync()
            return
        }

        fun num(vararg keys: String): Long {
            for (k in keys) {
                val v = data.extras?.get(k)
                if (v is Number) return v.toLong()
            }
            return -1L
        }
        val pos = num("position", "extra_position")
        val dur = num("duration", "extra_duration")
        val finished = data.getStringExtra("end_by") == "playback_completion"
        Log.i("PlayerBridge", "result pos=$pos dur=$dur finished=$finished")
        if (pos < 0 && !finished) {
            if (genuinelyReturned) stopNativePlaybackAsync()
            return
        }
        val done = finished || (dur > 0 && pos >= dur * 0.9)

        if (!ioExecutor.isShutdown) {
            ioExecutor.execute {
                NativeBridge.recordProgress(
                    provider = meta.provider,
                    subjectId = meta.subjectId,
                    title = meta.title,
                    year = meta.year,
                    series = meta.series,
                    season = meta.season,
                    episode = meta.episode,
                    coverUrl = meta.coverUrl,
                    progressSecs = pos.coerceAtLeast(0L) / 1000L,
                    durationSecs = if (dur > 0) dur / 1000L else 0L,
                    completed = done
                )
                if (genuinelyReturned) NativeBridge.stopPlayback()
                onHistoryUpdated()
            }
        }
    }

    private fun openVideo(
        url: String,
        headers: List<Pair<String, String>> = emptyList(),
        title: String = "MovieBox"
    ) {
        val saved = prefs.getString("player_pkg", null)
        if (saved == BUILTIN_PLAYER_PKG) {
            if (launchBuiltIn(url, headers, title)) return
        } else if (saved != null) {
            if (launchPlayer(videoIntent(url, headers, title).setPackage(saved))) return
            prefs.edit().remove("player_pkg").apply()
        }
        pickPlayer(url, headers, title)
    }

    fun pickPlayer(
        url: String?,
        headers: List<Pair<String, String>> = emptyList(),
        title: String = "MovieBox"
    ) {
        val probe = videoIntent(url ?: "http://example.com/video.mp4", headers, title)
        probe.setDataAndType(probe.data, "video/*")
        val apps = activity.packageManager.queryIntentActivities(probe, 0)
            .distinctBy { it.activityInfo.packageName }

        // Always list Built-in Player (Media3) first so movies & series work with zero external apps.
        val entries = mutableListOf<Pair<String, String>>()
        entries.add(BUILTIN_PLAYER_PKG to BUILTIN_PLAYER_LABEL)
        for (app in apps) {
            val pkg = app.activityInfo.packageName
            if (pkg == activity.packageName) continue
            entries.add(pkg to app.loadLabel(activity.packageManager).toString())
        }

        val labels = entries.map { it.second }.toTypedArray()
        palette.showStyledDialog(
            AlertDialog.Builder(activity)
                .setTitle(if (url != null) "Play with" else "Choose default player")
                .setItems(labels) { _, i ->
                    val (pkg, label) = entries[i]
                    if (url == null) {
                        prefs.edit().putString("player_pkg", pkg).apply()
                        Toast.makeText(activity, "Default player: $label", Toast.LENGTH_SHORT).show()
                    } else {
                        fun runChosen() {
                            if (pkg == BUILTIN_PLAYER_PKG) {
                                launchBuiltIn(url, headers, title)
                            } else {
                                launchPlayer(videoIntent(url, headers, title).setPackage(pkg))
                            }
                        }
                        palette.showStyledDialog(
                            AlertDialog.Builder(activity)
                                .setTitle("Use $label every time?")
                                .setPositiveButton("Always") { _, _ ->
                                    prefs.edit().putString("player_pkg", pkg).apply()
                                    runChosen()
                                }
                                .setNegativeButton("Just once") { _, _ ->
                                    runChosen()
                                }
                        )
                    }
                }
                .setNeutralButton(if (url == null) "Ask every time" else "Cancel") { _, _ ->
                    if (url == null) {
                        prefs.edit().remove("player_pkg").apply()
                        Toast.makeText(activity, "Default player: Ask every time", Toast.LENGTH_SHORT).show()
                    } else {
                        activePlayback = null
                        stopNativePlaybackAsync()
                    }
                }
                .setOnCancelListener {
                    if (url != null) {
                        activePlayback = null
                        stopNativePlaybackAsync()
                    }
                }
        )
    }
}
