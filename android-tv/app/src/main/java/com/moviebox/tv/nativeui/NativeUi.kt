package com.moviebox.tv.nativeui

import android.app.Activity
import android.os.Handler
import android.view.KeyEvent
import android.view.View
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import java.io.File
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class RowKind(val id: String) { CONTINUE("cw"), RESULTS("results"), FAVORITES("fav") }

@Immutable
data class HomeRow(val kind: RowKind, val title: String, val cards: List<Card>)

/** Home focus. row = -1 is the top bar (col 0 = search, 1..4 = tabs). */
@Immutable
data class HomeCursor(val row: Int = 0, val cols: Map<RowKind, Int> = emptyMap(), val top: Int = 0)

enum class Zone { BUTTONS, SEASONS, EPISODES, LANGUAGES, FILTERS, STREAMS }

enum class FilterKind(val label: String) {
    SOURCE("Source"),
    QUALITY("Quality"),
    LANGUAGE("Language")
}

@Immutable
data class StreamFilter(
    val source: String? = null,
    val quality: String? = null,
    val language: String? = null
) {
    val active: Boolean get() = source != null || quality != null || language != null
}

@Immutable
data class FilterOption(val value: String?, val label: String, val count: Int)

@Immutable
data class DetailsCursor(
    val zone: Zone = Zone.BUTTONS,
    val index: Int = 0,
    val stream: Int = 0,
    val filter: StreamFilter = StreamFilter(),
    val openFilter: FilterKind? = null,
    val optionIndex: Int = 0
)

fun qualityBucket(resolution: Int): String = when {
    resolution >= 2160 -> "4K UHD"
    resolution > 0 -> "${resolution}p"
    else -> "Auto"
}

private fun qualityRank(label: String): Int = when (label) {
    "4K UHD" -> 2160
    "Auto" -> 0
    else -> label.removeSuffix("p").toIntOrNull() ?: 1
}

fun streamLanguages(s: Stream): List<String> = s.parsedLanguages

fun streamMatchesFilter(
    s: Stream,
    filter: StreamFilter,
    ignore: FilterKind? = null
): Boolean {
    if (ignore != FilterKind.SOURCE && filter.source != null &&
        !s.addon.equals(filter.source, ignoreCase = true)
    ) {
        return false
    }
    if (ignore != FilterKind.QUALITY && filter.quality != null &&
        qualityBucket(s.resolution) != filter.quality
    ) {
        return false
    }
    if (ignore != FilterKind.LANGUAGE && filter.language != null &&
        filter.language.lowercase(Locale.US) !in s.normalizedLanguages
    ) {
        return false
    }
    return true
}

fun filteredStreams(d: Details, filter: StreamFilter): List<Stream> =
    if (!filter.active) d.streams else d.streams.filter { streamMatchesFilter(it, filter) }

fun filterOptions(d: Details, kind: FilterKind, filter: StreamFilter): List<FilterOption> {
    val base = d.streams.filter { streamMatchesFilter(it, filter, ignore = kind) }
    val options = mutableListOf(FilterOption(null, "All", base.size))
    when (kind) {
        FilterKind.SOURCE -> {
            val counts = linkedMapOf<String, Pair<String, Int>>()
            for (s in base) {
                val name = s.addon.trim(); if (name.isEmpty()) continue
                val key = name.lowercase(java.util.Locale.US)
                val cur = counts[key]
                counts[key] = (cur?.first ?: name) to ((cur?.second ?: 0) + 1)
            }
            counts.values
                .sortedWith(
                    compareByDescending<Pair<String, Int>> { it.second }
                        .thenBy { it.first.lowercase(java.util.Locale.US) }
                )
                .forEach { (name, count) -> options.add(FilterOption(name, name, count)) }
        }
        FilterKind.QUALITY -> {
            val counts = linkedMapOf<String, Int>()
            for (s in base) {
                val q = qualityBucket(s.resolution)
                counts[q] = (counts[q] ?: 0) + 1
            }
            counts.entries
                .sortedByDescending { qualityRank(it.key) }
                .forEach { (q, count) -> options.add(FilterOption(q, q, count)) }
        }
        FilterKind.LANGUAGE -> {
            val counts = linkedMapOf<String, Pair<String, Int>>()
            for (s in base) {
                for (lang in streamLanguages(s)) {
                    val key = lang.lowercase(java.util.Locale.US)
                    val cur = counts[key]
                    counts[key] = (cur?.first ?: lang) to ((cur?.second ?: 0) + 1)
                }
            }
            counts.values
                .sortedWith(
                    compareByDescending<Pair<String, Int>> { it.second }
                        .thenBy { it.first.lowercase(java.util.Locale.US) }
                )
                .forEach { (lang, count) -> options.add(FilterOption(lang, lang, count)) }
        }
    }
    return options
}

enum class MenuItem(val label: String) {
    SEARCH("Search"), BROWSE("Browse"), FAVORITE("Favorite / Unfavorite"), DOWNLOAD("Download"),
    HISTORY("Watch History"), LIVE_TV("Live TV"), ADDONS("Addons & Sources"), SETTINGS("Settings")
}

enum class MenuArea { SIDE, TABS, KEYS }

@Immutable
data class MenuCursor(
    val area: MenuArea = MenuArea.SIDE,
    val side: Int = 0,
    val tab: Int = 0,
    val row: Int = 0,
    val col: Int = 0,
    val text: String = ""
)

val KEY_ROWS: List<List<String>> = listOf(
    listOf("A", "B", "C", "D", "E", "F", "G", "H", "I", "J"),
    listOf("K", "L", "M", "N", "O", "P", "Q", "R", "S", "T"),
    listOf("U", "V", "W", "X", "Y", "Z", "1", "2", "3", "4"),
    listOf("5", "6", "7", "8", "9", "0", "Space", "DEL", "Clear", "GO")
)

fun homeRows(home: Home): List<HomeRow> = buildList {
    if (home.query.isEmpty() && home.continueWatching.isNotEmpty()) {
        add(HomeRow(RowKind.CONTINUE, "Continue Watching", home.continueWatching))
    }
    if (home.results.isNotEmpty()) add(HomeRow(RowKind.RESULTS, home.title, home.results))
    if (home.query.isEmpty() && home.favorites.isNotEmpty()) {
        add(HomeRow(RowKind.FAVORITES, "Favorites", home.favorites))
    }
}

/**
 * Draws the native screens above the terminal. The terminal keeps Android focus
 * and runs all the logic; this class only tracks what is highlighted.
 */
class NativeUi(
    private val activity: Activity,
    val view: ComposeView,
    private val handler: Handler,
    private val io: ExecutorService,
    private val onReady: () -> Unit,
    private val sendToTerminal: (String) -> Unit,
    private val onVisibility: (Boolean) -> Unit,
    private val onLiveTv: () -> Unit,
    private val onSettings: () -> Unit,
    private val onExit: () -> Unit
) {
    var state by mutableStateOf(UiState())
        private set
    var home by mutableStateOf(HomeCursor())
        private set
    var details by mutableStateOf(DetailsCursor())
        private set
    var menu by mutableStateOf<MenuCursor?>(null)
        private set
    /** Scroll position of a text popup, in steps. Lists are scrolled by the core. */
    var popupScroll by mutableStateOf(0)

    private val files = activity.filesDir
    private var detailsTitle: String? = null
    private var previewTask: Runnable? = null
    private var okHeld = false
    private var lastMoveAt = 0L
    private var okPressed = false

    val visible: Boolean get() = state.visible

    init {
        view.visibility = View.GONE
        view.isFocusable = false
        view.setContent { NativeRoot(this) }
    }

    private val refreshQueued = AtomicBoolean(false)
    private val refreshCounter = AtomicLong(0L)
    private val latestRequestedSeq = AtomicLong(0L)
    private var lastAppliedSeq = 0L
    private val cmdSeq = AtomicLong(0L)
    private val cmdsDir = File(files, "ui-cmds")

    /** Reads and parses off the main thread so scrolling never stalls. */
    fun refresh(titleSeq: Long = 0L) {
        val seq = if (titleSeq > 0L) titleSeq else refreshCounter.incrementAndGet()
        latestRequestedSeq.accumulateAndGet(seq) { cur, next -> maxOf(cur, next) }
        // One pending read is enough: it always picks up the newest file.
        if (io.isShutdown || !refreshQueued.compareAndSet(false, true)) return
        io.execute {
            refreshQueued.set(false)
            val snapshotSeq = latestRequestedSeq.get()
            val next = try {
                parseUiState(File(files, "ui.json").readText())
            } catch (_: Exception) {
                return@execute
            }
            handler.post {
                if (snapshotSeq < lastAppliedSeq) return@post
                lastAppliedSeq = snapshotSeq
                onReady()
                show(next)
            }
        }
    }

    fun hide() = show(UiState())

    private fun show(next: UiState) {
        if (activity.isFinishing || activity.isDestroyed) return
        val changed = next.visible != state.visible
        if (next.popup?.title != state.popup?.title) popupScroll = 0
        state = next
        // Opening a title again starts from a clean cursor and filter.
        if (next.visible && !next.onDetails) detailsTitle = null
        if (next.popup != null) menu = null
        next.details?.let {
            if (it.title != detailsTitle) {
                detailsTitle = it.title
                details = DetailsCursor(stream = it.streamIndex)
            } else {
                val visibleCount = filteredStreams(it, details.filter).size
                if (visibleCount > 0 && details.stream >= visibleCount) {
                    details = details.copy(stream = 0)
                } else if (visibleCount == 0 && details.zone == Zone.STREAMS) {
                    details = details.copy(
                        zone = if (it.streams.isNotEmpty()) Zone.FILTERS else Zone.BUTTONS,
                        index = 0,
                        stream = 0,
                        openFilter = null
                    )
                }
            }
        }
        if (!next.visible) menu = null
        if (changed) {
            view.visibility = if (next.visible) View.VISIBLE else View.GONE
            onVisibility(next.visible)
        }
    }

    fun command(line: String) {
        if (io.isShutdown) return
        val seq = cmdSeq.incrementAndGet()
        io.execute {
            try {
                if (!cmdsDir.exists()) cmdsDir.mkdirs()
                val tmp = File(files, "cmd-$seq.tmp")
                val dst = File(cmdsDir, "cmd-${"%012d".format(Locale.US, seq)}.cmd")
                tmp.writeText("$line\n")
                if (!tmp.renameTo(dst)) {
                    dst.writeText("$line\n")
                    tmp.delete()
                }
                handler.post { sendToTerminal("\u001b[24~") } // F12: "read the command queue"
            } catch (_: Exception) {
            }
        }
    }

    fun openMenu(area: MenuArea = MenuArea.SIDE) {
        menu = MenuCursor(area = area, tab = state.providers.indexOf(state.provider).coerceAtLeast(0))
    }

    /** Returns true when the key was used by the native screens. */
    fun onKey(e: KeyEvent): Boolean {
        if (!visible) return false
        val code = e.keyCode
        val isOk = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER ||
            code == KeyEvent.KEYCODE_NUMPAD_ENTER
        val down = e.action == KeyEvent.ACTION_DOWN
        // A held D-pad repeats faster than a slow box can redraw, so moves queue
        // up and the highlight keeps running after release. Cap the repeat rate.
        if (down && code in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (e.repeatCount > 0 && e.eventTime - lastMoveAt < 90) return true
            lastMoveAt = e.eventTime
        }
        if (state.popup != null) return popupKey(code, isOk, down, e.repeatCount)
        if (isOk) {
            // Short press selects; long press opens the menu (same as before).
            // A release whose press happened before these screens appeared is ignored.
            if (down && e.repeatCount == 0) {
                okPressed = true
                okHeld = false
            } else if (down && okPressed && !okHeld && e.eventTime - e.downTime >= 450) {
                okHeld = true
                openMenu()
            } else if (!down) {
                if (okPressed && !okHeld) select()
                okPressed = false
            }
            return true
        }
        val handled = when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> { if (down) move(0, -1); true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { if (down) move(0, 1); true }
            KeyEvent.KEYCODE_DPAD_LEFT -> { if (down) move(-1, 0); true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { if (down) move(1, 0); true }
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> {
                if (!down) { if (menu == null) openMenu() else menu = null }
                true
            }
            KeyEvent.KEYCODE_SEARCH, KeyEvent.KEYCODE_PROG_RED -> {
                if (!down) openMenu(MenuArea.KEYS)
                true
            }
            KeyEvent.KEYCODE_PROG_YELLOW -> { if (!down) toggleFavorite(); true }
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> { if (!down) back(); true }
            else -> typed(e, down)
        }
        return handled
    }

    /** The core owns popup selection, so keys are passed straight through to it. */
    private fun popupKey(code: Int, isOk: Boolean, down: Boolean, repeat: Int): Boolean {
        val isText = state.popup?.isText == true
        if (isOk) {
            if (down && repeat == 0) {
                okPressed = true
            } else if (!down) {
                // Text popups have nothing to select, so OK closes them.
                if (okPressed) sendToTerminal(if (isText) "\u001b" else "\r")
                okPressed = false
            }
            return true
        }
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> if (down) {
                if (isText) popupScroll = (popupScroll - 1).coerceAtLeast(0) else sendToTerminal("\u001b[A")
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> if (down) {
                if (isText) popupScroll++ else sendToTerminal("\u001b[B")
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> if (down && !isText) sendToTerminal("\u001b[D")
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (down && !isText) sendToTerminal("\u001b[C")
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> if (!down) sendToTerminal("\u001b")
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_SEARCH -> Unit
            else -> return false
        }
        return true
    }

    private fun typed(e: KeyEvent, down: Boolean): Boolean {
        val m = menu ?: return false
        if (e.keyCode == KeyEvent.KEYCODE_DEL) {
            if (down) menu = m.copy(text = m.text.dropLast(1))
            return true
        }
        val c = e.unicodeChar
        if (c < 32) return false
        if (down) menu = m.copy(text = m.text + c.toChar(), area = MenuArea.KEYS)
        return true
    }

    private fun back() {
        val h = state.home
        when {
            menu != null -> menu = null
            state.onDetails && details.openFilter != null -> {
                details = details.copy(openFilter = null)
            }
            state.onDetails -> sendToTerminal("\u001b")
            h != null && h.query.isNotEmpty() -> command("home")
            else -> onExit()
        }
    }

    private fun move(dx: Int, dy: Int) {
        when {
            menu != null -> moveMenu(dx, dy)
            state.onDetails -> moveDetails(dx, dy)
            else -> moveHome(dx, dy)
        }
    }

    private fun moveHome(dx: Int, dy: Int) {
        val rows = homeRows(state.home ?: return)
        var row = home.row.coerceIn(-1, (rows.size - 1).coerceAtLeast(-1))
        val cols = home.cols.toMutableMap()
        if (dy != 0) row = (row + dy).coerceIn(-1, (rows.size - 1).coerceAtLeast(-1))
        var top = home.top
        if (row == -1) {
            top = if (home.row == -1) (top + dx).coerceIn(0, 4) else 0
        } else if (dx != 0) {
            val r = rows[row]
            cols[r.kind] = ((cols[r.kind] ?: 0) + dx).coerceIn(0, r.cards.size - 1)
        }
        home = HomeCursor(row, cols, top)
        schedulePreview()
    }

    /** Asks for extra metadata only after the highlight rests on a result. */
    private fun schedulePreview() {
        previewTask?.let(handler::removeCallbacks)
        val rows = homeRows(state.home ?: return)
        val r = rows.getOrNull(home.row) ?: return
        if (r.kind != RowKind.RESULTS) return
        val col = home.cols[r.kind] ?: 0
        val task = Runnable { if (visible && !state.onDetails) command("preview results $col") }
        previewTask = task
        handler.postDelayed(task, 400L)
    }

    fun zones(d: Details): List<Zone> = buildList {
        add(Zone.BUTTONS)
        if (d.series && d.seasons.isNotEmpty()) add(Zone.SEASONS)
        if (d.series && d.episodes.isNotEmpty()) add(Zone.EPISODES)
        if (d.languages.size > 1) add(Zone.LANGUAGES)
        if (d.streams.isNotEmpty()) add(Zone.FILTERS)
        if (filteredStreams(d, details.filter).isNotEmpty()) add(Zone.STREAMS)
    }

    private fun moveDetails(dx: Int, dy: Int) {
        val d = state.details ?: return
        val open = details.openFilter
        if (open != null) {
            if (dx != 0) {
                val options = filterOptions(d, open, details.filter)
                val maxIdx = (options.size - 1).coerceAtLeast(0)
                details = details.copy(optionIndex = (details.optionIndex + dx).coerceIn(0, maxIdx))
                return
            }
            if (dy != 0) {
                details = details.copy(openFilter = null)
            }
        }
        val zones = zones(d)
        val zone = if (details.zone in zones) details.zone else Zone.BUTTONS
        val visibleStreams = filteredStreams(d, details.filter)
        if (zone == Zone.STREAMS && dy != 0) {
            val next = details.stream + dy
            if (next >= 0 && next < visibleStreams.size) {
                details = details.copy(zone = zone, stream = next)
                return
            }
            if (next >= visibleStreams.size) return
        }
        if (dy != 0) {
            val next = zones[(zones.indexOf(zone) + dy).coerceIn(0, zones.size - 1)]
            val index = when (next) {
                Zone.SEASONS -> d.seasonIndex
                Zone.EPISODES -> d.episodeIndex
                Zone.LANGUAGES -> d.languageIndex
                Zone.FILTERS -> 0
                else -> 0
            }
            if (next != zone) details = details.copy(zone = next, index = index, openFilter = null)
        } else if (dx != 0 && zone != Zone.STREAMS) {
            val count = when (zone) {
                Zone.BUTTONS -> 4
                Zone.SEASONS -> d.seasons.size
                Zone.EPISODES -> d.episodes.size
                Zone.LANGUAGES -> d.languages.size
                Zone.FILTERS -> if (details.filter.active) 4 else 3
                Zone.STREAMS -> 1
            }
            details = details.copy(
                zone = zone,
                index = (details.index + dx).coerceIn(0, (count - 1).coerceAtLeast(0))
            )
        }
    }

    private fun moveMenu(dx: Int, dy: Int) {
        val m = menu ?: return
        val tabs = state.providers.size
        menu = when (m.area) {
            MenuArea.SIDE -> when {
                dx > 0 -> m.copy(area = MenuArea.KEYS)
                else -> m.copy(side = (m.side + dy).coerceIn(0, MenuItem.entries.size - 1))
            }
            MenuArea.TABS -> when {
                dy > 0 -> m.copy(area = MenuArea.KEYS)
                dx < 0 && m.tab == 0 -> m.copy(area = MenuArea.SIDE)
                else -> m.copy(tab = (m.tab + dx).coerceIn(0, (tabs - 1).coerceAtLeast(0)))
            }
            MenuArea.KEYS -> when {
                dy < 0 && m.row == 0 -> m.copy(area = MenuArea.TABS)
                dx < 0 && m.col == 0 -> m.copy(area = MenuArea.SIDE)
                else -> m.copy(row = (m.row + dy).coerceIn(0, 3), col = (m.col + dx).coerceIn(0, 9))
            }
        }
    }

    private fun select() {
        val m = menu
        when {
            m != null -> selectMenu(m)
            state.onDetails -> selectDetails()
            else -> selectHome()
        }
    }

    private fun selectHome() {
        val rows = homeRows(state.home ?: return)
        if (home.row >= 0 && rows.isNotEmpty()) {
            val r = rows[home.row.coerceAtMost(rows.size - 1)]
            val col = (home.cols[r.kind] ?: 0).coerceAtMost(r.cards.size - 1)
            previewTask?.let(handler::removeCallbacks)
            command("open ${r.kind.id} $col")
            return
        }
        when (home.top) {
            0 -> openMenu(MenuArea.KEYS)
            1 -> openMenu(MenuArea.TABS)
            2 -> onLiveTv()
            3 -> command("favorites")
            else -> onSettings()
        }
    }

    private fun selectDetails() {
        val d = state.details ?: return
        val visibleStreams = filteredStreams(d, details.filter)
        val activeStream = visibleStreams.getOrNull(details.stream)
        when (details.zone) {
            Zone.BUTTONS -> when (details.index) {
                0 -> activeStream?.let { command("play ${it.index}") }
                1 -> command("favorite")
                2 -> activeStream?.let { command("download ${it.index}") }
                else -> {
                    if (visibleStreams.isNotEmpty()) {
                        details = details.copy(zone = Zone.STREAMS, openFilter = null)
                    } else if (d.streams.isNotEmpty()) {
                        details = details.copy(zone = Zone.FILTERS, index = 0, openFilter = null)
                    }
                }
            }
            Zone.SEASONS -> command("season ${details.index}")
            Zone.EPISODES -> command("episode ${details.index}")
            Zone.LANGUAGES -> command("language ${details.index}")
            Zone.FILTERS -> {
                val open = details.openFilter
                if (open != null) {
                    val options = filterOptions(d, open, details.filter)
                    val chosen = options.getOrNull(details.optionIndex)?.value
                    val nextFilter = when (open) {
                        FilterKind.SOURCE -> details.filter.copy(source = chosen)
                        FilterKind.QUALITY -> details.filter.copy(quality = chosen)
                        FilterKind.LANGUAGE -> details.filter.copy(language = chosen)
                    }
                    details = details.copy(
                        filter = nextFilter,
                        openFilter = null,
                        optionIndex = 0,
                        stream = 0
                    )
                } else if (details.index == 3 && details.filter.active) {
                    details = details.copy(
                        filter = StreamFilter(),
                        index = 0,
                        stream = 0,
                        openFilter = null,
                        optionIndex = 0
                    )
                } else {
                    val kind = FilterKind.entries.getOrNull(details.index) ?: return
                    val options = filterOptions(d, kind, details.filter)
                    val currentVal = when (kind) {
                        FilterKind.SOURCE -> details.filter.source
                        FilterKind.QUALITY -> details.filter.quality
                        FilterKind.LANGUAGE -> details.filter.language
                    }
                    val currentIdx = options.indexOfFirst {
                        (it.value == null && currentVal == null) ||
                            (it.value != null && currentVal != null && it.value.equals(currentVal, ignoreCase = true))
                    }.coerceAtLeast(0)
                    details = details.copy(openFilter = kind, optionIndex = currentIdx)
                }
            }
            Zone.STREAMS -> activeStream?.let { command("play ${it.index}") }
        }
    }

    /** The highlighted home card as "row index", or null on the top bar. */
    private fun focusedCard(): String? {
        val rows = homeRows(state.home ?: return null)
        val r = rows.getOrNull(home.row) ?: return null
        return "${r.kind.id} ${(home.cols[r.kind] ?: 0).coerceAtMost(r.cards.size - 1)}"
    }

    private fun toggleFavorite() {
        if (state.onDetails) command("favorite") else focusedCard()?.let { command("favorite-card $it") }
    }

    private fun selectMenu(m: MenuCursor) {
        when (m.area) {
            MenuArea.TABS -> state.providers.getOrNull(m.tab)?.let {
                command("provider $it")
                menu = m.copy(area = MenuArea.KEYS)
            }
            MenuArea.KEYS -> when (val key = KEY_ROWS[m.row][m.col]) {
                "Space" -> menu = m.copy(text = m.text + " ")
                "DEL" -> menu = m.copy(text = m.text.dropLast(1))
                "Clear" -> menu = m.copy(text = "")
                "GO" -> if (m.text.isNotBlank()) {
                    menu = null
                    home = HomeCursor()
                    command("search ${m.text.trim()}")
                }
                else -> menu = m.copy(text = m.text + key.lowercase())
            }
            MenuArea.SIDE -> {
                val item = MenuItem.entries[m.side]
                if (item == MenuItem.SEARCH) {
                    menu = m.copy(area = MenuArea.KEYS)
                    return
                }
                menu = null
                when (item) {
                    MenuItem.BROWSE -> command("browse")
                    MenuItem.FAVORITE -> toggleFavorite()
                    MenuItem.DOWNLOAD -> {
                        if (state.onDetails) {
                            state.details?.let { d ->
                                filteredStreams(d, details.filter).getOrNull(details.stream)
                            }?.let { command("download ${it.index}") }
                        } else {
                            focusedCard()?.let { command("open $it") }
                        }
                    }
                    MenuItem.HISTORY -> command("search /history")
                    MenuItem.LIVE_TV -> onLiveTv()
                    MenuItem.ADDONS -> command("addons")
                    MenuItem.SETTINGS -> onSettings()
                    MenuItem.SEARCH -> Unit
                }
            }
        }
    }
}
