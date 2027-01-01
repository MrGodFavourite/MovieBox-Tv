package com.moviebox.tv.playback

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.core.content.FileProvider
import com.moviebox.tv.core.model.MediaDetails
import com.moviebox.tv.core.model.StreamSource
import com.moviebox.tv.core.storage.AppDatabase
import com.moviebox.tv.core.storage.SettingsStore
import com.moviebox.tv.core.storage.WatchHistoryEntity
import com.moviebox.tv.core.theme.ThemeViews
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

/**
 * Unified playback bridge supporting built-in Media3 ExoPlayer, external players
 * (mpv, mpvNova, MX Player, VLC, Just Player), LocalRelayProxy for header-protected streams,
 * torrent magnet handoff, and Room WatchHistory persistence.
 */
class PlayerBridge(
    private val activity: Activity,
    private val settings: SettingsStore,
    private val db: AppDatabase,
    private val scope: CoroutineScope,
    private val onHistoryUpdated: () -> Unit = {}
) {
    companion object {
        const val REQ_PLAY = 4242
    }

    private val relayProxy = LocalRelayProxy()
    private val torrentEngine: TorrentEngine = ExternalMagnetTorrentEngine(activity)

    @Volatile
    private var activeDetails: MediaDetails? = null
    @Volatile
    private var activeSeason: Int = 0
    @Volatile
    private var activeEpisode: Int = 0
    @Volatile
    private var keepAliveActive = false
    @Volatile
    private var lastLaunchMs = 0L

    fun playStream(
        details: MediaDetails,
        stream: StreamSource,
        season: Int = 0,
        episode: Int = 0,
        resumeSecs: Long = 0L
    ) {
        if (stream.isTorrent || stream.url.startsWith("magnet:", ignoreCase = true)) {
            torrentEngine.openMagnet(stream.url, details.title)
            return
        }

        activeDetails = details
        activeSeason = season
        activeEpisode = episode

        val pref = settings.playerPreference
        when (pref) {
            SettingsStore.PLAYER_MEDIA3 -> launchMedia3(details, stream, season, episode, resumeSecs)
            SettingsStore.PLAYER_ASK -> showPlayerPicker(details, stream, season, episode, resumeSecs)
            else -> {
                val url = if (stream.requiresHeaderRelay) {
                    relayProxy.startFor(stream.url, stream.headers)
                } else stream.url
                val intent = buildExternalIntent(url, stream, details.title, resumeSecs, pref).setPackage(pref)
                if (!launchExternal(intent)) {
                    settings.playerPreference = SettingsStore.PLAYER_MEDIA3
                    launchMedia3(details, stream, season, episode, resumeSecs)
                }
            }
        }
    }

    fun launchMedia3(
        details: MediaDetails,
        stream: StreamSource,
        season: Int,
        episode: Int,
        resumeSecs: Long
    ) {
        val hObj = JSONObject()
        for ((k, v) in stream.headers) hObj.put(k, v)
        val intent = Intent(activity, Media3PlayerActivity::class.java).apply {
            putExtra(Media3PlayerActivity.EXTRA_URL, stream.url)
            putExtra(Media3PlayerActivity.EXTRA_TITLE, details.title)
            putExtra(Media3PlayerActivity.EXTRA_HEADERS_JSON, hObj.toString())
            putExtra(Media3PlayerActivity.EXTRA_SUBTITLE_URL, stream.subtitles.firstOrNull()?.url.orEmpty())
            putExtra(Media3PlayerActivity.EXTRA_IS_LIVE, false)
            putExtra(Media3PlayerActivity.EXTRA_RESUME_SECS, resumeSecs)
            putExtra(Media3PlayerActivity.EXTRA_PROVIDER, details.provider)
            putExtra(Media3PlayerActivity.EXTRA_SUBJECT_ID, details.subjectId)
            putExtra(Media3PlayerActivity.EXTRA_YEAR, details.year)
            putExtra(Media3PlayerActivity.EXTRA_IS_SERIES, details.isSeries)
            putExtra(Media3PlayerActivity.EXTRA_SEASON, season)
            putExtra(Media3PlayerActivity.EXTRA_EPISODE, episode)
            putExtra(Media3PlayerActivity.EXTRA_COVER_URL, details.posterUrl)
        }
        activity.startActivity(intent)
    }

    fun showDefaultPlayerDialog(onChanged: (String) -> Unit = {}) {
        val probe = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("http://example.com/v.mp4"), "video/*")
        val apps = activity.packageManager.queryIntentActivities(probe, 0)
            .distinctBy { it.activityInfo.packageName }

        val labels = mutableListOf("Built-in Media3 Player (Recommended)", "Ask Every Time")
        val values = mutableListOf(SettingsStore.PLAYER_MEDIA3, SettingsStore.PLAYER_ASK)
        for (app in apps) {
            labels.add(app.loadLabel(activity.packageManager).toString())
            values.add(app.activityInfo.packageName)
        }

        ThemeViews.showStyledDialog(
            activity,
            AlertDialog.Builder(activity)
                .setTitle("Video Player")
                .setItems(labels.toTypedArray()) { _, idx ->
                    settings.playerPreference = values[idx]
                    Toast.makeText(activity, "Player: ${labels[idx]}", Toast.LENGTH_SHORT).show()
                    onChanged(labels[idx])
                }
        )
    }

    fun activePlayerLabel(): String {
        return when (val pref = settings.playerPreference) {
            SettingsStore.PLAYER_MEDIA3 -> "Media3"
            SettingsStore.PLAYER_ASK -> "Ask"
            else -> runCatching {
                val ai = activity.packageManager.getApplicationInfo(pref, 0)
                activity.packageManager.getApplicationLabel(ai).toString()
            }.getOrDefault(pref.substringAfterLast('.'))
        }
    }

    private fun showPlayerPicker(
        details: MediaDetails,
        stream: StreamSource,
        season: Int,
        episode: Int,
        resumeSecs: Long
    ) {
        val probe = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("http://example.com/v.mp4"), "video/*")
        val apps = activity.packageManager.queryIntentActivities(probe, 0)
            .distinctBy { it.activityInfo.packageName }
        val labels = mutableListOf("Built-in Media3 Player")
        apps.forEach { labels.add(it.loadLabel(activity.packageManager).toString()) }

        ThemeViews.showStyledDialog(
            activity,
            AlertDialog.Builder(activity)
                .setTitle("Play with")
                .setItems(labels.toTypedArray()) { _, idx ->
                    if (idx == 0) {
                        launchMedia3(details, stream, season, episode, resumeSecs)
                    } else {
                        val pkg = apps[idx - 1].activityInfo.packageName
                        val url = if (stream.requiresHeaderRelay) {
                            relayProxy.startFor(stream.url, stream.headers)
                        } else stream.url
                        launchExternal(buildExternalIntent(url, stream, details.title, resumeSecs, pkg).setPackage(pkg))
                    }
                }
                .setNegativeButton("Cancel", null)
        )
    }

    private fun buildExternalIntent(
        url: String,
        stream: StreamSource,
        title: String,
        resumeSecs: Long,
        pkg: String
    ): Intent {
        val mime = when {
            url.contains(".m3u8", true) -> "application/x-mpegURL"
            url.contains(".mpd", true) -> "application/dash+xml"
            else -> "video/*"
        }
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(url), mime)
            putExtra("return_result", true)
            putExtra("title", title)
            if (resumeSecs > 0) {
                val ms = resumeSecs * 1000L
                if (pkg.startsWith("org.videolan")) {
                    putExtra("position", ms)
                    putExtra("from_start", false)
                } else {
                    putExtra("position", ms.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                }
            }
            val subUrl = stream.subtitles.firstOrNull()?.url.orEmpty()
            if (subUrl.isNotBlank()) {
                val subUri = resolveSubtitleUri(subUrl)
                if (subUri != null) {
                    val subs = arrayOf<android.os.Parcelable>(subUri)
                    putExtra("subs", subs)
                    putExtra("subs.enable", subs)
                    if (subUri.scheme == "content") {
                        clipData = ClipData.newRawUri("subtitle", subUri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                }
            }
        }
    }

    private fun resolveSubtitleUri(raw: String): Uri? {
        if (raw.startsWith("http", true) || raw.startsWith("content://", true)) return Uri.parse(raw)
        val f = File(raw)
        if (!f.isFile) return null
        return runCatching {
            FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", f)
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    private fun launchExternal(intent: Intent): Boolean {
        lastLaunchMs = System.currentTimeMillis()
        startKeepAlive()
        val launched = runCatching { activity.startActivityForResult(intent, REQ_PLAY); true }.getOrDefault(false)
        if (launched) return true
        val data = intent.data
        if (data != null && intent.type != "video/*") {
            intent.setDataAndType(data, "video/*")
            if (runCatching { activity.startActivityForResult(intent, REQ_PLAY); true }.getOrDefault(false)) return true
        }
        stopKeepAlive()
        relayProxy.stop()
        return false
    }

    fun onActivityResult(requestCode: Int, data: Intent?) {
        if (requestCode != REQ_PLAY) return
        stopKeepAlive()
        relayProxy.stop()
        val details = activeDetails ?: return
        activeDetails = null
        if (data == null) return

        fun num(vararg keys: String): Long {
            for (k in keys) {
                val v = data.extras?.get(k)
                if (v is Number) return v.toLong()
            }
            return -1L
        }
        val posMs = num("position", "extra_position")
        val durMs = num("duration", "extra_duration")
        val finished = data.getStringExtra("end_by") == "playback_completion" ||
            (durMs > 0 && posMs >= (durMs * 0.9).toLong())
        if (posMs < 0 && !finished) return

        scope.launch(Dispatchers.IO) {
            db.watchHistoryDao().upsert(
                WatchHistoryEntity(
                    provider = details.provider,
                    subjectId = details.subjectId,
                    title = details.title,
                    year = details.year,
                    isSeries = details.isSeries,
                    season = activeSeason,
                    episode = activeEpisode,
                    coverUrl = details.posterUrl,
                    progressSecs = posMs.coerceAtLeast(0L) / 1000L,
                    durationSecs = if (durMs > 0) durMs / 1000L else 0L,
                    completed = finished,
                    updatedAtMs = System.currentTimeMillis()
                )
            )
            onHistoryUpdated()
        }
    }

    fun onActivityResumed() {
        if (keepAliveActive && System.currentTimeMillis() - lastLaunchMs > 1500L) {
            stopKeepAlive()
            relayProxy.stop()
        }
    }

    private fun startKeepAlive() {
        keepAliveActive = true
        runCatching {
            val svc = Intent(activity, KeepAliveService::class.java)
            if (Build.VERSION.SDK_INT >= 26) activity.startForegroundService(svc) else activity.startService(svc)
        }.onFailure { keepAliveActive = false }
    }

    fun stopKeepAlive() {
        keepAliveActive = false
        runCatching { activity.stopService(Intent(activity, KeepAliveService::class.java)) }
    }

    fun shutdown() {
        stopKeepAlive()
        relayProxy.stop()
    }
}
