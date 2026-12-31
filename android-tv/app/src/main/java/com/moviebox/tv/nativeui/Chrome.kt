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

val Accent = Color(0xFF38BDF8)
val DimText = Color(0xFF9CA3AF)
val Divide = Color(0xFF1C2029)
val RailFill = Color(0xFF090B0F)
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
    val navIcons = listOf(AppIcons.Movie, AppIcons.Tv, AppIcons.StarOutline, Icons.Outlined.Settings)
    val labels = listOf(providerLabel, "Live TV", "Favorites", "Settings")
    Column(Modifier.width(190.dp).fillMaxHeight().background(RailFill)) {
        Row(
            Modifier.fillMaxWidth().height(60.dp).padding(horizontal = 18.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "MOVIEBOX",
                color = Color.White,
                fontSize = 17.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 0.5.sp
            )
            Spacer(Modifier.width(7.dp))
            Box(Modifier.size(6.dp).clip(CircleShape).background(Accent))
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Divide))
        Column(Modifier.weight(1f).fillMaxWidth().padding(12.dp)) {
            var searchFocused by remember { mutableStateOf(false) }
            val searchRing = searchFocused || highlighted == 0
            val searchPill = RoundedCornerShape(20.dp)
            Row(
                (if (onSearch != null) itemModifier.onFocusChanged { searchFocused = it.isFocused }.clickable { onSearch() } else Modifier)
                    .fillMaxWidth()
                    .height(38.dp)
                    .clip(searchPill)
                    .background(Color(0xFF12141A))
                    .border(if (searchRing) 1.5.dp else 1.dp, if (searchRing) Accent else Color(0xFF2A2F3B), searchPill)
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Outlined.Search, null, Modifier.size(16.dp), tint = if (searchRing) Color.White else DimText)
                Spacer(Modifier.width(8.dp))
                Text("Search", color = if (searchRing) Color.White else DimText, fontSize = 13.sp, maxLines = 1)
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
                        .background(if (selected) Color(0xFF142130) else if (ring) Color(0xFF121720) else Color.Transparent)
                        .border(1.5.dp, if (ring) Accent else Color.Transparent, shape),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier.size(3.dp, 22.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(if (selected) Accent else Color.Transparent)
                    )
                    Spacer(Modifier.width(10.dp))
                    Icon(
                        navIcons[i],
                        null,
                        Modifier.size(18.dp),
                        tint = if (selected) Accent else if (ring) Color.White else DimText
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        label,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        fontWeight = if (selected || ring) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (selected || ring) Color.White else DimText
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            footer()
        }
    }
}

@Composable
fun RemoteHintPill(key: String, label: String) {
    val pill = RoundedCornerShape(16.dp)
    Row(
        Modifier.clip(pill).background(Color(0xFF12141A)).border(1.dp, Color(0xFF242833), pill)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(key, color = DimText, fontSize = 10.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.width(7.dp))
        Text(label, color = Color.White, fontSize = 11.sp)
    }
}
