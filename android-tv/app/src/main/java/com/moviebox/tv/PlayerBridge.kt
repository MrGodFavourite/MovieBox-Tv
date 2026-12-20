package com.moviebox.tv

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.FileObserver
import android.os.Handler
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ExecutorService

/** Bridges Rust playback requests to external Android video players and syncs resume progress. */
class PlayerBridge(
    private val activity: Activity,
    private val filesDir: File,
    private val prefs: SharedPreferences,
    private val palette: ThemePalette,
    private val handler: Handler,
    private val ioExecutor: ExecutorService,
    private val sendToTerminal: (String) -> Unit
) {
    companion object {
        const val REQ_PLAY = 4242
    }

    private val playFile = File(filesDir, "play-request.txt")
    private var playObserver: FileObserver? = null
    @Volatile
    private var activePlaybackStatePath: String? = null

    fun writeOpenScript() {
        val script = File(filesDir, "open.sh")
        script.writeText(
            "#!/system/bin/sh\n" +
                "for a; do U=\"\$a\"; done\n" +
                "printf '%s\\n%s\\n' \"\$U\" \"\${MOVIEBOX_PLAYBACK_STATE_FILE:-}\" > \"\$MOVIEBOX_FILES/play-request.tmp\"\n" +
                "if [ -n \"\${MOVIEBOX_PLAYBACK_HEADERS:-}\" ]; then\n" +
                "  printf '%s\\n' \"\$MOVIEBOX_PLAYBACK_HEADERS\" >> \"\$MOVIEBOX_FILES/play-request.tmp\"\n" +
                "fi\n" +
                "mv \"\$MOVIEBOX_FILES/play-request.tmp\" \"\$MOVIEBOX_FILES/play-request.txt\"\n"
        )
        script.setExecutable(true, false)
    }

    @Suppress("DEPRECATION")
    fun startObserver() {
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

    fun stopObserver() {
        playObserver?.stopWatching()
        playObserver = null
    }

    fun consumePlayRequest() {
        if (ioExecutor.isShutdown) return
        ioExecutor.execute {
            try {
                if (!playFile.exists()) return@execute
                val lines = playFile.readLines()
                playFile.delete()
                val url = lines.getOrNull(0)?.trim().orEmpty()
                val statePath = lines.getOrNull(1)?.trim().orEmpty()
                val headers = lines.drop(2).mapNotNull { raw ->
                    val idx = raw.indexOf(':')
                    if (idx <= 0) null
                    else {
                        val k = raw.substring(0, idx).trim()
                        val v = raw.substring(idx + 1).trim()
                        if (k.isNotEmpty() && v.isNotEmpty()) k to v else null
                    }
                }
                if (url.isNotEmpty()) {
                    activePlaybackStatePath = statePath.ifEmpty { null }
                    handler.post {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            openVideo(url, headers)
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun videoIntent(
        url: String,
        headers: List<Pair<String, String>> = emptyList()
    ): Intent =
        Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(url), "video/*")
            putExtra("return_result", true)
            putExtra("title", "MovieBox")
            if (headers.isNotEmpty()) {
                val flatPairs = ArrayList<String>(headers.size * 2)
                val colonLines = ArrayList<String>(headers.size)
                for ((k, v) in headers) {
                    flatPairs.add(k)
                    flatPairs.add(v)
                    colonLines.add("$k: $v")
                    if (k.equals("User-Agent", ignoreCase = true)) {
                        putExtra("user_agent", v)
                    } else if (k.equals("Referer", ignoreCase = true)) {
                        putExtra("referer", v)
                    }
                }
                // Standard MX Player / Nova / VLC / mpv-android header extras
                putExtra("headers", flatPairs.toTypedArray())
                putExtra("http_headers", colonLines.toTypedArray())
            }
        }

    private fun startKeepAlive() {
        try {
            val svc = Intent(activity, KeepAliveService::class.java)
            if (Build.VERSION.SDK_INT >= 26) activity.startForegroundService(svc) else activity.startService(svc)
        } catch (_: Exception) {
        }
    }

    fun stopKeepAlive() {
        try {
            activity.stopService(Intent(activity, KeepAliveService::class.java))
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    private fun launchPlayer(intent: Intent): Boolean {
        startKeepAlive()
        return try {
            activity.startActivityForResult(intent, REQ_PLAY)
            true
        } catch (_: Exception) {
            stopKeepAlive()
            false
        }
    }

    fun onActivityResult(requestCode: Int, data: Intent?) {
        if (requestCode == REQ_PLAY) stopKeepAlive()
        if (requestCode != REQ_PLAY || data == null) return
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
                handler.post { sendToTerminal("\u001b[I") }
            } catch (_: Exception) {
            }
        }
    }

    private fun openVideo(url: String, headers: List<Pair<String, String>> = emptyList()) {
        val saved = prefs.getString("player_pkg", null)
        if (saved != null) {
            if (launchPlayer(videoIntent(url, headers).setPackage(saved))) return
            prefs.edit().remove("player_pkg").apply()
        }
        pickPlayer(url, headers)
    }

    fun pickPlayer(url: String?, headers: List<Pair<String, String>> = emptyList()) {
        val probe = videoIntent(url ?: "http://example.com/video.mp4", headers)
        val apps = activity.packageManager.queryIntentActivities(probe, 0)
            .distinctBy { it.activityInfo.packageName }
        if (apps.isEmpty()) {
            Toast.makeText(activity, "No video player found. Install MPV, VLC or Nova.", Toast.LENGTH_LONG).show()
            return
        }
        val labels = apps.map { it.loadLabel(activity.packageManager).toString() }.toTypedArray()
        palette.showStyledDialog(
            AlertDialog.Builder(activity)
                .setTitle(if (url != null) "Play with" else "Choose default player")
                .setItems(labels) { _, i ->
                    val pkg = apps[i].activityInfo.packageName
                    if (url == null) {
                        prefs.edit().putString("player_pkg", pkg).apply()
                        Toast.makeText(activity, "Default player: " + labels[i], Toast.LENGTH_SHORT).show()
                    } else {
                        palette.showStyledDialog(
                            AlertDialog.Builder(activity)
                                .setTitle("Use " + labels[i] + " every time?")
                                .setPositiveButton("Always") { _, _ ->
                                    prefs.edit().putString("player_pkg", pkg).apply()
                                    launchPlayer(videoIntent(url, headers).setPackage(pkg))
                                }
                                .setNegativeButton("Just once") { _, _ ->
                                    launchPlayer(videoIntent(url, headers).setPackage(pkg))
                                }
                        )
                    }
                }
                .setNeutralButton(if (url == null) "Ask every time" else "Cancel") { _, _ ->
                    if (url == null) prefs.edit().remove("player_pkg").apply()
                }
        )
    }
}
