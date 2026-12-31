package com.moviebox.tv.nativeui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val Accent = Color(0xFF38BDF8)
val DimText = Color(0xFF9CA3AF)
val Divide = Color(0xFF1C2029)
val RailFill = Color(0xFF090B0F)
val NAV_TABS = listOf("MovieBox", "Live TV", "Favorites", "Settings")

/**
 * Shared header. With [onTab] the tabs take Compose focus (Live TV); without it,
 * [highlighted] shows the remote position (Settings, which handles keys itself).
 */
@Composable
fun TopNavBar(
    active: Int,
    highlighted: Int = -1,
    onTab: ((Int) -> Unit)? = null,
    tabModifier: Modifier = Modifier,
    center: @Composable () -> Unit = {}
) {
    Column {
        Row(
            Modifier.fillMaxWidth().height(60.dp).padding(horizontal = 24.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("MOVIEBOX", color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 0.5.sp)
            Spacer(Modifier.width(7.dp))
            Box(Modifier.size(6.dp).clip(CircleShape).background(Accent))
            Box(Modifier.weight(1f).padding(horizontal = 16.dp), contentAlignment = Alignment.Center) { center() }
            val pill = RoundedCornerShape(24.dp)
            Row(Modifier.clip(pill).background(Color(0xFF12141A)).border(1.dp, Color(0xFF262A34), pill).padding(4.dp)) {
                NAV_TABS.forEachIndexed { i, label ->
                    var focused by remember { mutableStateOf(false) }
                    val ring = focused || highlighted == i
                    val light = i == active && i == 1
                    Box(
                        (if (onTab != null) tabModifier.onFocusChanged { focused = it.isFocused }.clickable { onTab(i) } else Modifier)
                            .clip(pill)
                            .background(if (light) Color(0xFFE5E7EB) else if (i == active) Color(0xFF262A34) else Color.Transparent)
                            .border(2.dp, if (ring) Accent else Color.Transparent, pill)
                            .padding(horizontal = 14.dp, vertical = 7.dp)
                    ) {
                        Text(label, fontSize = 13.sp, maxLines = 1,
                            fontWeight = if (i == active) FontWeight.Bold else FontWeight.Medium,
                            color = if (light) Color.Black else if (i == active || ring) Color.White else DimText)
                    }
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Divide))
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
