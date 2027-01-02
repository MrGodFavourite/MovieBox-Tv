package com.moviebox.tv

import android.app.Activity
import android.app.AlertDialog
import android.graphics.drawable.GradientDrawable
import android.view.View
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb

/**
 * Compile-time flat color specification for a single zero-overhead app theme.
 * No blurs, shaders, or extra allocations — safe for 1 GB Android TV boxes.
 */
@Immutable
data class ThemeSpec(
    val id: String,
    val subtitle: String,
    val base: Color,
    val mantle: Color,
    val rail: Color,
    val panel: Color,
    val card: Color,
    val cardFocus: Color,
    val border: Color,
    val divide: Color,
    val accent: Color,
    val accentSoft: Color,
    val onAccent: Color,
    val text: Color,
    val textDim: Color,
    val textMuted: Color,
    val heroTint: Color,
    val danger: Color = Color(0xFFF87171),
    val dangerSoft: Color = Color(0xFF2B1419)
)

val APP_THEMES: List<ThemeSpec> = listOf(
    ThemeSpec(
        id = "OLED",
        subtitle = "Pure #000000 Everywhere • Electric Cyan",
        base = Color(0xFF000000),
        mantle = Color(0xFF000000),
        rail = Color(0xFF000000),
        panel = Color(0xFF000000),
        card = Color(0xFF000000),
        cardFocus = Color(0xFF091620),
        border = Color(0xFF222834),
        divide = Color(0xFF1A1F28),
        accent = Color(0xFF38BDF8),
        accentSoft = Color(0xFF0A2230),
        onAccent = Color(0xFF04131B),
        text = Color(0xFFFFFFFF),
        textDim = Color(0xFFB4BCCB),
        textMuted = Color(0xFF7B8496),
        heroTint = Color(0xFF000000)
    ),
    ThemeSpec(
        id = "OLED Crimson",
        subtitle = "Pure #000000 Everywhere • Theater Red",
        base = Color(0xFF000000),
        mantle = Color(0xFF000000),
        rail = Color(0xFF000000),
        panel = Color(0xFF000000),
        card = Color(0xFF000000),
        cardFocus = Color(0xFF1B090D),
        border = Color(0xFF2E1E24),
        divide = Color(0xFF22161A),
        accent = Color(0xFFE50914),
        accentSoft = Color(0xFF29080C),
        onAccent = Color(0xFFFFFFFF),
        text = Color(0xFFFFFFFF),
        textDim = Color(0xFFC4B8BC),
        textMuted = Color(0xFF8A7D82),
        heroTint = Color(0xFF000000)
    ),
    ThemeSpec(
        id = "OLED Emerald",
        subtitle = "Pure #000000 Everywhere • Mint Emerald",
        base = Color(0xFF000000),
        mantle = Color(0xFF000000),
        rail = Color(0xFF000000),
        panel = Color(0xFF000000),
        card = Color(0xFF000000),
        cardFocus = Color(0xFF081C15),
        border = Color(0xFF1B3026),
        divide = Color(0xFF14241D),
        accent = Color(0xFF10B981),
        accentSoft = Color(0xFF07241A),
        onAccent = Color(0xFF031710),
        text = Color(0xFFFFFFFF),
        textDim = Color(0xFFB3C7BE),
        textMuted = Color(0xFF778F84),
        heroTint = Color(0xFF000000)
    ),
    ThemeSpec(
        id = "OLED Gold",
        subtitle = "Pure #000000 Everywhere • Cinema Gold",
        base = Color(0xFF000000),
        mantle = Color(0xFF000000),
        rail = Color(0xFF000000),
        panel = Color(0xFF000000),
        card = Color(0xFF000000),
        cardFocus = Color(0xFF1B1406),
        border = Color(0xFF302616),
        divide = Color(0xFF221B11),
        accent = Color(0xFFF59E0B),
        accentSoft = Color(0xFF261A05),
        onAccent = Color(0xFF1A1102),
        text = Color(0xFFFFFFFF),
        textDim = Color(0xFFCCC2B2),
        textMuted = Color(0xFF918673),
        heroTint = Color(0xFF000000)
    ),
    ThemeSpec(
        id = "Mocha",
        subtitle = "Catppuccin • Soft Mauve",
        base = Color(0xFF1E1E2E),
        mantle = Color(0xFF181825),
        rail = Color(0xFF161622),
        panel = Color(0xFF242437),
        card = Color(0xFF2C2C42),
        cardFocus = Color(0xFF373252),
        border = Color(0xFF45475A),
        divide = Color(0xFF313244),
        accent = Color(0xFFCBA6F7),
        accentSoft = Color(0xFF3A2D4F),
        onAccent = Color(0xFF11111B),
        text = Color(0xFFCDD6F4),
        textDim = Color(0xFFA6ADC8),
        textMuted = Color(0xFF7F849C),
        heroTint = Color(0xFF2A2440)
    ),
    ThemeSpec(
        id = "Cinema Crimson",
        subtitle = "Deep Obsidian • Netflix Red",
        base = Color(0xFF0B0A0E),
        mantle = Color(0xFF110F15),
        rail = Color(0xFF121016),
        panel = Color(0xFF18151D),
        card = Color(0xFF201C26),
        cardFocus = Color(0xFF31161C),
        border = Color(0xFF342C3B),
        divide = Color(0xFF25202B),
        accent = Color(0xFFE50914),
        accentSoft = Color(0xFF3A1016),
        onAccent = Color(0xFFFFFFFF),
        text = Color(0xFFF5F5F7),
        textDim = Color(0xFFB8B2C2),
        textMuted = Color(0xFF817A8C),
        heroTint = Color(0xFF240D12)
    ),
    ThemeSpec(
        id = "Emerald Noir",
        subtitle = "Charcoal Forest • Mint Accent",
        base = Color(0xFF080E0C),
        mantle = Color(0xFF0C1411),
        rail = Color(0xFF0D1613),
        panel = Color(0xFF13201B),
        card = Color(0xFF192923),
        cardFocus = Color(0xFF143528),
        border = Color(0xFF284037),
        divide = Color(0xFF1D3029),
        accent = Color(0xFF10B981),
        accentSoft = Color(0xFF0F3527),
        onAccent = Color(0xFF031911),
        text = Color(0xFFECFDF5),
        textDim = Color(0xFFA7C4B8),
        textMuted = Color(0xFF6F8F82),
        heroTint = Color(0xFF0D261D)
    ),
    ThemeSpec(
        id = "Amber Gold",
        subtitle = "Warm Espresso • Cinema Gold",
        base = Color(0xFF0E0B08),
        mantle = Color(0xFF14100B),
        rail = Color(0xFF16110C),
        panel = Color(0xFF1E1811),
        card = Color(0xFF261F16),
        cardFocus = Color(0xFF362A14),
        border = Color(0xFF3D3224),
        divide = Color(0xFF2C241A),
        accent = Color(0xFFF59E0B),
        accentSoft = Color(0xFF3B290A),
        onAccent = Color(0xFF1C1202),
        text = Color(0xFFFFFBEB),
        textDim = Color(0xFFCBBFA9),
        textMuted = Color(0xFF8F826C),
        heroTint = Color(0xFF281D0B)
    ),
    ThemeSpec(
        id = "Nord Frost",
        subtitle = "Arctic Slate • Ice Blue",
        base = Color(0xFF141923),
        mantle = Color(0xFF1A202C),
        rail = Color(0xFF1B2230),
        panel = Color(0xFF222A3A),
        card = Color(0xFF293346),
        cardFocus = Color(0xFF243B4A),
        border = Color(0xFF3B4861),
        divide = Color(0xFF2E384D),
        accent = Color(0xFF88C0D0),
        accentSoft = Color(0xFF213C47),
        onAccent = Color(0xFF0C181E),
        text = Color(0xFFECEFF4),
        textDim = Color(0xFFB4C0D3),
        textMuted = Color(0xFF7B88A1),
        heroTint = Color(0xFF1B2B3A)
    ),
    ThemeSpec(
        id = "Tokyo Night",
        subtitle = "Midnight Indigo • Storm Blue",
        base = Color(0xFF16161E),
        mantle = Color(0xFF1A1B26),
        rail = Color(0xFF191B26),
        panel = Color(0xFF202333),
        card = Color(0xFF272B3F),
        cardFocus = Color(0xFF253252),
        border = Color(0xFF3B4261),
        divide = Color(0xFF292E42),
        accent = Color(0xFF7AA2F7),
        accentSoft = Color(0xFF223052),
        onAccent = Color(0xFF0D1426),
        text = Color(0xFFC0CAF5),
        textDim = Color(0xFF9AA5CE),
        textMuted = Color(0xFF6B7499),
        heroTint = Color(0xFF1C233B)
    ),
    ThemeSpec(
        id = "Dracula",
        subtitle = "Dark Violet • Vibrant Purple",
        base = Color(0xFF191A21),
        mantle = Color(0xFF21222C),
        rail = Color(0xFF1E1F29),
        panel = Color(0xFF262836),
        card = Color(0xFF2E3142),
        cardFocus = Color(0xFF3B3354),
        border = Color(0xFF44475A),
        divide = Color(0xFF343746),
        accent = Color(0xFFBD93F9),
        accentSoft = Color(0xFF3A2D54),
        onAccent = Color(0xFF171124),
        text = Color(0xFFF8F8F2),
        textDim = Color(0xFFBDBFD4),
        textMuted = Color(0xFF7F83A0),
        heroTint = Color(0xFF292340)
    ),
    ThemeSpec(
        id = "Rose Pine",
        subtitle = "Muted Plum • Dusty Rose",
        base = Color(0xFF191724),
        mantle = Color(0xFF1F1D2E),
        rail = Color(0xFF1C1A29),
        panel = Color(0xFF26233A),
        card = Color(0xFF2E2A45),
        cardFocus = Color(0xFF403144),
        border = Color(0xFF403D52),
        divide = Color(0xFF302D42),
        accent = Color(0xFFEBBCBA),
        accentSoft = Color(0xFF422F3A),
        onAccent = Color(0xFF191724),
        text = Color(0xFFE0DEF4),
        textDim = Color(0xFFB0ACC9),
        textMuted = Color(0xFF7E7A99),
        heroTint = Color(0xFF2E2233)
    )
)

/** Shared observable Compose theme state synced across MainActivity, Settings, Search, and Live TV. */
object AppTheme {
    var current: ThemeSpec by mutableStateOf(APP_THEMES.first())
        private set

    fun find(name: String?): ThemeSpec {
        val key = name?.trim().orEmpty()
        if (key.isEmpty()) return APP_THEMES.first()
        return APP_THEMES.firstOrNull { it.id.equals(key, ignoreCase = true) }
            ?: when (key.lowercase()) {
                "oled midnight", "midnight", "dark" -> APP_THEMES.first()
                "catppuccin", "catppuccin mocha" -> APP_THEMES.first { it.id == "Mocha" }
                "crimson", "red" -> APP_THEMES.first { it.id == "Cinema Crimson" }
                "emerald", "green" -> APP_THEMES.first { it.id == "Emerald Noir" }
                "gold", "amber" -> APP_THEMES.first { it.id == "Amber Gold" }
                "nord", "frost" -> APP_THEMES.first { it.id == "Nord Frost" }
                "tokyo" -> APP_THEMES.first { it.id == "Tokyo Night" }
                "rose", "rosepine" -> APP_THEMES.first { it.id == "Rose Pine" }
                else -> APP_THEMES.first()
            }
    }

    fun select(name: String?): ThemeSpec {
        val spec = find(name)
        current = spec
        return spec
    }
}

/** Holds the active UI palette for native Android views/dialogs and keeps AppTheme in sync. */
class ThemePalette(private val activity: Activity) {

    var spec: ThemeSpec = AppTheme.current
        private set

    var colBase: Int = spec.base.toArgb()
        private set
    var colMantle: Int = spec.mantle.toArgb()
        private set
    var colSurface: Int = spec.panel.toArgb()
        private set
    var colText: Int = spec.text.toArgb()
        private set
    var colAccent: Int = spec.accent.toArgb()
        private set
    var colAccentSoft: Int = spec.accentSoft.toArgb()
        private set
    var colOnAccent: Int = spec.onAccent.toArgb()
        private set
    var colDrawerBg: Int = spec.rail.toArgb()
        private set
    var colDrawerBorder: Int = spec.border.toArgb()
        private set
    var colDivide: Int = spec.divide.toArgb()
        private set
    var colCardBg: Int = spec.card.toArgb()
        private set
    var colCardFocus: Int = spec.cardFocus.toArgb()
        private set
    var colCardBorder: Int = spec.border.toArgb()
        private set
    var colCrimson: Int = spec.accent.toArgb()
        private set
    var colDanger: Int = spec.danger.toArgb()
        private set
    var colDangerSoft: Int = spec.dangerSoft.toArgb()
        private set
    var colTextDim: Int = spec.textDim.toArgb()
        private set
    var colIconMuted: Int = spec.textMuted.toArgb()
        private set
    var colCyan: Int = spec.accent.toArgb()
        private set

    fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()

    fun apply(themeName: String, rootLayout: View? = null) {
        val next = AppTheme.select(themeName)
        spec = next
        colBase = next.base.toArgb()
        colMantle = next.mantle.toArgb()
        colSurface = next.panel.toArgb()
        colText = next.text.toArgb()
        colAccent = next.accent.toArgb()
        colAccentSoft = next.accentSoft.toArgb()
        colOnAccent = next.onAccent.toArgb()
        colDrawerBg = next.rail.toArgb()
        colDrawerBorder = next.border.toArgb()
        colDivide = next.divide.toArgb()
        colCardBg = next.card.toArgb()
        colCardFocus = next.cardFocus.toArgb()
        colCardBorder = next.border.toArgb()
        colCrimson = next.accent.toArgb()
        colDanger = next.danger.toArgb()
        colDangerSoft = next.dangerSoft.toArgb()
        colTextDim = next.textDim.toArgb()
        colIconMuted = next.textMuted.toArgb()
        colCyan = next.accent.toArgb()

        activity.window.decorView.setBackgroundColor(colBase)
        activity.window.statusBarColor = colBase
        activity.window.navigationBarColor = colMantle
        rootLayout?.setBackgroundColor(colBase)
    }

    fun styleDialogWindow(dlg: AlertDialog) {
        dlg.window?.setBackgroundDrawable(
            GradientDrawable().apply {
                setColor(colDrawerBg)
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), colDrawerBorder)
            }
        )
    }

    fun showStyledDialog(builder: AlertDialog.Builder): AlertDialog {
        val dlg = builder.create()
        styleDialogWindow(dlg)
        dlg.show()
        return dlg
    }
}
