package com.moviebox.tv.livetv

import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.window.Dialog
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.graphicsLayer
import com.moviebox.tv.AppTheme
import com.moviebox.tv.nativeui.LeftBezelEdgePill
import com.moviebox.tv.nativeui.LeftNavSidebar
import com.moviebox.tv.nativeui.RemoteHintPill
import com.moviebox.tv.nativeui.RailFill
import com.moviebox.tv.nativeui.Divide
import android.content.Context
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import com.moviebox.tv.AppIcons
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ChannelLogoImage(
    logoUrl: String?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    placeholderColor: Color = AppTheme.current.card,
    contentScale: ContentScale = ContentScale.Fit
) {
    if (!logoUrl.isNullOrBlank()) {
        val context = LocalContext.current
        val imageRequest = remember(logoUrl) {
            val referer = when {
                logoUrl.contains("lyngsat", ignoreCase = true) -> "https://www.lyngsat.com/"
                logoUrl.contains("wikimedia", ignoreCase = true) -> "https://commons.wikimedia.org/"
                logoUrl.contains("wikia", ignoreCase = true) || logoUrl.contains("fandom", ignoreCase = true) -> "https://www.fandom.com/"
                else -> "https://google.com/"
            }
            ImageRequest.Builder(context)
                .data(logoUrl)
                .setHeader("User-Agent", DEFAULT_USER_AGENT)
                .setHeader("Referer", referer)
                .memoryCacheKey(logoUrl)
                .diskCacheKey(logoUrl)
                .memoryCachePolicy(CachePolicy.ENABLED)
                .diskCachePolicy(CachePolicy.ENABLED)
                .networkCachePolicy(CachePolicy.ENABLED)
                .crossfade(false)
                .build()
        }
        AsyncImage(
            model = imageRequest,
            contentDescription = contentDescription,
            modifier = modifier,
            contentScale = contentScale,
            placeholder = ColorPainter(placeholderColor),
            error = ColorPainter(placeholderColor)
        )
    }
}

@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalComposeUiApi::class)
@Composable
fun LiveTvScreen(onExit: () -> Unit = {}, onNavigate: (String) -> Unit = {}) {
    val context = LocalContext.current
    val isTv = remember(context) {
        context.packageManager.hasSystemFeature("android.software.leanback") ||
            context.packageManager.hasSystemFeature("amazon.hardware.fire_tv")
    }
    val prefs = remember { context.getSharedPreferences("livetv_prefs", Context.MODE_PRIVATE) }
    val appIcon = remember(context) {
        try {
            context.packageManager.getApplicationIcon(context.packageName)
        } catch (_: Exception) {
            null
        }
    }
    var reloadTrigger by remember { mutableStateOf(0) }
    val focusManager = LocalFocusManager.current
    val uiScope = rememberCoroutineScope()

    var selectedCountryCode by remember {
        mutableStateOf(prefs.getString("selected_country_code", "IN_GEO") ?: "IN_GEO")
    }
    var selectedCountryName by remember {
        mutableStateOf(prefs.getString("selected_country_name", "India Geo-Locked") ?: "India Geo-Locked")
    }
    var selectedCountryFlag by remember {
        mutableStateOf(prefs.getString("selected_country_flag", "🇮🇳") ?: "🇮🇳")
    }

    var channels by remember(selectedCountryCode) {
        val memTime = channelsMemoryFetchTime[selectedCountryCode] ?: 0L
        val isMemValid = (System.currentTimeMillis() - memTime) <= cacheExpiryMsForCountry(selectedCountryCode)
        val initialList = if (isMemValid) {
            cachedChannelsByCountry[selectedCountryCode] ?: emptyList()
        } else {
            emptyList()
        }
        mutableStateOf(initialList)
    }
    var isLoading by remember(selectedCountryCode) { mutableStateOf(channels.isEmpty()) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var selectedCategory by remember { mutableStateOf("All") }
    var searchQuery by remember { mutableStateOf("") }
    var favoriteKeys by remember {
        mutableStateOf(prefs.getStringSet("favorite_channels", emptySet()).orEmpty().toSet())
    }
    var showCountryDialog by remember { mutableStateOf(false) }

    // Active streaming channel state & D-pad focus restoration state
    var activePlayingChannel by remember { mutableStateOf<UnifiedChannel?>(null) }
    var lastFocusedChannelKey by remember { mutableStateOf<String?>(null) }
    var lastFocusedIndex by remember { mutableStateOf(0) }
    var focusRestoreNonce by remember { mutableStateOf(0) }
    var hasInitialGridFocus by remember(selectedCountryCode) { mutableStateOf(false) }
    var pendingPageTargetIndex by remember { mutableStateOf<Int?>(null) }

    val gridState = rememberLazyGridState()
    val selectedCategoryFocus = remember { FocusRequester() }
    val leftNavFocus = remember { FocusRequester() }
    val searchFieldFocus = remember { FocusRequester() }
    val clearSearchFocus = remember { FocusRequester() }
    val errorRetryFocus = remember { FocusRequester() }
    val targetCardFocus = remember { FocusRequester() }

    BackHandler(enabled = activePlayingChannel == null && !showCountryDialog) {
        onExit()
    }

    // Pre-warm ClearKey database in background so first channel tap is instant
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { warmFallbackKeysIfNeeded() }
    }

    // Load channels with real 6-hour cache enforcement and CancellationException rethrow
    LaunchedEffect(selectedCountryCode, reloadTrigger) {
        errorMessage = null
        selectedCategory = "All"
        val forceRefresh = reloadTrigger > 0

        if (!forceRefresh) {
            val cached = withContext(Dispatchers.IO) {
                getCachedChannels(context, selectedCountryCode)
            }
            if (cached.channels.isNotEmpty()) {
                channels = cached.channels
                isLoading = false
                if (cached.isFresh) {
                    return@LaunchedEffect
                }
            } else {
                isLoading = true
            }
        } else {
            if (channels.isEmpty()) isLoading = true
        }

        val showPartial = channels.isEmpty()
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        try {
            val fetchedChannels = withContext(Dispatchers.IO) {
                fetchChannelsForCountry(
                    selectedCountryCode = selectedCountryCode,
                    selectedCountryName = selectedCountryName,
                    onPartialAppend = if (showPartial) {
                        { soFar ->
                            mainHandler.post {
                                channels = soFar
                                isLoading = false
                            }
                        }
                    } else {
                        null
                    }
                )
            }
            if (fetchedChannels.isNotEmpty()) {
                channels = fetchedChannels
                withContext(Dispatchers.IO) {
                    saveChannelsToCache(context, selectedCountryCode, fetchedChannels)
                }
            } else if (channels.isEmpty()) {
                errorMessage = "No channels available for $selectedCountryName"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (channels.isEmpty()) {
                errorMessage = e.localizedMessage ?: "Failed to load channels"
            }
        } finally {
            isLoading = false
        }
    }

    // Keeps saved details current, including favourites made before details were stored.
    LaunchedEffect(channels) {
        val country = selectedCountryCode
        val favorites = channels.filter { channelIdentityKey(it) in favoriteKeys }
        withContext(Dispatchers.IO) { rememberFavoriteChannels(context, favorites, country) }
    }

    val categories = remember(channels) {
        val list = mutableListOf("All", "Favorites")
        val parsedCategories = channels.map { it.category }
            .filter { it.isNotBlank() && !it.equals("general", ignoreCase = true) }
            .distinct()
            .toMutableList()
        if (channels.any { it.category.equals("Kids", ignoreCase = true) } && !parsedCategories.contains("Kids")) {
            parsedCategories.add("Kids")
        }
        parsedCategories.sort()
        list.addAll(parsedCategories)
        list
    }

    val filteredChannels = remember(channels, selectedCategory, searchQuery, favoriteKeys) {
        channels.filter { ch ->
            val matchesCategory = when (selectedCategory) {
                "All" -> true
                "Favorites" -> channelIdentityKey(ch) in favoriteKeys
                "Kids" -> ch.category.equals("Kids", ignoreCase = true) ||
                    ch.name.contains("cartoon", ignoreCase = true) ||
                    ch.name.contains("pogo", ignoreCase = true) ||
                    ch.name.contains("hungama", ignoreCase = true) ||
                    ch.name.contains("disney", ignoreCase = true) ||
                    ch.name.contains("nick", ignoreCase = true) ||
                    ch.name.contains("sonic", ignoreCase = true) ||
                    ch.name.contains("animax", ignoreCase = true) ||
                    ch.name.contains("power kids", ignoreCase = true) ||
                    ch.name.contains("gubbare", ignoreCase = true)
                else -> ch.category.equals(selectedCategory, ignoreCase = true)
            }
            val matchesSearch = searchQuery.isBlank() || ch.name.contains(searchQuery, ignoreCase = true)
            matchesCategory && matchesSearch
        }
    }

    // Precompute stable unique keys for LazyVerticalGrid so partial appends never reshuffle keys
    val stableKeys = remember(filteredChannels) {
        val counts = HashMap<String, Int>(filteredChannels.size)
        filteredChannels.map { ch ->
            val base = channelIdentityKey(ch)
            val occ = (counts[base] ?: 0)
            counts[base] = occ + 1
            if (occ == 0) base else "$base#$occ"
        }
    }

    val focusTargetIndex = remember(filteredChannels, lastFocusedChannelKey, pendingPageTargetIndex) {
        val pageTarget = pendingPageTargetIndex
        if (pageTarget != null && filteredChannels.isNotEmpty()) {
            pageTarget.coerceIn(0, filteredChannels.lastIndex)
        } else if (lastFocusedChannelKey != null) {
            // Normally the last focused index still matches: avoid scanning
            // every channel on each D-pad press.
            val last = filteredChannels.getOrNull(lastFocusedIndex)
            val idx = if (last != null && channelIdentityKey(last) == lastFocusedChannelKey) {
                lastFocusedIndex
            } else {
                filteredChannels.indexOfFirst { channelIdentityKey(it) == lastFocusedChannelKey }
            }
            if (idx >= 0) idx else 0
        } else {
            0
        }
    }

    // 1. Initial focus on first channel when channels appear on screen
    LaunchedEffect(filteredChannels.isNotEmpty(), isLoading, activePlayingChannel, showCountryDialog) {
        if (filteredChannels.isNotEmpty() && !isLoading && activePlayingChannel == null && !showCountryDialog && !hasInitialGridFocus) {
            hasInitialGridFocus = true
            delay(80)
            runCatching { targetCardFocus.requestFocus() }
        }
    }

    // 2. Restore focus to the last-watched channel when closing the player or paging
    LaunchedEffect(focusRestoreNonce) {
        if (focusRestoreNonce > 0 && filteredChannels.isNotEmpty() && activePlayingChannel == null) {
            val idx = focusTargetIndex.coerceIn(0, filteredChannels.lastIndex)
            gridState.scrollToItem(idx)
            delay(80)
            runCatching { targetCardFocus.requestFocus() }
            pendingPageTargetIndex = null
        }
    }

    // Auto-focus Retry button if loading failed
    LaunchedEffect(errorMessage) {
        if (errorMessage != null && !isLoading) {
            delay(80)
            runCatching { errorRetryFocus.requestFocus() }
        }
    }

    var showSearch by remember { mutableStateOf(false) }
    fun focusGrid() {
        if (filteredChannels.isEmpty()) return
        val idx = focusTargetIndex.coerceIn(0, filteredChannels.lastIndex)
        uiScope.launch {
            if (gridState.layoutInfo.visibleItemsInfo.none { it.index == idx }) gridState.scrollToItem(idx)
            delay(30)
            runCatching { targetCardFocus.requestFocus() }
        }
    }
    val columnCount = if (isTv) 4 else 3
    val pageJump = columnCount * 3

    var navOpen by remember { mutableStateOf(false) }
    val navProgress by animateFloatAsState(if (navOpen) 1f else 0f, tween(160), label = "liveNav")

    Box(Modifier.fillMaxSize().background(ObsidianDark)) {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                Row(Modifier.fillMaxSize()) {
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                    Row(
                        Modifier.fillMaxWidth().height(60.dp).padding(horizontal = 20.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        var focused by remember { mutableStateOf(false) }
                        val pill = RoundedCornerShape(24.dp)
                        Row(
                            Modifier.widthIn(max = 320.dp).fillMaxWidth().height(38.dp)
                                .focusRequester(searchFieldFocus)
                                .onPreviewKeyEvent { e ->
                                    if (e.type == KeyEventType.KeyDown) {
                                        when (e.nativeKeyEvent.keyCode) {
                                            KeyEvent.KEYCODE_DPAD_DOWN -> { focusGrid(); true }
                                            KeyEvent.KEYCODE_DPAD_LEFT -> { runCatching { leftNavFocus.requestFocus() }; true }
                                            else -> false
                                        }
                                    } else false
                                }
                                .onFocusChanged { focused = it.isFocused }
                                .clickable { showSearch = true }
                                .clip(pill).background(AppTheme.current.panel)
                                .border(if (focused) 1.5.dp else 1.dp, if (focused) CinematicRed else AppTheme.current.border, pill)
                                .padding(horizontal = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Filled.Search, null, Modifier.size(16.dp), tint = TextSecondary)
                            Spacer(Modifier.width(8.dp))
                            Text(searchQuery.ifEmpty { "Search channels..." }, color = TextSecondary, fontSize = 13.sp, maxLines = 1)
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(1.dp).background(Divide))
                    Row(Modifier.weight(1f).fillMaxWidth()) {
                        Column(Modifier.weight(1f).fillMaxHeight()) {
                            Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 4.dp)) {
                                Text(
                                    "LIVE TV \u2022 $selectedCategory",
                                    color = TextPrimary,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1
                                )
                                Text(
                                    "${filteredChannels.size} Channels",
                                    color = TextSecondary,
                                    fontSize = 12.sp,
                                    maxLines = 1
                                )
                            }
                            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (isLoading) {
                        CircularProgressIndicator(color = CinematicRed)
                    } else if (errorMessage != null) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                            Text("Could Not Load Channels", color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                            Text(errorMessage ?: "", color = TextSecondary, fontSize = 13.sp, textAlign = TextAlign.Center)
                            Spacer(Modifier.height(16.dp))
                            var focused by remember { mutableStateOf(false) }
                            Text("Retry", color = TextPrimary, fontSize = 13.sp,
                                modifier = Modifier.focusRequester(errorRetryFocus)
                                    .onFocusChanged { focused = it.isFocused }
                                    .clickable { reloadTrigger++ }
                                    .border(if (focused) 2.dp else 1.dp, CinematicRed, RoundedCornerShape(20.dp))
                                    .padding(horizontal = 20.dp, vertical = 8.dp))
                        }
                    } else if (filteredChannels.isEmpty()) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.padding(24.dp)
                        ) {
                            Text("No channels found", color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                            var resetFocused by remember { mutableStateOf(false) }
                            val actionLabel = if (searchQuery.isNotBlank() || selectedCategory != "All") "Reset Filters" else "Switch Country"
                            Text(
                                text = actionLabel,
                                color = if (resetFocused) Color.White else TextPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier
                                    .focusRequester(targetCardFocus)
                                    .onFocusChanged { resetFocused = it.isFocused }
                                    .onPreviewKeyEvent { e ->
                                        if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                        when (e.nativeKeyEvent.keyCode) {
                                            KeyEvent.KEYCODE_DPAD_LEFT -> { runCatching { leftNavFocus.requestFocus() }; true }
                                            KeyEvent.KEYCODE_DPAD_RIGHT -> { runCatching { selectedCategoryFocus.requestFocus() }; true }
                                            KeyEvent.KEYCODE_DPAD_UP -> { runCatching { searchFieldFocus.requestFocus() }; true }
                                            else -> false
                                        }
                                    }
                                    .clickable {
                                        if (searchQuery.isNotBlank() || selectedCategory != "All") {
                                            searchQuery = ""
                                            selectedCategory = "All"
                                            focusRestoreNonce++
                                        } else {
                                            showCountryDialog = true
                                        }
                                    }
                                    .clip(RoundedCornerShape(20.dp))
                                    .background(if (resetFocused) CinematicRed else ObsidianCard)
                                    .border(if (resetFocused) 2.dp else 1.dp, CinematicRed, RoundedCornerShape(20.dp))
                                    .padding(horizontal = 20.dp, vertical = 9.dp)
                            )
                        }
                    } else {
                        LazyVerticalGrid(
                            state = gridState,
                            columns = GridCells.Fixed(columnCount),
                            modifier = Modifier.fillMaxSize()
                            .onPreviewKeyEvent { event ->
                                if (event.type != KeyEventType.KeyDown || filteredChannels.isEmpty()) {
                                    return@onPreviewKeyEvent false
                                }
                                val delta = when (event.nativeKeyEvent.keyCode) {
                                    KeyEvent.KEYCODE_PAGE_DOWN,
                                    KeyEvent.KEYCODE_CHANNEL_UP,
                                    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> pageJump
                                    KeyEvent.KEYCODE_PAGE_UP,
                                    KeyEvent.KEYCODE_CHANNEL_DOWN,
                                    KeyEvent.KEYCODE_MEDIA_REWIND -> -pageJump
                                    else -> 0
                                }
                                if (delta != 0) {
                                    val target = (lastFocusedIndex + delta).coerceIn(0, filteredChannels.lastIndex)
                                    lastFocusedIndex = target
                                    lastFocusedChannelKey = channelIdentityKey(filteredChannels[target])
                                    pendingPageTargetIndex = target
                                    focusRestoreNonce++
                                    true
                                } else {
                                    false
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            itemsIndexed(filteredChannels, key = { index, _ -> stableKeys[index] }) { index, channel ->
                                ChannelItemCard(
                                    channel = channel,
                                    isFavorite = channelIdentityKey(channel) in favoriteKeys,
                                    onLongClick = {
                                        val key = channelIdentityKey(channel)
                                        val added = key !in favoriteKeys
                                        favoriteKeys = if (added) favoriteKeys + key else favoriteKeys - key
                                        prefs.edit().putStringSet("favorite_channels", favoriteKeys).apply()
                                        if (added) rememberFavoriteChannels(context, listOf(channel), selectedCountryCode)
                                        else removeLiveFavorite(context, key)
                                        if (!added && selectedCategory == "Favorites") {
                                            lastFocusedIndex = (index - 1).coerceAtLeast(0)
                                            lastFocusedChannelKey = filteredChannels
                                                .getOrNull(if (index > 0) index - 1 else 1)
                                                ?.let { channelIdentityKey(it) }
                                            if (filteredChannels.size == 1) {
                                                runCatching { selectedCategoryFocus.requestFocus() }
                                            } else focusRestoreNonce++
                                        }
                                        android.widget.Toast.makeText(
                                            context,
                                            if (added) "Added to Favorites" else "Removed from Favorites",
                                            android.widget.Toast.LENGTH_SHORT
                                        ).show()
                                    },
                                    modifier = Modifier
                                        .then(if (index == focusTargetIndex) Modifier.focusRequester(targetCardFocus) else Modifier)
                                        .onPreviewKeyEvent { e ->
                                            val code = e.nativeKeyEvent.keyCode
                                            val target = when {
                                                code == KeyEvent.KEYCODE_DPAD_LEFT && index % columnCount == 0 -> leftNavFocus
                                                code == KeyEvent.KEYCODE_DPAD_RIGHT && (index % columnCount == columnCount - 1 || index == filteredChannels.lastIndex) -> selectedCategoryFocus
                                                code == KeyEvent.KEYCODE_DPAD_UP && index < columnCount -> searchFieldFocus
                                                else -> null
                                            }
                                            if (e.type == KeyEventType.KeyDown && target != null) {
                                                runCatching { target.requestFocus() }
                                                true
                                            } else false
                                        },
                                    onFocused = {
                                        lastFocusedIndex = index
                                        lastFocusedChannelKey = channelIdentityKey(channel)
                                    },
                                    onClick = { activePlayingChannel = channel }
                                )
                            }
                        }
                    }
                            }
                        }
                        Box(Modifier.width(1.dp).fillMaxHeight().background(Divide))
                        Column(Modifier.width(164.dp).fillMaxHeight().background(RailFill).padding(10.dp)) {
                            Text(
                                "Categories",
                                color = TextPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                            LazyColumn(Modifier.weight(1f)) {
                                items(categories) { cat ->
                                    val selected = cat == selectedCategory
                                    var focused by remember { mutableStateOf(false) }
                                    val shape = RoundedCornerShape(10.dp)
                                    Row(
                                        Modifier.fillMaxWidth().height(38.dp)
                                            .then(if (selected) Modifier.focusRequester(selectedCategoryFocus) else Modifier)
                                            .onPreviewKeyEvent { e ->
                                                if (e.type == KeyEventType.KeyDown &&
                                                    e.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_DPAD_LEFT
                                                ) { focusGrid(); true } else false
                                            }
                                            .onFocusChanged { focused = it.isFocused }
                                            .clickable {
                                                selectedCategory = cat
                                                lastFocusedChannelKey = null
                                                lastFocusedIndex = 0
                                                uiScope.launch { gridState.scrollToItem(0) }
                                            }
                                            .clip(shape)
                                            .background(if (selected) AppTheme.current.accentSoft else Color.Transparent)
                                            .border(1.5.dp, if (focused) CinematicRed else Color.Transparent, shape),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Box(Modifier.size(3.dp, 20.dp).background(if (selected) CinematicRed else Color.Transparent))
                                        Spacer(Modifier.width(10.dp))
                                        Text(
                                            if (cat == "All") "All \u2022 ${channels.size}" else cat,
                                            fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (selected) TextPrimary else TextSecondary
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                            }

                if (!navOpen) {
                    LeftBezelEdgePill(Modifier.align(Alignment.CenterStart).padding(start = 3.dp))
                }
                if (navProgress > 0.01f) {
                    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f * navProgress)))
                }
                Row(
                    Modifier
                        .fillMaxHeight()
                        .onFocusChanged { navOpen = it.hasFocus }
                        .graphicsLayer { translationX = -(1f - navProgress) * 196.dp.toPx() }
                ) {
                    LeftNavSidebar(
                    active = 1,
                    activeTabFocusRequester = leftNavFocus,
                    itemModifier = Modifier.onPreviewKeyEvent { e ->
                        if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                            focusGrid(); true
                        } else false
                    },
                    onSearch = { onNavigate("search") },
                    onTab = { tab ->
                        when (tab) {
                            0 -> onExit()
                            2 -> onNavigate("favorites")
                            3 -> onNavigate("settings")
                            else -> focusGrid()
                        }
                    },
                    footer = {
                        var focused by remember { mutableStateOf(false) }
                        val pill = RoundedCornerShape(20.dp)
                        Row(
                            Modifier.onPreviewKeyEvent { e ->
                                if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                                    focusGrid(); true
                                } else false
                            }
                                .onFocusChanged { focused = it.isFocused }
                                .clickable { showCountryDialog = true }
                                .clip(pill).background(AppTheme.current.panel)
                                .border(1.dp, if (focused) CinematicRed else AppTheme.current.border, pill)
                                .padding(horizontal = 12.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(AppIcons.Public, "Country", Modifier.size(15.dp), tint = TextSecondary)
                            Spacer(Modifier.width(6.dp))
                            Text(
                                when (selectedCountryCode) { "IN_GEO" -> "IN (GEO)"; "AF" -> "AnyFilm TV"; else -> selectedCountryCode },
                                color = TextPrimary, fontSize = 12.sp
                            )
                        }
                    }
                )
                    Box(Modifier.width(1.dp).fillMaxHeight().background(AppTheme.current.border))
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(Divide))
            Row(
                Modifier.fillMaxWidth().height(42.dp).padding(horizontal = 24.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    filteredChannels.getOrNull(lastFocusedIndex)?.let { ch ->
                        Text(ch.name, color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                        val quality = qualityTag(ch.name)?.let { "  \u2022  $it" }.orEmpty()
                        Text("  \u2022  ${ch.category}  \u2022  Live$quality", color = TextSecondary, fontSize = 12.sp, maxLines = 1)
                    }
                }
                RemoteHintPill("OK", "Watch")
                RemoteHintPill("HOLD OK", "Favorite")
                RemoteHintPill("BACK", "Home")
            }
        }

        if (showSearch) {
            Dialog(onDismissRequest = { showSearch = false }) {
                val field = remember { FocusRequester() }
                LaunchedEffect(Unit) { delay(80); runCatching { field.requestFocus() } }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(ObsidianCard)
                        .border(1.5.dp, AppTheme.current.border, RoundedCornerShape(14.dp))
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = {
                            searchQuery = it
                            lastFocusedChannelKey = null
                            lastFocusedIndex = 0
                        },
                        singleLine = true,
                        placeholder = { Text("Search channels...", color = TextSecondary) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = {
                            showSearch = false
                            focusRestoreNonce++
                        }),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(field)
                            .onPreviewKeyEvent { e ->
                                if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                                    showSearch = false
                                    focusRestoreNonce++
                                    true
                                } else false
                            }
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (searchQuery.isNotEmpty()) {
                            var clearFocused by remember { mutableStateOf(false) }
                            Text(
                                "Clear",
                                color = if (clearFocused) Color.White else TextSecondary,
                                fontSize = 13.sp,
                                modifier = Modifier
                                    .onFocusChanged { clearFocused = it.isFocused }
                                    .clickable {
                                        searchQuery = ""
                                        lastFocusedChannelKey = null
                                        lastFocusedIndex = 0
                                    }
                                    .clip(RoundedCornerShape(8.dp))
                                    .border(if (clearFocused) 2.dp else 1.dp, if (clearFocused) CinematicRed else AppTheme.current.border, RoundedCornerShape(8.dp))
                                    .padding(horizontal = 14.dp, vertical = 6.dp)
                            )
                            Spacer(Modifier.width(10.dp))
                        }
                        var doneFocused by remember { mutableStateOf(false) }
                        Text(
                            "Done",
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .onFocusChanged { doneFocused = it.isFocused }
                                .clickable {
                                    showSearch = false
                                    focusRestoreNonce++
                                }
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (doneFocused) CinematicRed else AppTheme.current.accentSoft)
                                .border(if (doneFocused) 2.dp else 1.dp, CinematicRed, RoundedCornerShape(8.dp))
                                .padding(horizontal = 16.dp, vertical = 6.dp)
                        )
                    }
                }
            }
        }

        if (showCountryDialog) {
            SelectCountryDialog(
                currentSelectedCode = selectedCountryCode,
                onDismiss = { showCountryDialog = false },
                onSelectCountry = { country ->
                    selectedCountryCode = country.code
                    selectedCountryName = country.name
                    selectedCountryFlag = country.flag ?: "🌐"
                    lastFocusedChannelKey = null
                    lastFocusedIndex = 0
                    prefs.edit()
                        .putString("selected_country_code", country.code)
                        .putString("selected_country_name", country.name)
                        .putString("selected_country_flag", country.flag ?: "🌐")
                        .putBoolean("livetv_user_manually_set", true)
                        .apply()
                    showCountryDialog = false
                }
            )
        }

        AnimatedVisibility(
            visible = activePlayingChannel != null,
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            val channel = activePlayingChannel
            if (channel != null) {
                UnifiedLiveTvPlayerDialog(
                    channel = channel,
                    channels = filteredChannels,
                    onSelectChannel = { next ->
                        activePlayingChannel = next
                        lastFocusedChannelKey = channelIdentityKey(next)
                        val idx = filteredChannels.indexOfFirst { channelIdentityKey(it) == lastFocusedChannelKey }
                        if (idx >= 0) lastFocusedIndex = idx
                    },
                    onDismiss = {
                        activePlayingChannel = null
                        focusRestoreNonce++
                    }
                )
            }
        }
    }
}

@kotlin.OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChannelItemCard(
    channel: UnifiedChannel,
    modifier: Modifier = Modifier,
    onFocused: () -> Unit = {},
    isFavorite: Boolean = false,
    onLongClick: () -> Unit = {},
    onClick: () -> Unit
) {
    var isFocused by remember { mutableStateOf(false) }
    var okPressed by remember { mutableStateOf(false) }
    var okHeld by remember { mutableStateOf(false) }
    val zoom by animateFloatAsState(if (isFocused) 1.03f else 1f, tween(120), label = "zoom")
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer {
                scaleX = zoom
                scaleY = zoom
            }
            .onFocusChanged {
                isFocused = it.isFocused
                if (it.isFocused) onFocused()
            }
            .onPreviewKeyEvent { event ->
                val code = event.nativeKeyEvent.keyCode
                if (code != KeyEvent.KEYCODE_MENU && code != KeyEvent.KEYCODE_STAR) return@onPreviewKeyEvent false
                if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) onLongClick()
                true
            }
            // Remote OK: short press plays, hold toggles favourite.
            .onPreviewKeyEvent { event ->
                val code = event.nativeKeyEvent.keyCode
                if (code != KeyEvent.KEYCODE_DPAD_CENTER && code != KeyEvent.KEYCODE_ENTER &&
                    code != KeyEvent.KEYCODE_NUMPAD_ENTER
                ) return@onPreviewKeyEvent false
                if (event.type == KeyEventType.KeyDown) {
                    val repeat = event.nativeKeyEvent.repeatCount
                    if (repeat == 0) {
                        okPressed = true
                        okHeld = false
                    } else if (repeat >= 6 && okPressed && !okHeld) {
                        okHeld = true
                        onLongClick()
                    }
                } else if (event.type == KeyEventType.KeyUp && okPressed) {
                    okPressed = false
                    if (!okHeld) onClick()
                }
                true
            }
            // Touch screens.
            .combinedClickable(onLongClick = onLongClick, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(1.75f).clip(shape)
                .background(if (isFocused) AppTheme.current.cardFocus else ObsidianCard)
                .border(if (isFocused) 2.dp else 1.dp, if (isFocused) CinematicRed else AppTheme.current.border, shape),
            contentAlignment = Alignment.Center
        ) {
            if (!channel.logo.isNullOrBlank()) {
                ChannelLogoImage(channel.logo, channel.name, Modifier.fillMaxSize().padding(18.dp))
            } else {
                Icon(AppIcons.Tv, null, Modifier.size(28.dp), tint = TextSecondary)
            }
            val badge = if (isFavorite) "\u2605" else qualityTag(channel.name)
            badge?.let {
                Text(it, color = Color(0xFFE5E7EB), fontSize = 10.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.align(Alignment.TopEnd).padding(6.dp)
                        .background(Color(0xA6000000), RoundedCornerShape(4.dp))
                        .border(1.dp, AppTheme.current.border, RoundedCornerShape(4.dp))
                        .padding(horizontal = 5.dp, vertical = 1.dp))
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            channel.name, fontSize = 13.sp, fontWeight = FontWeight.Medium,
            color = if (isFocused) TextPrimary else Color(0xFFD1D5DB),
            maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

/** Only reports a quality that the channel name itself states. */
private fun qualityTag(name: String): String? =
    Regex("\\b(4K|FHD|HD)\\b", RegexOption.IGNORE_CASE).find(name)?.value?.uppercase()
