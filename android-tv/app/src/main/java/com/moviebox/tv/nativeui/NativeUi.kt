package com.moviebox.tv.nativeui

import android.app.Activity
import android.content.SharedPreferences
import android.os.Handler
import android.view.InputDevice
import android.view.KeyEvent
import android.view.View
import android.widget.Toast
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import com.moviebox.tv.APP_THEMES
import com.moviebox.tv.AppTheme
import com.moviebox.tv.livetv.liveFavorites
import org.json.JSONObject
import com.moviebox.tv.livetv.removeLiveFavorite
import java.util.Locale
import java.util.concurrent.ExecutorService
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
                val name = s.addon.trim()
                if (name.isEmpty()) continue
                val key = name.lowercase(Locale.US)
                val cur = counts[key]
                counts[key] = (cur?.first ?: name) to ((cur?.second ?: 0) + 1)
            }
            counts.values
                .sortedWith(
                    compareByDescending<Pair<String, Int>> { it.second }
                        .thenBy { it.first.lowercase(Locale.US) }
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
                    val key = lang.lowercase(Locale.US)
                    val cur = counts[key]
                    counts[key] = (cur?.first ?: lang) to ((cur?.second ?: 0) + 1)
                }
            }
            counts.values
                .sortedWith(
                    compareByDescending<Pair<String, Int>> { it.second }
                        .thenBy { it.first.lowercase(Locale.US) }
                )
                .forEach { (lang, count) -> options.add(FilterOption(lang, lang, count)) }
        }
    }
    return options
}

enum class MenuItem(val label: String) {
    SEARCH("Search"), BROWSE("Browse"), FAVORITE("Favorite / Unfavorite"), DOWNLOAD("Download"),
    HISTORY("Watch History"), LIVE_TV("Live TV"), ADDONS("Stremio Addons"), SETTINGS("Settings")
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

/** Remote position in Settings. header >= 0 means a top tab is highlighted. */
@Immutable
data class SettingsCursor(val section: Int = 0, val row: Int = 0, val inRail: Boolean = false, val header: Int = -1)

val KEY_ROWS: List<List<String>> = listOf(
    listOf("A", "B", "C", "D", "E", "F", "G", "H", "I", "J"),
    listOf("K", "L", "M", "N", "O", "P", "Q", "R", "S", "T"),
    listOf("U", "V", "W", "X", "Y", "Z", "1", "2", "3", "4"),
    listOf("5", "6", "7", "8", "9", "0", "Space", "DEL", "Clear", "GO")
)

/** Marks Home cards that are Live TV channels; their id is the favourite key. */
const val LIVE_TV_CARD = "LiveTV"

fun homeRows(
    home: Home,
    showHistory: Boolean,
    showFavorites: Boolean = true,
    showLiveFavoritesOnHome: Boolean = true,
    live: List<Card> = emptyList()
): List<HomeRow> = buildList {
    val favoritesView = home.query.equals("/favorites", ignoreCase = true)
    if (showHistory && home.query.isEmpty() && home.continueWatching.isNotEmpty()) {
        add(HomeRow(RowKind.CONTINUE, "Continue Watching", home.continueWatching))
    }
    if (!favoritesView && home.results.isNotEmpty()) add(HomeRow(RowKind.RESULTS, home.title, home.results))
    val favorites = if (favoritesView) home.results else home.favorites
    val liveCards = if (favoritesView || showLiveFavoritesOnHome) live else emptyList()
    val all = favorites + liveCards
    if ((favoritesView || (home.query.isEmpty() && showFavorites)) && all.isNotEmpty()) {
        add(HomeRow(RowKind.FAVORITES, "Favorites", all))
    }
}

private enum class PopupMode {
    NONE, BROWSE, PROVIDER, SOURCES, ADDONS, ADDON_ACTIONS, THEME, SUBTITLES, DOWNLOAD_SUBTITLES, HELP, OVERVIEW
}

/**
 * Direct JNI-backed controller for the Compose Android TV UI.
 * No terminal emulator, no ui.json, and no ui-cmd.txt IPC.
 */
class NativeUi(
    private val activity: Activity,
    val view: ComposeView,
    private val prefs: SharedPreferences,
    private val handler: Handler,
    private val io: ExecutorService,
    private val onReady: () -> Unit,
    private val onPlay: (NativePlaybackResponse) -> Unit,
    private val onLiveTv: () -> Unit,
    private val onPlayFavoriteChannel: (String) -> Unit,
    private val onOpenMenuDrawer: () -> Unit,
    private val onPickPlayer: () -> Unit,
    private val onPickDownloadFolder: () -> Unit,
    private val onOpenStremioInstaller: () -> Unit,
    private val onCheckUpdates: () -> Unit,
    private val onThemeChanged: (String) -> Unit,
    private val onRunSelfTest: () -> Unit,
    private val onExit: () -> Unit
) {
    var state by mutableStateOf(
        UiState(
            visible = true,
            loading = true,
            showHistory = prefs.getBoolean("show_history", true),
            showFavorites = prefs.getBoolean("show_favorites", true),
            showLiveFavoritesOnHome = prefs.getBoolean("show_live_favorites_home", true),
            liveFavorites = liveFavoriteCards()
        )
    )
        private set
    var home by mutableStateOf(HomeCursor())
        private set
    var details by mutableStateOf(DetailsCursor())
        private set
    var menu by mutableStateOf<MenuCursor?>(null)
        private set
    var popupScroll by mutableStateOf(0)

    private val reqSeq = AtomicLong(0)
    private val playSeq = AtomicLong(0)
    // Paging state for the results row; listEpoch changes whenever the list is replaced.
    private var listEpoch = 0L
    private var homeTab = "2"
    private var pageNum = 1
    private var noMore = true
    private var loadingMore = false
    private var readySignaled = false
    private var homeDirty = false
    private var popupMode = PopupMode.NONE
    private var selectedAddonId: String? = null
    var settingsData by mutableStateOf<NativeSettingsResponse?>(null)
        private set
    var settings by mutableStateOf<SettingsCursor?>(null)
        private set
    var settingsTick by mutableStateOf(0)
        private set
    private var lastSettings = SettingsCursor()
    private var pendingSubtitleStreamIndex: Int = -1
    private var okHeld = false
    private var okPressed = false
    private var lastMoveAt = 0L
    private var pendingMessageClear: Runnable? = null

    private fun clearBannerMessageSoon(expected: String?, delayMs: Long = 3000L) {
        pendingMessageClear?.let { handler.removeCallbacks(it) }
        pendingMessageClear = null
        if (expected.isNullOrBlank()) return
        val task = Runnable {
            if (state.message == expected) {
                state = state.copy(message = null)
            }
            pendingMessageClear = null
        }
        pendingMessageClear = task
        handler.postDelayed(task, delayMs)
    }

    private val downloadPollTask = object : Runnable {
        override fun run() {
            if (io.isShutdown) return
            io.execute {
                val st = NativeBridge.downloadStatus()
                handler.post {
                    when (st.status) {
                        "running" -> {
                            state = state.copy(
                                download = "Downloading ${st.title}  ${st.progress.toInt()}%"
                            )
                            handler.postDelayed(this, 1000L)
                        }
                        "done" -> {
                            val msg = "Saved: ${st.title}"
                            state = state.copy(download = null, message = msg)
                            clearBannerMessageSoon(msg)
                            Toast.makeText(activity, "Download complete: ${st.title}", Toast.LENGTH_LONG).show()
                        }
                        "cancelled" -> {
                            val msg = "Download cancelled."
                            state = state.copy(download = null, message = msg)
                            clearBannerMessageSoon(msg)
                        }
                        "error" -> {
                            val msg = st.error ?: "Download failed."
                            state = state.copy(download = null, message = msg)
                            clearBannerMessageSoon(msg, 4500L)
                            Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                        }
                        else -> {
                            state = state.copy(download = null)
                        }
                    }
                }
            }
        }
    }

    init {
        view.visibility = View.VISIBLE
        view.isFocusable = true
        view.setContent { NativeRoot(this) }
    }

    fun loadHome(provider: String = state.provider, tabId: String = "2") {
        closeSettings()
        val seq = reqSeq.incrementAndGet()
        listEpoch++
        homeTab = tabId
        pageNum = 1
        noMore = true
        loadingMore = false
        homeDirty = false
        popupMode = PopupMode.NONE
        state = state.copy(
            visible = true,
            onDetails = false,
            provider = provider,
            loading = true,
            popup = null,
            message = null
        )
        io.execute {
            val res = NativeBridge.home(provider, tabId, 1)
            handler.post {
                if (seq != reqSeq.get()) return@post
                state = state.copy(
                    visible = true,
                    onDetails = false,
                    provider = res.provider,
                    providers = res.providers,
                    loading = false,
                    home = res.home,
                    details = null,
                    message = res.error
                )
                home = if (rowsFor(res.home).isEmpty()) HomeCursor(row = -1, top = 1) else HomeCursor()
                noMore = res.home.results.isEmpty()
                if (!readySignaled) {
                    readySignaled = true
                    onReady()
                }
            }
        }
    }

    private fun liveFavoriteCards(): List<Card> = liveFavorites(activity).map {
        Card(
            title = it.channel.name, year = "", series = false, image = it.channel.logo,
            progress = null, rating = null, duration = null, genres = it.channel.category,
            season = 0, episode = 0, id = it.key, provider = LIVE_TV_CARD
        )
    }

    fun refreshLiveFavorites() {
        state = state.copy(liveFavorites = liveFavoriteCards())
        clampHomeRow()
    }

    private fun rowsFor(current: Home) = homeRows(current, state.showHistory, state.showFavorites, state.showLiveFavoritesOnHome, state.liveFavorites)

    private fun clampHomeRow() {
        val rows = state.home?.let(::rowsFor) ?: return
        if (home.row >= rows.size) home = home.copy(row = rows.size - 1)
    }

    fun refreshHome() {
        if (!state.onDetails) {
            homeDirty = false
            refreshLibrary()
        } else {
            homeDirty = true
        }
    }

    /** Updates history and favorites without replacing search or browse results. */
    private fun refreshLibrary() {
        val epoch = listEpoch
        val provider = state.provider
        val query = state.home?.query.orEmpty()
        io.execute {
            val continuing = NativeBridge.search(provider, "/continue").items.map { it.card }
            val favorites = NativeBridge.search(provider, "/favorites").items.map { it.card }
            val history = if (query.equals("/history", ignoreCase = true)) {
                NativeBridge.search(provider, "/history").items.map { it.card }
            } else {
                null
            }
            handler.post {
                if (epoch != listEpoch) return@post
                val current = state.home ?: return@post
                val results = when {
                    query.equals("/favorites", ignoreCase = true) -> favorites
                    history != null -> history
                    else -> current.results
                }
                state = state.copy(
                    home = current.copy(
                        continueWatching = continuing,
                        favorites = favorites,
                        results = results
                    )
                )
                // Un-favouriting can remove the last row; keep focus on a real one.
                clampHomeRow()
            }
        }
    }

    private fun loadMore() {
        val current = state.home ?: return
        if (loadingMore || noMore || state.loading) return
        loadingMore = true
        val epoch = listEpoch
        val provider = state.provider
        val tab = homeTab
        val next = pageNum + 1
        val query = current.query
        io.execute {
            val cards: List<Card>
            val last: Boolean
            val error: String?
            if (query.isEmpty()) {
                val res = NativeBridge.home(provider, tab, next)
                cards = res.home.results
                last = false
                error = res.error
            } else {
                val res = NativeBridge.search(provider, query, next)
                cards = res.items.map { it.card }
                last = res.exhausted
                error = res.error
            }
            handler.post {
                if (epoch != listEpoch) return@post
                loadingMore = false
                if (error != null) return@post
                val shown = state.home ?: return@post
                val seen = shown.results.mapTo(HashSet()) { "${it.provider}/${it.id}" }
                val fresh = cards.filter { seen.add("${it.provider}/${it.id}") }
                if (last || fresh.isEmpty()) noMore = true
                if (fresh.isNotEmpty()) {
                    pageNum = next
                    state = state.copy(home = shown.copy(results = shown.results + fresh))
                }
            }
        }
    }

    fun switchProvider(provider: String) {
        loadHome(provider)
    }

    fun handleCommandLine(raw: String) {
        val trimmed = raw.trim().removeSuffix("\r").trim()
        if (trimmed.isEmpty()) return
        val lower = trimmed.lowercase(Locale.US)
        when {
            lower == "f" -> toggleFavoriteCurrent()
            lower == "d" -> downloadCurrent()
            lower == "b" -> cycleStreamFilter()
            lower == "/browse" -> openBrowsePopup()
            lower == "/settings" -> openSettings()
            lower == "/config" || lower == "/addons" || lower == "/stremio" -> openAddonsPopup()
            lower.startsWith("/addon add ") -> {
                val url = trimmed.substring(11).trim()
                if (url.isNotEmpty()) installStremioUrl(url)
            }
            lower.startsWith("/stremio add ") -> {
                val url = trimmed.substring(13).trim()
                if (url.isNotEmpty()) installStremioUrl(url)
            }
            lower.startsWith("/config add ") -> {
                val url = trimmed.substring(12).trim()
                if (url.isNotEmpty()) installStremioUrl(url)
            }
            lower == "/favorites" -> runSearch("/favorites")
            lower == "/history" -> runSearch("/history")
            lower == "/help" -> openHelpPopup()
            lower == "/clear" -> loadHome(state.provider)
            lower == "/list" || lower.startsWith("/list ") -> onLiveTv()
            lower == "/stream" || lower == "/streaming" -> loadHome(state.provider)
            lower.startsWith("/provider ") -> {
                val target = trimmed.substring(10).trim()
                if (target.isNotEmpty()) loadHome(target)
            }
            else -> runSearch(trimmed)
        }
    }

    fun runSearch(query: String, forceRefresh: Boolean = false) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            loadHome(state.provider)
            return
        }
        closeSettings()
        val seq = reqSeq.incrementAndGet()
        listEpoch++
        pageNum = 1
        noMore = true
        loadingMore = false
        popupMode = PopupMode.NONE
        val provider = state.provider
        val title = when {
            trimmed.equals("/favorites", ignoreCase = true) -> "Favorites"
            trimmed.equals("/history", ignoreCase = true) -> "Watch History"
            else -> "Results for \u201c$trimmed\u201d"
        }
        state = state.copy(
            onDetails = false,
            loading = true,
            popup = null,
            message = "Searching\u2026"
        )
        io.execute {
            val res = NativeBridge.search(provider, trimmed, 1, forceRefresh)
            handler.post {
                if (seq != reqSeq.get()) return@post
                val existingHome = state.home
                val cards = res.items.map { it.card }
                val searchMsg = res.error ?: if (cards.isNotEmpty()) "Found ${cards.size} results." else null
                state = state.copy(
                    onDetails = false,
                    provider = res.provider,
                    loading = false,
                    home = Home(
                        query = trimmed,
                        title = title,
                        continueWatching = existingHome?.continueWatching.orEmpty(),
                        favorites = existingHome?.favorites.orEmpty(),
                        results = cards,
                        error = res.error ?: if (cards.isEmpty()) "No matches for '$trimmed'." else null
                    ),
                    details = null,
                    message = searchMsg
                )
                if (res.error == null) clearBannerMessageSoon(searchMsg)
                home = HomeCursor()
                noMore = res.exhausted
            }
        }
    }

    fun openCard(card: Card) {
        if (card.id.isBlank()) return
        val seq = reqSeq.incrementAndGet()
        popupMode = PopupMode.NONE
        val targetProvider = card.provider.ifBlank { state.provider }
        state = state.copy(
            onDetails = true,
            loading = true,
            popup = null,
            message = "Loading details\u2026",
            details = Details(
                title = card.title,
                year = card.year.ifBlank { null },
                duration = card.duration,
                rating = card.rating,
                genres = card.genres?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty(),
                description = null,
                image = card.image,
                series = card.series,
                favorite = false,
                seasons = emptyList(),
                seasonIndex = 0,
                episodes = emptyList(),
                episodeIndex = 0,
                languages = emptyList(),
                languageIndex = 0,
                streams = emptyList(),
                streamIndex = 0,
                fetching = true,
                error = null,
                id = card.id,
                provider = targetProvider
            )
        )
        details = DetailsCursor()
        io.execute {
            val res = NativeBridge.details(targetProvider, card.id, card.season, card.episode, false)
            handler.post {
                if (seq != reqSeq.get()) return@post
                if (res.details != null) {
                    state = state.copy(
                        onDetails = true,
                        loading = false,
                        details = res.details,
                        message = res.details.error
                    )
                    details = DetailsCursor()
                    pollStreamsIfLoading(seq)
                } else {
                    state = state.copy(
                        loading = false,
                        details = state.details?.copy(fetching = false, error = res.error),
                        message = res.error
                    )
                }
            }
        }
    }

    private fun switchSeason(seasonIndex: Int) {
        val d = state.details ?: return
        val seasonNum = d.seasons.getOrNull(seasonIndex) ?: return
        val seq = reqSeq.incrementAndGet()
        clearBannerMessageSoon(null)
        details = details.copy(stream = 0, filter = StreamFilter(), openFilter = null, optionIndex = 0)
        state = state.copy(
            message = "Loading Season $seasonNum streams\u2026",
            details = d.copy(
                seasonIndex = seasonIndex,
                episodeIndex = 0,
                streams = emptyList(),
                fetching = true,
                loadingMore = false,
                error = null
            )
        )
        io.execute {
            val res = NativeBridge.switchEpisode(seasonNum, 0)
            handler.post {
                if (seq != reqSeq.get()) return@post
                applyDetailsUpdate(res)
                pollStreamsIfLoading(seq)
            }
        }
    }

    private fun switchEpisode(episodeIndex: Int) {
        val d = state.details ?: return
        val seasonNum = d.seasons.getOrNull(d.seasonIndex) ?: 1
        val epNum = d.episodes.getOrNull(episodeIndex) ?: return
        val seq = reqSeq.incrementAndGet()
        clearBannerMessageSoon(null)
        details = details.copy(stream = 0, filter = StreamFilter(), openFilter = null, optionIndex = 0)
        state = state.copy(
            message = "Loading S${seasonNum} E${epNum} streams\u2026",
            details = d.copy(
                episodeIndex = episodeIndex,
                streams = emptyList(),
                fetching = true,
                loadingMore = false,
                error = null
            )
        )
        io.execute {
            val res = NativeBridge.switchEpisode(seasonNum, epNum)
            handler.post {
                if (seq != reqSeq.get()) return@post
                applyDetailsUpdate(res)
                pollStreamsIfLoading(seq)
            }
        }
    }

    private fun switchLanguage(languageIndex: Int) {
        val d = state.details ?: return
        val langLabel = d.languages.getOrNull(languageIndex) ?: "language"
        val seq = reqSeq.incrementAndGet()
        clearBannerMessageSoon(null)
        details = details.copy(stream = 0, filter = StreamFilter(), openFilter = null, optionIndex = 0)
        state = state.copy(
            message = "Switching to $langLabel\u2026",
            details = d.copy(
                languageIndex = languageIndex,
                streams = emptyList(),
                fetching = true,
                loadingMore = false,
                error = null
            )
        )
        io.execute {
            val res = NativeBridge.switchLanguage(languageIndex)
            handler.post {
                if (seq != reqSeq.get()) return@post
                applyDetailsUpdate(res)
                pollStreamsIfLoading(seq)
            }
        }
    }

    /** Adds streams from slower providers while the first ones are already playable. */
    private fun pollStreamsIfLoading(seq: Long) {
        if (state.details?.loadingMore != true) return
        handler.postDelayed({
            if (seq != reqSeq.get() || io.isShutdown) return@postDelayed
            io.execute {
                val res = NativeBridge.pollStreams()
                handler.post {
                    if (seq != reqSeq.get()) return@post
                    val shown = state.details ?: return@post
                    val next = res.details
                    state = if (next != null) {
                        // Only the stream fields change, so the cursor and filters stay put.
                        state.copy(
                            details = shown.copy(
                                streams = next.streams,
                                loadingMore = next.loadingMore,
                                error = next.error
                            )
                        )
                    } else {
                        state.copy(details = shown.copy(loadingMore = false))
                    }
                    pollStreamsIfLoading(seq)
                }
            }
        }, 700L)
    }

    private fun applyDetailsUpdate(res: NativeDetailsResponse) {
        if (!state.onDetails) return
        if (res.details != null) {
            val count = res.details.streams.size
            val doneMsg = res.details.error ?: if (count > 0) {
                "Loaded $count stream${if (count == 1) "" else "s"}"
            } else {
                null
            }
            state = state.copy(loading = false, details = res.details, message = doneMsg)
            if (res.details.error == null) clearBannerMessageSoon(doneMsg, 2200L)
            details = details.copy(stream = 0, filter = StreamFilter(), openFilter = null, optionIndex = 0)
        } else {
            state = state.copy(
                loading = false,
                details = state.details?.copy(fetching = false, error = res.error),
                message = res.error
            )
        }
    }

    private fun requestPlayback(streamIndex: Int) {
        val d = state.details ?: return
        if (d.fetching) return
        if (d.subtitles.size > 1) {
            pendingSubtitleStreamIndex = streamIndex
            popupMode = PopupMode.SUBTITLES
            popupScroll = 0
            val rows = buildList {
                add(PopupRow("Auto / Best English", ""))
                d.subtitles.forEach { add(PopupRow(it, "")) }
            }
            state = state.copy(
                popup = Popup("Subtitles", false, rows, emptyList(), 0, emptyList(), 0)
            )
            return
        }
        resolveAndPlay(streamIndex, -1)
    }

    private fun resolveAndPlay(streamIndex: Int, subtitleIndex: Int) {
        if (state.resolving) return
        val seq = reqSeq.incrementAndGet()
        val play = playSeq.incrementAndGet()
        state = state.copy(resolving = true, message = "Resolving stream\u2026")
        io.execute {
            val res = NativeBridge.resolvePlayback(streamIndex, subtitleIndex)
            handler.post {
                if (activity.isFinishing || activity.isDestroyed) {
                    if (res.ok && !io.isShutdown) {
                        io.execute { NativeBridge.stopPlayback() }
                    }
                    return@post
                }
                if (seq != reqSeq.get()) {
                    // A newer play owns the resolving flag and the native player session.
                    if (play != playSeq.get()) return@post
                    if (state.resolving) state = state.copy(resolving = false)
                    if (res.ok && !io.isShutdown) {
                        io.execute { NativeBridge.stopPlayback() }
                    }
                    return@post
                }
                state = state.copy(resolving = false, message = res.error)
                onPlay(res)
            }
        }
    }

    private fun requestDownload(streamIndex: Int) {
        val d = state.details ?: return
        if (d.fetching) return
        if (d.subtitles.size > 1) {
            pendingSubtitleStreamIndex = streamIndex
            popupMode = PopupMode.DOWNLOAD_SUBTITLES
            popupScroll = 0
            val rows = buildList {
                add(PopupRow("Auto / Best English", ""))
                d.subtitles.forEach { add(PopupRow(it, "")) }
                add(PopupRow("No subtitles", ""))
            }
            state = state.copy(
                popup = Popup("Download subtitles", false, rows, emptyList(), 0, emptyList(), 0)
            )
            return
        }
        startDownload(streamIndex, -1)
    }

    private fun startDownload(streamIndex: Int, subtitleIndex: Int) {
        val customDir = prefs.getString("download_dir", null).orEmpty()
        state = state.copy(message = "Starting download\u2026")
        io.execute {
            val res = NativeBridge.startDownload(streamIndex, subtitleIndex, customDir)
            handler.post {
                if (res.ok) {
                    state = state.copy(message = res.message)
                    handler.removeCallbacks(downloadPollTask)
                    handler.postDelayed(downloadPollTask, 500L)
                } else {
                    state = state.copy(message = res.error ?: "Download failed.")
                    Toast.makeText(activity, res.error ?: "Download failed.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun cancelDownload() {
        io.execute {
            NativeBridge.cancelDownload()
            handler.post {
                handler.removeCallbacks(downloadPollTask)
                state = state.copy(download = null, message = "Download cancelled.")
            }
        }
    }

    private fun toggleFavoriteCurrent() {
        if (state.onDetails) {
            val d = state.details ?: return
            io.execute {
                val fav = NativeBridge.toggleFavorite(
                    d.provider.ifBlank { state.provider },
                    d.id,
                    d.title,
                    d.year.orEmpty(),
                    d.series,
                    d.image.orEmpty()
                )
                handler.post {
                    homeDirty = true
                    val msg = if (fav) "Added to Favorites" else "Removed from Favorites"
                    state = state.copy(
                        details = state.details?.copy(favorite = fav),
                        message = msg
                    )
                    clearBannerMessageSoon(msg)
                }
            }
        } else {
            val card = focusedCard() ?: return
            if (card.provider == LIVE_TV_CARD) {
                removeLiveFavorite(activity, card.id)
                val msg = "Removed from Favorites"
                state = state.copy(message = msg)
                clearBannerMessageSoon(msg)
                refreshLiveFavorites()
                return
            }
            io.execute {
                val fav = NativeBridge.toggleFavorite(
                    card.provider.ifBlank { state.provider },
                    card.id,
                    card.title,
                    card.year,
                    card.series,
                    card.image.orEmpty()
                )
                handler.post {
                    val msg = if (fav) "Added to Favorites" else "Removed from Favorites"
                    state = state.copy(message = msg)
                    clearBannerMessageSoon(msg)
                    refreshLibrary()
                }
            }
        }
    }

    private fun downloadCurrent() {
        if (state.onDetails) {
            val d = state.details ?: return
            val stream = filteredStreams(d, details.filter).getOrNull(details.stream)
                ?: d.streams.firstOrNull()
            if (stream != null) {
                requestDownload(stream.index)
            } else {
                state = state.copy(message = "No playable stream to download.")
            }
        } else {
            focusedCard()?.takeIf { it.provider != LIVE_TV_CARD }?.let(::openCard)
        }
    }

    private fun cycleStreamFilter() {
        val d = state.details
        if (!state.onDetails || d == null || d.streams.isEmpty()) {
            state = state.copy(message = "Open a title with streams to cycle filters.")
            return
        }
        val options = filterOptions(d, FilterKind.SOURCE, details.filter)
        if (options.size <= 1) {
            state = state.copy(message = "No extra stream sources to filter.")
            return
        }
        val cur = details.filter.source
        val curIdx = options.indexOfFirst {
            (it.value == null && cur == null) ||
                (it.value != null && cur != null && it.value.equals(cur, ignoreCase = true))
        }.coerceAtLeast(0)
        val next = options[(curIdx + 1) % options.size]
        details = details.copy(
            filter = details.filter.copy(source = next.value),
            openFilter = null,
            optionIndex = 0,
            stream = 0
        )
        val msg = "Source filter: ${next.label} (${next.count})"
        state = state.copy(message = msg)
        clearBannerMessageSoon(msg)
    }

    private fun openBrowsePopup() {
        io.execute {
            val cfg = NativeBridge.settingsGet()
            handler.post {
                settingsData = cfg
                val rows = cfg.browsePresets.ifEmpty {
                    listOf("Trending", "Top Rated", "Newest")
                }.map { PopupRow(it, "") }
                popupMode = PopupMode.BROWSE
                popupScroll = 0
                state = state.copy(popup = Popup("Browse", false, rows, emptyList(), 0, emptyList(), 0))
            }
        }
    }

    fun openSettings() {
        menu = null
        io.execute {
            val cfg = NativeBridge.settingsGet()
            handler.post {
                settingsData = cfg
                popupMode = PopupMode.NONE
                state = state.copy(onDetails = false, popup = null)
                settings = lastSettings.copy(header = -1, inRail = false)
            }
        }
    }

    private fun closeSettings() {
        settings?.let { lastSettings = it }
        settings = null
    }

    fun openFavorites() {
        closeSettings()
        menu = null
        home = HomeCursor()
        runSearch("/favorites")
    }

    fun openSearch() {
        closeSettings()
        openMenu(MenuArea.KEYS)
    }

    /** Player and folder pickers are dialogs; redraw their values when they close. */
    fun onWindowFocus() {
        settingsTick++
    }

    fun settingsRows(section: Int): List<SettingRow> {
        val cfg = settingsData ?: return emptyList()
        val pick = SettingKind.PICKER
        val value = SettingKind.VALUE
        return when (section) {
            0 -> listOf(
                SettingRow("Default Media Player", com.moviebox.tv.PlayerBridge.displayLabel(prefs.getString("player_pkg", null)),
                    pick, "Choose Built-in Player (Media3) or an external player for movies & series"),
                SettingRow("Download Folder", "Change", pick,
                    "Select internal storage or a connected USB drive for downloads",
                    prefs.getString("download_dir", null) ?: cfg.downloadDir),
                SettingRow("MovieBox Compatibility", if (cfg.movieboxExtendedCompat) "Extended" else "Classic",
                    value, "Switch between Extended and Classic resolver compatibility"),
                SettingRow("Active Download", if (state.download != null) "Cancel" else "Idle",
                    if (state.download != null) value else SettingKind.STATUS,
                    "Shows current download status or lets you cancel an active transfer", state.download),
                SettingRow("Open App In", if (prefs.getBoolean("start_live_tv", false)) "Live TV" else "Streaming",
                    value, "Choose which side the app opens on")
            )
            1 -> listOf(
                SettingRow("Streaming Sources", "${cfg.sources.count { it.enabled }} Active", pick, "Turn built-in streaming providers on or off"),
                SettingRow("Stremio Addons", "${cfg.stremioAddons.count { it.enabled }} Active • ${cfg.stremioAddons.size} Installed", pick, "Install, enable, refresh, or remove Stremio addons"),
                SettingRow("Show Torrent Streams", "", SettingKind.TOGGLE, "Show magnet/torrent streams from Stremio addons (plays via TorrServe or external torrent app)", on = cfg.showTorrentStreams),
                SettingRow("Live TV", "Open", pick, "Go to Live TV"),
                SettingRow("Run Self-Test", "Run", pick, "Check that MovieBox playback is working")
            )
            2 -> listOf(
                SettingRow("Theme", AppTheme.find(prefs.getString("ui_theme", cfg.theme)).id, pick, "Choose from 12 zero-overhead themes applied everywhere in the app"),
                SettingRow("Show Watch History on Home", "", SettingKind.TOGGLE,
                    "Show or hide the Continue Watching row on the Home screen", on = state.showHistory),
                SettingRow("Show Favorites on Home", "", SettingKind.TOGGLE,
                    "Show or hide the Favorites row on the Home screen", on = state.showFavorites),
                SettingRow("Show Live TV in Home Favorites", "", SettingKind.TOGGLE,
                    "Include favorited Live TV channels in the Home Favorites row", on = state.showLiveFavoritesOnHome)
            )
            else -> listOf(
                SettingRow("Check for Updates", "Check", pick, "Look for a newer version of the app"),
                SettingRow("Clear Disk Cache", "Purge", pick, "Free storage used by cached data"),
                SettingRow("Clear Watch History", "Clear", pick, "Remove all watched titles")
            )
        }
    }

    private fun handleSettingsKey(code: Int): Boolean {
        val c = settings ?: return false
        val last = settingsRows(c.section).lastIndex.coerceAtLeast(0)
        settings = when (code) {
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                closeSettings()
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP -> when {
                c.header >= 0 -> c.copy(header = (c.header - 1).coerceAtLeast(0))
                c.inRail && c.section > 0 -> c.copy(section = c.section - 1, row = 0)
                !c.inRail && c.row > 0 -> c.copy(row = c.row - 1)
                else -> c
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> when {
                c.header >= 0 -> c.copy(header = (c.header + 1).coerceAtMost(4))
                c.inRail -> c.copy(section = (c.section + 1).coerceAtMost(SETTINGS_SECTIONS.lastIndex), row = 0)
                else -> c.copy(row = (c.row + 1).coerceAtMost(last))
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> when {
                c.header >= 0 -> c
                c.inRail -> c.copy(header = 4)
                else -> c.copy(inRail = true)
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> when {
                c.header >= 0 -> c.copy(header = -1, inRail = true)
                else -> c.copy(inRail = false)
            }
            else -> return false
        }
        return true
    }

    private fun selectSettings() {
        val c = settings ?: return
        if (c.header >= 0) {
            when (c.header) {
                0 -> openSearch()
                1 -> closeSettings()
                2 -> onLiveTv()
                3 -> openFavorites()
                else -> settings = c.copy(header = -1, inRail = true)
            }
            return
        }
        if (c.inRail) {
            settings = c.copy(inRail = false)
            return
        }
        when (c.section) {
            0 -> when (c.row) {
                0 -> onPickPlayer()
                1 -> onPickDownloadFolder()
                2 -> runSettingsAction("toggle_compat")
                3 -> if (state.download != null) cancelDownload()
                4 -> {
                    prefs.edit().putBoolean("start_live_tv", !prefs.getBoolean("start_live_tv", false)).apply()
                    settingsTick++
                }
            }
            1 -> when (c.row) {
                0 -> openSourcesPopup()
                1 -> openAddonsPopup()
                2 -> runSettingsAction("toggle_torrent_streams")
                3 -> onLiveTv()
                4 -> onRunSelfTest()
            }
            2 -> when (c.row) {
                0 -> openThemePopup()
                1 -> {
                    val show = !state.showHistory
                    prefs.edit().putBoolean("show_history", show).apply()
                    state = state.copy(showHistory = show)
                    home = HomeCursor()
                }
                2 -> {
                    val show = !state.showFavorites
                    prefs.edit().putBoolean("show_favorites", show).apply()
                    state = state.copy(showFavorites = show)
                    home = HomeCursor()
                }
                3 -> {
                    val show = !state.showLiveFavoritesOnHome
                    prefs.edit().putBoolean("show_live_favorites_home", show).apply()
                    state = state.copy(showLiveFavoritesOnHome = show)
                    home = HomeCursor()
                }
            }
            else -> when (c.row) {
                0 -> onCheckUpdates()
                1 -> runSettingsAction("clear_cache")
                2 -> runSettingsAction("clear_history")
            }
        }
    }

    private fun openSourcesPopup() {
        io.execute {
            val cfg = NativeBridge.settingsGet()
            handler.post {
                settingsData = cfg
                val rows = cfg.sources.map { PopupRow(it.label, if (it.enabled) "On" else "Off") }
                popupMode = PopupMode.SOURCES
                popupScroll = 0
                state = state.copy(popup = Popup("Streaming Sources", false, rows, emptyList(), 0, emptyList(), 0))
            }
        }
    }

    private fun buildAddonRows(cfg: NativeSettingsResponse): List<PopupRow> {
        val addonRows = cfg.stremioAddons.map { a ->
            val status = if (a.enabled) "On" else "Off"
            val suffix = a.maskedUrl.takeIf { it.isNotBlank() }?.let { " • $it" }.orEmpty()
            PopupRow("${a.name} v${a.version}", "$status$suffix")
        }
        return addonRows + listOf(
            PopupRow("Install Stremio Addon (Phone Web / TV)", "+"),
            PopupRow("Refresh All Addon Manifests", "↻")
        )
    }

    private fun openAddonsPopup(selectedIndex: Int = 0) {
        io.execute {
            val cfg = NativeBridge.settingsGet()
            handler.post {
                settingsData = cfg
                val rows = buildAddonRows(cfg)
                popupMode = PopupMode.ADDONS
                selectedAddonId = null
                popupScroll = 0
                val sel = selectedIndex.coerceIn(0, (rows.size - 1).coerceAtLeast(0))
                state = state.copy(popup = Popup("Stremio Addons", false, rows, emptyList(), sel, emptyList(), 0))
            }
        }
    }

    private fun openAddonActionsPopup(addon: NativeStremioAddon) {
        selectedAddonId = addon.id
        popupMode = PopupMode.ADDON_ACTIONS
        popupScroll = 0
        val rows = listOf(
            PopupRow(if (addon.enabled) "Disable Addon" else "Enable Addon", if (addon.enabled) "On" else "Off"),
            PopupRow("Refresh Manifest", "v${addon.version}"),
            PopupRow("Remove Addon", "Delete"),
            PopupRow("Back to Addons", "←")
        )
        state = state.copy(popup = Popup(addon.name, false, rows, emptyList(), 0, emptyList(), 0))
    }

    private fun openThemePopup() {
        val currentId = AppTheme.find(prefs.getString("ui_theme", null)).id
        val rows = APP_THEMES.map { PopupRow(it.id, it.subtitle) }
        val selectedIdx = APP_THEMES.indexOfFirst { it.id.equals(currentId, ignoreCase = true) }.coerceAtLeast(0)
        popupMode = PopupMode.THEME
        popupScroll = 0
        state = state.copy(popup = Popup("Select Theme", false, rows, emptyList(), selectedIdx, emptyList(), 0))
    }

    private fun openProviderPopup() {
        io.execute {
            val fresh = NativeBridge.providers().ifEmpty { listOf("MovieBox") }
            val cfg = NativeBridge.settingsGet()
            handler.post {
                settingsData = cfg
                val builtInLabels = cfg.sources.mapTo(HashSet()) { it.label.lowercase(Locale.US) }
                val currentIdx = fresh.indexOfFirst { it.equals(state.provider, ignoreCase = true) }.coerceAtLeast(0)
                val rows = fresh.map { p ->
                    val isActive = p.equals(state.provider, ignoreCase = true)
                    val isStremio = p.lowercase(Locale.US) !in builtInLabels
                    val badge = when {
                        isActive && isStremio -> "Active • Stremio"
                        isActive -> "Active"
                        isStremio -> "Stremio"
                        else -> ""
                    }
                    PopupRow(p, badge)
                } + PopupRow(
                    "Manage Stremio Addons…",
                    "${cfg.stremioAddons.count { it.enabled }} active • ${cfg.stremioAddons.size} total"
                )
                popupMode = PopupMode.PROVIDER
                popupScroll = 0
                state = state.copy(
                    providers = fresh,
                    popup = Popup("Select Source", false, rows, emptyList(), currentIdx, emptyList(), 0)
                )
            }
        }
    }

    private fun openHelpPopup() {
        val lines = listOf(
            "TV remote controls:",
            "  D-pad: Navigate rows, cards, seasons, episodes & streams",
            "  OK / Enter: Open title, play stream, or select option",
            "  Hold OK or Menu button: Open Quick Menu & Search",
            "  Back: Close popup, return to Home, or exit",
            "",
            "Tips:",
            "  • Use Quick Menu -> Download Folder to pick USB storage",
            "  • Use Quick Menu -> Stremio Addons to install or manage Stremio addons",
            "  • Live TV launches directly with built-in Media3 player"
        )
        popupMode = PopupMode.HELP
        popupScroll = 0
        state = state.copy(popup = Popup("Help", true, emptyList(), lines, 0, emptyList(), 0))
    }

    fun onStremioUpdated(reopenAddons: Boolean = false) {
        if (io.isShutdown) return
        io.execute {
            val cfg = NativeBridge.settingsGet()
            val providers = NativeBridge.providers()
            handler.post {
                settingsData = cfg
                settingsTick++
                state = state.copy(providers = providers)
                if (reopenAddons) {
                    val rows = buildAddonRows(cfg)
                    popupMode = PopupMode.ADDONS
                    selectedAddonId = null
                    popupScroll = 0
                    state = state.copy(
                        providers = providers,
                        popup = Popup("Stremio Addons", false, rows, emptyList(), 0, emptyList(), 0)
                    )
                }
            }
        }
    }

    private fun installStremioUrl(url: String) {
        state = state.copy(message = "Installing Stremio addon\u2026")
        io.execute {
            val res = NativeBridge.settingsAction("add_stremio_addon", url)
            val cfg = NativeBridge.settingsGet()
            val providers = NativeBridge.providers()
            handler.post {
                settingsData = cfg
                settingsTick++
                val msg = res.message.ifBlank { res.error }
                state = state.copy(
                    providers = providers,
                    message = msg
                )
                clearBannerMessageSoon(msg, 4000L)
                if (popupMode == PopupMode.ADDONS) openAddonsPopup()
            }
        }
    }

    private fun closePopup() {
        popupMode = PopupMode.NONE
        popupScroll = 0
        state = state.copy(popup = null)
    }

    fun onKey(event: KeyEvent): Boolean {
        val code = event.keyCode
        val action = event.action
        // Ignore navigation until native init finishes; Back and volume keys still work.
        if (!NativeBridge.isReady) {
            return code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_SEARCH ||
                code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER ||
                code == KeyEvent.KEYCODE_NUMPAD_ENTER
        }
        if (code == KeyEvent.KEYCODE_MENU) {
            if (action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                onOpenMenuDrawer()
            }
            return true
        }
        if (code == KeyEvent.KEYCODE_SEARCH) {
            if (action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                openMenu(MenuArea.KEYS)
            }
            return true
        }
        if (state.popup == null && menu != null) {
            if (action == KeyEvent.ACTION_MULTIPLE) {
                val chars = event.characters
                if (!chars.isNullOrEmpty()) {
                    val m = menu ?: return true
                    menu = m.copy(text = m.text + chars)
                    return true
                }
            }
            if ((code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER) &&
                event.device?.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC
            ) {
                if (action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    submitMenuSearch()
                }
                return true
            }
        }
        if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            return handleOkKey(action, event.repeatCount)
        }
        if (action != KeyEvent.ACTION_DOWN) return false

        val popup = state.popup
        if (popup != null) {
            return handlePopupKey(code, popup)
        }
        val m = menu
        if (m != null) {
            return handleMenuKey(event, m)
        }
        if (settings != null) return handleSettingsKey(code)
        if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE) {
            if (state.resolving) {
                reqSeq.incrementAndGet()
                state = state.copy(resolving = false, message = null)
                if (!io.isShutdown) io.execute { NativeBridge.stopPlayback() }
                return true
            }
            if (state.onDetails) {
                if (details.openFilter != null) {
                    details = details.copy(openFilter = null)
                } else {
                    reqSeq.incrementAndGet()
                    state = state.copy(onDetails = false, loading = false, resolving = false, details = null, message = null)
                    if (homeDirty) {
                        homeDirty = false
                        refreshLibrary()
                    }
                }
            } else if (home.row < 0 && state.home?.let(::rowsFor).orEmpty().isNotEmpty()) {
                home = home.copy(row = 0)
            } else if (!state.home?.query.isNullOrEmpty()) {
                loadHome(state.provider)
            } else {
                onExit()
            }
            return true
        }

        val now = System.currentTimeMillis()
        if (now - lastMoveAt < 55L && event.repeatCount > 0) return true
        lastMoveAt = now

        return if (state.onDetails) handleDetailsMove(code) else handleHomeMove(code)
    }

    private fun handleOkKey(action: Int, repeatCount: Int): Boolean {
        if (action == KeyEvent.ACTION_DOWN) {
            if (repeatCount == 0) {
                okPressed = true
                okHeld = false
            } else if (repeatCount >= 6 && !okHeld && state.popup == null && menu == null && settings == null) {
                okHeld = true
                onOpenMenuDrawer()
            }
            return true
        }
        if (action == KeyEvent.ACTION_UP && okPressed) {
            okPressed = false
            if (okHeld) {
                okHeld = false
                return true
            }
            val popup = state.popup
            if (popup != null) {
                selectPopupItem(popup)
            } else {
                val m = menu
                if (m != null) selectMenu(m) else if (settings != null) selectSettings() else if (state.onDetails) selectDetails() else selectHome()
            }
            return true
        }
        return false
    }

    private fun handlePopupKey(code: Int, popup: Popup): Boolean {
        when (code) {
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                if (popupMode == PopupMode.ADDON_ACTIONS) {
                    openAddonsPopup()
                } else {
                    closePopup()
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (popup.isText) {
                    popupScroll = (popupScroll - 1).coerceAtLeast(0)
                } else if (popup.rows.isNotEmpty()) {
                    val next = (popup.selected - 1).coerceAtLeast(0)
                    state = state.copy(popup = popup.copy(selected = next))
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (popup.isText) {
                    popupScroll += 1
                } else if (popup.rows.isNotEmpty()) {
                    val next = (popup.selected + 1).coerceAtMost(popup.rows.size - 1)
                    state = state.copy(popup = popup.copy(selected = next))
                }
                return true
            }
            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                if (!popup.isText && popup.rows.isNotEmpty()) {
                    val next = (popup.selected - 6).coerceAtLeast(0)
                    state = state.copy(popup = popup.copy(selected = next))
                }
                return true
            }
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_CHANNEL_UP -> {
                if (!popup.isText && popup.rows.isNotEmpty()) {
                    val next = (popup.selected + 6).coerceAtMost(popup.rows.size - 1)
                    state = state.copy(popup = popup.copy(selected = next))
                }
                return true
            }
        }
        return false
    }

    private fun selectPopupItem(popup: Popup) {
        if (popup.isText) {
            closePopup()
            return
        }
        val idx = popup.selected
        when (popupMode) {
            PopupMode.BROWSE -> {
                closePopup()
                loadHome(state.provider, tabId = "preset:$idx")
            }
            PopupMode.PROVIDER -> {
                if (idx == popup.rows.lastIndex && popup.rows.getOrNull(idx)?.label?.startsWith("Manage Stremio") == true) {
                    closePopup()
                    openAddonsPopup()
                    return
                }
                val chosen = popup.rows.getOrNull(idx)?.label ?: return
                closePopup()
                home = home.copy(row = 0)
                loadHome(chosen)
            }
            PopupMode.SUBTITLES -> {
                val streamIdx = pendingSubtitleStreamIndex
                closePopup()
                if (streamIdx >= 0) {
                    resolveAndPlay(streamIdx, if (idx == 0) -1 else idx - 1)
                }
            }
            PopupMode.DOWNLOAD_SUBTITLES -> {
                val streamIdx = pendingSubtitleStreamIndex
                closePopup()
                if (streamIdx >= 0) {
                    val choice = when (idx) {
                        0 -> -1
                        popup.rows.lastIndex -> -2
                        else -> idx - 1
                    }
                    startDownload(streamIdx, choice)
                }
            }
            PopupMode.SOURCES -> {
                val source = settingsData?.sources?.getOrNull(idx) ?: return
                io.execute {
                    val res = NativeBridge.settingsAction("toggle_source", source.key)
                    val updated = NativeBridge.settingsGet()
                    val providers = NativeBridge.providers()
                    handler.post {
                        settingsData = updated
                        val rows = updated.sources.map { PopupRow(it.label, if (it.enabled) "On" else "Off") }
                        state = state.copy(
                            providers = providers,
                            message = res.message.ifBlank { res.error },
                            popup = Popup("Streaming Sources", false, rows, emptyList(), idx, emptyList(), 0)
                        )
                    }
                }
            }
            PopupMode.ADDONS -> {
                val addons = settingsData?.stremioAddons.orEmpty()
                when {
                    idx < addons.size -> openAddonActionsPopup(addons[idx])
                    idx == addons.size -> {
                        closePopup()
                        onOpenStremioInstaller()
                    }
                    else -> {
                        state = state.copy(message = "Refreshing Stremio addons\u2026")
                        io.execute {
                            val res = NativeBridge.settingsAction("refresh_all_stremio_addons", "")
                            val updated = NativeBridge.settingsGet()
                            val providers = NativeBridge.providers()
                            handler.post {
                                settingsData = updated
                                settingsTick++
                                val rows = buildAddonRows(updated)
                                val msg = res.message.ifBlank { res.error }
                                state = state.copy(
                                    providers = providers,
                                    message = msg,
                                    popup = Popup("Stremio Addons", false, rows, emptyList(), idx.coerceAtMost(rows.lastIndex), emptyList(), 0)
                                )
                                clearBannerMessageSoon(msg, 4000L)
                            }
                        }
                    }
                }
            }
            PopupMode.ADDON_ACTIONS -> {
                val addonId = selectedAddonId
                if (addonId.isNullOrBlank() || idx == 3) {
                    openAddonsPopup()
                    return
                }
                val action = when (idx) {
                    0 -> "toggle_stremio_addon"
                    1 -> "refresh_stremio_addon"
                    2 -> "remove_stremio_addon"
                    else -> return
                }
                val busyMsg = when (idx) {
                    0 -> "Updating addon\u2026"
                    1 -> "Refreshing manifest\u2026"
                    else -> "Removing addon\u2026"
                }
                state = state.copy(message = busyMsg)
                io.execute {
                    val res = NativeBridge.settingsAction(action, addonId)
                    val updated = NativeBridge.settingsGet()
                    val providers = NativeBridge.providers()
                    handler.post {
                        settingsData = updated
                        settingsTick++
                        val rows = buildAddonRows(updated)
                        val msg = res.message.ifBlank { res.error }
                        popupMode = PopupMode.ADDONS
                        selectedAddonId = null
                        popupScroll = 0
                        val nextSel = updated.stremioAddons
                            .indexOfFirst { it.id.equals(addonId, ignoreCase = true) }
                            .takeIf { it >= 0 } ?: 0
                        state = state.copy(
                            providers = providers,
                            message = msg,
                            popup = Popup("Stremio Addons", false, rows, emptyList(), nextSel.coerceAtMost(rows.lastIndex), emptyList(), 0)
                        )
                        clearBannerMessageSoon(msg, 4000L)
                    }
                }
            }
            PopupMode.THEME -> {
                val theme = popup.rows.getOrNull(idx)?.label ?: "OLED"
                closePopup()
                prefs.edit().putString("ui_theme", theme).apply()
                onThemeChanged(theme)
                io.execute { NativeBridge.settingsAction("set_theme", theme) }
            }
            else -> closePopup()
        }
    }

    private fun runSettingsAction(action: String) {
        io.execute {
            val res = NativeBridge.settingsAction(action, "")
            val updated = NativeBridge.settingsGet()
            handler.post {
                settingsData = updated
                val msg = res.message.ifBlank { res.error }
                state = state.copy(message = msg)
                clearBannerMessageSoon(msg)
                if (action == "clear_history") refreshLibrary()
            }
        }
    }

    fun setMenuText(text: String) {
        val m = menu ?: return
        if (m.text != text) {
            menu = m.copy(text = text)
        }
    }

    fun submitMenuSearch() {
        val m = menu ?: return
        if (m.text.isNotBlank()) {
            val query = m.text.trim()
            menu = null
            home = HomeCursor()
            handleCommandLine(query)
        }
    }

    private fun openMenu(area: MenuArea) {
        val currentProvIdx = state.providers.indexOfFirst { it.equals(state.provider, ignoreCase = true) }.coerceAtLeast(0)
        closeSettings()
        menu = MenuCursor(area = area, tab = currentProvIdx)
        if (!io.isShutdown) {
            io.execute {
                val fresh = NativeBridge.providers()
                if (fresh.isNotEmpty()) {
                    handler.post {
                        state = state.copy(providers = fresh)
                        val idx = fresh.indexOfFirst { it.equals(state.provider, ignoreCase = true) }.coerceAtLeast(0)
                        menu = menu?.copy(tab = idx)
                    }
                }
            }
        }
    }

    private fun handleMenuKey(event: KeyEvent, m: MenuCursor): Boolean {
        when (event.keyCode) {
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                menu = null
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                menu = when (m.area) {
                    MenuArea.SIDE -> m.copy(side = (m.side - 1).coerceAtLeast(0))
                    MenuArea.TABS -> m
                    MenuArea.KEYS -> if (m.row > 0) m.copy(row = m.row - 1) else m.copy(area = MenuArea.TABS)
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                menu = when (m.area) {
                    MenuArea.SIDE -> m.copy(side = (m.side + 1).coerceAtMost(MenuItem.entries.size - 1))
                    MenuArea.TABS -> m.copy(area = MenuArea.KEYS, row = 0)
                    MenuArea.KEYS -> m.copy(row = (m.row + 1).coerceAtMost(KEY_ROWS.size - 1))
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                menu = when (m.area) {
                    MenuArea.SIDE -> m
                    MenuArea.TABS -> if (m.tab > 0) m.copy(tab = m.tab - 1) else m.copy(area = MenuArea.SIDE)
                    MenuArea.KEYS -> if (m.col > 0) m.copy(col = m.col - 1) else m.copy(area = MenuArea.SIDE)
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                menu = when (m.area) {
                    MenuArea.SIDE -> m.copy(area = MenuArea.KEYS)
                    MenuArea.TABS -> m.copy(tab = (m.tab + 1).coerceAtMost((state.providers.size - 1).coerceAtLeast(0)))
                    MenuArea.KEYS -> m.copy(col = (m.col + 1).coerceAtMost(KEY_ROWS[m.row].size - 1))
                }
                return true
            }
            KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL -> {
                menu = m.copy(text = m.text.dropLast(1))
                return true
            }
            KeyEvent.KEYCODE_SPACE -> {
                menu = m.copy(text = m.text + " ")
                return true
            }
            else -> {
                val ch = event.unicodeChar
                if (ch != 0 && !Character.isISOControl(ch)) {
                    menu = m.copy(text = m.text + String(Character.toChars(ch)))
                    return true
                }
            }
        }
        return false
    }

    private fun handleHomeMove(code: Int): Boolean {
        val rows = state.home?.let(::rowsFor).orEmpty()
        val inSidebar = home.row < 0 || rows.isEmpty()
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> {
                home = if (inSidebar) {
                    home.copy(row = -1, top = (home.top - 1).coerceAtLeast(0))
                } else {
                    home.copy(row = (home.row - 1).coerceAtLeast(0))
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                home = if (inSidebar) {
                    home.copy(row = -1, top = (home.top + 1).coerceAtMost(4))
                } else {
                    home.copy(row = (home.row + 1).coerceAtMost(rows.size - 1))
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (inSidebar) {
                    home = home.copy(row = -1)
                } else {
                    val r = rows.getOrNull(home.row) ?: return true
                    val cur = (home.cols[r.kind] ?: 0).coerceAtMost(r.cards.size - 1)
                    if (cur == 0) {
                        val isFavView = state.home?.query.equals("/favorites", ignoreCase = true)
                        home = home.copy(row = -1, top = if (isFavView) 3 else 1)
                    } else {
                        home = home.copy(cols = home.cols + (r.kind to cur - 1))
                    }
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (inSidebar) {
                    if (rows.isNotEmpty()) home = home.copy(row = 0)
                } else {
                    val r = rows.getOrNull(home.row) ?: return true
                    val cur = home.cols[r.kind] ?: 0
                    home = home.copy(cols = home.cols + (r.kind to (cur + 1).coerceAtMost(r.cards.size - 1)))
                    if (r.kind == RowKind.RESULTS && cur + 5 >= r.cards.size) loadMore()
                }
                return true
            }
        }
        return false
    }

    private fun handleDetailsMove(code: Int): Boolean {
        val d = state.details ?: return false
        val open = details.openFilter
        if (open != null) {
            val options = filterOptions(d, open, details.filter)
            when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT -> details = details.copy(optionIndex = (details.optionIndex - 1).coerceAtLeast(0))
                KeyEvent.KEYCODE_DPAD_RIGHT -> details = details.copy(optionIndex = (details.optionIndex + 1).coerceAtMost((options.size - 1).coerceAtLeast(0)))
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> details = details.copy(openFilter = null)
            }
            return true
        }

        val zones = buildList {
            add(Zone.BUTTONS)
            if (d.series && d.seasons.isNotEmpty()) add(Zone.SEASONS)
            if (d.series && d.episodes.isNotEmpty()) add(Zone.EPISODES)
            if (d.languages.size > 1) add(Zone.LANGUAGES)
            if (d.streams.isNotEmpty()) add(Zone.FILTERS)
            if (filteredStreams(d, details.filter).isNotEmpty()) add(Zone.STREAMS)
        }
        val zIdx = zones.indexOf(details.zone).coerceAtLeast(0)
        val visibleStreams = filteredStreams(d, details.filter)

        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (details.zone == Zone.STREAMS && details.stream > 0) {
                    details = details.copy(stream = details.stream - 1)
                } else if (zIdx > 0) {
                    val prev = zones[zIdx - 1]
                    details = details.copy(zone = prev, index = defaultIndexForZone(d, prev))
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (details.zone == Zone.STREAMS) {
                    if (details.stream < visibleStreams.size - 1) {
                        details = details.copy(stream = details.stream + 1)
                    }
                } else if (zIdx < zones.size - 1) {
                    val next = zones[zIdx + 1]
                    details = details.copy(zone = next, index = defaultIndexForZone(d, next))
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (details.zone == Zone.STREAMS) {
                    val targetZone = if (d.streams.isNotEmpty()) Zone.FILTERS else Zone.BUTTONS
                    details = details.copy(zone = targetZone, index = 0)
                } else {
                    details = details.copy(index = (details.index - 1).coerceAtLeast(0))
                }
                return true
            }
            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                if (details.zone == Zone.STREAMS && visibleStreams.isNotEmpty()) {
                    details = details.copy(stream = (details.stream - 5).coerceAtLeast(0))
                }
                return true
            }
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_CHANNEL_UP -> {
                if (details.zone == Zone.STREAMS && visibleStreams.isNotEmpty()) {
                    details = details.copy(stream = (details.stream + 5).coerceAtMost(visibleStreams.lastIndex))
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (details.zone != Zone.STREAMS) {
                    val maxIdx = when (details.zone) {
                        Zone.BUTTONS -> 3
                        Zone.SEASONS -> (d.seasons.size - 1).coerceAtLeast(0)
                        Zone.EPISODES -> (d.episodes.size - 1).coerceAtLeast(0)
                        Zone.LANGUAGES -> (d.languages.size - 1).coerceAtLeast(0)
                        Zone.FILTERS -> if (details.filter.active) 3 else 2
                        Zone.STREAMS -> 0
                    }
                    details = details.copy(index = (details.index + 1).coerceAtMost(maxIdx))
                }
                return true
            }
        }
        return false
    }

    private fun defaultIndexForZone(d: Details, zone: Zone): Int = when (zone) {
        Zone.SEASONS -> d.seasonIndex
        Zone.EPISODES -> d.episodeIndex
        Zone.LANGUAGES -> d.languageIndex
        else -> 0
    }

    private fun selectHome() {
        val rows = rowsFor(state.home ?: return)
        if (home.row >= 0 && rows.isNotEmpty()) {
            val r = rows[home.row.coerceAtMost(rows.size - 1)]
            val col = (home.cols[r.kind] ?: 0).coerceAtMost(r.cards.size - 1)
            r.cards.getOrNull(col)?.let {
                if (it.provider == LIVE_TV_CARD) onPlayFavoriteChannel(it.id) else openCard(it)
            }
            return
        }
        when (home.top) {
            0 -> openMenu(MenuArea.KEYS)
            1 -> openProviderPopup()
            2 -> onLiveTv()
            3 -> runSearch("/favorites")
            else -> openSettings()
        }
    }

    private fun selectDetails() {
        val d = state.details ?: return
        val visibleStreams = filteredStreams(d, details.filter)
        val activeStream = visibleStreams.getOrNull(details.stream)
        when (details.zone) {
            Zone.BUTTONS -> when (details.index) {
                0 -> activeStream?.let { requestPlayback(it.index) }
                1 -> toggleFavoriteCurrent()
                2 -> activeStream?.let { requestDownload(it.index) }
                else -> {
                    if (visibleStreams.isNotEmpty()) {
                        details = details.copy(zone = Zone.STREAMS, openFilter = null)
                    } else if (d.streams.isNotEmpty()) {
                        details = details.copy(zone = Zone.FILTERS, index = 0, openFilter = null)
                    }
                }
            }
            Zone.SEASONS -> switchSeason(details.index)
            Zone.EPISODES -> switchEpisode(details.index)
            Zone.LANGUAGES -> switchLanguage(details.index)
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
            Zone.STREAMS -> activeStream?.let { requestPlayback(it.index) }
        }
    }

    fun focusedTitle(): String? = when {
        state.onDetails -> state.details?.title
        home.row >= 0 -> focusedCard()?.title
        else -> null
    }

    fun canRemoveFocusedFromHistory(): Boolean {
        if (state.onDetails || home.row < 0) return false
        val h = state.home ?: return false
        val rows = rowsFor(h)
        val r = rows.getOrNull(home.row) ?: return false
        val inHistory = r.kind == RowKind.CONTINUE || h.query.equals("/history", ignoreCase = true)
        if (!inHistory) return false
        val card = focusedCard() ?: return false
        return card.provider != LIVE_TV_CARD
    }

    fun removeFocusedHistoryItem() {
        if (!canRemoveFocusedFromHistory()) return
        val card = focusedCard() ?: return
        val payload = JSONObject().apply {
            put("provider", card.provider.ifBlank { state.provider })
            put("subject_id", card.id)
            put("season", card.season)
            put("episode", card.episode)
        }.toString()
        io.execute {
            val res = NativeBridge.settingsAction("remove_history_item", payload)
            handler.post {
                val msg = if (res.ok) "Removed ${card.title} from history" else (res.error ?: "Could not remove item.")
                state = state.copy(message = msg)
                clearBannerMessageSoon(msg)
                if (res.ok) refreshLibrary()
            }
        }
    }

    private fun focusedCard(): Card? {
        val rows = rowsFor(state.home ?: return null)
        val r = rows.getOrNull(home.row) ?: return null
        val col = (home.cols[r.kind] ?: 0).coerceAtMost(r.cards.size - 1)
        return r.cards.getOrNull(col)
    }

    private fun selectMenu(m: MenuCursor) {
        when (m.area) {
            MenuArea.TABS -> state.providers.getOrNull(m.tab)?.let {
                loadHome(it)
                menu = m.copy(area = MenuArea.KEYS)
            }
            MenuArea.KEYS -> when (val key = KEY_ROWS[m.row][m.col]) {
                "Space" -> menu = m.copy(text = m.text + " ")
                "DEL" -> menu = m.copy(text = m.text.dropLast(1))
                "Clear" -> menu = m.copy(text = "")
                "GO" -> submitMenuSearch()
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
                    MenuItem.BROWSE -> openBrowsePopup()
                    MenuItem.FAVORITE -> toggleFavoriteCurrent()
                    MenuItem.DOWNLOAD -> {
                        if (state.onDetails) {
                            state.details?.let { d ->
                                filteredStreams(d, details.filter).getOrNull(details.stream)
                            }?.let { requestDownload(it.index) }
                        } else {
                            focusedCard()?.takeIf { it.provider != LIVE_TV_CARD }?.let(::openCard)
                        }
                    }
                    MenuItem.HISTORY -> runSearch("/history")
                    MenuItem.LIVE_TV -> onLiveTv()
                    MenuItem.ADDONS -> openAddonsPopup()
                    MenuItem.SETTINGS -> openSettings()
                    MenuItem.SEARCH -> Unit
                }
            }
        }
    }

    fun destroy() {
        handler.removeCallbacks(downloadPollTask)
        pendingMessageClear?.let { handler.removeCallbacks(it) }
        pendingMessageClear = null
    }
}
