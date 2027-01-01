package com.moviebox.tv.core.theme

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.View
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Compile-time flat ARGB color specification for all 12 zero-blur MovieBox TV themes.
 * Pure Android Views (zero Compose dependencies) for minimum RAM on 1-2 GB TV boxes.
 */
data class ThemeSpec(
    val id: String,
    val subtitle: String,
    val base: Int,
    val mantle: Int,
    val rail: Int,
    val panel: Int,
    val card: Int,
    val cardFocus: Int,
    val border: Int,
    val divide: Int,
    val accent: Int,
    val accentSoft: Int,
    val onAccent: Int,
    val text: Int,
    val textDim: Int,
    val textMuted: Int,
    val heroTint: Int,
    val danger: Int = 0xFFF87171.toInt(),
    val dangerSoft: Int = 0xFF2B1419.toInt()
)

val APP_THEMES: List<ThemeSpec> = listOf(
    ThemeSpec(
        id = "OLED",
        subtitle = "Pure #000000 • Electric Cyan",
        base = 0xFF000000.toInt(),
        mantle = 0xFF07090D.toInt(),
        rail = 0xFF090B10.toInt(),
        panel = 0xFF101319.toInt(),
        card = 0xFF151821.toInt(),
        cardFocus = 0xFF142230.toInt(),
        border = 0xFF262C38.toInt(),
        divide = 0xFF1B202A.toInt(),
        accent = 0xFF38BDF8.toInt(),
        accentSoft = 0xFF0E2B3A.toInt(),
        onAccent = 0xFF04131B.toInt(),
        text = 0xFFFFFFFF.toInt(),
        textDim = 0xFFB4BCCB.toInt(),
        textMuted = 0xFF7B8496.toInt(),
        heroTint = 0xFF091622.toInt()
    ),
    ThemeSpec(
        id = "OLED Crimson",
        subtitle = "Pure #000000 • Theater Red",
        base = 0xFF000000.toInt(),
        mantle = 0xFF090708.toInt(),
        rail = 0xFF0C080A.toInt(),
        panel = 0xFF141012.toInt(),
        card = 0xFF1B1518.toInt(),
        cardFocus = 0xFF2C1318.toInt(),
        border = 0xFF32252A.toInt(),
        divide = 0xFF23191D.toInt(),
        accent = 0xFFE50914.toInt(),
        accentSoft = 0xFF330D12.toInt(),
        onAccent = 0xFFFFFFFF.toInt(),
        text = 0xFFFFFFFF.toInt(),
        textDim = 0xFFC4B8BC.toInt(),
        textMuted = 0xFF8A7D82.toInt(),
        heroTint = 0xFF22090D.toInt()
    ),
    ThemeSpec(
        id = "OLED Emerald",
        subtitle = "Pure #000000 • Mint Emerald",
        base = 0xFF000000.toInt(),
        mantle = 0xFF060A08.toInt(),
        rail = 0xFF080E0B.toInt(),
        panel = 0xFF0F1713.toInt(),
        card = 0xFF141F1A.toInt(),
        cardFocus = 0xFF102A20.toInt(),
        border = 0xFF22352C.toInt(),
        divide = 0xFF182620.toInt(),
        accent = 0xFF10B981.toInt(),
        accentSoft = 0xFF0B2E22.toInt(),
        onAccent = 0xFF031710.toInt(),
        text = 0xFFFFFFFF.toInt(),
        textDim = 0xFFB3C7BE.toInt(),
        textMuted = 0xFF778F84.toInt(),
        heroTint = 0xFF081F17.toInt()
    ),
    ThemeSpec(
        id = "OLED Gold",
        subtitle = "Pure #000000 • Cinema Gold",
        base = 0xFF000000.toInt(),
        mantle = 0xFF0A0805.toInt(),
        rail = 0xFF0D0B07.toInt(),
        panel = 0xFF15120C.toInt(),
        card = 0xFF1D1810.toInt(),
        cardFocus = 0xFF2C2210.toInt(),
        border = 0xFF362C1C.toInt(),
        divide = 0xFF251F14.toInt(),
        accent = 0xFFF59E0B.toInt(),
        accentSoft = 0xFF332309.toInt(),
        onAccent = 0xFF1A1102.toInt(),
        text = 0xFFFFFFFF.toInt(),
        textDim = 0xFFCCC2B2.toInt(),
        textMuted = 0xFF918673.toInt(),
        heroTint = 0xFF211808.toInt()
    ),
    ThemeSpec(
        id = "Mocha",
        subtitle = "Catppuccin • Soft Mauve",
        base = 0xFF1E1E2E.toInt(),
        mantle = 0xFF181825.toInt(),
        rail = 0xFF161622.toInt(),
        panel = 0xFF242437.toInt(),
        card = 0xFF2C2C42.toInt(),
        cardFocus = 0xFF373252.toInt(),
        border = 0xFF45475A.toInt(),
        divide = 0xFF313244.toInt(),
        accent = 0xFFCBA6F7.toInt(),
        accentSoft = 0xFF3A2D4F.toInt(),
        onAccent = 0xFF11111B.toInt(),
        text = 0xFFCDD6F4.toInt(),
        textDim = 0xFFA6ADC8.toInt(),
        textMuted = 0xFF7F849C.toInt(),
        heroTint = 0xFF2A2440.toInt()
    ),
    ThemeSpec(
        id = "Cinema Crimson",
        subtitle = "Deep Obsidian • Netflix Red",
        base = 0xFF0B0A0E.toInt(),
        mantle = 0xFF110F15.toInt(),
        rail = 0xFF121016.toInt(),
        panel = 0xFF18151D.toInt(),
        card = 0xFF201C26.toInt(),
        cardFocus = 0xFF31161C.toInt(),
        border = 0xFF342C3B.toInt(),
        divide = 0xFF25202B.toInt(),
        accent = 0xFFE50914.toInt(),
        accentSoft = 0xFF3A1016.toInt(),
        onAccent = 0xFFFFFFFF.toInt(),
        text = 0xFFF5F5F7.toInt(),
        textDim = 0xFFB8B2C2.toInt(),
        textMuted = 0xFF817A8C.toInt(),
        heroTint = 0xFF240D12.toInt()
    ),
    ThemeSpec(
        id = "Emerald Noir",
        subtitle = "Charcoal Forest • Mint Accent",
        base = 0xFF080E0C.toInt(),
        mantle = 0xFF0C1411.toInt(),
        rail = 0xFF0D1613.toInt(),
        panel = 0xFF13201B.toInt(),
        card = 0xFF192923.toInt(),
        cardFocus = 0xFF143528.toInt(),
        border = 0xFF284037.toInt(),
        divide = 0xFF1D3029.toInt(),
        accent = 0xFF10B981.toInt(),
        accentSoft = 0xFF0F3527.toInt(),
        onAccent = 0xFF031911.toInt(),
        text = 0xFFECFDF5.toInt(),
        textDim = 0xFFA7C4B8.toInt(),
        textMuted = 0xFF6F8F82.toInt(),
        heroTint = 0xFF0D261D.toInt()
    ),
    ThemeSpec(
        id = "Amber Gold",
        subtitle = "Warm Espresso • Cinema Gold",
        base = 0xFF0E0B08.toInt(),
        mantle = 0xFF14100B.toInt(),
        rail = 0xFF16110C.toInt(),
        panel = 0xFF1E1811.toInt(),
        card = 0xFF261F16.toInt(),
        cardFocus = 0xFF362A14.toInt(),
        border = 0xFF3D3224.toInt(),
        divide = 0xFF2C241A.toInt(),
        accent = 0xFFF59E0B.toInt(),
        accentSoft = 0xFF3B290A.toInt(),
        onAccent = 0xFF1C1202.toInt(),
        text = 0xFFFFFBEB.toInt(),
        textDim = 0xFFCBBFA9.toInt(),
        textMuted = 0xFF8F826C.toInt(),
        heroTint = 0xFF281D0B.toInt()
    ),
    ThemeSpec(
        id = "Nord Frost",
        subtitle = "Arctic Slate • Ice Blue",
        base = 0xFF141923.toInt(),
        mantle = 0xFF1A202C.toInt(),
        rail = 0xFF1B2230.toInt(),
        panel = 0xFF222A3A.toInt(),
        card = 0xFF293346.toInt(),
        cardFocus = 0xFF243B4A.toInt(),
        border = 0xFF3B4861.toInt(),
        divide = 0xFF2E384D.toInt(),
        accent = 0xFF88C0D0.toInt(),
        accentSoft = 0xFF213C47.toInt(),
        onAccent = 0xFF0C181E.toInt(),
        text = 0xFFECEFF4.toInt(),
        textDim = 0xFFB4C0D3.toInt(),
        textMuted = 0xFF7B88A1.toInt(),
        heroTint = 0xFF1B2B3A.toInt()
    ),
    ThemeSpec(
        id = "Tokyo Night",
        subtitle = "Midnight Indigo • Storm Blue",
        base = 0xFF16161E.toInt(),
        mantle = 0xFF1A1B26.toInt(),
        rail = 0xFF191B26.toInt(),
        panel = 0xFF202333.toInt(),
        card = 0xFF272B3F.toInt(),
        cardFocus = 0xFF253252.toInt(),
        border = 0xFF3B4261.toInt(),
        divide = 0xFF292E42.toInt(),
        accent = 0xFF7AA2F7.toInt(),
        accentSoft = 0xFF223052.toInt(),
        onAccent = 0xFF0D1426.toInt(),
        text = 0xFFC0CAF5.toInt(),
        textDim = 0xFF9AA5CE.toInt(),
        textMuted = 0xFF6B7499.toInt(),
        heroTint = 0xFF1C233B.toInt()
    ),
    ThemeSpec(
        id = "Dracula",
        subtitle = "Dark Violet • Vibrant Purple",
        base = 0xFF191A21.toInt(),
        mantle = 0xFF21222C.toInt(),
        rail = 0xFF1E1F29.toInt(),
        panel = 0xFF262836.toInt(),
        card = 0xFF2E3142.toInt(),
        cardFocus = 0xFF3B3354.toInt(),
        border = 0xFF44475A.toInt(),
        divide = 0xFF343746.toInt(),
        accent = 0xFFBD93F9.toInt(),
        accentSoft = 0xFF3A2D54.toInt(),
        onAccent = 0xFF171124.toInt(),
        text = 0xFFF8F8F2.toInt(),
        textDim = 0xFFBDBFD4.toInt(),
        textMuted = 0xFF7F83A0.toInt(),
        heroTint = 0xFF292340.toInt()
    ),
    ThemeSpec(
        id = "Rose Pine",
        subtitle = "Muted Plum • Dusty Rose",
        base = 0xFF191724.toInt(),
        mantle = 0xFF1F1D2E.toInt(),
        rail = 0xFF1C1A29.toInt(),
        panel = 0xFF26233A.toInt(),
        card = 0xFF2E2A45.toInt(),
        cardFocus = 0xFF403144.toInt(),
        border = 0xFF403D52.toInt(),
        divide = 0xFF302D42.toInt(),
        accent = 0xFFEBBCBA.toInt(),
        accentSoft = 0xFF422F3A.toInt(),
        onAccent = 0xFF191724.toInt(),
        text = 0xFFE0DEF4.toInt(),
        textDim = 0xFFB0ACC9.toInt(),
        textMuted = 0xFF7E7A99.toInt(),
        heroTint = 0xFF2E2233.toInt()
    )
)

object AppTheme {
    @Volatile
    var current: ThemeSpec = APP_THEMES.first()
        private set

    private val listeners = CopyOnWriteArrayList<(ThemeSpec) -> Unit>()

    fun addListener(listener: (ThemeSpec) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (ThemeSpec) -> Unit) {
        listeners.remove(listener)
    }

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
        for (l in listeners) l(spec)
        return spec
    }
}

/** Flat, zero-blur Android View styling helpers synced with AppTheme. */
object ThemeViews {
    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    fun applyToActivity(activity: Activity, spec: ThemeSpec = AppTheme.current, root: View? = null) {
        activity.window.decorView.setBackgroundColor(spec.base)
        activity.window.statusBarColor = spec.base
        activity.window.navigationBarColor = spec.mantle
        root?.setBackgroundColor(spec.base)
    }

    fun roundedDrawable(
        context: Context,
        fillColor: Int,
        strokeColor: Int? = null,
        strokeDp: Int = 1,
        radiusDp: Int = 10
    ): GradientDrawable = GradientDrawable().apply {
        setColor(fillColor)
        cornerRadius = dp(context, radiusDp).toFloat()
        if (strokeColor != null && strokeDp > 0) {
            setStroke(dp(context, strokeDp), strokeColor)
        }
    }

    fun focusableCardBackground(
        context: Context,
        spec: ThemeSpec = AppTheme.current,
        radiusDp: Int = 10
    ): StateListDrawable = StateListDrawable().apply {
        val focused = roundedDrawable(context, spec.cardFocus, spec.accent, strokeDp = 2, radiusDp = radiusDp)
        val normal = roundedDrawable(context, spec.card, spec.border, strokeDp = 1, radiusDp = radiusDp)
        addState(intArrayOf(android.R.attr.state_focused), focused)
        addState(intArrayOf(android.R.attr.state_pressed), focused)
        addState(intArrayOf(), normal)
    }

    fun focusablePillBackground(
        context: Context,
        selected: Boolean,
        spec: ThemeSpec = AppTheme.current,
        radiusDp: Int = 8
    ): StateListDrawable = StateListDrawable().apply {
        val focused = roundedDrawable(
            context,
            if (selected) spec.accent else spec.cardFocus,
            spec.accent,
            strokeDp = 2,
            radiusDp = radiusDp
        )
        val normal = roundedDrawable(
            context,
            if (selected) spec.accentSoft else spec.panel,
            if (selected) spec.accent else spec.border,
            strokeDp = 1,
            radiusDp = radiusDp
        )
        addState(intArrayOf(android.R.attr.state_focused), focused)
        addState(intArrayOf(android.R.attr.state_pressed), focused)
        addState(intArrayOf(), normal)
    }

    fun styleDialogWindow(context: Context, dlg: AlertDialog, spec: ThemeSpec = AppTheme.current) {
        dlg.window?.setBackgroundDrawable(
            roundedDrawable(context, spec.rail, spec.border, strokeDp = 1, radiusDp = 14)
        )
    }

    fun showStyledDialog(context: Context, builder: AlertDialog.Builder, spec: ThemeSpec = AppTheme.current): AlertDialog {
        val dlg = builder.create()
        styleDialogWindow(context, dlg, spec)
        dlg.show()
        return dlg
    }
}
