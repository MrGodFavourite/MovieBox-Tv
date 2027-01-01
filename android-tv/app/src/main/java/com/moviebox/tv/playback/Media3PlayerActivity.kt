package com.moviebox.tv.playback

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.moviebox.tv.R
import com.moviebox.tv.core.network.NetworkModule
import com.moviebox.tv.core.storage.AppDatabase
import com.moviebox.tv.core.storage.WatchHistoryEntity
import com.moviebox.tv.core.theme.AppTheme
import com.moviebox.tv.core.theme.ThemeViews
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Unified Jetpack Media3 ExoPlayer Activity for both VOD and Live TV playback.
 * - Uses single shared OkHttpClient via OkHttpDataSource (custom headers, cookies, DASH/HLS)
 * - Supports ClearKey DRM for Live TV
 * - Caps buffer at 10 MB on low-RAM (< 2.2 GB) Android TV boxes
 * - Uses modern Display API on API 30+ (fixes deprecated defaultDisplay)
 * - Centralizes switchToChannel() resetting attemptCount = 1 cleanly
 */
class Media3PlayerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URL = "extra_url"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_HEADERS_JSON = "extra_headers_json"
        const val EXTRA_SUBTITLE_URL = "extra_subtitle_url"
        const val EXTRA_DRM_KEY_ID = "extra_drm_key_id"
        const val EXTRA_DRM_KEY = "extra_drm_key"
        const val EXTRA_IS_LIVE = "extra_is_live"
        const val EXTRA_RESUME_SECS = "extra_resume_secs"
        const val EXTRA_PROVIDER = "extra_provider"
        const val EXTRA_SUBJECT_ID = "extra_subject_id"
        const val EXTRA_YEAR = "extra_year"
        const val EXTRA_IS_SERIES = "extra_is_series"
        const val EXTRA_SEASON = "extra_season"
        const val EXTRA_EPISODE = "extra_episode"
        const val EXTRA_COVER_URL = "extra_cover_url"
    }

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var loadingSpinner: ProgressBar
    private lateinit var errorOverlay: View
    private lateinit var errorText: TextView
    private lateinit var titleOverlay: TextView

    private var attemptCount = 1
    private var currentUrl = ""
    private var currentTitle = ""
    private var currentHeaders: Map<String, String> = emptyMap()
    private var currentSubtitleUrl = ""
    private var currentDrmKeyId = ""
    private var currentDrmKey = ""
    private var isLive = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_media3_player)
        ThemeViews.applyToActivity(this, AppTheme.current)

        playerView = findViewById(R.id.player_view)
        loadingSpinner = findViewById(R.id.player_loading)
        errorOverlay = findViewById(R.id.player_error_overlay)
        errorText = findViewById(R.id.player_error_text)
        titleOverlay = findViewById(R.id.player_title_overlay)

        findViewById<View>(R.id.btn_player_retry).setOnClickListener {
            attemptCount = 1
            errorOverlay.visibility = View.GONE
            playCurrent()
        }
        findViewById<View>(R.id.btn_player_close).setOnClickListener { finish() }

        currentUrl = intent.getStringExtra(EXTRA_URL).orEmpty()
        currentTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "MovieBox" }
        currentSubtitleUrl = intent.getStringExtra(EXTRA_SUBTITLE_URL).orEmpty()
        currentDrmKeyId = intent.getStringExtra(EXTRA_DRM_KEY_ID).orEmpty()
        currentDrmKey = intent.getStringExtra(EXTRA_DRM_KEY).orEmpty()
        isLive = intent.getBooleanExtra(EXTRA_IS_LIVE, false)
        currentHeaders = parseHeaders(intent.getStringExtra(EXTRA_HEADERS_JSON))

        titleOverlay.text = currentTitle
        if (currentUrl.isBlank()) {
            Toast.makeText(this, "No stream URL provided", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        switchToStream(currentUrl, currentTitle, currentHeaders, currentDrmKeyId, currentDrmKey)
    }

    /** Centralized stream/channel switch always resetting attemptCount = 1 cleanly. */
    fun switchToStream(
        url: String,
        title: String,
        headers: Map<String, String>,
        drmKeyId: String = "",
        drmKey: String = ""
    ) {
        attemptCount = 1
        currentUrl = url
        currentTitle = title
        currentHeaders = headers
        currentDrmKeyId = drmKeyId
        currentDrmKey = drmKey
        titleOverlay.text = title
        errorOverlay.visibility = View.GONE
        playCurrent()
    }

    private fun isLowRamDevice(): Boolean {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return am.isLowRamDevice || mi.totalMem < (2.2 * 1024 * 1024 * 1024).toLong()
    }

    private fun buildLoadControl(): DefaultLoadControl {
        val builder = DefaultLoadControl.Builder()
        if (isLowRamDevice()) {
            // Strict 10 MB buffer cap for 1-2 GB RAM Android TV boxes
            builder
                .setTargetBufferBytes(10 * 1024 * 1024)
                .setBufferDurationsMs(10_000, 25_000, 1_500, 3_000)
                .setPrioritizeTimeOverSizeThresholds(false)
        } else {
            builder.setBufferDurationsMs(15_000, 50_000, 2_000, 4_000)
        }
        return builder.build()
    }

    private fun playCurrent() {
        releasePlayer()
        loadingSpinner.visibility = View.VISIBLE

        val dataSourceFactory = OkHttpDataSource.Factory(NetworkModule.sharedClient).apply {
            if (currentHeaders.isNotEmpty()) {
                setDefaultRequestProperties(currentHeaders)
            }
        }

        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
        if (currentDrmKeyId.isNotBlank() && currentDrmKey.isNotBlank()) {
            val clearKeyJson = buildClearKeyJson(currentDrmKeyId, currentDrmKey)
            val drmSessionManager = DefaultDrmSessionManager.Builder()
                .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                .build(LocalMediaDrmCallback(clearKeyJson.toByteArray(Charsets.UTF_8)))
            mediaSourceFactory.setDrmSessionManagerProvider { drmSessionManager }
        }

        val exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(buildLoadControl())
            .build()

        val mediaItemBuilder = MediaItem.Builder().setUri(Uri.parse(currentUrl))
        val lower = currentUrl.lowercase()
        when {
            lower.contains(".m3u8") -> mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
            lower.contains(".mpd") -> mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_MPD)
        }
        if (currentSubtitleUrl.startsWith("http", ignoreCase = true)) {
            val subMime = if (currentSubtitleUrl.endsWith(".vtt", true)) {
                MimeTypes.TEXT_VTT
            } else {
                MimeTypes.APPLICATION_SUBRIP
            }
            val subConfig = MediaItem.SubtitleConfiguration.Builder(Uri.parse(currentSubtitleUrl))
                .setMimeType(subMime)
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
            mediaItemBuilder.setSubtitleConfigurations(listOf(subConfig))
        }

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                loadingSpinner.visibility =
                    if (playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
            }

            override fun onPlayerError(error: PlaybackException) {
                loadingSpinner.visibility = View.GONE
                if (attemptCount < 2) {
                    attemptCount++
                    exo.prepare()
                    exo.play()
                } else {
                    errorText.text = "Playback failed: ${error.errorCodeName}"
                    errorOverlay.visibility = View.VISIBLE
                    findViewById<View>(R.id.btn_player_retry).requestFocus()
                }
            }
        })

        player = exo
        playerView.player = exo
        exo.setMediaItem(mediaItemBuilder.build())
        val resumeSecs = intent.getLongExtra(EXTRA_RESUME_SECS, 0L)
        if (!isLive && resumeSecs > 5L) {
            exo.seekTo(resumeSecs * 1000L)
        }
        exo.prepare()
        exo.playWhenReady = true
    }

    private fun buildClearKeyJson(keyIdHex: String, keyHex: String): String {
        fun hexToB64Url(hex: String): String {
            val clean = hex.replace("-", "").trim()
            val bytes = ByteArray(clean.length / 2) { i ->
                clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        }
        val keyObj = JSONObject().apply {
            put("kty", "oct")
            put("kid", hexToB64Url(keyIdHex))
            put("k", hexToB64Url(keyHex))
        }
        return JSONObject().apply {
            put("keys", JSONArray().put(keyObj))
            put("type", "temporary")
        }.toString()
    }

    private fun parseHeaders(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            buildMap {
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    put(k, obj.optString(k))
                }
            }
        }.getOrDefault(emptyMap())
    }

    private fun saveWatchProgress() {
        if (isLive) return
        val exo = player ?: return
        val provider = intent.getStringExtra(EXTRA_PROVIDER).orEmpty()
        val subjectId = intent.getStringExtra(EXTRA_SUBJECT_ID).orEmpty()
        if (provider.isBlank() || subjectId.isBlank()) return
        val posSecs = (exo.currentPosition / 1000L).coerceAtLeast(0L)
        val durSecs = (exo.duration / 1000L).coerceAtLeast(0L)
        val completed = durSecs > 0 && posSecs >= (durSecs * 0.9).toLong()
        val entity = WatchHistoryEntity(
            provider = provider,
            subjectId = subjectId,
            title = currentTitle,
            year = intent.getStringExtra(EXTRA_YEAR).orEmpty(),
            isSeries = intent.getBooleanExtra(EXTRA_IS_SERIES, false),
            season = intent.getIntExtra(EXTRA_SEASON, 0),
            episode = intent.getIntExtra(EXTRA_EPISODE, 0),
            coverUrl = intent.getStringExtra(EXTRA_COVER_URL).orEmpty(),
            progressSecs = posSecs,
            durationSecs = durSecs,
            completed = completed,
            updatedAtMs = System.currentTimeMillis()
        )
        lifecycleScope.launch(Dispatchers.IO) {
            AppDatabase.getInstance(applicationContext).watchHistoryDao().upsert(entity)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (errorOverlay.visibility != View.VISIBLE && !playerView.isControllerFullyVisible) {
                        player?.let { if (it.isPlaying) it.pause() else it.play() }
                        playerView.showController()
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (!isLive && !playerView.isControllerFullyVisible) {
                        player?.let { it.seekTo((it.currentPosition + 10_000L).coerceAtMost(it.duration.coerceAtLeast(0L))) }
                        playerView.showController()
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (!isLive && !playerView.isControllerFullyVisible) {
                        player?.let { it.seekTo((it.currentPosition - 10_000L).coerceAtLeast(0L)) }
                        playerView.showController()
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    @Suppress("DEPRECATION")
    fun currentDisplayRefreshRate(): Float {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.refreshRate ?: 60f
        } else {
            windowManager.defaultDisplay?.refreshRate ?: 60f
        }
    }

    private fun releasePlayer() {
        playerView.player = null
        player?.release()
        player = null
    }

    override fun onPause() {
        saveWatchProgress()
        player?.pause()
        super.onPause()
    }

    override fun onDestroy() {
        saveWatchProgress()
        releasePlayer()
        super.onDestroy()
    }
}
