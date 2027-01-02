package com.moviebox.tv.nativeui

import com.moviebox.tv.livetv.ChannelLogoImage
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.animateScrollBy
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.toArgb
import com.moviebox.tv.APP_THEMES
import com.moviebox.tv.AppTheme
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import com.moviebox.tv.AppIcons
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Precision
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// All sizes below are pixels of the 2576x1449 design pictures.
private const val DESIGN_WIDTH = 2576f
private val HOURS_REGEX = Regex("(\\d+)\\s*h")
private val MINUTES_REGEX = Regex("(\\d+)\\s*m")
private val SHAPE_CARD = RoundedCornerShape(22.dp)
private val SHAPE_POSTER = RoundedCornerShape(18.dp)
private val SHAPE_CHIP = RoundedCornerShape(9.dp)
private val SHAPE_STREAM_BAR = RoundedCornerShape(3.dp)

private val Cyan: Color get() = AppTheme.current.accent
private val Red: Color get() = AppTheme.current.accent
private val Panel: Color get() = AppTheme.current.panel
private val Line: Color get() = AppTheme.current.border
private val Grey: Color get() = AppTheme.current.textDim
private val Dim: Color get() = AppTheme.current.textMuted

@Composable
fun NativeRoot(ui: NativeUi) {
    val state = ui.state
    if (!state.visible) return
    val widthPx = LocalContext.current.resources.displayMetrics.widthPixels
    val settings = ui.settings
    // Settings uses a 960dp-wide canvas to match Live TV; other screens use the design canvas.
    val canvas = if (settings != null && ui.menu == null) 960f else DESIGN_WIDTH
    if (settings != null && ui.menu == null) {
        CompositionLocalProvider(LocalDensity provides Density(widthPx / canvas, 1f)) { SettingsScreen(ui, settings) }
    }
    CompositionLocalProvider(LocalDensity provides Density(widthPx / DESIGN_WIDTH, 1f)) {
        Box(Modifier.fillMaxSize().background(if (settings != null) Color.Transparent else AppTheme.current.base)) {
            val menu = ui.menu
            when {
                menu != null -> MenuScreen(ui, state, menu)
                settings != null -> Unit
                state.onDetails -> state.details?.let { DetailsScreen(ui, state, it) }
                else -> HomeScreen(ui, state)
            }
            AnimatedVisibility(
                visible = state.popup != null,
                enter = fadeIn(tween(150)) + scaleIn(tween(170, easing = FastOutSlowInEasing), initialScale = 0.95f),
                exit = fadeOut(tween(120)) + scaleOut(tween(120), targetScale = 0.97f)
            ) {
                state.popup?.let { PopupScreen(ui, it) }
            }
            Banner(state)
        }
    }
}

@Composable
private fun BoxScope.Banner(state: UiState) {
    val text = when {
        state.resolving -> "Preparing playback…"
        state.download != null -> state.download
        else -> state.message
    }
    val t = AppTheme.current
    val isBusy = state.resolving || state.loading || state.details?.fetching == true || state.download != null
    AnimatedVisibility(
        visible = text != null,
        enter = fadeIn(tween(160)) + slideInVertically(tween(180, easing = FastOutSlowInEasing)) { -it / 2 },
        exit = fadeOut(tween(140)) + slideOutVertically(tween(140)) { -it / 2 },
        modifier = Modifier.align(Alignment.TopCenter).padding(top = 24.dp)
    ) {
        val pulse = if (isBusy) {
            val inf = rememberInfiniteTransition(label = "bannerPulse")
            inf.animateFloat(
                initialValue = 0.35f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(650, easing = FastOutSlowInEasing), RepeatMode.Reverse),
                label = "bannerDot"
            ).value
        } else 1f
        Row(
            modifier = Modifier
                .panel(40, t.panel.copy(alpha = 0.97f), t.accent, 2)
                .padding(horizontal = 34.dp, vertical = 15.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier
                    .size(14.dp)
                    .clip(CircleShape)
                    .background(t.accent.copy(alpha = pulse))
            )
            Spacer(Modifier.width(18.dp))
            Text(
                text.orEmpty(),
                color = t.text,
                fontSize = 28.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 2
            )
        }
    }
}

@Composable
private fun PopupScreen(ui: NativeUi, popup: Popup) {
    val t = AppTheme.current
    Box(Modifier.fillMaxSize().background(Color(0xD9000000)), contentAlignment = Alignment.Center) {
        Column(Modifier.width(1420.dp).panel(32, t.rail, t.border, 3).padding(42.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp, 46.dp).clip(RoundedCornerShape(5.dp)).background(t.accent))
                Spacer(Modifier.width(22.dp))
                Text(popup.title, color = t.text, fontSize = 44.sp, fontWeight = FontWeight.Bold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.height(26.dp))
            if (popup.tabs.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    popup.tabs.forEachIndexed { i, tab ->
                        Text(tab, color = if (i == popup.tab) t.onAccent else t.text, fontSize = 28.sp,
                            fontWeight = if (i == popup.tab) FontWeight.SemiBold else FontWeight.Normal,
                            modifier = Modifier.panel(30, if (i == popup.tab) t.accent else t.card, t.border, 2)
                                .padding(horizontal = 28.dp, vertical = 10.dp))
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
            if (popup.isText) PopupText(ui, popup.lines) else PopupList(popup)
        }
    }
}

@Composable
private fun PopupList(popup: Popup) {
    val t = AppTheme.current
    val isThemePicker = popup.title.contains("Theme", ignoreCase = true)
    val selected = popup.selected.coerceIn(0, (popup.rows.size - 1).coerceAtLeast(0))
    val list = rememberLazyListState()
    LaunchedEffect(selected, popup.rows.size) {
        if (popup.rows.isNotEmpty()) list.scrollToItem((selected - 3).coerceAtLeast(0))
    }
    LazyColumn(state = list, modifier = Modifier.heightIn(max = 820.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        itemsIndexed(popup.rows, key = { i, item -> "$i:${item.label}" }) { i, item ->
            val on = i == selected
            val themeSwatch = if (isThemePicker) APP_THEMES.firstOrNull { it.id.equals(item.label, ignoreCase = true) } else null
            val rowBg by animateColorAsState(if (on) t.accentSoft else Color.Transparent, tween(130), label = "popBg")
            val rowBorder by animateColorAsState(if (on) t.accent else Color.Transparent, tween(130), label = "popBorder")
            Row(
                Modifier.fillMaxWidth()
                    .panel(18, rowBg, rowBorder, 4)
                    .padding(horizontal = 30.dp, vertical = 18.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (themeSwatch != null) {
                    Box(
                        Modifier.size(34.dp).clip(CircleShape)
                            .background(themeSwatch.base)
                            .border(4.dp, themeSwatch.accent, CircleShape)
                    )
                    Spacer(Modifier.width(22.dp))
                }
                Text(item.label, color = t.text, fontSize = 34.sp,
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (item.value.isNotEmpty()) {
                    Spacer(Modifier.width(30.dp))
                    Text(item.value, color = if (on) t.accent else t.textDim, fontSize = 30.sp, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 700.dp))
                }
            }
        }
    }
}

@Composable
private fun PopupText(ui: NativeUi, lines: List<String>) {
    val scroll = rememberScrollState()
    val step = (150 * LocalDensity.current.density).toInt().coerceAtLeast(1)
    val wanted = ui.popupScroll
    LaunchedEffect(wanted) {
        // Do not let extra Down presses pile up past the end.
        val max = scroll.maxValue
        if (max != Int.MAX_VALUE && wanted > (max + step - 1) / step) {
            ui.popupScroll = (max + step - 1) / step
        } else {
            scroll.animateScrollTo(wanted * step)
        }
    }
    Column(Modifier.fillMaxWidth().heightIn(max = 850.dp).verticalScroll(scroll)) {
        lines.forEach { Text(it, color = Color(0xFFD4D4DA), fontSize = 30.sp, lineHeight = 44.sp) }
    }
}

private fun Modifier.at(x: Int, y: Int) = offset(x = x.dp, y = y.dp)

private fun Modifier.panel(radius: Int, fill: Color = Panel, stroke: Color = Line, width: Int = 2) =
    clip(RoundedCornerShape(radius.dp))
        .background(fill)
        .border(width.dp, stroke, RoundedCornerShape(radius.dp))

/** Posters are decoded at card size in 16-bit colour to keep memory low on TV boxes. */
@Composable
private fun Poster(source: String?, width: Int, height: Int, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val density = LocalDensity.current.density
    Box(modifier.size(width.dp, height.dp).background(AppTheme.current.card)) {
        if (source != null) {
            val request = remember(source, width, height, density) {
                ImageRequest.Builder(context)
                    .data(if (source.startsWith("/")) File(source) else source)
                    .memoryCacheKey(source)
                    .diskCacheKey(source)
                    .size((width * density).toInt(), (height * density).toInt())
                    .precision(Precision.INEXACT)
                    .bitmapConfig(Bitmap.Config.RGB_565)
                    .crossfade(false)
                    .build()
            }
            AsyncImage(request, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
    }
}

// ---------- Home (design 1) ----------

@Composable
private fun HomeScreen(ui: NativeUi, state: UiState) {
    val home = state.home ?: return
    val t = AppTheme.current
    val rows = remember(home, state.showHistory, state.showFavorites, state.showLiveFavoritesOnHome, state.liveFavorites) {
        homeRows(home, state.showHistory, state.showFavorites, state.showLiveFavoritesOnHome, state.liveFavorites)
    }
    val cursor = ui.home
    val row = cursor.row.coerceAtMost(rows.size - 1)
    val inSidebar = row < 0 || rows.isEmpty()
    val favoritesView = home.query.equals("/favorites", ignoreCase = true)
    val activeNav = if (favoritesView) 2 else 0
    val railProgress by animateFloatAsState(if (inSidebar) 1f else 0f, tween(160), label = "homeRail")

    // Full-width widescreen poster canvas (2576dp — fits 6 posters across cleanly).
    Box(Modifier.at(0, 0).size(2576.dp, 1326.dp).background(t.base).clipToBounds()) {
        if (rows.isEmpty()) {
            if (state.loading) {
                HomeLoadingSkeleton(t)
            } else {
                Text(
                    home.error ?: "Search for a movie or series to start.",
                    color = t.textDim, fontSize = 34.sp, modifier = Modifier.at(560, 180)
                )
            }
        }
        val first = row.coerceAtLeast(0)
        // Short slide when moving between rows. It only moves a layer, so nothing is composed twice.
        val previous = remember { intArrayOf(first) }
        val slide = remember(first) {
            Animatable((first - previous[0]).coerceIn(-1, 1).toFloat()).also { previous[0] = first }
        }
        LaunchedEffect(slide) { slide.animateTo(0f, tween(180)) }
        Box(Modifier.fillMaxSize().graphicsLayer { translationY = slide.value * 60.dp.toPx() }) {
            // Keyed by row kind so each row keeps its own scroll position when rows shift.
            rows.getOrNull(first)?.let { key(it.kind) { CardRow(it, 54, cursor.cols[it.kind] ?: 0, !inSidebar && row == first) } }
            rows.getOrNull(first + 1)?.let { key(it.kind) { CardRow(it, 682, cursor.cols[it.kind] ?: 0, !inSidebar && row == first + 1) } }
        }

        // Subtle glowing edge indicator when the left bezel is auto-hidden
        if (!inSidebar) {
            Box(
                Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 10.dp)
                    .size(10.dp, 148.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(t.accent.copy(alpha = 0.72f))
            )
        }

        // Auto-hiding Left Navigation Bezel overlay (GPU translation only — zero relayout cost)
        if (railProgress > 0.01f) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f * railProgress)))
            Row(
                Modifier
                    .size(514.dp, 1326.dp)
                    .graphicsLayer { translationX = -(1f - railProgress) * 520.dp.toPx() }
            ) {
                Column(Modifier.size(510.dp, 1326.dp).background(t.rail)) {
                    Row(
                        Modifier.fillMaxWidth().height(160.dp).padding(horizontal = 48.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "MOVIEBOX",
                            color = t.text,
                            fontSize = 44.sp,
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = 1.sp
                        )
                        Spacer(Modifier.width(18.dp))
                        Box(Modifier.size(16.dp).clip(CircleShape).background(t.accent))
                    }
                    Box(Modifier.fillMaxWidth().height(2.dp).background(t.divide))
                    Column(Modifier.weight(1f).fillMaxWidth().padding(32.dp)) {
                        val searchFocused = inSidebar && cursor.top == 0
                        Row(
                            Modifier.fillMaxWidth().height(102.dp)
                                .panel(51, if (searchFocused) t.cardFocus else t.card, if (searchFocused) t.accent else t.border, if (searchFocused) 5 else 2)
                                .padding(horizontal = 32.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Outlined.Search, null, tint = if (searchFocused) t.text else t.textDim, modifier = Modifier.size(40.dp))
                            Spacer(Modifier.width(20.dp))
                            Text(
                                home.query.takeUnless { it.isEmpty() || favoritesView } ?: "Search",
                                color = if (searchFocused) t.text else t.textDim,
                                fontSize = 33.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(Modifier.height(36.dp))
                        val navItems = listOf(
                            "${state.provider} ▾" to AppIcons.Movie,
                            "Live TV" to AppIcons.Tv,
                            "Favorites" to AppIcons.StarOutline,
                            "Settings" to Icons.Outlined.Settings
                        )
                        navItems.forEachIndexed { i, (label, navIcon) ->
                            val selected = i == activeNav
                            val focused = inSidebar && cursor.top == i + 1
                            val itemShape = RoundedCornerShape(26.dp)
                            Row(
                                Modifier.padding(bottom = 16.dp).fillMaxWidth().height(110.dp)
                                    .clip(itemShape)
                                    .background(if (selected) t.accentSoft else if (focused) t.cardFocus else Color.Transparent)
                                    .border(4.dp, if (focused) t.accent else Color.Transparent, itemShape),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    Modifier.size(8.dp, 58.dp)
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(if (selected) t.accent else Color.Transparent)
                                )
                                Spacer(Modifier.width(26.dp))
                                Icon(
                                    navIcon,
                                    null,
                                    tint = if (selected) t.accent else if (focused) t.text else t.textDim,
                                    modifier = Modifier.size(46.dp)
                                )
                                Spacer(Modifier.width(26.dp))
                                Text(
                                    label,
                                    color = if (selected || focused) t.text else t.textDim,
                                    fontSize = 34.sp,
                                    fontWeight = if (selected || focused) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
                Box(Modifier.size(4.dp, 1326.dp).background(t.border))
            }
        }
    }

    val active = if (inSidebar) null else rows.getOrNull(row)
    val card = active?.cards?.getOrNull((cursor.cols[active.kind] ?: 0).coerceAtMost(active.cards.size - 1))
    Box(Modifier.at(0, 1326).size(2576.dp, 2.dp).background(t.divide))
    Row(
        Modifier.at(0, 1328).size(2576.dp, 121.dp).background(t.mantle).padding(start = 68.dp, end = 68.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (card != null) {
            Text(card.title.uppercase(), color = t.text, fontSize = 32.sp, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            val meta = listOfNotNull(
                card.year.ifEmpty { null },
                card.duration,
                card.genres?.ifEmpty { null },
                if (card.provider == LIVE_TV_CARD) "Live TV" else if (card.series && card.season > 0) "S${card.season} E${card.episode}" else if (card.series) "Series" else "Movie"
            )
            meta.forEach { Text("   •   $it", color = t.textDim, fontSize = 29.sp, maxLines = 1) }
        }
        Spacer(Modifier.weight(1f))
        Hint("OK", "Play")
        Spacer(Modifier.width(24.dp))
        Hint("HOLD OK", "Quick Menu")
    }
}

@Composable
private fun Hint(key: String, label: String) {
    val t = AppTheme.current
    Row(
        Modifier.height(66.dp).panel(33, t.panel, t.border, 2).padding(horizontal = 28.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(key, color = t.accent, fontSize = 22.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.border(2.dp, t.border, RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 2.dp))
        Spacer(Modifier.width(16.dp))
        Text(label, color = t.text, fontSize = 28.sp)
    }
}

@Composable
private fun CardRow(data: HomeRow, y: Int, selected: Int, focused: Boolean) {
    val index = selected.coerceIn(0, data.cards.size - 1)
    val list = rememberLazyListState(initialFirstVisibleItemIndex = (index - 1).coerceAtLeast(0))
    val density = LocalDensity.current
    val spacingPx = with(density) { 46.dp.roundToPx() }
    val posterWidthPx = with(density) { 344.dp.roundToPx() }
    val liveWidthPx = with(density) { 420.dp.roundToPx() }
    fun itemOffsetPx(upto: Int): Int {
        var total = 0
        val limit = upto.coerceIn(0, data.cards.size)
        for (idx in 0 until limit) {
            total += (if (data.cards[idx].provider == LIVE_TV_CARD) liveWidthPx else posterWidthPx) + spacingPx
        }
        return total
    }
    LaunchedEffect(data.kind, index, data.cards.size) {
        val target = itemOffsetPx((index - 1).coerceAtLeast(0))
        val current = itemOffsetPx(list.firstVisibleItemIndex) + list.firstVisibleItemScrollOffset
        list.animateScrollBy((target - current).toFloat(), tween(180, easing = LinearOutSlowInEasing))
    }
    Text(data.title, color = AppTheme.current.text, fontSize = 40.sp, fontWeight = FontWeight.SemiBold,
        maxLines = 1, modifier = Modifier.at(64, y))
    val allLive = data.cards.all { it.provider == LIVE_TV_CARD }
    LazyRow(
        state = list,
        modifier = Modifier.at(0, y + 54).size(2576.dp, if (allLive) 364.dp else 548.dp),
        contentPadding = PaddingValues(horizontal = 64.dp, vertical = 26.dp),
        horizontalArrangement = Arrangement.spacedBy(46.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        itemsIndexed(data.cards, key = { i, card -> "${data.kind.id}:$i:${card.title}:${card.year}" }) { i, card ->
            val on = focused && i == index
            val shape = SHAPE_CARD
            val zoom = animateFloatAsState(if (on) 1.07f else 1f, tween(160, easing = FastOutSlowInEasing), label = "zoom")
            val borderCol by animateColorAsState(if (on) Cyan else Line, tween(140), label = "cardBorder")
            val live = card.provider == LIVE_TV_CARD
            if (live) {
                // Match Live TV channel cards (1.75:1 landscape tile + channel name below).
                Column(
                    modifier = Modifier.width(420.dp)
                        .graphicsLayer { scaleX = zoom.value; scaleY = zoom.value },
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        Modifier.size(420.dp, 240.dp)
                            .clip(shape)
                            .background(if (on) AppTheme.current.cardFocus else AppTheme.current.card)
                            .border(if (on) 6.dp else 2.dp, borderCol, shape),
                        contentAlignment = Alignment.Center
                    ) {
                        if (!card.image.isNullOrBlank()) {
                            ChannelLogoImage(
                                logoUrl = card.image,
                                contentDescription = card.title,
                                modifier = Modifier.fillMaxSize().padding(34.dp),
                                placeholderColor = Color.Transparent
                            )
                        } else {
                            Icon(AppIcons.Tv, null, Modifier.size(72.dp), tint = Grey)
                        }
                        Badge("LIVE", Modifier.align(Alignment.TopEnd).padding(14.dp))
                    }
                    Spacer(Modifier.height(16.dp))
                    Text(
                        card.title,
                        color = if (on) AppTheme.current.text else AppTheme.current.textDim,
                        fontSize = 30.sp,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            } else {
                Box(
                    Modifier.size(344.dp, 492.dp)
                        // Read inside the layer block so each frame redraws without recomposing.
                        .graphicsLayer { scaleX = zoom.value; scaleY = zoom.value }
                        .clip(shape)
                        .border(if (on) 6.dp else 2.dp, borderCol, shape)
                        .padding(2.dp)
                ) {
                    Poster(card.image, 344, 492, Modifier.clip(SHAPE_POSTER))
                    if (card.image == null) {
                        Text(card.title, color = Color.White, fontSize = 30.sp, textAlign = TextAlign.Center,
                            modifier = Modifier.align(Alignment.Center).padding(20.dp))
                    }
                    if (on) {
                        Box(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(160.dp)
                                .background(
                                    Brush.verticalGradient(
                                        listOf(Color.Transparent, Color(0xD8000000))
                                    )
                                )
                        )
                        if (card.progress == null) {
                            Column(
                                Modifier
                                    .align(Alignment.BottomStart)
                                    .fillMaxWidth()
                                    .padding(horizontal = 18.dp, vertical = 16.dp)
                            ) {
                                Text(
                                    card.title,
                                    color = Color.White,
                                    fontSize = 24.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    lineHeight = 30.sp
                                )
                                if (card.year.isNotBlank()) {
                                    Text(
                                        card.year,
                                        color = Color(0xFFD0D0D8),
                                        fontSize = 20.sp,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                        card.rating?.let {
                            Badge("★ $it", Modifier.align(Alignment.TopEnd).padding(16.dp))
                        }
                    }
                    card.progress?.let { p ->
                        Box(
                            Modifier.align(Alignment.BottomCenter).padding(start = 22.dp, end = 22.dp, bottom = 22.dp)
                                .fillMaxWidth().height(9.dp).clip(RoundedCornerShape(5.dp)).background(Color(0xAA000000))
                        ) {
                            Box(Modifier.fillMaxHeight().fillMaxWidth((p / 100f).coerceIn(0f, 1f)).background(AppTheme.current.accent))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Badge(text: String, modifier: Modifier) {
    Text(text, color = Color.White, fontSize = 27.sp, fontWeight = FontWeight.Bold,
        modifier = modifier.panel(10, AppTheme.current.panel.copy(alpha = 0.88f)).padding(horizontal = 14.dp, vertical = 5.dp))
}

@Composable
private fun HomeLoadingSkeleton(t: com.moviebox.tv.ThemeSpec) {
    val inf = rememberInfiniteTransition(label = "homeSkel")
    val alpha by inf.animateFloat(
        initialValue = 0.30f,
        targetValue = 0.72f,
        animationSpec = infiniteRepeatable(tween(750, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "homeSkelAlpha"
    )
    val shimmer = t.cardFocus.copy(alpha = alpha)
    Column(Modifier.at(64, 58)) {
        Box(Modifier.size(380.dp, 42.dp).clip(RoundedCornerShape(12.dp)).background(shimmer))
        Spacer(Modifier.height(34.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(46.dp)) {
            repeat(6) {
                Box(
                    Modifier
                        .size(344.dp, 492.dp)
                        .clip(RoundedCornerShape(22.dp))
                        .background(shimmer)
                        .border(2.dp, t.border.copy(alpha = 0.5f), RoundedCornerShape(22.dp))
                )
            }
        }
        Spacer(Modifier.height(64.dp))
        Box(Modifier.size(290.dp, 38.dp).clip(RoundedCornerShape(12.dp)).background(shimmer))
        Spacer(Modifier.height(30.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(46.dp)) {
            repeat(6) {
                Box(
                    Modifier
                        .size(344.dp, 492.dp)
                        .clip(RoundedCornerShape(22.dp))
                        .background(shimmer.copy(alpha = alpha * 0.75f))
                )
            }
        }
    }
}

// ---------- Details (design 2) ----------

@Composable
private fun DetailsScreen(ui: NativeUi, state: UiState, d: Details) {
    val cursor = ui.details
    val t = AppTheme.current
    Box(Modifier.fillMaxWidth().height(480.dp).background(Brush.verticalGradient(listOf(t.heroTint, t.base))))
    Row(Modifier.at(1940, 44), verticalAlignment = Alignment.CenterVertically) {
        Text("MOVIEBOX", color = t.text, fontSize = 40.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 1.sp)
        Spacer(Modifier.width(14.dp))
        Box(Modifier.size(14.dp).clip(CircleShape).background(t.accent))
        Spacer(Modifier.width(34.dp))
        val timeFmt = remember { SimpleDateFormat("h:mm a", Locale.US) }
        Text(remember(state) { timeFmt.format(Date()) },
            color = t.textDim, fontSize = 31.sp)
    }

    Poster(d.image, 533, 802, Modifier.at(109, 108).panel(28, t.card, t.border, 3))

    Text(d.title.uppercase(), color = t.text, fontSize = 84.sp, fontWeight = FontWeight.ExtraBold,
        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.at(752, 104).width(1716.dp))

    Row(Modifier.at(752, 224), horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically) {
        if (d.provider.isNotBlank()) {
            Text(
                d.provider.uppercase(),
                color = t.accent,
                fontSize = 25.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                modifier = Modifier.panel(12, t.accentSoft, t.accent, 2).padding(horizontal = 20.dp, vertical = 8.dp)
            )
        }
        listOfNotNull(d.year, d.duration, d.rating?.let { "★ $it" }, d.genres.take(2).joinToString(", ").ifEmpty { null })
            .forEach {
                Text(it, color = t.text, fontSize = 28.sp, maxLines = 1,
                    modifier = Modifier.panel(12, t.card, t.border, 2).padding(horizontal = 20.dp, vertical = 8.dp))
            }
    }

    Text(d.description.orEmpty(), color = t.textDim, fontSize = 30.sp, lineHeight = 42.sp,
        maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.at(752, 296).width(1716.dp))

    Row(Modifier.at(752, 444), horizontalArrangement = Arrangement.spacedBy(30.dp)) {
        val buttons = listOf<Pair<String, ImageVector?>>(
            "Play" to Icons.Filled.PlayArrow,
            (if (d.favorite) "Favorited" else "Favorite") to Icons.Filled.Star,
            "Download" to AppIcons.FileDownload,
            "Sources" to null
        )
        buttons.forEachIndexed { i, (label, icon) ->
            val on = cursor.zone == Zone.BUTTONS && cursor.index == i
            val scale by animateFloatAsState(if (on) 1.05f else 1f, tween(150, easing = FastOutSlowInEasing), label = "btnScale")
            val bg by animateColorAsState(if (on) t.accent else t.card, tween(140), label = "btnBg")
            val border by animateColorAsState(if (on) t.accent else t.border, tween(140), label = "btnBorder")
            Row(
                Modifier
                    .height(92.dp)
                    .graphicsLayer { scaleX = scale; scaleY = scale }
                    .panel(46, bg, border, if (on) 3 else 2)
                    .padding(horizontal = 44.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val tint = if (on) t.onAccent else t.text
                icon?.let {
                    Icon(it, null, tint = tint, modifier = Modifier.size(40.dp))
                    Spacer(Modifier.width(14.dp))
                }
                Text(label, color = tint, fontSize = 33.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }

    // Series and dub pickers sit between the buttons and the stream list.
    var y = 556
    if (d.series && d.seasons.isNotEmpty()) {
        Picker(d.seasons.map { if (it == 0) "Specials" else "Season $it" }, d.seasonIndex, cursor, Zone.SEASONS, y, d.fetching)
        y += 72
    }
    if (d.series && d.episodes.isNotEmpty()) {
        Picker(d.episodes.map { "E$it" }, d.episodeIndex, cursor, Zone.EPISODES, y, d.fetching)
        y += 72
    }
    if (d.languages.size > 1) {
        Picker(d.languages, d.languageIndex, cursor, Zone.LANGUAGES, y, d.fetching)
        y += 72
    }
    StreamList(d, cursor, maxOf(564, y + 8))
}

@Composable
private fun Picker(labels: List<String>, current: Int, cursor: DetailsCursor, zone: Zone, y: Int, fetching: Boolean) {
    val t = AppTheme.current
    val list = rememberLazyListState()
    val on = cursor.zone == zone
    val target = if (on) cursor.index else current
    LaunchedEffect(target, labels.size) { list.animateScrollToItem((target - 2).coerceIn(0, labels.size - 1)) }
    LazyRow(
        state = list,
        modifier = Modifier.at(752, y).size(1716.dp, 64.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        itemsIndexed(labels, key = { i, label -> "${zone.name}:$i:$label" }) { i, label ->
            val isSelected = i == current
            val isFocused = on && i == cursor.index
            val scale by animateFloatAsState(if (isFocused) 1.05f else 1f, tween(130, easing = FastOutSlowInEasing), label = "pickScale")
            val bg by animateColorAsState(if (isSelected) t.accent else if (isFocused) t.cardFocus else t.card, tween(140), label = "pickBg")
            val stroke by animateColorAsState(if (isFocused) Cyan else if (isSelected) t.accent else t.border, tween(140), label = "pickBorder")
            Row(
                modifier = Modifier
                    .graphicsLayer { scaleX = scale; scaleY = scale }
                    .panel(30, bg, stroke, if (isFocused) 5 else 2)
                    .padding(horizontal = 28.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isSelected && fetching) {
                    val inf = rememberInfiniteTransition(label = "pickPulse")
                    val dotAlpha by inf.animateFloat(
                        initialValue = 0.25f,
                        targetValue = 1f,
                        animationSpec = infiniteRepeatable(tween(550, easing = FastOutSlowInEasing), RepeatMode.Reverse),
                        label = "pickDot"
                    )
                    Box(
                        Modifier
                            .size(12.dp)
                            .clip(CircleShape)
                            .background(t.onAccent.copy(alpha = dotAlpha))
                    )
                    Spacer(Modifier.width(12.dp))
                }
                Text(
                    label,
                    color = if (isSelected) t.onAccent else t.text,
                    fontSize = 28.sp,
                    fontWeight = if (isSelected || isFocused) FontWeight.SemiBold else FontWeight.Normal
                )
            }
        }
    }
}

@Composable
private fun StreamLoadingBar(accent: Color, track: Color) {
    val inf = rememberInfiniteTransition(label = "streamBar")
    val pos by inf.animateFloat(
        initialValue = -0.35f,
        targetValue = 1.35f,
        animationSpec = infiniteRepeatable(tween(1050, easing = LinearEasing), RepeatMode.Restart),
        label = "streamBarPos"
    )
    Box(
        Modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(track)
            .clipToBounds()
    ) {
        Box(
            Modifier
                .fillMaxHeight()
                .fillMaxWidth(0.32f)
                .graphicsLayer { translationX = pos * 1648.dp.toPx() }
                .clip(RoundedCornerShape(3.dp))
                .background(accent)
        )
    }
}

@Composable
private fun StreamSkeletonRows(t: com.moviebox.tv.ThemeSpec) {
    val inf = rememberInfiniteTransition(label = "streamSkel")
    val alpha by inf.animateFloat(
        initialValue = 0.26f,
        targetValue = 0.70f,
        animationSpec = infiniteRepeatable(tween(700, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "streamSkelAlpha"
    )
    val fill = t.cardFocus.copy(alpha = alpha)
    val chipFill = t.border.copy(alpha = alpha)
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        repeat(4) { idx ->
            val rowAlpha = (1f - idx * 0.14f).coerceAtLeast(0.45f)
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(84.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(fill.copy(alpha = alpha * rowAlpha))
                    .padding(horizontal = 26.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.size(310.dp, 28.dp).clip(RoundedCornerShape(8.dp)).background(chipFill))
                Spacer(Modifier.width(76.dp))
                Box(Modifier.size(110.dp, 26.dp).clip(RoundedCornerShape(8.dp)).background(chipFill))
                Spacer(Modifier.width(66.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Box(Modifier.size(92.dp, 36.dp).clip(RoundedCornerShape(9.dp)).background(chipFill))
                    Box(Modifier.size(112.dp, 36.dp).clip(RoundedCornerShape(9.dp)).background(chipFill))
                    Box(Modifier.size(86.dp, 36.dp).clip(RoundedCornerShape(9.dp)).background(chipFill))
                }
                Spacer(Modifier.weight(1f))
                Box(Modifier.size(210.dp, 26.dp).clip(RoundedCornerShape(8.dp)).background(chipFill))
            }
        }
    }
}

private enum class StreamPaneState { LOADING, FILTER_EMPTY, EMPTY, READY }

@Composable
private fun StreamList(d: Details, cursor: DetailsCursor, y: Int) {
    val t = AppTheme.current
    val visibleStreams = remember(d.streams, cursor.filter) { filteredStreams(d, cursor.filter) }
    val list = rememberLazyListState()
    val selected = cursor.stream.coerceIn(0, (visibleStreams.size - 1).coerceAtLeast(0))
    LaunchedEffect(selected, visibleStreams.size) {
        if (visibleStreams.isNotEmpty()) {
            val info = list.layoutInfo
            val item = info.visibleItemsInfo.firstOrNull { it.index == selected }
            val fullyVisible = item != null &&
                item.offset >= info.viewportStartOffset &&
                (item.offset + item.size) <= info.viewportEndOffset
            if (!fullyVisible) {
                list.animateScrollToItem(selected)
            }
        }
    }
    Column(Modifier.at(752, y).size(1716.dp, (1408 - y).dp).panel(30, t.panel, t.border)
        .padding(horizontal = 34.dp, vertical = 22.dp)) {
        val header = when {
            d.fetching -> {
                val epTag = if (d.series && d.seasons.isNotEmpty() && d.episodes.isNotEmpty()) {
                    val sNum = d.seasons.getOrNull(d.seasonIndex) ?: 1
                    val eNum = d.episodes.getOrNull(d.episodeIndex) ?: 1
                    " S${sNum} E${eNum}"
                } else ""
                val langTag = d.languages.getOrNull(d.languageIndex)?.takeIf { d.languages.size > 1 }?.let { " • $it" }.orEmpty()
                "STREAM SELECTOR — LOADING${epTag}${langTag} SOURCES…"
            }
            d.streams.isNotEmpty() && cursor.filter.active ->
                "STREAM SELECTOR — ${visibleStreams.size} OF ${d.streams.size} SOURCES"
            d.streams.isNotEmpty() && d.loadingMore ->
                "STREAM SELECTOR — ${d.streams.size} SOURCES, LOADING MORE…"
            d.streams.isNotEmpty() -> "STREAM SELECTOR — ${d.streams.size} SOURCES AVAILABLE"
            else -> d.error ?: "STREAM SELECTOR — NO SOURCES YET"
        }
        Text(
            header,
            color = if (d.fetching) t.accent else Grey,
            fontSize = 28.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (d.fetching || d.loadingMore) {
            Spacer(Modifier.height(10.dp))
            StreamLoadingBar(t.accent, t.divide)
        }
        if (!d.fetching && d.streams.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            StreamFilterBar(d, cursor)
        }
        Spacer(Modifier.height(12.dp))

        val paneState = when {
            d.fetching -> StreamPaneState.LOADING
            d.streams.isNotEmpty() && visibleStreams.isEmpty() -> StreamPaneState.FILTER_EMPTY
            visibleStreams.isEmpty() -> StreamPaneState.EMPTY
            else -> StreamPaneState.READY
        }

        AnimatedContent(
            targetState = paneState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            transitionSpec = {
                (fadeIn(tween(200)) + slideInVertically(tween(200, easing = FastOutSlowInEasing)) { it / 16 })
                    .togetherWith(fadeOut(tween(130)))
            },
            label = "streamPane"
        ) { state ->
            when (state) {
                StreamPaneState.LOADING -> StreamSkeletonRows(t)
                StreamPaneState.FILTER_EMPTY -> Text(
                    "No streams match the active filters — select Reset or change a filter.",
                    color = Grey,
                    fontSize = 28.sp,
                    modifier = Modifier.padding(top = 24.dp)
                )
                StreamPaneState.EMPTY -> Text(
                    d.error ?: "No playable streams found for this selection.",
                    color = Grey,
                    fontSize = 28.sp,
                    modifier = Modifier.padding(top = 24.dp)
                )
                StreamPaneState.READY -> LazyColumn(
                    state = list,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(top = 4.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    itemsIndexed(
                        visibleStreams,
                        key = { _, s -> s.index },
                        contentType = { _, s ->
                            if (s.description.isNotBlank() || s.displayTitle.isNotBlank() || s.filename.isNotBlank()) "rich" else "compact"
                        }
                    ) { i, s ->
                        val on = i == selected
                        val focused = on && cursor.zone == Zone.STREAMS
                        val detailLines = s.description.ifBlank { s.filename }
                        val hasRichDetails = s.displayTitle.isNotBlank() || detailLines.isNotBlank()
                        val rowBg by animateColorAsState(if (on) t.accentSoft else t.card, tween(130), label = "stBg")
                        val rowBorder by animateColorAsState(
                            if (on) Cyan else t.border.copy(alpha = 0.65f),
                            tween(130),
                            label = "stBorder"
                        )
                        val res = resolutionLabel(s.resolution)
                        val sizeText = sizeLabel(s.size)
                        val rate = remember(s.size, d.duration) { bitrate(s.size, d.duration) }

                        if (hasRichDetails) {
                            Column(
                                Modifier.fillMaxWidth()
                                    .heightIn(min = 96.dp)
                                    .panel(20, rowBg, rowBorder, if (focused) 5 else 2)
                                    .padding(horizontal = 24.dp, vertical = 16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        Modifier
                                            .size(6.dp, 34.dp)
                                            .clip(SHAPE_STREAM_BAR)
                                            .background(if (on) t.accent else Color.Transparent)
                                    )
                                    Spacer(Modifier.width(16.dp))
                                    val headerText = s.displayTitle.ifBlank {
                                        "Stream #%02d • %s • %s".format(i + 1, res, s.server)
                                    }
                                    Text(
                                        headerText,
                                        color = t.text,
                                        fontSize = 30.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = if (on) 2 else 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Spacer(Modifier.width(20.dp))
                                    val rightMeta = listOfNotNull(
                                        "#%02d".format(i + 1),
                                        sizeText.ifEmpty { null },
                                        rate
                                    ).joinToString(" • ")
                                    Text(
                                        rightMeta,
                                        color = if (on) t.accent else Grey,
                                        fontSize = 26.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1
                                    )
                                }
                                if (detailLines.isNotBlank()) {
                                    Text(
                                        detailLines,
                                        color = if (on) t.text.copy(alpha = 0.92f) else Grey,
                                        fontSize = 25.sp,
                                        lineHeight = 35.sp,
                                        maxLines = if (on) 8 else 4,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(start = 22.dp)
                                    )
                                }
                                Row(
                                    Modifier.fillMaxWidth().padding(start = 22.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(
                                        Modifier.weight(1f),
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (s.resolution > 0) Chip(if (s.resolution >= 2160) "4K" else res, Color(0xFF0E5A6B))
                                        s.codec?.let { Chip(it, Color(0xFF5B2A9E)) }
                                        s.source?.let { Chip(it, Color(0xFF17406F)) }
                                        s.hdr?.let { Chip(it, Color(0xFF7A4A0E)) }
                                        if (s.imax) Chip("IMAX", Color(0xFF0B5FA5))
                                        s.language?.let { Chip(it.take(10), Color(0xFF232329)) }
                                        if (s.isTorrent) Chip("TORRENT", Color(0xFF7A2E0E))
                                        if (s.isTorrent && s.seeders > 0) Chip("S:${s.seeders}", Color(0xFF1F6E43))
                                        if (s.isExternal) Chip("EXT", Color(0xFF5A3E7A))
                                        if (s.https) Chip("HTTPS", Color(0xFF14653A))
                                        if (sizeText.isNotEmpty()) Chip(sizeText, Color(0xFF253244))
                                    }
                                    if (s.addon.isNotBlank() && !s.displayTitle.contains(s.addon, ignoreCase = true)) {
                                        Spacer(Modifier.width(16.dp))
                                        Text(
                                            s.addon.take(26),
                                            color = Dim,
                                            fontSize = 24.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        } else {
                            Row(
                                Modifier.fillMaxWidth().height(84.dp)
                                    .panel(18, rowBg, rowBorder, if (focused) 5 else 2)
                                    .padding(horizontal = 24.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    Modifier
                                        .size(6.dp, 40.dp)
                                        .clip(SHAPE_STREAM_BAR)
                                        .background(if (on) t.accent else Color.Transparent)
                                )
                                Spacer(Modifier.width(18.dp))
                                Text("Stream #%02d • %s".format(i + 1, res), color = t.text, fontSize = 30.sp,
                                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 1, modifier = Modifier.width(370.dp))
                                Text(sizeText, color = Grey, fontSize = 30.sp, maxLines = 1, modifier = Modifier.width(168.dp))
                                Row(Modifier.width(700.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                    if (s.resolution > 0) Chip(if (s.resolution >= 2160) "4K" else res, Color(0xFF0E5A6B))
                                    s.codec?.let { Chip(it, Color(0xFF5B2A9E)) }
                                    s.source?.let { Chip(it, Color(0xFF17406F)) }
                                    s.hdr?.let { Chip(it, Color(0xFF7A4A0E)) }
                                    if (s.imax) Chip("IMAX", Color(0xFF0B5FA5))
                                    s.language?.let { Chip(it.take(8), Color(0xFF232329)) }
                                    if (s.isTorrent) Chip("TORRENT", Color(0xFF7A2E0E))
                                    if (s.isTorrent && s.seeders > 0) Chip("S:${s.seeders}", Color(0xFF1F6E43))
                                    if (s.isExternal) Chip("EXT", Color(0xFF5A3E7A))
                                    if (s.https) Chip("HTTPS", Color(0xFF14653A))
                                }
                                Spacer(Modifier.weight(1f))
                                Text(listOfNotNull(s.server.take(22), rate).joinToString(" • "), color = Grey,
                                    fontSize = 27.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StreamFilterBar(d: Details, cursor: DetailsCursor) {
    val open = cursor.openFilter
    if (open != null) {
        val options = remember(d.streams, open, cursor.filter) {
            filterOptions(d, open, cursor.filter)
        }
        val list = rememberLazyListState()
        val idx = cursor.optionIndex.coerceIn(0, (options.size - 1).coerceAtLeast(0))
        LaunchedEffect(open, idx, options.size) {
            if (options.isNotEmpty()) {
                list.animateScrollToItem((idx - 2).coerceIn(0, options.size - 1))
            }
        }
        val currentVal = when (open) {
            FilterKind.SOURCE -> cursor.filter.source
            FilterKind.QUALITY -> cursor.filter.quality
            FilterKind.LANGUAGE -> cursor.filter.language
        }
        Row(
            Modifier.fillMaxWidth().height(54.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "${open.label.uppercase()}:",
                color = Cyan,
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )
            Spacer(Modifier.width(16.dp))
            LazyRow(
                state = list,
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                itemsIndexed(options, key = { _, opt -> opt.value ?: "__all__" }) { i, opt ->
                    val focused = i == idx
                    val active = (opt.value == null && currentVal == null) ||
                        (opt.value != null && currentVal != null && opt.value.equals(currentVal, ignoreCase = true))
                    val fill = when {
                        active -> AppTheme.current.accent
                        focused -> AppTheme.current.accentSoft
                        else -> AppTheme.current.card
                    }
                    val textColor = if (active) AppTheme.current.onAccent else AppTheme.current.text
                    val stroke = if (focused) Cyan else Line
                    Text(
                        "${opt.label} (${opt.count})",
                        color = textColor,
                        fontSize = 25.sp,
                        fontWeight = if (active || focused) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        modifier = Modifier
                            .panel(26, fill, stroke, if (focused) 4 else 2)
                            .padding(horizontal = 22.dp, vertical = 8.dp)
                    )
                }
            }
        }
        return
    }

    val buttons = buildList {
        add(Triple("Source", cursor.filter.source ?: "All", cursor.filter.source != null))
        add(Triple("Quality", cursor.filter.quality ?: "All", cursor.filter.quality != null))
        add(Triple("Language", cursor.filter.language ?: "All", cursor.filter.language != null))
        if (cursor.filter.active) add(Triple("Reset", "", true))
    }
    Row(
        Modifier.fillMaxWidth().height(54.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        buttons.forEachIndexed { i, (label, value, isActive) ->
            val focused = cursor.zone == Zone.FILTERS && cursor.index == i
            val isReset = label == "Reset"
            val fill = when {
                isReset && focused -> AppTheme.current.danger
                isReset -> AppTheme.current.dangerSoft
                isActive -> AppTheme.current.accentSoft
                focused -> AppTheme.current.cardFocus
                else -> AppTheme.current.card
            }
            val stroke = when {
                focused -> Cyan
                isReset -> AppTheme.current.danger
                isActive -> Cyan
                else -> Line
            }
            val text = if (isReset) "Reset" else "$label: $value ▾"
            Text(
                text,
                color = Color.White,
                fontSize = 25.sp,
                fontWeight = if (focused || isActive) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .panel(26, fill, stroke, if (focused) 4 else 2)
                    .padding(horizontal = 24.dp, vertical = 8.dp)
            )
        }
    }
}

@Composable
private fun Chip(text: String, color: Color) {
    Text(text.uppercase(), color = Color.White, fontSize = 23.sp, maxLines = 1,
        modifier = Modifier.clip(SHAPE_CHIP).background(color).padding(horizontal = 15.dp, vertical = 5.dp))
}

private fun resolutionLabel(r: Int) = when {
    r >= 2160 -> "4K UHD"
    r > 0 -> "${r}p"
    else -> "Auto"
}

private fun sizeLabel(bytes: Long) = when {
    bytes <= 0 -> ""
    bytes >= 1L shl 30 -> "%.1f GB".format(Locale.US, bytes / (1L shl 30).toDouble())
    else -> "%d MB".format(bytes / (1L shl 20))
}

/** Average bitrate from file size and runtime; null when either is unknown. */
private fun bitrate(bytes: Long, duration: String?): String? {
    if (bytes <= 0 || duration == null) return null
    val hours = HOURS_REGEX.find(duration)?.groupValues?.get(1)?.toInt() ?: 0
    val minutes = MINUTES_REGEX.find(duration)?.groupValues?.get(1)?.toInt() ?: 0
    val seconds = hours * 3600 + minutes * 60
    if (seconds <= 0) return null
    return "%.1f Mbps".format(Locale.US, bytes * 8.0 / seconds / 1_000_000.0)
}

// ---------- Menu and search (design 3) ----------

private fun icon(item: MenuItem): ImageVector = when (item) {
    MenuItem.SEARCH -> Icons.Outlined.Search
    MenuItem.BROWSE -> AppIcons.Explore
    MenuItem.FAVORITE -> Icons.Outlined.FavoriteBorder
    MenuItem.DOWNLOAD -> AppIcons.FileDownload
    MenuItem.HISTORY -> AppIcons.Schedule
    MenuItem.LIVE_TV -> AppIcons.Tv
    MenuItem.ADDONS -> AppIcons.Extension
    MenuItem.SETTINGS -> Icons.Outlined.Settings
}

/** Dimmed poster strip behind the menu, capped to 8 items to avoid decode/GC spikes on 1 GB TVs. */
@Composable
private fun MenuBackdrop(home: Home?) {
    val images = remember(home) {
        home?.let { h -> (h.results + h.continueWatching + h.favorites).mapNotNull { it.image }.take(8) }.orEmpty()
    }
    images.forEachIndexed { i, image ->
        Poster(image, 257, 390, Modifier.at(109 + (i % 8) * 300, 350))
    }
    Box(Modifier.fillMaxSize().background(AppTheme.current.base.copy(alpha = 0.86f)))
}

@Composable
private fun MenuScreen(ui: NativeUi, state: UiState, m: MenuCursor) {
    val t = AppTheme.current
    MenuBackdrop(state.home)

    Column(Modifier.at(109, 210).size(596.dp, 1042.dp).panel(30).padding(horizontal = 46.dp)) {
        Row(Modifier.height(176.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(11.dp, 68.dp).clip(RoundedCornerShape(6.dp)).background(t.accent))
            Spacer(Modifier.width(30.dp))
            Text("MOVIEBOX", color = t.text, fontSize = 50.sp, fontWeight = FontWeight.Bold)
        }
        Box(Modifier.fillMaxWidth().height(2.dp).background(Line))
        Spacer(Modifier.height(32.dp))
        MenuItem.entries.forEachIndexed { i, item ->
            val on = m.side == i
            val fill = when {
                on && m.area == MenuArea.SIDE -> t.accent
                on -> t.cardFocus
                else -> Color.Transparent
            }
            val tint = when {
                on && m.area == MenuArea.SIDE -> t.onAccent
                on -> t.text
                else -> t.textDim
            }
            Row(
                Modifier.padding(bottom = 9.dp).fillMaxWidth().height(90.dp)
                    .clip(RoundedCornerShape(18.dp)).background(fill).padding(start = 29.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(icon(item), null, tint = tint, modifier = Modifier.size(46.dp))
                Spacer(Modifier.width(22.dp))
                Text(item.label, color = tint, fontSize = 37.sp, maxLines = 1,
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal)
            }
        }
    }

    Box(Modifier.at(1033, 258).size(1207.dp, 98.dp), contentAlignment = Alignment.Center) {
        val tabs = rememberLazyListState()
        LaunchedEffect(m.tab, state.providers.size) {
            if (state.providers.isNotEmpty()) tabs.animateScrollToItem((m.tab - 2).coerceIn(0, state.providers.lastIndex))
        }
        LazyRow(
            Modifier.panel(49, t.panel, if (m.area == MenuArea.TABS) t.accent else t.border, if (m.area == MenuArea.TABS) 3 else 2)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            state = tabs,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            itemsIndexed(state.providers, key = { _, provider -> provider }) { i, provider ->
                val focused = m.area == MenuArea.TABS && m.tab == i
                val active = provider == state.provider
                Text(provider, color = when { active -> t.onAccent; focused -> t.text; else -> t.textDim }, fontSize = 28.sp,
                    fontWeight = if (active || focused) FontWeight.Bold else FontWeight.SemiBold,
                    maxLines = 1,
                    modifier = Modifier
                        .panel(39, if (active) t.accent else if (focused) t.cardFocus else Color.Transparent,
                            if (focused) t.text else Color.Transparent, 4)
                        .padding(horizontal = 20.dp, vertical = 14.dp))
            }
        }
    }

    val searchTextSizePx = with(LocalDensity.current) { 43.sp.toPx() }
    Row(
        Modifier.at(1033, 425).size(1207.dp, 126.dp).panel(63, t.card, if (m.area != MenuArea.SIDE) t.accent else t.border, 4)
            .padding(start = 44.dp, end = 44.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Outlined.Search, null, tint = Grey, modifier = Modifier.size(52.dp))
        Spacer(Modifier.width(26.dp))
        AndroidView(
            modifier = Modifier.weight(1f).fillMaxHeight(),
            factory = { ctx ->
                EditText(ctx).apply {
                    hint = "Search movies, shows, genres..."
                    setHintTextColor(t.textMuted.toArgb())
                    setTextColor(t.text.toArgb())
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, searchTextSizePx)
                    background = null
                    setSingleLine(true)
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, 0, 0, 0)
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
                    // Keep D-pad focus in Compose's deterministic MenuCursor; allow touch/mouse click to edit.
                    isFocusable = false
                    isFocusableInTouchMode = true
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        showSoftInputOnFocus = false
                    }
                    setText(m.text)
                    setSelection(text.length)
                    addTextChangedListener(object : TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                        override fun afterTextChanged(s: Editable?) {
                            if (tag == true) return
                            ui.setMenuText(s?.toString().orEmpty())
                        }
                    })
                    setOnEditorActionListener { _, actionId, _ ->
                        if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                            actionId == EditorInfo.IME_ACTION_DONE ||
                            actionId == EditorInfo.IME_ACTION_GO ||
                            actionId == EditorInfo.IME_ACTION_UNSPECIFIED
                        ) {
                            ui.submitMenuSearch()
                            true
                        } else {
                            false
                        }
                    }
                    // Do not grab Android View focus on TV remotes
                }
            },
            update = { edit ->
                edit.setTextColor(t.text.toArgb())
                edit.setHintTextColor(t.textMuted.toArgb())
                edit.setTextSize(TypedValue.COMPLEX_UNIT_PX, searchTextSizePx)
                val current = edit.text?.toString().orEmpty()
                if (current != m.text) {
                    edit.tag = true
                    edit.setText(m.text)
                    edit.setSelection(m.text.length)
                    edit.tag = false
                }
            },
            onRelease = { edit ->
                edit.clearFocus()
                val imm = edit.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(edit.windowToken, 0)
            }
        )
    }

    Box(Modifier.at(1033, 593).size(1207.dp, 538.dp).panel(30))
    KEY_ROWS.forEachIndexed { r, row ->
        row.forEachIndexed { c, key ->
            val on = m.area == MenuArea.KEYS && m.row == r && m.col == c
            Box(
                Modifier.at(1079 + (c * 113.5f).toInt(), 641 + r * 116).size(93.dp, 96.dp)
                    .panel(16, if (on) t.accent else t.card, if (on) t.text else t.border, if (on) 3 else 2),
                contentAlignment = Alignment.Center
            ) {
                val keyTint = if (on) t.onAccent else t.text
                when (key) {
                    "DEL" -> Icon(AppIcons.Backspace, null, tint = keyTint, modifier = Modifier.size(46.dp))
                    "GO" -> Icon(Icons.Outlined.Search, null, tint = keyTint, modifier = Modifier.size(46.dp))
                    "Space", "Clear" -> Text(key, color = if (on) t.onAccent else t.textDim, fontSize = 25.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.Normal)
                    else -> Text(key, color = keyTint, fontSize = 46.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
    }
    Text("▲ Switch Source (MovieBox, 4KHDHub, MX Player, AniFam, Stremio Addons)  •  ◀ Menu", color = Dim, fontSize = 26.sp,
        textAlign = TextAlign.Center, modifier = Modifier.at(1033, 1162).width(1207.dp))
}
