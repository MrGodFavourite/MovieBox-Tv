package com.moviebox.tv

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.moviebox.tv.backend.NetworkModule
import kotlinx.coroutines.delay
import org.json.JSONObject

/**
 * Built-in Media3 ExoPlayer Activity for Movies & Series.
 * Supports HLS, DASH, progressive MP4/MKV, custom HTTP headers, external subtitles,
 * audio/subtitle track selection, D-pad remote controls, and resume progress reporting.
 */
@OptIn(UnstableApi::class)
class BuiltInPlayerActivity : ComponentActivity() {

    companion object {
        const val EXTRA_URL = "url"
        const val EXTRA_TITLE = "title"
        const val EXTRA_HEADERS_JSON = "headers_json"
        const val EXTRA_SUBTITLE_URL = "subtitle_url"
        const val EXTRA_RESUME_MS = "resume_ms"
    }

    private var player: ExoPlayer? = null
    private var showHud by mutableStateOf(true)
    private var isPlaying by mutableStateOf(true)
    private var isBuffering by mutableStateOf(true)
    private var errorText by mutableStateOf<String?>(null)
    private var positionMs by mutableLongStateOf(0L)
    private var durationMs by mutableLongStateOf(0L)
    private var hudBump by mutableLongStateOf(0L)
    private var videoTitle: String = "MovieBox"
    private var playbackCompleted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val url = intent.getStringExtra(EXTRA_URL).orEmpty().trim()
        videoTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "MovieBox" }
        val headersJson = intent.getStringExtra(EXTRA_HEADERS_JSON).orEmpty()
        val subtitleUrl = intent.getStringExtra(EXTRA_SUBTITLE_URL)?.trim()?.takeIf { it.isNotEmpty() }
        val resumeMs = intent.getLongExtra(EXTRA_RESUME_MS, 0L).coerceAtLeast(0L)

        if (url.isEmpty()) {
            Toast.makeText(this, "Missing stream URL.", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val headers = LinkedHashMap<String, String>()
        if (headersJson.startsWith("{")) {
            runCatching {
                val obj = JSONObject(headersJson)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = obj.optString(k)
                    if (k.isNotBlank() && v.isNotBlank() && !k.equals("X-Subtitle-Url", true)) {
                        headers[k] = v
                    }
                }
            }
        }

        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val isLowRam = am?.isLowRamDevice == true || memInfo.totalMem < 2_200_000_000L

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                if (isLowRam) 10_000 else 15_000,
                if (isLowRam) 25_000 else 50_000,
                1_500,
                3_000
            )
            .setTargetBufferBytes(if (isLowRam) 10 * 1024 * 1024 else 32 * 1024 * 1024)
            .build()

        val okFactory = OkHttpDataSource.Factory(NetworkModule.sharedClient)
        headers["User-Agent"]?.let { okFactory.setUserAgent(it) }
        if (headers.isNotEmpty()) {
            okFactory.setDefaultRequestProperties(headers)
        }

        val exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this).setDataSourceFactory(okFactory))
            .setLoadControl(loadControl)
            .build()

        val mediaItemBuilder = MediaItem.Builder().setUri(Uri.parse(url))
        val pathLower = Uri.parse(url).path.orEmpty().lowercase()
        when {
            pathLower.endsWith(".m3u8") -> mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
            pathLower.endsWith(".mpd") -> mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_MPD)
        }

        if (subtitleUrl != null) {
            val subMime = when {
                subtitleUrl.contains(".vtt", true) -> MimeTypes.TEXT_VTT
                subtitleUrl.contains(".ass", true) || subtitleUrl.contains(".ssa", true) -> MimeTypes.TEXT_SSA
                else -> MimeTypes.APPLICATION_SUBRIP
            }
            val subConfig = MediaItem.SubtitleConfiguration.Builder(Uri.parse(subtitleUrl))
                .setMimeType(subMime)
                .setLanguage("en")
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
            mediaItemBuilder.setSubtitleConfigurations(listOf(subConfig))
        }

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                isBuffering = state == Player.STATE_BUFFERING
                if (state == Player.STATE_ENDED) {
                    playbackCompleted = true
                    finishWithProgress()
                }
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onPlayerError(error: PlaybackException) {
                isBuffering = false
                errorText = "Playback failed: ${error.errorCodeName} (${error.message ?: "unknown error"})"
                showHud = true
            }
        })

        exo.setMediaItem(mediaItemBuilder.build())
        if (resumeMs > 0L) exo.seekTo(resumeMs)
        exo.playWhenReady = true
        exo.prepare()
        player = exo

        setContent {
            BuiltInPlayerScreen(exo)
        }
    }

    @Composable
    private fun BuiltInPlayerScreen(exo: ExoPlayer) {
        LaunchedEffect(Unit) {
            while (true) {
                positionMs = exo.currentPosition.coerceAtLeast(0L)
                durationMs = exo.duration.coerceAtLeast(0L)
                delay(500L)
            }
        }
        LaunchedEffect(showHud, hudBump, isPlaying) {
            if (showHud && isPlaying && errorText == null) {
                delay(4000L)
                showHud = false
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .clickable {
                    showHud = !showHud
                    hudBump++
                }
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        useController = false
                        keepScreenOn = true
                        this.player = exo
                    }
                }
            )

            if (isBuffering && errorText == null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xCC000000))
                        .padding(horizontal = 22.dp, vertical = 12.dp)
                ) {
                    Text("Loading stream...", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                }
            }

            errorText?.let { err ->
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xE6111318))
                        .border(1.dp, Color(0xFFEF4444), RoundedCornerShape(14.dp))
                        .padding(24.dp)
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(err, color = Color(0xFFFCA5A5), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(10.dp))
                        Text("Press Back to return and try another stream or player.", color = Color(0xFFB4BCCB), fontSize = 13.sp)
                    }
                }
            }

            if (showHud) {
                Column(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .fillMaxWidth()
                        .background(Color(0xB3000000))
                        .padding(horizontal = 28.dp, vertical = 18.dp)
                ) {
                    Text(
                        text = videoTitle,
                        color = Color.White,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "Built-in Player (Media3)  •  OK: Play/Pause  •  ◀/▶: ±10s  •  ▲: Audio  •  ▼: Subtitles",
                        color = Color(0xFFB4BCCB),
                        fontSize = 12.sp
                    )
                }

                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(Color(0xCC000000))
                        .padding(horizontal = 28.dp, vertical = 18.dp)
                ) {
                    val progress = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(RoundedCornerShape(3.dp)),
                        color = Color(0xFF38BDF8),
                        trackColor = Color(0xFF334155)
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${formatTime(positionMs)} / ${formatTime(durationMs)}",
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            HudActionChip(if (isPlaying) "Pause" else "Play") { togglePlayPause() }
                            HudActionChip("-10s") { seekBy(-10_000L) }
                            HudActionChip("+10s") { seekBy(10_000L) }
                            HudActionChip("Audio") { showTrackPicker(C.TRACK_TYPE_AUDIO, "Audio Track") }
                            HudActionChip("Subtitles") { showTrackPicker(C.TRACK_TYPE_TEXT, "Subtitles") }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun HudActionChip(label: String, onClick: () -> Unit) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xFF1E293B))
                .border(1.dp, Color(0xFF475569), RoundedCornerShape(8.dp))
                .clickable(onClick = onClick)
                .padding(horizontal = 12.dp, vertical = 6.dp)
        ) {
            Text(label, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        }
    }

    private fun togglePlayPause() {
        val exo = player ?: return
        if (exo.isPlaying) exo.pause() else exo.play()
        showHud = true
        hudBump++
    }

    private fun seekBy(deltaMs: Long) {
        val exo = player ?: return
        val target = (exo.currentPosition + deltaMs).coerceAtLeast(0L)
        exo.seekTo(if (exo.duration > 0L) target.coerceAtMost(exo.duration) else target)
        showHud = true
        hudBump++
    }

    private fun showTrackPicker(trackType: Int, title: String) {
        val exo = player ?: return
        val groups = exo.currentTracks.groups.filter { it.type == trackType }
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()

        if (trackType == C.TRACK_TYPE_TEXT) {
            labels.add("Off")
            actions.add {
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
            }
        }

        for (g in groups) {
            for (i in 0 until g.length) {
                if (!g.isTrackSupported(i)) continue
                val fmt = g.getTrackFormat(i)
                val name = listOfNotNull(
                    fmt.label?.takeIf { it.isNotBlank() },
                    fmt.language?.takeIf { it.isNotBlank() && it != "und" }
                ).joinToString(" • ").ifBlank { "Track ${labels.size + 1}" }
                labels.add(name)
                val group = g
                val idx = i
                actions.add {
                    exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(trackType, false)
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, idx))
                        .build()
                }
            }
        }

        if (labels.isEmpty()) {
            Toast.makeText(this, "No $title available", Toast.LENGTH_SHORT).show()
            return
        }

        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(labels.toTypedArray()) { _, which -> actions[which]() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_SPACE,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    togglePlayPause()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    seekBy(-10_000L)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    seekBy(10_000L)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    showTrackPicker(C.TRACK_TYPE_AUDIO, "Audio Track")
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    showTrackPicker(C.TRACK_TYPE_TEXT, "Subtitles")
                    return true
                }
                KeyEvent.KEYCODE_BACK -> {
                    finishWithProgress()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun finishWithProgress() {
        val exo = player
        val pos = exo?.currentPosition?.coerceAtLeast(0L) ?: positionMs
        val dur = exo?.duration?.coerceAtLeast(0L) ?: durationMs
        val data = Intent().apply {
            putExtra("position", pos)
            putExtra("duration", dur)
            if (playbackCompleted) putExtra("end_by", "playback_completion")
        }
        setResult(Activity.RESULT_OK, data)
        finish()
    }

    override fun onStop() {
        super.onStop()
        player?.pause()
    }

    override fun onDestroy() {
        player?.release()
        player = null
        super.onDestroy()
    }
}
