package com.moviebox.tv.nativeui

import android.app.Activity
import android.os.Handler
import android.view.KeyEvent
import android.view.View
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import java.io.File
import java.util.concurrent.ExecutorService

enum class RowKind(val id: String) { CONTINUE("cw"), RESULTS("results"), FAVORITES("fav") }

data class HomeRow(val kind: RowKind, val title: String, val cards: List<Card>)

/** Home focus. row = -1 is the top bar (col 0 = search, 1..4 = tabs). */
data class HomeCursor(val row: Int = 0, val cols: Map<RowKind, Int> = emptyMap(), val top: Int = 0)

enum class Zone { BUTTONS, SEASONS, EPISODES, LANGUAGES, STREAMS }

data class DetailsCursor(val zone: Zone = Zone.BUTTONS, val index: Int = 0, val stream: Int = 0)

enum class MenuItem(val label: String) {
    SEARCH("Search"), BROWSE("Browse"), FAVORITE("Favorite / Unfavorite"), DOWNLOAD("Download"),
    HISTORY("Watch History"), LIVE_TV("Live TV"), ADDONS("Addons & Sources"), SETTINGS("Settings")
}

enum class MenuArea { SIDE, TABS, KEYS }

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

    private val files = activity.filesDir
    private var detailsTitle: String? = null
    private var previewTask: Runnable? = null
    private var okHeld = false
    private var okPressed = false

    val visible: Boolean get() = state.visible

    init {
        view.visibility = View.GONE
        view.isFocusable = false
        view.setContent { NativeRoot(this) }
    }

    /** Reads and parses off the main thread so scrolling never stalls. */
    fun refresh() {
        if (io.isShutdown) return
        io.execute {
            val next = try {
                parseUiState(File(files, "ui.json").readText())
            } catch (_: Exception) {
                return@execute
            }
            handler.post { show(next) }
        }
    }

    fun hide() = show(UiState())

    private fun show(next: UiState) {
        if (activity.isFinishing || activity.isDestroyed) return
        val changed = next.visible != state.visible
        state = next
        next.details?.let {
            if (it.title != detailsTitle) {
                detailsTitle = it.title
                details = DetailsCursor(stream = it.streamIndex)
            } else if (it.streams.isNotEmpty() && details.stream >= it.streams.size) {
                details = details.copy(stream = 0)
            }
        }
        if (!next.visible) menu = null
        if (changed) {
            view.visibility = if (next.visible) View.VISIBLE else View.GONE
            onVisibility(next.visible)
        }
    }

    private fun command(line: String) {
        try {
            File(files, "ui-cmd.txt").appendText("$line\n")
            sendToTerminal("\u001b[24~") // F12: "read the command file"
        } catch (_: Exception) {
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
        if (d.streams.isNotEmpty()) add(Zone.STREAMS)
    }

    private fun moveDetails(dx: Int, dy: Int) {
        val d = state.details ?: return
        val zones = zones(d)
        val zone = if (details.zone in zones) details.zone else Zone.BUTTONS
        if (zone == Zone.STREAMS && dy != 0) {
            val next = details.stream + dy
            if (next >= 0 && next < d.streams.size) {
                details = details.copy(zone = zone, stream = next)
                return
            }
            if (next >= d.streams.size) return
        }
        if (dy != 0) {
            val next = zones[(zones.indexOf(zone) + dy).coerceIn(0, zones.size - 1)]
            val index = when (next) {
                Zone.SEASONS -> d.seasonIndex
                Zone.EPISODES -> d.episodeIndex
                Zone.LANGUAGES -> d.languageIndex
                else -> 0
            }
            if (next != zone) details = details.copy(zone = next, index = index)
        } else if (dx != 0 && zone != Zone.STREAMS) {
            val count = when (zone) {
                Zone.BUTTONS -> 4
                Zone.SEASONS -> d.seasons.size
                Zone.EPISODES -> d.episodes.size
                Zone.LANGUAGES -> d.languages.size
                Zone.STREAMS -> 1
            }
            details = details.copy(zone = zone, index = (details.index + dx).coerceIn(0, count - 1))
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
        when (details.zone) {
            Zone.BUTTONS -> when (details.index) {
                0 -> if (d.streams.isNotEmpty()) command("play ${details.stream}")
                1 -> command("favorite")
                2 -> if (d.streams.isNotEmpty()) command("download ${details.stream}")
                else -> if (d.streams.isNotEmpty()) details = details.copy(zone = Zone.STREAMS)
            }
            Zone.SEASONS -> command("season ${details.index}")
            Zone.EPISODES -> command("episode ${details.index}")
            Zone.LANGUAGES -> command("language ${details.index}")
            Zone.STREAMS -> command("play ${details.stream}")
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
                        if (state.onDetails) command("download ${details.stream}")
                        else focusedCard()?.let { command("open $it") }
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
