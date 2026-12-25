package com.moviebox.tv.livetv

import android.app.Activity
import android.app.ActivityManager
import android.app.PictureInPictureParams
import android.content.Context
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Build
import android.util.Rational
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import com.moviebox.tv.AppIcons
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Switches the TV to a refresh rate that is a multiple of the video frame rate. */
private fun matchRefreshRate(activity: Activity, fps: Float) {
    if (Build.VERSION.SDK_INT < 23 || fps <= 0f) return
    val window = activity.window
    @Suppress("DEPRECATION")
    val display = window.windowManager.defaultDisplay
    val current = display.mode
    fun fits(rate: Float) = (1..3).any { kotlin.math.abs(rate - fps * it) < 0.06f }
    if (fits(current.refreshRate)) return
    val best = display.supportedModes
        .filter {
            it.physicalWidth == current.physicalWidth &&
                it.physicalHeight == current.physicalHeight && fits(it.refreshRate)
        }
        .maxByOrNull { it.refreshRate } ?: return
    window.attributes = window.attributes.apply { preferredDisplayModeId = best.modeId }
}

/** Adds a clear TV D-pad focus ring and subtle highlight tint to player controls. */
private fun Modifier.tvFocusRing(
    shape: Shape,
    focusColor: Color = CinematicRed
): Modifier = composed {
    var focused by remember { mutableStateOf(false) }
    this
        .onFocusChanged { focused = it.isFocused }
        .border(
            width = if (focused) 2.5.dp else 0.dp,
            color = if (focused) focusColor else Color.Transparent,
            shape = shape
        )
}

data class LiveAudioTrackItem(
    val language: String,
    val displayName: String,
    val isSelected: Boolean,
    val trackGroup: TrackGroup? = null,
    val trackIndex: Int = 0
)

/**
 * Full-screen Live TV Player optimized for both Android TV D-pad and touch:
 * - Up/Down switches channel directly when controls are hidden; OK/Center opens controls
 * - Layered Back navigation: audio dialog -> channel drawer -> controls -> exit player
 * - Channel drawer scrolls to and focuses the active channel
 * - Error overlay focuses Retry automatically
 * - Touch-only buttons (PiP, Lock, Rotate) hidden on Android TV
 */
@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalComposeUiApi::class)
@Composable
fun UnifiedLiveTvPlayerDialog(
    channel: UnifiedChannel,
    channels: List<UnifiedChannel> = emptyList(),
    onSelectChannel: (UnifiedChannel) -> Unit = {},
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val activity = remember { context as? Activity }
    val isTv = remember(context) {
        context.packageManager.hasSystemFeature("android.software.leanback") ||
            context.packageManager.hasSystemFeature("amazon.hardware.fire_tv")
    }
    val dialogView = LocalView.current
    val playerCoroutineScope = rememberCoroutineScope()

    var attemptCount by remember { mutableStateOf(1) }
    var retryJob by remember { mutableStateOf<Job?>(null) }
    val lifecycleOwner = LocalLifecycleOwner.current

    val rootFocus = remember { FocusRequester() }
    val playFocus = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }
    val drawerCurrentFocus = remember { FocusRequester() }
    val drawerListState = rememberLazyListState()

    var keyPresses by remember { mutableStateOf(0) }
    var swallowKeyUp by remember { mutableStateOf(0) }
    var streamResolutionKey by remember { mutableStateOf(0L) }

    LaunchedEffect(channel) {
        retryJob?.cancel()
        attemptCount = 1
    }

    var isResolving by remember { mutableStateOf(true) }
    var resolveError by remember { mutableStateOf<String?>(null) }
    var areControlsVisible by remember { mutableStateOf(true) }
    var isMuted by remember { mutableStateOf(false) }
    var isPlayingStream by remember { mutableStateOf(true) }
    var showChannelDrawer by remember { mutableStateOf(false) }
    var isFullscreen by remember { mutableStateOf(true) }
    var isLocked by remember { mutableStateOf(false) }
    var resizeMode by remember { mutableStateOf(AspectRatioFrameLayout.RESIZE_MODE_FIT) }

    var videoResolution by remember { mutableStateOf<String?>(null) }
    var availableAudioTracks by remember { mutableStateOf<List<LiveAudioTrackItem>>(emptyList()) }
    var showAudioDialog by remember { mutableStateOf(false) }

    val currentIndex = remember(channel, channels) {
        val exact = channels.indexOfFirst { it == channel }
        if (exact != -1) exact else channels.indexOfFirst { it.id == channel.id && it.name == channel.name }
    }
    val prevChannel = remember(currentIndex, channels) {
        if (channels.isNotEmpty() && currentIndex != -1) {
            val pIdx = if (currentIndex > 0) currentIndex - 1 else channels.size - 1
            channels[pIdx]
        } else {
            null
        }
    }
    val nextChannel = remember(currentIndex, channels) {
        if (channels.isNotEmpty() && currentIndex != -1) {
            val nIdx = if (currentIndex < channels.size - 1) currentIndex + 1 else 0
            channels[nIdx]
        } else {
            null
        }
    }

    var doubleTapActionText by remember { mutableStateOf<String?>(null) }
    var doubleTapActionSide by remember { mutableStateOf<String?>(null) }
    var gestureAnimTrigger by remember { mutableStateOf(0L) }

    fun switchToChannel(target: UnifiedChannel, side: String, prefix: String) {
        attemptCount = 1
        onSelectChannel(target)
        doubleTapActionSide = side
        doubleTapActionText = "$prefix ${target.name}"
        gestureAnimTrigger = System.currentTimeMillis()
    }

    val exoPlayer = remember {
        val memory = ActivityManager.MemoryInfo()
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        activityManager.getMemoryInfo(memory)
        val lowRam = activityManager.isLowRamDevice || memory.totalMem < 2_200_000_000L
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                if (lowRam) 15000 else 30000,
                if (lowRam) 30000 else 60000,
                2500,
                4000
            )
            // Low-RAM boxes keep a strict 10 MB byte cap so high-bitrate streams stay bounded.
            .apply { if (lowRam) setTargetBufferBytes(10 * 1024 * 1024) }
            .setPrioritizeTimeOverSizeThresholds(!lowRam)
            .build()
        ExoPlayer.Builder(context)
            .setLoadControl(loadControl)
            .build().apply {
                playWhenReady = true
            }
    }

    DisposableEffect(dialogView) {
        val window = activity?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    fun updateSystemBars(immersive: Boolean) {
        activity?.window?.let { window ->
            WindowCompat.setDecorFitsSystemWindows(window, !immersive)
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            if (immersive) {
                controller.hide(WindowInsetsCompat.Type.systemBars())
                controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            } else {
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    LaunchedEffect(isFullscreen) {
        if (isFullscreen) {
            if (!isTv) activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            updateSystemBars(true)
        } else {
            if (!isTv) activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            updateSystemBars(false)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            retryJob?.cancel()
            retryJob = null
            if (!isTv) activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            updateSystemBars(false)
            exoPlayer.stop()
            exoPlayer.release()
            activity?.window?.let { w ->
                if (Build.VERSION.SDK_INT >= 23) {
                    w.attributes = w.attributes.apply { preferredDisplayModeId = 0 }
                }
            }
        }
    }

    DisposableEffect(lifecycleOwner, exoPlayer) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                exoPlayer.pause()
            } else if (event == Lifecycle.Event.ON_START && isPlayingStream) {
                exoPlayer.seekToDefaultPosition()
                exoPlayer.play()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Coordinated D-pad focus management: Error Retry -> Channel Drawer -> Play button -> Root
    LaunchedEffect(areControlsVisible, showChannelDrawer, isLocked, resolveError, currentIndex) {
        if (resolveError != null) {
            delay(80)
            runCatching { retryFocus.requestFocus() }
            return@LaunchedEffect
        }
        if (showChannelDrawer && !isLocked && channels.isNotEmpty()) {
            val targetIdx = currentIndex.coerceAtLeast(0)
            drawerListState.scrollToItem((targetIdx - 1).coerceAtLeast(0))
            delay(100)
            runCatching { drawerCurrentFocus.requestFocus() }
            return@LaunchedEffect
        }
        delay(100)
        runCatching {
            if (areControlsVisible && !isLocked) playFocus.requestFocus() else rootFocus.requestFocus()
        }
    }

    LaunchedEffect(gestureAnimTrigger) {
        if (gestureAnimTrigger > 0L) {
            delay(850)
            doubleTapActionSide = null
            doubleTapActionText = null
        }
    }

    // Auto-hide controls after 4.5s
    LaunchedEffect(areControlsVisible, isPlayingStream, showChannelDrawer, showAudioDialog, isLocked, keyPresses) {
        if (areControlsVisible && isPlayingStream && !showChannelDrawer && !showAudioDialog && !isLocked) {
            delay(4500)
            areControlsVisible = false
        }
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    isResolving = false
                    isPlayingStream = true
                    attemptCount = 1
                    resolveError = null
                } else if (state == Player.STATE_BUFFERING) {
                    isResolving = true
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (attemptCount < 3) {
                    attemptCount++
                    isResolving = true
                    retryJob?.cancel()
                    retryJob = playerCoroutineScope.launch {
                        delay(3500)
                        streamResolutionKey = System.currentTimeMillis()
                    }
                } else {
                    resolveError =
                        "Unable to connect to live stream (${error.message ?: "Network error"}). Please check connection or try again."
                    isResolving = false
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (isTv) activity?.let { matchRefreshRate(it, exoPlayer.videoFormat?.frameRate ?: 0f) }
                if (videoSize.height > 0) {
                    videoResolution = when {
                        videoSize.height >= 1080 -> "1080p FHD"
                        videoSize.height >= 720 -> "720p HD"
                        videoSize.height >= 480 -> "480p"
                        else -> "${videoSize.height}p"
                    }
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                val audioList = mutableListOf<LiveAudioTrackItem>()
                for (group in tracks.groups) {
                    if (group.type == C.TRACK_TYPE_AUDIO) {
                        val trackGroup = group.mediaTrackGroup
                        for (i in 0 until trackGroup.length) {
                            val format = trackGroup.getFormat(i)
                            val lang = (format.language ?: "und").lowercase()
                            val label = format.label?.takeIf { it.isNotBlank() } ?: when (lang) {
                                "hi", "hin" -> "Hindi"
                                "en", "eng" -> "English"
                                "ta", "tam" -> "Tamil"
                                "te", "tel" -> "Telugu"
                                "bn", "ben" -> "Bengali"
                                "mr", "mar" -> "Marathi"
                                "pa", "pan" -> "Punjabi"
                                "gu", "guj" -> "Gujarati"
                                "kn", "kan" -> "Kannada"
                                "ml", "mal" -> "Malayalam"
                                else -> if (lang != "und") lang.uppercase() else "Audio Track ${audioList.size + 1}"
                            }
                            audioList.add(
                                LiveAudioTrackItem(
                                    language = lang,
                                    displayName = label,
                                    isSelected = group.isTrackSelected(i),
                                    trackGroup = trackGroup,
                                    trackIndex = i
                                )
                            )
                        }
                    }
                }
                availableAudioTracks = audioList
            }
        }

        exoPlayer.addListener(listener)
        onDispose { exoPlayer.removeListener(listener) }
    }

    fun reloadCurrentStream() {
        attemptCount = 1
        streamResolutionKey = System.currentTimeMillis()
    }

    LaunchedEffect(channel, streamResolutionKey) {
        isResolving = true
        resolveError = null
        videoResolution = null
        availableAudioTracks = emptyList()
        exoPlayer.stop()
        exoPlayer.clearMediaItems()

        var resolvedData: Pair<String, Map<String, String>>? = null
        var lastException: Exception? = null

        try {
            resolvedData = withContext(Dispatchers.IO) {
                if (channel.isJioTv) {
                    var url: String? = null
                    val keysMap = mutableMapOf<String, String>()
                    var primaryApiSucceeded = false
                    var primaryApiError: Exception? = null

                    if (attemptCount > 1) {
                        invalidateDynamicJioCookie()
                    }
                    // Attempt 1 uses the primary worker stream; attempt 2 falls through to Manish Worker;
                    // attempt 3 falls through to zio.m3u so dead/expired primary URLs actually recover.
                    if (attemptCount == 1 && channel.isDirectWorker && channel.streamUrl.isNotBlank()) {
                        url = channel.streamUrl

                        val dKeyId = channel.directKeyId
                        val dKey = channel.directKey
                        if (!dKeyId.isNullOrBlank() && dKeyId.contains(":")) {
                            dKeyId.split(",").forEach { pair ->
                                val parts = pair.split(":")
                                if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                                    keysMap[parts[0].trim()] = parts[1].trim()
                                }
                            }
                        } else if (!dKeyId.isNullOrBlank() && !dKey.isNullOrBlank()) {
                            keysMap[dKeyId] = dKey
                        }

                        if (keysMap.isEmpty()) {
                            val match = fallbackKeysCache?.find { it.id == channel.id }
                            if (match != null) {
                                if (!match.keyId.isNullOrBlank() && !match.key.isNullOrBlank()) {
                                    keysMap[match.keyId] = match.key
                                }
                                match.keys?.forEach { pair ->
                                    if (!pair.keyId.isNullOrBlank() && !pair.key.isNullOrBlank()) {
                                        keysMap[pair.keyId] = pair.key
                                    }
                                }
                            }
                        }

                        var token = if (url.contains("__hdnea__=")) {
                            url.substringAfter("__hdnea__=").substringBefore("&")
                        } else if (!channel.directCookie.isNullOrBlank() && !channel.directCookie.contains("error code")) {
                            if (channel.directCookie.contains("__hdnea__=")) {
                                channel.directCookie.substringAfter("__hdnea__=").substringBefore(";").trim()
                            } else {
                                channel.directCookie.substringBefore(";").trim()
                            }
                        } else ""

                        if (token.isBlank() && (url.contains("jio.com") || url.contains("bpk-tv"))) {
                            val liveDynToken = getActiveDynamicJioCookie()
                            if (!liveDynToken.isNullOrBlank()) {
                                token = liveDynToken
                            } else {
                                val (zioById, _) = fetchZioChannels()
                                val liveZioToken = zioById.values.firstNotNullOfOrNull { it.token?.takeIf { t -> t.isNotBlank() } }
                                if (!liveZioToken.isNullOrBlank()) {
                                    token = liveZioToken
                                }
                            }
                        }

                        if (token.isNotBlank() && !url.contains("__hdnea__")) {
                            val sep = if (url.contains("?")) "&" else "?"
                            url = "$url${sep}__hdnea__=$token"
                        }

                        primaryApiSucceeded = true
                    }

                    if (attemptCount <= 2 && (!primaryApiSucceeded || url == null)) {
                        try {
                            val (_, mById, mByName) = fetchManishWorkerChannels()
                            val normName = channel.name.lowercase().replace(NON_ALNUM_REGEX, "")
                            val matchedManish = mById[channel.id] ?: mByName[normName]

                            if (matchedManish != null && !matchedManish.url.isNullOrBlank()) {
                                var mUrl = matchedManish.url.trim()
                                val mKeyId = matchedManish.keyId?.trim()
                                val mKey = matchedManish.key?.trim()

                                if (!mKeyId.isNullOrBlank() && mKeyId.contains(":")) {
                                    mKeyId.split(",").forEach { pair ->
                                        val parts = pair.split(":")
                                        if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                                            keysMap[parts[0].trim()] = parts[1].trim()
                                        }
                                    }
                                } else if (!mKeyId.isNullOrBlank() && !mKey.isNullOrBlank()) {
                                    keysMap[mKeyId] = mKey
                                }

                                var token = if (mUrl.contains("__hdnea__=")) {
                                    mUrl.substringAfter("__hdnea__=").substringBefore("&")
                                } else if (!matchedManish.cookie.isNullOrBlank() && !matchedManish.cookie.contains("error code")) {
                                    if (matchedManish.cookie.contains("__hdnea__=")) {
                                        matchedManish.cookie.substringAfter("__hdnea__=").substringBefore(";").trim()
                                    } else {
                                        matchedManish.cookie.substringBefore(";").trim()
                                    }
                                } else ""

                                if (token.isBlank() && (mUrl.contains("jio.com") || mUrl.contains("bpk-tv"))) {
                                    val liveDynToken = getActiveDynamicJioCookie()
                                    if (!liveDynToken.isNullOrBlank()) {
                                        token = liveDynToken
                                    } else {
                                        val (zioById, _) = fetchZioChannels()
                                        val liveZioToken = zioById.values.firstNotNullOfOrNull { it.token?.takeIf { t -> t.isNotBlank() } }
                                        if (!liveZioToken.isNullOrBlank()) {
                                            token = liveZioToken
                                        }
                                    }
                                }

                                if (token.isNotBlank() && !mUrl.contains("__hdnea__")) {
                                    val sep = if (mUrl.contains("?")) "&" else "?"
                                    mUrl = "$mUrl${sep}__hdnea__=$token"
                                }

                                url = mUrl
                                primaryApiSucceeded = true
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        }
                    }

                    if (!primaryApiSucceeded || url == null) {
                        val (zioById, zioByName) = fetchZioChannels()
                        val normName = channel.name.lowercase().replace(NON_ALNUM_REGEX, "")
                        val matchedZio = zioById[channel.id] ?: zioByName[normName]

                        if (matchedZio != null && matchedZio.url.isNotBlank()) {
                            var zioUrl = matchedZio.url
                            val token = matchedZio.token ?: ""
                            if (token.isNotBlank() && !zioUrl.contains("__hdnea__")) {
                                val sep = if (zioUrl.contains("?")) "&" else "?"
                                zioUrl = "$zioUrl${sep}__hdnea__=$token"
                            }
                            url = zioUrl
                            keysMap.clear()
                            keysMap.putAll(matchedZio.keysMap)
                        } else if (channel.isDirectWorker && channel.streamUrl.isNotBlank()) {
                            val baseNoToken = channel.streamUrl
                                .replace(Regex("([?&])__hdnea__=[^&]*"), "$1")
                                .replace("?&", "?")
                                .trimEnd('?', '&')
                            val freshCookie = getActiveDynamicJioCookie()
                            url = if (!freshCookie.isNullOrBlank()) {
                                val sep = if (baseNoToken.contains("?")) "&" else "?"
                                "$baseNoToken${sep}__hdnea__=$freshCookie"
                            } else {
                                channel.streamUrl
                            }
                        } else {
                            throw primaryApiError ?: Exception("Failed to resolve channel from primary API, backup worker, and zio.m3u")
                        }
                    }

                    Pair(url, keysMap)
                } else {
                    val kMap = mutableMapOf<String, String>()
                    val dKeyId = channel.directKeyId?.trim()
                    val dKey = channel.directKey?.trim()
                    if (!dKeyId.isNullOrBlank() && dKeyId.contains(":")) {
                        dKeyId.split(",").forEach { pair ->
                            val parts = pair.split(":")
                            if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                                kMap[parts[0].trim()] = parts[1].trim()
                            }
                        }
                    } else if (!dKeyId.isNullOrBlank() && !dKey.isNullOrBlank()) {
                        kMap[dKeyId] = dKey
                    }
                    Pair(channel.streamUrl, kMap)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            lastException = e
        }

        if (resolvedData == null) {
            if (attemptCount < 3) {
                attemptCount++
                delay(3500)
                streamResolutionKey = System.currentTimeMillis()
                return@LaunchedEffect
            } else {
                resolveError = lastException?.localizedMessage ?: "Failed to connect to stream"
                isResolving = false
                return@LaunchedEffect
            }
        }

        val (resolvedUrl, resolvedKeysMap) = resolvedData

        try {
            val isJioCdn = resolvedUrl.contains("jio.com") || resolvedUrl.contains("bpk-tv")
            val defaultUa = if (isJioCdn) {
                "PlayTV/7.1.5 (Linux;Android 8.1.0) ExoPlayerLib/2.11.7"
            } else {
                DEFAULT_USER_AGENT
            }

            // Route ExoPlayer through OkHttp + AppDohDns so ISP DNS blocks do not break live playback.
            val streamHttpClient = liveHttpClient.newBuilder()
                .followRedirects(true)
                .followSslRedirects(true)
                .connectTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            val httpDataSourceFactory = OkHttpDataSource.Factory(streamHttpClient)
                .setUserAgent(defaultUa)

            val token = if (resolvedUrl.contains("__hdnea__")) {
                resolvedUrl.substringAfter("__hdnea__=").substringBefore("&")
            } else {
                null
            }

            val mergedHeaders = LinkedHashMap<String, String>()
            if (resolvedUrl.contains("slivcdn.com", ignoreCase = true) || channel.category.equals("Sony", ignoreCase = true)) {
                mergedHeaders["Referer"] = "https://www.sonyliv.com/"
                mergedHeaders["Origin"] = "https://www.sonyliv.com"
                httpDataSourceFactory.setUserAgent("Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36")
                if (resolvedUrl.contains("hdnea=")) {
                    val sToken = resolvedUrl.substringAfter("hdnea=").substringBefore("&")
                    if (sToken.isNotBlank()) mergedHeaders["Cookie"] = "hdnea=$sToken"
                }
            }
            if (!channel.headers.isNullOrEmpty()) {
                val h = channel.headers.toMutableMap()
                val ua = h.remove("User-Agent") ?: h.remove("user-agent")
                if (!ua.isNullOrBlank()) httpDataSourceFactory.setUserAgent(ua)
                mergedHeaders.putAll(h)
            }
            if (!token.isNullOrBlank()) {
                mergedHeaders["Cookie"] = "__hdnea__=$token"
            }
            if (mergedHeaders.isNotEmpty()) {
                httpDataSourceFactory.setDefaultRequestProperties(mergedHeaders)
            }

            val dataSourceFactory: DataSource.Factory = if (!token.isNullOrBlank()) {
                ResolvingDataSource.Factory(
                    httpDataSourceFactory,
                    object : ResolvingDataSource.Resolver {
                        override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
                            val uriStr = dataSpec.uri.toString()
                            if (!uriStr.contains("__hdnea__")) {
                                val sep = if (uriStr.contains("?")) "&" else "?"
                                val newUri = Uri.parse("$uriStr${sep}__hdnea__=$token")
                                return dataSpec.buildUpon().setUri(newUri).build()
                            }
                            return dataSpec
                        }
                    }
                )
            } else {
                httpDataSourceFactory
            }

            val loadErrorHandlingPolicy = DefaultLoadErrorHandlingPolicy(8)
            val lowerUrl = resolvedUrl.lowercase()
            val isDash = lowerUrl.contains(".mpd") || lowerUrl.contains("format=mpd") || lowerUrl.contains("/dash/")
            val isHls = !isDash && (lowerUrl.contains(".m3u8") || lowerUrl.contains("m3u") || lowerUrl.contains("/hls/"))
            val liveConfiguration = MediaItem.LiveConfiguration.Builder()
                .setTargetOffsetMs(5000L)
                .setMinOffsetMs(2000L)
                .setMaxOffsetMs(12000L)
                .build()

            val mediaItemBuilder = MediaItem.Builder()
                .setUri(resolvedUrl)
                .setLiveConfiguration(liveConfiguration)
            if (isDash) {
                mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_MPD)
            } else if (isHls) {
                mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
            }
            val mediaItem = mediaItemBuilder.build()

            val clearKeyManager = if (resolvedKeysMap.isNotEmpty()) {
                val clearKeyBytes = ClearKeyHelper.createClearKeyJson(resolvedKeysMap)
                val drmCallback = LocalMediaDrmCallback(clearKeyBytes)
                DefaultDrmSessionManager.Builder()
                    .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                    .setMultiSession(true)
                    .build(drmCallback)
            } else {
                null
            }

            val mediaSource = when {
                isDash -> {
                    val dashFactory = DashMediaSource.Factory(dataSourceFactory)
                        .setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
                    if (clearKeyManager != null) {
                        dashFactory.setDrmSessionManagerProvider { clearKeyManager }
                    }
                    dashFactory.createMediaSource(mediaItem)
                }
                isHls -> {
                    val hlsFactory = HlsMediaSource.Factory(dataSourceFactory)
                        .setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
                    if (clearKeyManager != null) {
                        hlsFactory.setDrmSessionManagerProvider { clearKeyManager }
                    }
                    hlsFactory.createMediaSource(mediaItem)
                }
                else -> {
                    val defaultFactory = DefaultMediaSourceFactory(dataSourceFactory)
                        .setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
                    if (clearKeyManager != null) {
                        defaultFactory.setDrmSessionManagerProvider { clearKeyManager }
                    }
                    defaultFactory.createMediaSource(mediaItem)
                }
            }

            exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters.buildUpon()
                .setPreferredAudioLanguages("hi", "hin", "en", "eng")
                .build()

            exoPlayer.setMediaSource(mediaSource)
            exoPlayer.prepare()
            isPlayingStream = true
            exoPlayer.playWhenReady = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            resolveError = e.localizedMessage ?: "Failed to load stream"
            isResolving = false
        }
    }

    // Layered Back button: audio dialog -> channel drawer -> hide controls -> exit player
    BackHandler {
        when {
            showAudioDialog -> showAudioDialog = false
            showChannelDrawer -> showChannelDrawer = false
            areControlsVisible && resolveError == null -> areControlsVisible = false
            else -> onDismiss()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .zIndex(100f)
            .focusRequester(rootFocus)
            .focusProperties { exit = { FocusRequester.Cancel } }
            .focusable()
            .onPreviewKeyEvent { keyEvent ->
                val code = keyEvent.nativeKeyEvent.keyCode
                if (keyEvent.type == KeyEventType.KeyUp && code == swallowKeyUp) {
                    swallowKeyUp = 0
                    return@onPreviewKeyEvent true
                }
                if (keyEvent.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                keyPresses++
                if (isLocked && (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER)) {
                    isLocked = false
                    areControlsVisible = true
                    swallowKeyUp = code
                    return@onPreviewKeyEvent true
                }
                when (code) {
                    KeyEvent.KEYCODE_CHANNEL_UP -> {
                        if (nextChannel != null) {
                            switchToChannel(nextChannel, "right", "⏭")
                            true
                        } else {
                            false
                        }
                    }
                    KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                        if (prevChannel != null) {
                            switchToChannel(prevChannel, "left", "⏮")
                            true
                        } else {
                            false
                        }
                    }
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                        if (isPlayingStream) {
                            exoPlayer.pause()
                            isPlayingStream = false
                        } else {
                            exoPlayer.play()
                            isPlayingStream = true
                        }
                        true
                    }
                    KeyEvent.KEYCODE_MENU,
                    KeyEvent.KEYCODE_INFO -> {
                        if (!isLocked) {
                            areControlsVisible = true
                            showChannelDrawer = !showChannelDrawer
                            true
                        } else {
                            false
                        }
                    }
                    // When controls are hidden: Up = next channel, Down = previous channel
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (!areControlsVisible && !showChannelDrawer && !showAudioDialog && resolveError == null && !isLocked) {
                            if (nextChannel != null) {
                                switchToChannel(nextChannel, "right", "⏭")
                            }
                            true
                        } else {
                            false
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (!areControlsVisible && !showChannelDrawer && !showAudioDialog && resolveError == null && !isLocked) {
                            if (prevChannel != null) {
                                switchToChannel(prevChannel, "left", "⏮")
                            }
                            true
                        } else {
                            false
                        }
                    }
                    // OK/Enter/Left/Right reveal controls when hidden
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_DPAD_LEFT,
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (!areControlsVisible && resolveError == null) {
                            areControlsVisible = true
                            swallowKeyUp = code
                            true
                        } else {
                            false
                        }
                    }
                    else -> false
                }
            }
    ) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    player = exoPlayer
                    useController = false
                    setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                    this.keepScreenOn = true
                    this.resizeMode = resizeMode
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
            },
            update = { view ->
                view.resizeMode = resizeMode
                view.keepScreenOn = true
            },
            modifier = Modifier.fillMaxSize()
        )

        // Touch Gestures Layer (for phones/tablets)
        if (!isTv) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(isLocked, prevChannel, nextChannel, isPlayingStream) {
                        detectTapGestures(
                            onTap = { areControlsVisible = !areControlsVisible },
                            onDoubleTap = { tapOffset ->
                                if (!isLocked) {
                                    val width = size.width.toFloat()
                                    val x = tapOffset.x
                                    when {
                                        x < width * 0.32f -> prevChannel?.let { switchToChannel(it, "left", "⏮") }
                                        x > width * 0.68f -> nextChannel?.let { switchToChannel(it, "right", "⏭") }
                                        else -> {
                                            if (isPlayingStream) {
                                                exoPlayer.pause()
                                                isPlayingStream = false
                                                doubleTapActionSide = "center"
                                                doubleTapActionText = "PAUSE"
                                            } else {
                                                exoPlayer.play()
                                                isPlayingStream = true
                                                doubleTapActionSide = "center"
                                                doubleTapActionText = "PLAY"
                                            }
                                            gestureAnimTrigger = System.currentTimeMillis()
                                        }
                                    }
                                }
                            }
                        )
                    }
            )
        }

        // Channel switch / play-pause feedback badge
        AnimatedVisibility(
            visible = doubleTapActionSide != null,
            enter = fadeIn() + scaleIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color.Black.copy(alpha = 0.85f)),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = doubleTapActionText ?: "",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp
                        )
                    }
                }
            }
        }

        // Locked Screen Floating Unlock Button (touch devices)
        if (isLocked && !isTv) {
            AnimatedVisibility(
                visible = areControlsVisible,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.align(Alignment.TopStart)
            ) {
                Box(
                    modifier = Modifier
                        .padding(20.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .background(Color.Black.copy(alpha = 0.75f))
                        .tvFocusRing(RoundedCornerShape(24.dp))
                        .clickable { isLocked = false }
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Lock, contentDescription = "Locked", tint = CinematicRed, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Screen Locked (Tap to Unlock)", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        // Controls Overlay
        if (!isLocked) {
            AnimatedVisibility(
                visible = areControlsVisible,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.fillMaxSize()
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    // Top Bar
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.TopCenter)
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(Color.Black.copy(alpha = 0.92f), Color.Transparent)
                                )
                            )
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            IconButton(
                                onClick = onDismiss,
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(CircleShape)
                                    .background(Color.Black.copy(alpha = 0.6f), CircleShape)
                                    .tvFocusRing(CircleShape)
                            ) {
                                Icon(Icons.Filled.ArrowBack, contentDescription = "Close", tint = Color.White)
                            }
                            Spacer(modifier = Modifier.width(10.dp))

                            if (!channel.logo.isNullOrBlank()) {
                                ChannelLogoImage(
                                    logoUrl = channel.logo,
                                    contentDescription = channel.name,
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(Color.White.copy(alpha = 0.1f)),
                                    contentScale = ContentScale.Fit
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                            }

                            Column {
                                Text(
                                    text = channel.name,
                                    color = Color.White,
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = "LIVE • ${channel.category}",
                                        color = CinematicRed,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    if (videoResolution != null) {
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Box(
                                            modifier = Modifier
                                                .background(Color.White.copy(alpha = 0.15f), RoundedCornerShape(3.dp))
                                                .padding(horizontal = 4.dp, vertical = 1.dp)
                                        ) {
                                            Text(
                                                text = videoResolution ?: "",
                                                color = Color.White,
                                                fontSize = 9.sp,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Top Action Controls
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            if (availableAudioTracks.size > 1) {
                                IconButton(
                                    onClick = { showAudioDialog = true },
                                    modifier = Modifier
                                        .size(34.dp)
                                        .clip(CircleShape)
                                        .background(Color.Black.copy(alpha = 0.6f), CircleShape)
                                        .tvFocusRing(CircleShape)
                                ) {
                                    Icon(
                                        AppIcons.Audiotrack,
                                        contentDescription = "Audio Tracks",
                                        tint = Color.White,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }

                            IconButton(
                                onClick = { reloadCurrentStream() },
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(Color.Black.copy(alpha = 0.6f), CircleShape)
                                    .tvFocusRing(CircleShape)
                            ) {
                                Icon(
                                    Icons.Filled.Refresh,
                                    contentDescription = "Reload",
                                    tint = Color.White,
                                    modifier = Modifier.size(18.dp)
                                )
                            }

                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Color.Black.copy(alpha = 0.6f))
                                    .tvFocusRing(RoundedCornerShape(6.dp))
                                    .clickable {
                                        resizeMode = when (resizeMode) {
                                            AspectRatioFrameLayout.RESIZE_MODE_FIT -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                                            AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                                            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                                        }
                                    }
                                    .padding(horizontal = 8.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    text = when (resizeMode) {
                                        AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> "ZOOM"
                                        AspectRatioFrameLayout.RESIZE_MODE_FILL -> "STRETCH"
                                        else -> "FIT"
                                    },
                                    color = Color.White,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }

                            // Hide touch-only PiP, Lock, and Rotate buttons on Android TV
                            if (!isTv) {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                    IconButton(
                                        onClick = {
                                            try {
                                                val pipParams = PictureInPictureParams.Builder()
                                                    .setAspectRatio(Rational(16, 9))
                                                    .build()
                                                activity?.enterPictureInPictureMode(pipParams)
                                            } catch (_: Exception) {
                                            }
                                        },
                                        modifier = Modifier
                                            .size(34.dp)
                                            .clip(CircleShape)
                                            .background(Color.Black.copy(alpha = 0.6f), CircleShape)
                                            .tvFocusRing(CircleShape)
                                    ) {
                                        Icon(
                                            AppIcons.PictureInPictureAlt,
                                            contentDescription = "PiP",
                                            tint = Color.White,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }

                                IconButton(
                                    onClick = {
                                        isLocked = true
                                        showChannelDrawer = false
                                        showAudioDialog = false
                                    },
                                    modifier = Modifier
                                        .size(34.dp)
                                        .clip(CircleShape)
                                        .background(Color.Black.copy(alpha = 0.6f), CircleShape)
                                        .tvFocusRing(CircleShape)
                                ) {
                                    Icon(
                                        AppIcons.LockOpen,
                                        contentDescription = "Lock Controls",
                                        tint = Color.White,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }

                                IconButton(
                                    onClick = { isFullscreen = !isFullscreen },
                                    modifier = Modifier
                                        .size(34.dp)
                                        .clip(CircleShape)
                                        .background(Color.Black.copy(alpha = 0.6f), CircleShape)
                                        .tvFocusRing(CircleShape)
                                ) {
                                    Icon(
                                        imageVector = if (isFullscreen) AppIcons.FullscreenExit else AppIcons.Fullscreen,
                                        contentDescription = "Fullscreen",
                                        tint = Color.White,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }

                    // Center Channel Surfing Controls
                    Row(
                        modifier = Modifier.align(Alignment.Center),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(28.dp)
                    ) {
                        IconButton(
                            onClick = { prevChannel?.let { switchToChannel(it, "left", "⏮") } },
                            enabled = prevChannel != null,
                            modifier = Modifier
                                .size(46.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.65f), CircleShape)
                                .tvFocusRing(CircleShape)
                        ) {
                            Icon(
                                imageVector = AppIcons.SkipPrevious,
                                contentDescription = "Previous Channel",
                                tint = if (prevChannel != null) Color.White else Color.Gray,
                                modifier = Modifier.size(28.dp)
                            )
                        }

                        Box(
                            modifier = Modifier
                                .size(64.dp)
                                .focusRequester(playFocus)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.7f), CircleShape)
                                .tvFocusRing(CircleShape, focusColor = Color.White)
                                .clickable {
                                    if (isPlayingStream) {
                                        exoPlayer.pause()
                                        isPlayingStream = false
                                    } else {
                                        exoPlayer.play()
                                        isPlayingStream = true
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (isPlayingStream) AppIcons.Pause else Icons.Filled.PlayArrow,
                                contentDescription = if (isPlayingStream) "Pause" else "Play",
                                tint = CinematicRed,
                                modifier = Modifier.size(38.dp)
                            )
                        }

                        IconButton(
                            onClick = { nextChannel?.let { switchToChannel(it, "right", "⏭") } },
                            enabled = nextChannel != null,
                            modifier = Modifier
                                .size(46.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.65f), CircleShape)
                                .tvFocusRing(CircleShape)
                        ) {
                            Icon(
                                imageVector = AppIcons.SkipNext,
                                contentDescription = "Next Channel",
                                tint = if (nextChannel != null) Color.White else Color.Gray,
                                modifier = Modifier.size(28.dp)
                            )
                        }
                    }

                    // Bottom Section: Channel Switcher Drawer + Status Bar
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.BottomCenter)
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.94f))
                                )
                            )
                    ) {
                        AnimatedVisibility(
                            visible = showChannelDrawer && channels.isNotEmpty(),
                            enter = slideInVertically(initialOffsetY = { it }) + fadeIn(),
                            exit = slideOutVertically(targetOffsetY = { it }) + fadeOut()
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(Color.Black.copy(alpha = 0.88f))
                                    .padding(horizontal = 12.dp, vertical = 8.dp)
                            ) {
                                Text(
                                    text = "Quick Channels (${channels.size})",
                                    color = TextPrimary,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(bottom = 8.dp)
                                )

                                LazyRow(
                                    state = drawerListState,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    contentPadding = PaddingValues(horizontal = 2.dp)
                                ) {
                                    itemsIndexed(
                                        channels,
                                        key = { index, ch -> "${ch.id}_${ch.streamUrl}_$index" }
                                    ) { index, ch ->
                                        val isCurrent = index == currentIndex
                                        var drawerCardFocused by remember { mutableStateOf(false) }
                                        Card(
                                            modifier = Modifier
                                                .width(115.dp)
                                                .height(72.dp)
                                                .then(if (isCurrent) Modifier.focusRequester(drawerCurrentFocus) else Modifier)
                                                .onFocusChanged { drawerCardFocused = it.isFocused }
                                                .border(
                                                    width = if (drawerCardFocused) 2.5.dp else 0.dp,
                                                    color = if (drawerCardFocused) CinematicRed else Color.Transparent,
                                                    shape = RoundedCornerShape(8.dp)
                                                )
                                                .clickable {
                                                    attemptCount = 1
                                                    onSelectChannel(ch)
                                                    showChannelDrawer = false
                                                },
                                            colors = CardDefaults.cardColors(
                                                containerColor = when {
                                                    drawerCardFocused -> Color(0xFF282835)
                                                    isCurrent -> CinematicRed.copy(alpha = 0.35f)
                                                    else -> ObsidianCard
                                                }
                                            ),
                                            shape = RoundedCornerShape(8.dp)
                                        ) {
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxSize()
                                                    .padding(6.dp),
                                                horizontalAlignment = Alignment.CenterHorizontally,
                                                verticalArrangement = Arrangement.Center
                                            ) {
                                                if (!ch.logo.isNullOrBlank()) {
                                                    ChannelLogoImage(
                                                        logoUrl = ch.logo,
                                                        contentDescription = ch.name,
                                                        modifier = Modifier.size(26.dp),
                                                        contentScale = ContentScale.Fit
                                                    )
                                                }
                                                Spacer(modifier = Modifier.height(4.dp))
                                                Text(
                                                    text = ch.name,
                                                    fontSize = 10.sp,
                                                    color = if (isCurrent) CinematicRed else TextPrimary,
                                                    fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Bottom Status Bar
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .background(CinematicRed, CircleShape)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "LIVE BROADCAST",
                                    color = Color.White,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 1.sp
                                )
                            }

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                if (channels.isNotEmpty()) {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(if (showChannelDrawer) CinematicRed else Color.Black.copy(alpha = 0.6f))
                                            .tvFocusRing(RoundedCornerShape(6.dp), focusColor = Color.White)
                                            .clickable { showChannelDrawer = !showChannelDrawer }
                                            .padding(horizontal = 10.dp, vertical = 5.dp)
                                    ) {
                                        Text(
                                            text = "CHANNELS (${channels.size})",
                                            color = Color.White,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }

                                IconButton(
                                    onClick = {
                                        isMuted = !isMuted
                                        exoPlayer.volume = if (isMuted) 0f else 1f
                                    },
                                    modifier = Modifier
                                        .size(34.dp)
                                        .clip(CircleShape)
                                        .background(Color.Black.copy(alpha = 0.6f), CircleShape)
                                        .tvFocusRing(CircleShape)
                                ) {
                                    Icon(
                                        imageVector = if (isMuted) AppIcons.VolumeOff else AppIcons.VolumeUp,
                                        contentDescription = if (isMuted) "Unmute" else "Mute",
                                        tint = Color.White,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Audio Track Selection Dialog
        if (showAudioDialog && availableAudioTracks.isNotEmpty()) {
            AlertDialog(
                onDismissRequest = { showAudioDialog = false },
                title = {
                    Text("Audio Language Tracks", color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                },
                text = {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(availableAudioTracks) { track ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (track.isSelected) CinematicRed.copy(alpha = 0.2f) else ObsidianCard)
                                    .tvFocusRing(RoundedCornerShape(8.dp))
                                    .clickable {
                                        val paramsBuilder = exoPlayer.trackSelectionParameters
                                            .buildUpon()
                                            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                                            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                                        if (track.trackGroup != null) {
                                            paramsBuilder.setOverrideForType(
                                                TrackSelectionOverride(track.trackGroup, track.trackIndex)
                                            )
                                        } else if (track.language != "und") {
                                            paramsBuilder.setPreferredAudioLanguage(track.language)
                                        }
                                        exoPlayer.trackSelectionParameters = paramsBuilder.build()
                                        showAudioDialog = false
                                    }
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = track.displayName,
                                    color = if (track.isSelected) CinematicRed else TextPrimary,
                                    fontWeight = if (track.isSelected) FontWeight.Bold else FontWeight.Normal,
                                    fontSize = 14.sp
                                )
                                if (track.isSelected) {
                                    Icon(Icons.Filled.Check, contentDescription = "Selected", tint = CinematicRed, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = { showAudioDialog = false },
                        modifier = Modifier.tvFocusRing(RoundedCornerShape(8.dp))
                    ) {
                        Text("Close", color = CinematicRed)
                    }
                },
                containerColor = ObsidianCard
            )
        }

        // Buffering Indicator
        if (isResolving && resolveError == null) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color.Black.copy(alpha = 0.75f)),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        CircularProgressIndicator(color = CinematicRed, modifier = Modifier.size(36.dp))
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = if (attemptCount > 1) "Connecting to Live Stream (Attempt $attemptCount/3)..." else "Connecting to Live Stream...",
                            color = Color.White,
                            fontSize = 14.sp
                        )
                    }
                }
            }
        }

        // Error Message Overlay (auto-focuses Retry)
        if (resolveError != null) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = ObsidianCard),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.padding(24.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(AppIcons.ErrorOutline, contentDescription = null, tint = CinematicRed, modifier = Modifier.size(40.dp))
                        Spacer(modifier = Modifier.height(8.dp))
                        Text("Stream Unavailable", color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(resolveError ?: "", color = TextSecondary, fontSize = 13.sp, textAlign = TextAlign.Center)
                        Spacer(modifier = Modifier.height(16.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = onDismiss,
                                modifier = Modifier.tvFocusRing(RoundedCornerShape(24.dp))
                            ) {
                                Text("Back", color = TextSecondary)
                            }
                            if (nextChannel != null) {
                                OutlinedButton(
                                    onClick = { onSelectChannel(nextChannel) },
                                    modifier = Modifier.tvFocusRing(RoundedCornerShape(24.dp))
                                ) {
                                    Text("Next Channel", color = TextPrimary)
                                }
                            }
                            Button(
                                onClick = { reloadCurrentStream() },
                                colors = ButtonDefaults.buttonColors(containerColor = CinematicRed),
                                modifier = Modifier
                                    .focusRequester(retryFocus)
                                    .tvFocusRing(RoundedCornerShape(24.dp), focusColor = Color.White)
                            ) {
                                Text("Retry")
                            }
                        }
                    }
                }
            }
        }
    }
}
