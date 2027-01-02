package com.moviebox.tv.nativeui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moviebox.tv.AppTheme

val SETTINGS_SECTIONS = listOf("General", "Sources & Addons", "Appearance", "Storage & Updates")

enum class SettingKind { PICKER, VALUE, TOGGLE, STATUS }

data class SettingRow(
    val title: String,
    val value: String,
    val kind: SettingKind,
    val hint: String,
    val subtitle: String? = null,
    val on: Boolean = false
)

@Composable
fun SettingsScreen(ui: NativeUi, cursor: SettingsCursor) {
    ui.settingsTick // Preference changes are not observable, so read the refresh counter.
    val t = AppTheme.current
    val rows = ui.settingsRows(cursor.section)
    val list = rememberLazyListState()
    LaunchedEffect(cursor.section, cursor.row) { list.scrollToItem((cursor.row - 3).coerceAtLeast(0)) }
    val inContent = !cursor.inRail && cursor.header < 0
    val navOpen = cursor.header >= 0
    val railProgress by animateFloatAsState(if (navOpen) 1f else 0f, tween(160), label = "settingsRail")

    Column(Modifier.fillMaxSize().background(t.base)) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().height(60.dp).padding(horizontal = 24.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Settings \u2022 ${SETTINGS_SECTIONS[cursor.section]}",
                        color = t.text,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(t.divide))
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    Column(Modifier.width(210.dp).fillMaxHeight().background(t.rail).padding(10.dp)) {
                        SETTINGS_SECTIONS.forEachIndexed { i, label ->
                            val active = i == cursor.section
                            val tint = if (active) t.text else t.textDim
                            val shape = RoundedCornerShape(10.dp)
                            Row(
                                Modifier.padding(bottom = 6.dp).fillMaxWidth().height(48.dp).clip(shape)
                                    .background(if (active) t.cardFocus else Color.Transparent)
                                    .border(1.5.dp, if (cursor.inRail && cursor.header < 0 && active) t.accent else Color.Transparent, shape),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(Modifier.size(3.dp, 26.dp).background(if (active) t.accent else Color.Transparent))
                                Spacer(Modifier.width(12.dp))
                                SectionIcon(i, if (active) t.accent else tint)
                                Spacer(Modifier.width(10.dp))
                                Text(label, color = tint, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
                            }
                        }
                    }
                    Box(Modifier.width(1.dp).fillMaxHeight().background(t.divide))
                    Column(Modifier.weight(1f).fillMaxHeight().padding(horizontal = 28.dp, vertical = 16.dp)) {
                        LazyColumn(Modifier.weight(1f), state = list, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            itemsIndexed(rows, key = { _, row -> row.title }, contentType = { _, row -> row.kind }) { i, row ->
                                SettingCard(row, inContent && i == cursor.row)
                            }
                        }
                        rows.getOrNull(cursor.row)?.let {
                            Text(it.hint, color = t.textDim, fontSize = 12.sp,
                                modifier = Modifier.align(Alignment.End).padding(top = 8.dp).clip(RoundedCornerShape(10.dp))
                                    .background(t.panel)
                                    .border(1.dp, t.border, RoundedCornerShape(10.dp))
                                    .padding(horizontal = 14.dp, vertical = 8.dp))
                        }
                    }
                }
            }

            // Subtle left-edge hint when the main nav bezel is auto-hidden
            if (!navOpen) {
                LeftBezelEdgePill(Modifier.align(Alignment.CenterStart).padding(start = 3.dp))
            }

            // Auto-hiding Left Navigation Bezel overlay (GPU translation only)
            if (railProgress > 0.01f) {
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f * railProgress)))
                Row(
                    Modifier
                        .fillMaxHeight()
                        .graphicsLayer { translationX = -(1f - railProgress) * 194.dp.toPx() }
                ) {
                    LeftNavSidebar(active = 3, highlighted = cursor.header, providerLabel = ui.state.provider)
                    Box(Modifier.width(1.dp).fillMaxHeight().background(t.border))
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(t.divide))
        Row(
            Modifier.fillMaxWidth().height(42.dp).background(t.mantle).padding(horizontal = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RemoteHintPill("OK", "Change")
            RemoteHintPill("\u25C0", "Category / Nav")
            RemoteHintPill("BACK", "Home")
        }
    }
}

@Composable
private fun SettingCard(row: SettingRow, focused: Boolean) {
    val t = AppTheme.current
    val shape = RoundedCornerShape(12.dp)
    val bg by animateColorAsState(if (focused) t.cardFocus else t.card, tween(140), label = "setCardBg")
    val borderCol by animateColorAsState(if (focused) t.accent else t.border, tween(140), label = "setCardBorder")
    Row(
        Modifier.fillMaxWidth().heightIn(min = 62.dp).clip(shape)
            .background(bg)
            .border(if (focused) 2.dp else 1.dp, borderCol, shape)
            .padding(horizontal = 22.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(row.title, color = t.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            row.subtitle?.let { Text(it, color = t.textDim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        Spacer(Modifier.width(16.dp))
        when (row.kind) {
            SettingKind.TOGGLE -> Box(
                Modifier.size(44.dp, 24.dp).clip(CircleShape)
                    .background(if (row.on) t.accent else t.divide).padding(3.dp),
                contentAlignment = if (row.on) Alignment.CenterEnd else Alignment.CenterStart
            ) { Box(Modifier.size(18.dp).clip(CircleShape).background(if (row.on) t.onAccent else t.textDim)) }
            SettingKind.STATUS -> Text(row.value, color = t.textDim, fontSize = 13.sp)
            else -> Text(
                if (row.kind == SettingKind.PICKER) "${row.value}  \u203A" else row.value,
                color = if (focused) t.accent else t.text,
                fontSize = 13.sp,
                fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                modifier = Modifier.clip(RoundedCornerShape(8.dp))
                    .background(if (focused) t.accentSoft else t.panel)
                    .padding(horizontal = 14.dp, vertical = 7.dp)
            )
        }
    }
}

/** Grid, palette and drive are drawn here to avoid the large extended icon library. */
@Composable
private fun SectionIcon(section: Int, tint: Color) {
    if (section == 0) {
        Icon(Icons.Outlined.Settings, null, Modifier.size(20.dp), tint = tint)
        return
    }
    Canvas(Modifier.size(20.dp)) {
        val u = size.width / 20f
        val line = Stroke(1.7f * u)
        fun box(x: Float, y: Float, w: Float, h: Float) =
            drawRoundRect(tint, Offset(x * u, y * u), Size(w * u, h * u), CornerRadius(2f * u), style = line)
        fun dot(x: Float, y: Float) = drawCircle(tint, 1.4f * u, Offset(x * u, y * u))
        when (section) {
            1 -> { box(2f, 2f, 6f, 6f); box(12f, 2f, 6f, 6f); box(2f, 12f, 6f, 6f); box(12f, 12f, 6f, 6f) }
            2 -> { drawCircle(tint, 8f * u, style = line); dot(6f, 8f); dot(10f, 5.5f); dot(14f, 8f) }
            else -> { box(2f, 5f, 16f, 10f); dot(14f, 10f) }
        }
    }
}
