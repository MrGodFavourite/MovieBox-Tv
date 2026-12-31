package com.moviebox.tv.livetv

import android.content.Context
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.ui.graphics.graphicsLayer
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
    placeholderColor: Color = Color(0xFF1E1E22),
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

private fun channelIdentityKey(channel: UnifiedChannel): String =
    "${channel.id}|${channel.streamUrl}|${channel.name}"

@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalComposeUiApi::class)
@Composable
fun LiveTvScreen(onExit: () -> Unit = {}) {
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
        val isMemValid = (System.currentTimeMillis() - memTime) <= CHANNELS_CACHE_EXPIRY_MS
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

    val hasFavorites = remember(channels, favoriteKeys) {
        channels.any { channelIdentityKey(it) in favoriteKeys }
    }
    // Don't leave the user on an empty tab after removing the last favourite.
    LaunchedEffect(hasFavorites) {
        if (!hasFavorites && selectedCategory == "Favorites") selectedCategory = "All"
    }

    val categories = remember(channels, hasFavorites) {
        val list = mutableListOf("All")
        if (hasFavorites) list.add("Favorites")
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

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianDark)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 10.dp)
        ) {
            // Header: Back + Title + Count + Country Picker
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    var backFocused by remember { mutableStateOf(false) }
                    IconButton(
                        onClick = onExit,
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(ObsidianCard)
                            .onFocusChanged { backFocused = it.isFocused }
                            .border(
                                width = if (backFocused) 2.dp else 0.dp,
                                color = if (backFocused) CinematicRed else Color.Transparent,
                                shape = CircleShape
                            )
                    ) {
                        Icon(
                            imageVector = Icons.Filled.ArrowBack,
                            contentDescription = "Back",
                            tint = TextPrimary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    Box(
                        modifier = Modifier
                            .width(4.dp)
                            .height(20.dp)
                            .background(CinematicRed, RoundedCornerShape(2.dp))
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Live TV",
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        color = TextPrimary
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "${channels.size} channels",
                        fontSize = 13.sp,
                        color = TextSecondary
                    )
                }

                var countryPillFocused by remember { mutableStateOf(false) }
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(ObsidianCard)
                        .onFocusChanged { countryPillFocused = it.isFocused }
                        .border(
                            width = if (countryPillFocused) 2.dp else 0.dp,
                            color = if (countryPillFocused) CinematicRed else Color.Transparent,
                            shape = RoundedCornerShape(20.dp)
                        )
                        .clickable { showCountryDialog = true }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (selectedCountryCode == "AF") {
                        AsyncImage(
                            model = appIcon ?: com.moviebox.tv.R.drawable.icon,
                            contentDescription = "AnyFilm TV",
                            modifier = Modifier.size(16.dp).clip(CircleShape),
                            contentScale = ContentScale.Crop
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "AF",
                            color = TextPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    } else {
                        Icon(
                            imageVector = AppIcons.Public,
                            contentDescription = "Country",
                            tint = TextSecondary,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(text = selectedCountryFlag, fontSize = 14.sp)
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = if (selectedCountryCode == "IN_GEO") "IN (GEO)" else selectedCountryCode,
                            color = TextPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            // Search Box (D-pad Right reaches Clear button; Up/Down exit cleanly)
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .focusRequester(searchFieldFocus)
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (event.nativeKeyEvent.keyCode) {
                            KeyEvent.KEYCODE_DPAD_DOWN -> {
                                if (categories.size > 1) {
                                    runCatching { selectedCategoryFocus.requestFocus() }
                                } else {
                                    focusManager.moveFocus(FocusDirection.Down)
                                }
                                true
                            }
                            KeyEvent.KEYCODE_DPAD_UP -> {
                                focusManager.moveFocus(FocusDirection.Up)
                                true
                            }
                            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                                if (searchQuery.isNotEmpty()) {
                                    runCatching { clearSearchFocus.requestFocus() }
                                    true
                                } else {
                                    false
                                }
                            }
                            KeyEvent.KEYCODE_DPAD_LEFT -> {
                                if (searchQuery.isEmpty()) {
                                    focusManager.moveFocus(FocusDirection.Left)
                                    true
                                } else {
                                    false
                                }
                            }
                            else -> false
                        }
                    },
                placeholder = { Text("Search channel...", color = TextSecondary, fontSize = 13.sp) },
                leadingIcon = {
                    Icon(Icons.Filled.Search, contentDescription = "Search", tint = TextSecondary, modifier = Modifier.size(20.dp))
                },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        var clearFocused by remember { mutableStateOf(false) }
                        IconButton(
                            onClick = {
                                searchQuery = ""
                                runCatching { searchFieldFocus.requestFocus() }
                            },
                            modifier = Modifier
                                .focusRequester(clearSearchFocus)
                                .onFocusChanged { clearFocused = it.isFocused }
                                .border(
                                    width = if (clearFocused) 2.dp else 0.dp,
                                    color = if (clearFocused) CinematicRed else Color.Transparent,
                                    shape = CircleShape
                                )
                        ) {
                            Icon(Icons.Filled.Close, contentDescription = "Clear", tint = TextSecondary)
                        }
                    }
                },
                singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = CinematicRed,
                    unfocusedBorderColor = ObsidianCard,
                    focusedContainerColor = ObsidianCard,
                    unfocusedContainerColor = ObsidianCard,
                    focusedTextColor = TextPrimary,
                    unfocusedTextColor = TextPrimary
                ),
                shape = RoundedCornerShape(12.dp)
            )

            // Category Tabs Bar (selected chip holds selectedCategoryFocus for reliable Up navigation from grid)
            if (categories.size > 1) {
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(categories, key = { it }) { cat ->
                        val isSelected = selectedCategory == cat
                        var catFocused by remember { mutableStateOf(false) }
                        Box(
                            modifier = Modifier
                                .then(if (isSelected) Modifier.focusRequester(selectedCategoryFocus) else Modifier)
                                .clip(RoundedCornerShape(20.dp))
                                .background(if (isSelected) CinematicRed else ObsidianCard)
                                .onFocusChanged { catFocused = it.isFocused }
                                .border(
                                    width = if (catFocused) 2.dp else 0.dp,
                                    color = if (catFocused) Color.White else Color.Transparent,
                                    shape = RoundedCornerShape(20.dp)
                                )
                                .clickable {
                                    selectedCategory = cat
                                    lastFocusedChannelKey = null
                                    lastFocusedIndex = 0
                                    uiScope.launch { gridState.scrollToItem(0) }
                                }
                                .padding(horizontal = 16.dp, vertical = 7.dp)
                        ) {
                            Text(
                                text = cat,
                                fontSize = 12.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                color = if (isSelected) Color.White else TextSecondary
                            )
                        }
                    }
                }
            }

            // Main Channel List / Grid
            if (isLoading) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = CinematicRed, modifier = Modifier.size(36.dp))
                        Spacer(modifier = Modifier.height(12.dp))
                        Text("Loading $selectedCountryName channels...", color = TextSecondary, fontSize = 14.sp)
                    }
                }
            } else if (errorMessage != null) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                        Icon(AppIcons.ErrorOutline, contentDescription = null, tint = CinematicRed, modifier = Modifier.size(46.dp))
                        Spacer(modifier = Modifier.height(8.dp))
                        Text("Could Not Load Channels", color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        Text(errorMessage ?: "", color = TextSecondary, fontSize = 13.sp, textAlign = TextAlign.Center)
                        Spacer(modifier = Modifier.height(16.dp))
                        var retryFocused by remember { mutableStateOf(false) }
                        Button(
                            onClick = { reloadTrigger++ },
                            colors = ButtonDefaults.buttonColors(containerColor = CinematicRed),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier
                                .focusRequester(errorRetryFocus)
                                .onFocusChanged { retryFocused = it.isFocused }
                                .border(
                                    width = if (retryFocused) 2.5.dp else 0.dp,
                                    color = if (retryFocused) Color.White else Color.Transparent,
                                    shape = RoundedCornerShape(8.dp)
                                )
                        ) {
                            Text("Retry")
                        }
                    }
                }
            } else if (filteredChannels.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(AppIcons.TvOff, contentDescription = null, tint = TextSecondary, modifier = Modifier.size(46.dp))
                        Spacer(modifier = Modifier.height(8.dp))
                        Text("No channels found", color = TextSecondary, fontSize = 15.sp)
                    }
                }
            } else {
                // Fast paging (PageUp/PageDown, CH+/CH-, FF/Rew) + stable keys + exact top-row Up to selected category
                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    val columnCount = if (isTv) {
                        ((maxWidth - 24.dp + 8.dp) / 158.dp).toInt().coerceAtLeast(1)
                    } else {
                        3
                    }
                    val pageJump = (columnCount * 3).coerceAtLeast(9)
                    LazyVerticalGrid(
                        state = gridState,
                        columns = GridCells.Fixed(columnCount),
                        modifier = Modifier
                            .fillMaxSize()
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
                        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 80.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        itemsIndexed(
                            items = filteredChannels,
                            key = { index, _ -> stableKeys[index] }
                        ) { index, channel ->
                            val isTargetCard = index == focusTargetIndex
                            val isTopRow = index < columnCount
                        ChannelItemCard(
                            channel = channel,
                            isFavorite = channelIdentityKey(channel) in favoriteKeys,
                            onLongClick = {
                                val key = channelIdentityKey(channel)
                                val added = key !in favoriteKeys
                                favoriteKeys = if (added) favoriteKeys + key else favoriteKeys - key
                                prefs.edit().putStringSet("favorite_channels", favoriteKeys).apply()
                                lastFocusedIndex = index
                                lastFocusedChannelKey = key
                                if (!added && selectedCategory == "Favorites") {
                                    lastFocusedIndex = (index - 1).coerceAtLeast(0)
                                    lastFocusedChannelKey = filteredChannels
                                        .getOrNull(if (index > 0) index - 1 else 1)
                                        ?.let { channelIdentityKey(it) }
                                    focusRestoreNonce++
                                }
                                android.widget.Toast.makeText(
                                    context,
                                    if (added) "Added to Favorites" else "Removed from Favorites",
                                    android.widget.Toast.LENGTH_SHORT
                                ).show()
                            },
                            modifier = Modifier
                                .then(if (isTargetCard) Modifier.focusRequester(targetCardFocus) else Modifier)
                                .then(
                                    if (isTopRow) {
                                        Modifier.focusProperties {
                                            up = if (categories.size > 1) selectedCategoryFocus else searchFieldFocus
                                        }
                                    } else {
                                        Modifier
                                    }
                                ),
                            onFocused = {
                                lastFocusedIndex = index
                                lastFocusedChannelKey = channelIdentityKey(channel)
                            },
                            onClick = {
                                lastFocusedIndex = index
                                lastFocusedChannelKey = channelIdentityKey(channel)
                                activePlayingChannel = channel
                            }
                        )
                        }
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
    val zoom by animateFloatAsState(if (isFocused) 1.06f else 1f, tween(120), label = "zoom")
    Card(
        modifier = modifier
            .fillMaxWidth()
            .height(125.dp)
            .graphicsLayer {
                scaleX = zoom
                scaleY = zoom
            }
            .onFocusChanged {
                isFocused = it.isFocused
                if (it.isFocused) onFocused()
            }
            .border(
                width = if (isFocused) 2.5.dp else 0.dp,
                color = if (isFocused) CinematicRed else Color.Transparent,
                shape = RoundedCornerShape(12.dp)
            )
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
        colors = CardDefaults.cardColors(
            containerColor = if (isFocused) Color(0xFF252530) else ObsidianCard
        ),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color.Black.copy(alpha = 0.2f)),
                contentAlignment = Alignment.Center
            ) {
                if (!channel.logo.isNullOrBlank()) {
                    ChannelLogoImage(
                        logoUrl = channel.logo,
                        contentDescription = channel.name,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(4.dp),
                        contentScale = ContentScale.Fit
                    )
                } else {
                    Icon(
                        imageVector = AppIcons.Tv,
                        contentDescription = null,
                        tint = TextSecondary,
                        modifier = Modifier.size(28.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            Text(
                text = if (isFavorite) "★ ${channel.name}" else channel.name,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}
