package com.moviebox.tv

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.moviebox.tv.backend.NetworkModule
import kotlinx.coroutines.delay
import org.json.JSONObject

/**
 * Built-in Media3 ExoPlayer Activity for Movies & Series, fully optimized for Android TV D-pad.
 * - Hidden HUD: OK = Play/Pause, Left/Right = accelerated seek with OSD badge, Up/Down/Menu = open HUD, Back = exit.
 * - Visible HUD: Deterministic D-pad focus across Seekbar (row 0) and Action Bar (row 1: Play, -10s, +10s, Audio, Subtitles, Aspect, Speed); Back hides HUD first.
 * - Dark TV-themed Compose picker overlays for Audio, Subtitles, Aspect Ratio, and Speed (no light AlertDialogs).
 */
@OptIn(UnstableApi::class)
class BuiltInPlayerActivity : ComponentActivity() {

    companion object {
        const val EXTRA_URL = "url"
        const val EXTRA_TITLE = "title"
        const val EXTRA_HEADERS_JSON = "headers_json"
        const val EXTRA_SUBTITLE_URL = "subtitle_url"
        const val EXTRA_RESUME_MS = "resume_ms"

        private val SPEED_OPTIONS = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
        private val ASPECT_OPTIONS = listOf(
            "Fit" to AspectRatioFrameLayout.RESIZE_MODE_FIT,
            "Fill" to AspectRatioFrameLayout.RESIZE_MODE_FILL,
            "Zoom" to AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        )
        private const val ACTION_COUNT = 7
    }

    private enum class OverlayKind { NONE, AUDIO, SUBTITLES, ASPECT, SPEED }

    private data class PickerEntry(
        val label: String,
        val detail: String = "",
        val active: Boolean = false,
        val onSelect: () -> Unit
    )

    private var player: ExoPlayer? = null
    private var mediaTitle by mutableStateOf("MovieBox")
    private var isPlaying by mutableStateOf(true)
    private var isBuffering by mutableStateOf(true)
    private var positionMs by mutableLongStateOf(0L)
    private var durationMs by mutableLongStateOf(0L)
    private var bufferedMs by mutableLongStateOf(0L)
    private var showHud by mutableStateOf(true)
    private var hudInteractionSeq by mutableLongStateOf(0L)
    private var errorText by mutableStateOf<String?>(null)
    private var completed by mutableStateOf(false)

    // Deterministic D-pad focus state for HUD (row 0 = seekbar, row 1 = action buttons 0..6)
    private var hudRow by mutableIntStateOf(1)
    private var hudCol by mutableIntStateOf(0)

    // Quick seek OSD badge (shown when seeking with HUD hidden)
    private var seekBadgeText by mutableStateOf<String?>(null)
    private var seekBadgeSeq by mutableLongStateOf(0L)

    // Playback adjustments
    private var aspectIndex by mutableIntStateOf(0)
    private var playbackSpeed by mutableFloatStateOf(1.0f)

    // Dark TV-themed overlay picker state
    private var overlayKind by mutableStateOf(OverlayKind.NONE)
    private var overlayItems by mutableStateOf<List<PickerEntry>>(emptyList())
    private var overlayIndex by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val mainPrefs = getSharedPreferences("moviebox", MODE_PRIVATE)
        val spec = AppTheme.select(mainPrefs.getString("ui_theme", "OLED"))
        window.decorView.setBackgroundColor(spec.base.toArgb())

        val streamUrl = intent.getStringExtra(EXTRA_URL).orEmpty().trim()
        mediaTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "MovieBox" }
        val headersJson = intent.getStringExtra(EXTRA_HEADERS_JSON).orEmpty()
        val subtitleUrl = intent.getStringExtra(EXTRA_SUBTITLE_URL)?.trim()?.takeIf { it.isNotEmpty() }
        val resumeMs = intent.getLongExtra(EXTRA_RESUME_MS, 0L).coerceAtLeast(0L)

        if (streamUrl.isEmpty()) {
            finish()
            return
        }

        val headers = parseHeaders(headersJson)
        val exo = buildPlayer(headers)
        player = exo

        val mediaBuilder = MediaItem.Builder().setUri(Uri.parse(streamUrl))
        if (!subtitleUrl.isNullOrBlank()) {
            val subPath = subtitleUrl.substringBefore('?')
            val mime = when {
                subPath.endsWith(".vtt", true) -> MimeTypes.TEXT_VTT
                subPath.endsWith(".ass", true) || subPath.endsWith(".ssa", true) -> MimeTypes.TEXT_SSA
                else -> MimeTypes.APPLICATION_SUBRIP
            }
            val subConfig = MediaItem.SubtitleConfiguration.Builder(Uri.parse(subtitleUrl))
                .setMimeType(mime)
                .setLanguage("en")
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
            mediaBuilder.setSubtitleConfigurations(listOf(subConfig))
        }

        exo.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (!playing) revealHud()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                isBuffering = playbackState == Player.STATE_BUFFERING
                if (playbackState == Player.STATE_READY) {
                    durationMs = exo.duration.coerceAtLeast(0L)
                    errorText = null
                } else if (playbackState == Player.STATE_ENDED) {
                    completed = true
                    finishWithResult()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                isBuffering = false
                errorText = error.localizedMessage ?: "Playback failed (${error.errorCodeName})"
                revealHud()
            }
        })

        exo.setMediaItem(mediaBuilder.build())
        if (resumeMs > 0L) {
            exo.seekTo(resumeMs)
        }
        exo.prepare()
        exo.playWhenReady = true

        setContent {
            PlayerScreen(exo)
        }
    }

    private fun parseHeaders(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val map = LinkedHashMap<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k)
                if (v.isNotBlank()) map[k] = v
            }
            map
        }.getOrDefault(emptyMap())
    }

    private fun buildPlayer(headers: Map<String, String>): ExoPlayer {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val lowRam = am?.isLowRamDevice == true
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                if (lowRam) 10_000 else 20_000,
                if (lowRam) 30_000 else 60_000,
                2_000,
                4_000
            )
            .build()

        val dsFactory = OkHttpDataSource.Factory(NetworkModule.sharedClient).apply {
            if (headers.isNotEmpty()) {
                setDefaultRequestProperties(headers)
            }
        }
        val mediaSourceFactory = DefaultMediaSourceFactory(this)
            .setDataSourceFactory(dsFactory)

        return ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()
    }

    private fun revealHud(focusRow: Int = hudRow, focusCol: Int = hudCol) {
        hudRow = focusRow.coerceIn(0, 1)
        hudCol = focusCol.coerceIn(0, ACTION_COUNT - 1)
        showHud = true
        hudInteractionSeq++
    }

    private fun togglePlayPause() {
        val p = player ?: return
        if (p.isPlaying) {
            p.pause()
            revealHud(focusRow = 1, focusCol = 0)
        } else {
            p.play()
            revealHud(focusRow = 1, focusCol = 0)
        }
    }

    private fun seekBy(deltaMs: Long, showBadgeOnly: Boolean = false) {
        val p = player ?: return
        val dur = p.duration.coerceAtLeast(0L)
        val target = (p.currentPosition + deltaMs).coerceIn(0L, if (dur > 0L) dur else Long.MAX_VALUE)
        p.seekTo(target)
        positionMs = target
        if (showBadgeOnly) {
            val secs = deltaMs / 1000L
            val sign = if (secs >= 0) "+" else ""
            seekBadgeText = "${sign}${secs}s  •  ${formatTime(target)}"
            seekBadgeSeq++
        } else {
            hudInteractionSeq++
        }
    }

    private fun seekStepForRepeat(repeatCount: Int, baseMs: Long): Long = when {
        repeatCount >= 12 -> baseMs * 6L
        repeatCount >= 5 -> baseMs * 3L
        else -> baseMs
    }

    private fun openTrackOverlay(trackType: Int) {
        val p = player ?: return
        val kind = if (trackType == C.TRACK_TYPE_AUDIO) OverlayKind.AUDIO else OverlayKind.SUBTITLES
        val entries = mutableListOf<PickerEntry>()

        if (trackType == C.TRACK_TYPE_TEXT) {
            val subsDisabled = p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
            entries.add(
                PickerEntry(
                    label = "Off",
                    detail = "Disable subtitles",
                    active = subsDisabled
                ) {
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                        .build()
                    closeOverlay()
                }
            )
        }

        val groups = p.currentTracks.groups
        for (i in 0 until groups.size) {
            val g = groups[i]
            if (g.type != trackType) continue
            for (t in 0 until g.length) {
                if (!g.isTrackSupported(t)) continue
                val fmt = g.getTrackFormat(t)
                val lang = fmt.language?.uppercase() ?: "UND"
                val lbl = fmt.label?.takeIf { it.isNotBlank() } ?: lang
                val detailParts = buildList {
                    if (fmt.label != null && fmt.language != null) add(lang)
                    if (fmt.channelCount > 0) add("${fmt.channelCount}ch")
                    fmt.sampleMimeType?.substringAfter("/")?.uppercase()?.let { add(it) }
                }
                val isSelected = g.isTrackSelected(t)
                entries.add(
                    PickerEntry(
                        label = lbl,
                        detail = detailParts.joinToString(" · "),
                        active = isSelected
                    ) {
                        val builder = p.trackSelectionParameters.buildUpon()
                            .setTrackTypeDisabled(trackType, false)
                            .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, listOf(t)))
                        p.trackSelectionParameters = builder.build()
                        closeOverlay()
                    }
                )
            }
        }

        if (entries.isEmpty()) {
            entries.add(
                PickerEntry(
                    label = if (trackType == C.TRACK_TYPE_AUDIO) "Default Audio" else "No Subtitles Available",
                    active = true
                ) { closeOverlay() }
            )
        }
        overlayItems = entries
        overlayIndex = entries.indexOfFirst { it.active }.coerceAtLeast(0)
        overlayKind = kind
        showHud = true
    }

    private fun openAspectOverlay() {
        val entries = ASPECT_OPTIONS.mapIndexed { idx, (name, _) ->
            PickerEntry(
                label = name,
                detail = when (idx) {
                    0 -> "Original aspect ratio"
                    1 -> "Stretch to fill screen"
                    else -> "Crop to fill screen"
                },
                active = idx == aspectIndex
            ) {
                aspectIndex = idx
                closeOverlay()
            }
        }
        overlayItems = entries
        overlayIndex = aspectIndex.coerceIn(0, entries.lastIndex)
        overlayKind = OverlayKind.ASPECT
        showHud = true
    }

    private fun openSpeedOverlay() {
        val p = player ?: return
        val entries = SPEED_OPTIONS.map { spd ->
            PickerEntry(
                label = "${spd}x",
                detail = if (spd == 1.0f) "Normal" else "",
                active = kotlin.math.abs(playbackSpeed - spd) < 0.01f
            ) {
                playbackSpeed = spd
                p.playbackParameters = PlaybackParameters(spd)
                closeOverlay()
            }
        }
        overlayItems = entries
        overlayIndex = entries.indexOfFirst { it.active }.coerceAtLeast(0)
        overlayKind = OverlayKind.SPEED
        showHud = true
    }

    private fun closeOverlay() {
        overlayKind = OverlayKind.NONE
        overlayItems = emptyList()
        hudInteractionSeq++
    }

    private fun triggerAction(col: Int) {
        when (col) {
            0 -> togglePlayPause()
            1 -> seekBy(-10_000L)
            2 -> seekBy(10_000L)
            3 -> openTrackOverlay(C.TRACK_TYPE_AUDIO)
            4 -> openTrackOverlay(C.TRACK_TYPE_TEXT)
            5 -> openAspectOverlay()
            6 -> openSpeedOverlay()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        // Always let volume/mute/power keys pass through to Android TV system.
        if (code == KeyEvent.KEYCODE_VOLUME_UP ||
            code == KeyEvent.KEYCODE_VOLUME_DOWN ||
            code == KeyEvent.KEYCODE_VOLUME_MUTE
        ) {
            return super.dispatchKeyEvent(event)
        }

        if (event.action != KeyEvent.ACTION_DOWN) {
            // Consume key-up for handled keys so PlayerView/Compose doesn't double-fire.
            return when (code) {
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER,
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_BACK,
                KeyEvent.KEYCODE_ESCAPE,
                KeyEvent.KEYCODE_MENU,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_MEDIA_PLAY,
                KeyEvent.KEYCODE_MEDIA_PAUSE,
                KeyEvent.KEYCODE_MEDIA_REWIND,
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
                KeyEvent.KEYCODE_MEDIA_STOP,
                KeyEvent.KEYCODE_CAPTIONS -> true
                else -> super.dispatchKeyEvent(event)
            }
        }

        // 1. Overlay picker mode (Audio / Subtitles / Aspect / Speed)
        if (overlayKind != OverlayKind.NONE) {
            when (code) {
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_DPAD_LEFT -> {
                    closeOverlay()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (overlayItems.isNotEmpty()) {
                        overlayIndex = (overlayIndex - 1).coerceAtLeast(0)
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (overlayItems.isNotEmpty()) {
                        overlayIndex = (overlayIndex + 1).coerceAtMost(overlayItems.lastIndex)
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    overlayItems.getOrNull(overlayIndex)?.onSelect?.invoke()
                    return true
                }
            }
            return true
        }

        // 2. Dedicated media transport keys work regardless of HUD visibility
        when (code) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                togglePlayPause()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                player?.play()
                revealHud(focusRow = 1, focusCol = 0)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                player?.pause()
                revealHud(focusRow = 1, focusCol = 0)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_STOP -> {
                finishWithResult()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                seekBy(-seekStepForRepeat(event.repeatCount, 10_000L), showBadgeOnly = !showHud)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                seekBy(seekStepForRepeat(event.repeatCount, 10_000L), showBadgeOnly = !showHud)
                return true
            }
            KeyEvent.KEYCODE_CAPTIONS -> {
                openTrackOverlay(C.TRACK_TYPE_TEXT)
                return true
            }
            KeyEvent.KEYCODE_MENU -> {
                if (showHud) showHud = false else revealHud(focusRow = 1, focusCol = 0)
                return true
            }
        }

        // 3. Back key: dismiss HUD first; second press exits player
        if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE) {
            if (showHud && errorText == null) {
                showHud = false
            } else {
                finishWithResult()
            }
            return true
        }

        // 4. Hidden HUD mode: clean TV remote shortcuts
        if (!showHud) {
            when (code) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    togglePlayPause()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    seekBy(-seekStepForRepeat(event.repeatCount, 10_000L), showBadgeOnly = true)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    seekBy(seekStepForRepeat(event.repeatCount, 10_000L), showBadgeOnly = true)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    revealHud(focusRow = 1, focusCol = 0)
                    return true
                }
            }
            return super.dispatchKeyEvent(event)
        }

        // 5. Visible HUD mode: full D-pad navigation across Seekbar (row 0) & Action Buttons (row 1)
        hudInteractionSeq++
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (hudRow == 1) {
                    hudRow = 0
                } else {
                    showHud = false
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (hudRow == 0) {
                    hudRow = 1
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (hudRow == 0) {
                    seekBy(-seekStepForRepeat(event.repeatCount, 15_000L), showBadgeOnly = false)
                } else {
                    hudCol = (hudCol - 1).coerceAtLeast(0)
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (hudRow == 0) {
                    seekBy(seekStepForRepeat(event.repeatCount, 15_000L), showBadgeOnly = false)
                } else {
                    hudCol = (hudCol + 1).coerceAtMost(ACTION_COUNT - 1)
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (hudRow == 0) {
                    togglePlayPause()
                } else {
                    triggerAction(hudCol)
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun finishWithResult() {
        val p = player
        val pos = p?.currentPosition?.coerceAtLeast(0L) ?: positionMs
        val dur = p?.duration?.coerceAtLeast(0L) ?: durationMs
        val result = Intent().apply {
            putExtra("position", pos)
            putExtra("duration", dur)
            putExtra("end_by", if (completed) "playback_completion" else "user")
        }
        setResult(Activity.RESULT_OK, result)
        finish()
    }

    override fun onPause() {
        super.onPause()
        player?.pause()
    }

    override fun onDestroy() {
        player?.release()
        player = null
        super.onDestroy()
    }

    @Composable
    private fun PlayerScreen(exo: ExoPlayer) {
        val t = AppTheme.current
        val resizeMode = ASPECT_OPTIONS.getOrNull(aspectIndex)?.second ?: AspectRatioFrameLayout.RESIZE_MODE_FIT

        // Position polling loop
        LaunchedEffect(exo) {
            while (true) {
                positionMs = exo.currentPosition.coerceAtLeast(0L)
                val d = exo.duration
                if (d > 0L) durationMs = d
                bufferedMs = exo.bufferedPosition.coerceAtLeast(0L)
                delay(500L)
            }
        }

        // Auto-hide HUD after 5s of inactivity while playing and no overlay is open
        LaunchedEffect(showHud, hudInteractionSeq, isPlaying, overlayKind) {
            if (showHud && isPlaying && overlayKind == OverlayKind.NONE && errorText == null) {
                delay(5_000L)
                showHud = false
            }
        }

        // Auto-hide quick seek OSD badge after 1.4s
        LaunchedEffect(seekBadgeSeq) {
            if (seekBadgeText != null) {
                delay(1_400L)
                seekBadgeText = null
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .clickable {
                    if (overlayKind != OverlayKind.NONE) {
                        closeOverlay()
                    } else if (showHud) {
                        showHud = false
                    } else {
                        revealHud()
                    }
                }
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        useController = false
                        isFocusable = false
                        isFocusableInTouchMode = false
                        this.resizeMode = resizeMode
                        player = exo
                    }
                },
                update = { view ->
                    if (view.resizeMode != resizeMode) {
                        view.resizeMode = resizeMode
                    }
                }
            )

            // Buffering indicator
            if (isBuffering && errorText == null) {
                CircularProgressIndicator(
                    color = t.accent,
                    strokeWidth = 3.dp,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(46.dp)
                )
            }

            // Quick Seek OSD badge (when seeking with HUD hidden)
            AnimatedVisibility(
                visible = seekBadgeText != null && !showHud,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.align(Alignment.Center)
            ) {
                Text(
                    text = seekBadgeText.orEmpty(),
                    color = Color.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(t.panel.copy(alpha = 0.90f))
                        .border(1.5.dp, t.accent, RoundedCornerShape(14.dp))
                        .padding(horizontal = 24.dp, vertical = 12.dp)
                )
            }

            // Error banner
            errorText?.let { err ->
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .widthIn(max = 520.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(t.panel.copy(alpha = 0.92f))
                        .border(1.5.dp, t.accent, RoundedCornerShape(14.dp))
                        .padding(horizontal = 24.dp, vertical = 18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "Playback Error",
                        color = Color.White,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = err,
                        color = Color(0xFFE2E8F0),
                        fontSize = 14.sp
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = "Press BACK to return",
                        color = t.accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            // D-pad HUD overlay
            AnimatedVisibility(
                visible = showHud,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.fillMaxSize()
            ) {
                Box(Modifier.fillMaxSize()) {
                    // Top bar with title & playback badges
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .fillMaxWidth()
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color(0xCC000000), Color.Transparent)
                                )
                            )
                            .padding(horizontal = 32.dp, vertical = 22.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = mediaTitle,
                            color = Color.White,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(16.dp))
                        val aspectLabel = ASPECT_OPTIONS.getOrNull(aspectIndex)?.first ?: "Fit"
                        Text(
                            text = "$aspectLabel  •  ${playbackSpeed}x",
                            color = Color(0xFFCBD5E1),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(t.card.copy(alpha = 0.80f))
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }

                    // Bottom HUD: Seekbar (row 0) + Focusable Action Bar (row 1)
                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color.Transparent, t.base.copy(alpha = 0.92f))
                                )
                            )
                            .padding(horizontal = 32.dp, vertical = 22.dp)
                    ) {
                        val progress = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
                        val buffered = if (durationMs > 0L) (bufferedMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
                        val seekFocused = hudRow == 0 && overlayKind == OverlayKind.NONE

                        // Custom TV Seekbar with clear D-pad focus highlight
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (seekFocused) Color(0x33FFFFFF) else Color.Transparent)
                                .border(
                                    width = if (seekFocused) 2.dp else 0.dp,
                                    color = if (seekFocused) t.accent else Color.Transparent,
                                    shape = RoundedCornerShape(10.dp)
                                )
                                .padding(horizontal = 10.dp, vertical = 10.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(if (seekFocused) 8.dp else 5.dp)
                                    .clip(CircleShape)
                                    .background(Color(0x4DFFFFFF))
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(buffered)
                                        .height(if (seekFocused) 8.dp else 5.dp)
                                        .background(Color(0x73FFFFFF))
                                )
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(progress)
                                        .height(if (seekFocused) 8.dp else 5.dp)
                                        .background(t.accent)
                                )
                            }
                        }

                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "${formatTime(positionMs)} / ${formatTime(durationMs)}",
                                color = Color.White,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = if (seekFocused) "◀ ▶ Scrub ±15s (Hold for faster)   •   ▼ Controls"
                                else "▲ Seekbar   •   ◀ ▶ Select   •   BACK Hide",
                                color = Color(0xFF94A3B8),
                                fontSize = 12.sp
                            )
                        }

                        Spacer(Modifier.height(14.dp))

                        val aspectLabel = ASPECT_OPTIONS.getOrNull(aspectIndex)?.first ?: "Fit"
                        val buttons = listOf(
                            if (isPlaying) "Pause" else "Play",
                            "-10s",
                            "+10s",
                            "Audio",
                            "Subtitles",
                            "Aspect: $aspectLabel",
                            "Speed: ${playbackSpeed}x"
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            buttons.forEachIndexed { idx, label ->
                                val focused = hudRow == 1 && hudCol == idx && overlayKind == OverlayKind.NONE
                                HudActionChip(
                                    label = label,
                                    focused = focused,
                                    accent = t.accent,
                                    onAccent = t.onAccent,
                                    onClick = {
                                        hudRow = 1
                                        hudCol = idx
                                        triggerAction(idx)
                                    }
                                )
                            }
                        }
                    }
                }
            }

            // Dark TV-themed Track / Aspect / Speed Picker Overlay
            if (overlayKind != OverlayKind.NONE) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xA8000000)),
                    contentAlignment = Alignment.CenterEnd
                ) {
                    val listState = rememberLazyListState()
                    LaunchedEffect(overlayIndex, overlayItems.size) {
                        if (overlayItems.isNotEmpty()) {
                            listState.animateScrollToItem((overlayIndex - 2).coerceAtLeast(0))
                        }
                    }
                    Column(
                        modifier = Modifier
                            .padding(end = 36.dp)
                            .width(360.dp)
                            .heightIn(max = 460.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(t.panel)
                            .border(1.5.dp, t.border, RoundedCornerShape(16.dp))
                            .padding(18.dp)
                    ) {
                        val headerTitle = when (overlayKind) {
                            OverlayKind.AUDIO -> "Audio Track"
                            OverlayKind.SUBTITLES -> "Subtitles"
                            OverlayKind.ASPECT -> "Aspect Ratio"
                            OverlayKind.SPEED -> "Playback Speed"
                            OverlayKind.NONE -> ""
                        }
                        Text(
                            text = headerTitle,
                            color = t.text,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "▲ ▼ Choose   •   OK Apply   •   BACK Close",
                            color = t.textDim,
                            fontSize = 11.sp
                        )
                        Spacer(Modifier.height(12.dp))
                        LazyColumn(
                            state = listState,
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            itemsIndexed(overlayItems) { idx, entry ->
                                val focused = idx == overlayIndex
                                val shape = RoundedCornerShape(10.dp)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(shape)
                                        .background(
                                            when {
                                                focused -> t.cardFocus
                                                entry.active -> t.accentSoft
                                                else -> t.card
                                            }
                                        )
                                        .border(
                                            width = if (focused) 2.dp else 1.dp,
                                            color = if (focused) t.accent else t.border,
                                            shape = shape
                                        )
                                        .clickable { entry.onSelect() }
                                        .padding(horizontal = 14.dp, vertical = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = entry.label,
                                            color = if (focused) t.text else t.textDim,
                                            fontSize = 14.sp,
                                            fontWeight = if (focused || entry.active) FontWeight.Bold else FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (entry.detail.isNotBlank()) {
                                            Text(
                                                text = entry.detail,
                                                color = t.textDim,
                                                fontSize = 11.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                    if (entry.active) {
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            text = "ACTIVE",
                                            color = t.accent,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun HudActionChip(
        label: String,
        focused: Boolean,
        accent: Color,
        onAccent: Color,
        onClick: () -> Unit
    ) {
        val shape = RoundedCornerShape(10.dp)
        Text(
            text = label,
            color = if (focused) onAccent else Color.White,
            fontSize = 13.sp,
            fontWeight = if (focused) FontWeight.Bold else FontWeight.SemiBold,
            maxLines = 1,
            modifier = Modifier
                .clip(shape)
                .background(if (focused) accent else AppTheme.current.card.copy(alpha = 0.85f))
                .border(if (focused) 2.dp else 1.dp, if (focused) Color.White else Color(0x55FFFFFF), shape)
                .clickable(onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 9.dp)
        )
    }

    private fun formatTime(ms: Long): String {
        val totalSecs = (ms / 1000L).coerceAtLeast(0L)
        val hours = totalSecs / 3600L
        val mins = (totalSecs % 3600L) / 60L
        val secs = totalSecs % 60L
        return if (hours > 0L) "%d:%02d:%02d".format(hours, mins, secs)
        else "%02d:%02d".format(mins, secs)
    }
}
