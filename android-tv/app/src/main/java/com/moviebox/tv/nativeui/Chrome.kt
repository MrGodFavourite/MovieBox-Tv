package com.moviebox.tv.nativeui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moviebox.tv.AppIcons
import com.moviebox.tv.AppTheme

val Accent: Color get() = AppTheme.current.accent
val DimText: Color get() = AppTheme.current.textDim
val Divide: Color get() = AppTheme.current.divide
val RailFill: Color get() = AppTheme.current.rail
val NAV_TABS = listOf("MovieBox", "Live TV", "Favorites", "Settings")

/**
 * Shared left navigation sidebar (960dp canvas, used by Live TV and Settings).
 * [highlighted]: -1 = none (Compose focus mode); 0 = Search pill; 1..4 = NAV_TABS.
 */
@Composable
fun LeftNavSidebar(
    active: Int,
    highlighted: Int = -1,
    providerLabel: String = "MovieBox",
    onSearch: (() -> Unit)? = null,
    onTab: ((Int) -> Unit)? = null,
    itemModifier: Modifier = Modifier,
    activeTabFocusRequester: FocusRequester? = null,
    footer: @Composable () -> Unit = {}
) {
    val t = AppTheme.current
    val navIcons = listOf(AppIcons.Movie, AppIcons.Tv, AppIcons.StarOutline, Icons.Outlined.Settings)
    val labels = listOf(providerLabel, "Live TV", "Favorites", "Settings")
    Column(Modifier.width(190.dp).fillMaxHeight().background(t.rail)) {
        Row(
            Modifier.fillMaxWidth().height(60.dp).padding(horizontal = 18.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "MOVIEBOX",
                color = t.text,
                fontSize = 17.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 0.5.sp
            )
            Spacer(Modifier.width(7.dp))
            Box(Modifier.size(6.dp).clip(CircleShape).background(t.accent))
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(t.divide))
        Column(Modifier.weight(1f).fillMaxWidth().padding(12.dp)) {
            var searchFocused by remember { mutableStateOf(false) }
            val searchRing = searchFocused || highlighted == 0
            val searchPill = RoundedCornerShape(20.dp)
            Row(
                (if (onSearch != null) itemModifier.onFocusChanged { searchFocused = it.isFocused }.clickable { onSearch() } else Modifier)
                    .fillMaxWidth()
                    .height(38.dp)
                    .clip(searchPill)
                    .background(if (searchRing) t.cardFocus else t.card)
                    .border(if (searchRing) 1.5.dp else 1.dp, if (searchRing) t.accent else t.border, searchPill)
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Outlined.Search, null, Modifier.size(16.dp), tint = if (searchRing) t.text else t.textDim)
                Spacer(Modifier.width(8.dp))
                Text("Search", color = if (searchRing) t.text else t.textDim, fontSize = 13.sp, maxLines = 1)
            }
            Spacer(Modifier.height(14.dp))
            labels.forEachIndexed { i, label ->
                var focused by remember { mutableStateOf(false) }
                val selected = i == active
                val ring = focused || highlighted == i + 1
                val shape = RoundedCornerShape(10.dp)
                val baseMod = if (onTab != null) {
                    itemModifier
                        .then(if (selected && activeTabFocusRequester != null) Modifier.focusRequester(activeTabFocusRequester) else Modifier)
                        .onFocusChanged { focused = it.isFocused }
                        .clickable { onTab(i) }
                } else {
                    Modifier
                }
                Row(
                    baseMod
                        .padding(bottom = 6.dp)
                        .fillMaxWidth()
                        .height(42.dp)
                        .clip(shape)
                        .background(if (selected) t.accentSoft else if (ring) t.cardFocus else Color.Transparent)
                        .border(1.5.dp, if (ring) t.accent else Color.Transparent, shape),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier.size(3.dp, 22.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(if (selected) t.accent else Color.Transparent)
                    )
                    Spacer(Modifier.width(10.dp))
                    Icon(
                        navIcons[i],
                        null,
                        Modifier.size(18.dp),
                        tint = if (selected) t.accent else if (ring) t.text else t.textDim
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        label,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        fontWeight = if (selected || ring) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (selected || ring) t.text else t.textDim
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            footer()
        }
    }
}

/** Subtle themed edge pill shown on the far left when the navigation bezel is auto-hidden. */
@Composable
fun LeftBezelEdgePill(modifier: Modifier = Modifier) {
    val t = AppTheme.current
    Box(
        modifier
            .width(4.dp)
            .height(54.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(t.accent.copy(alpha = 0.65f))
    )
}

@Composable
fun RemoteHintPill(key: String, label: String) {
    val t = AppTheme.current
    val pill = RoundedCornerShape(16.dp)
    Row(
        Modifier.clip(pill).background(t.panel).border(1.dp, t.border, pill)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(key, color = t.accent, fontSize = 10.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.width(7.dp))
        Text(label, color = t.text, fontSize = 11.sp)
    }
}
