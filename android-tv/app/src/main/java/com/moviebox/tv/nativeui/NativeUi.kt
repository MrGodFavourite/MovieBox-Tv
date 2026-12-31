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

fun homeRows(home: Home, showHistory: Boolean): List<HomeRow> = buildList {
    if (showHistory && home.query.isEmpty() && home.continueWatching.isNotEmpty()) {
        add(HomeRow(RowKind.CONTINUE, "Continue Watching", home.continueWatching))
    }
    if (home.results.isNotEmpty()) add(HomeRow(RowKind.RESULTS, home.title, home.results))
    if (home.query.isEmpty() && home.favorites.isNotEmpty()) {
        add(HomeRow(RowKind.FAVORITES, "Favorites", home.favorites))
    }
}

private enum class PopupMode {
    NONE, BROWSE, PROVIDER, SETTINGS, SOURCES, ADDONS, THEME, SUBTITLES, DOWNLOAD_SUBTITLES, HELP, OVERVIEW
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
    private val onOpenMenuDrawer: () -> Unit,
    private val onPickPlayer: () -> Unit,
    private val onPickDownloadFolder: () -> Unit,
    private val onOpenAddonInstaller: () -> Unit,
    private val onCheckUpdates: () -> Unit,
    private val onThemeChanged: (String) -> Unit,
    private val onExit: () -> Unit
) {
    var state by mutableStateOf(
        UiState(visible = true, loading = true, showHistory = prefs.getBoolean("show_history", true))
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
    private var cachedSettings: NativeSettingsResponse? = null
    private var pendingSubtitleStreamIndex: Int = -1
    private var okHeld = false
    private var okPressed = false
    private var lastMoveAt = 0L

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
                            state = state.copy(download = null, message = "Saved: ${st.title}")
                            Toast.makeText(activity, "Download complete: ${st.title}", Toast.LENGTH_LONG).show()
                        }
                        "cancelled" -> {
                            state = state.copy(download = null, message = "Download cancelled.")
                        }
                        "error" -> {
                            state = state.copy(download = null, message = st.error ?: "Download failed.")
                            Toast.makeText(activity, st.error ?: "Download failed.", Toast.LENGTH_LONG).show()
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
                home = HomeCursor()
                noMore = res.provider.equals("Addons", ignoreCase = true)
                if (!readySignaled) {
                    readySignaled = true
                    onReady()
                }
            }
        }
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
                val rows = state.home?.let { homeRows(it, state.showHistory) }.orEmpty()
                if (home.row >= rows.size) home = home.copy(row = rows.size - 1)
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
            lower == "/settings" -> openSettingsPopup(0)
            lower == "/config" || lower == "/addons" -> openAddonsPopup()
            lower.startsWith("/config add ") -> {
                val url = trimmed.substring(12).trim()
                if (url.isNotEmpty()) installAddonUrl(url)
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
                    message = res.error ?: if (cards.isNotEmpty()) "Found ${cards.size} results." else null
                )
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
        state = state.copy(details = d.copy(seasonIndex = seasonIndex, episodeIndex = 0, fetching = true, error = null))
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
        state = state.copy(details = d.copy(episodeIndex = episodeIndex, fetching = true, error = null))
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
        val seq = reqSeq.incrementAndGet()
        state = state.copy(details = d.copy(languageIndex = languageIndex, fetching = true, error = null))
        io.execute {
            val res = NativeBridge.switchLanguage(languageIndex)
            handler.post {
                if (seq != reqSeq.get()) return@post
                applyDetailsUpdate(res)
                pollStreamsIfLoading(seq)
            }
        }
    }

    /** Adds streams from slower addons while the first ones are already playable. */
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
            state = state.copy(loading = false, details = res.details, message = res.details.error)
            details = details.copy(stream = 0, filter = StreamFilter(), openFilter = null)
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
                    state = state.copy(
                        details = state.details?.copy(favorite = fav),
                        message = if (fav) "Added to Favorites" else "Removed from Favorites"
                    )
                }
            }
        } else {
            val card = focusedCard() ?: return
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
                    state = state.copy(
                        message = if (fav) "Added to Favorites" else "Removed from Favorites"
                    )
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
            focusedCard()?.let(::openCard)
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
        state = state.copy(message = "Source filter: ${next.label} (${next.count})")
    }

    private fun openBrowsePopup() {
        io.execute {
            val cfg = NativeBridge.settingsGet()
            handler.post {
                cachedSettings = cfg
                val rows = if (state.provider.equals("Addons", ignoreCase = true) && cfg.addonCatalogs.isNotEmpty()) {
                    cfg.addonCatalogs.map { PopupRow(it.label, "") }
                } else {
                    cfg.browsePresets.ifEmpty {
                        listOf("Trending Now", "Top Rated (All-Time)", "Top Rated (Recent Releases)", "Most Watched")
                    }.map { PopupRow(it, "") }
                }
                popupMode = PopupMode.BROWSE
                popupScroll = 0
                state = state.copy(popup = Popup("Browse", false, rows, emptyList(), 0, emptyList(), 0))
            }
        }
    }

    private fun openSettingsPopup(tabIndex: Int = 0) {
        io.execute {
            val cfg = NativeBridge.settingsGet()
            handler.post {
                cachedSettings = cfg
                showSettingsTab(cfg, tabIndex.coerceIn(0, 3), 0)
            }
        }
    }

    private fun showSettingsTab(cfg: NativeSettingsResponse, tab: Int, selected: Int) {
        val tabs = listOf("General", "Sources", "Appearance", "Storage")
        val rows = when (tab) {
            0 -> listOf(
                PopupRow("Default Media Player", prefs.getString("player_pkg", null)?.substringAfterLast('.') ?: "Ask"),
                PopupRow("Download Folder", prefs.getString("download_dir", null) ?: cfg.downloadDir),
                PopupRow("MovieBox Compatibility", if (cfg.movieboxExtendedCompat) "Extended" else "Classic"),
                PopupRow("Cancel Active Download", if (state.download != null) "Cancel" else "Idle"),
                PopupRow("Continue Watching Row", if (state.showHistory) "Shown" else "Hidden")
            )
            1 -> listOf(
                PopupRow("Streaming Sources", "${cfg.sources.count { it.enabled }} Active"),
                PopupRow("Addons Manager", "${cfg.addons.count { it.enabled }} Enabled"),
                PopupRow("Live TV", "Open")
            )
            2 -> listOf(
                PopupRow("Theme", prefs.getString("ui_theme", cfg.theme) ?: "OLED")
            )
            else -> listOf(
                PopupRow("Check for Updates", "Check"),
                PopupRow("Clear Disk Cache", "Purge"),
                PopupRow("Clear Watch History", "Clear")
            )
        }
        popupMode = PopupMode.SETTINGS
        popupScroll = 0
        state = state.copy(
            popup = Popup(
                title = "Settings",
                isText = false,
                rows = rows,
                lines = emptyList(),
                selected = selected.coerceIn(0, (rows.size - 1).coerceAtLeast(0)),
                tabs = tabs,
                tab = tab
            )
        )
    }

    private fun openSourcesPopup() {
        io.execute {
            val cfg = NativeBridge.settingsGet()
            handler.post {
                cachedSettings = cfg
                val rows = cfg.sources.map { PopupRow(it.label, if (it.enabled) "On" else "Off") }
                popupMode = PopupMode.SOURCES
                popupScroll = 0
                state = state.copy(popup = Popup("Streaming Sources", false, rows, emptyList(), 0, emptyList(), 0))
            }
        }
    }

    private fun openAddonsPopup() {
        io.execute {
            val cfg = NativeBridge.settingsGet()
            handler.post {
                cachedSettings = cfg
                val rows = cfg.addons.map { PopupRow(it.name, if (it.enabled) "On" else "Off") } +
                    PopupRow("Add addon URL (Phone Web)", "")
                popupMode = PopupMode.ADDONS
                popupScroll = 0
                state = state.copy(popup = Popup("Addons", false, rows, emptyList(), 0, emptyList(), 0))
            }
        }
    }

    private fun openThemePopup() {
        val rows = listOf(PopupRow("OLED", "Pure black"), PopupRow("Mocha", "Catppuccin"))
        popupMode = PopupMode.THEME
        popupScroll = 0
        state = state.copy(popup = Popup("Theme", false, rows, emptyList(), 0, emptyList(), 0))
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
            "  • Use Quick Menu -> Addons & Sources to install Stremio addons",
            "  • Live TV launches directly with built-in Media3 player"
        )
        popupMode = PopupMode.HELP
        popupScroll = 0
        state = state.copy(popup = Popup("Help", true, emptyList(), lines, 0, emptyList(), 0))
    }

    private fun installAddonUrl(url: String) {
        state = state.copy(message = "Installing addon\u2026")
        io.execute {
            val res = NativeBridge.settingsAction("add_addon", url)
            val providers = NativeBridge.providers()
            handler.post {
                state = state.copy(
                    providers = providers,
                    message = res.message.ifBlank { res.error }
                )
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
            } else if (repeatCount >= 6 && !okHeld && state.popup == null && menu == null) {
                okHeld = true
                // Holding OK on a poster favourites it; elsewhere it opens the menu.
                if (!state.onDetails && home.row >= 0 && focusedCard() != null) {
                    toggleFavoriteCurrent()
                } else {
                    onOpenMenuDrawer()
                }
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
                if (m != null) selectMenu(m) else if (state.onDetails) selectDetails() else selectHome()
            }
            return true
        }
        return false
    }

    private fun handlePopupKey(code: Int, popup: Popup): Boolean {
        when (code) {
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                closePopup()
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
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (popupMode == PopupMode.SETTINGS && popup.tabs.isNotEmpty()) {
                    val cfg = cachedSettings ?: return true
                    val prevTab = (popup.tab - 1).coerceAtLeast(0)
                    showSettingsTab(cfg, prevTab, 0)
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (popupMode == PopupMode.SETTINGS && popup.tabs.isNotEmpty()) {
                    val cfg = cachedSettings ?: return true
                    val nextTab = (popup.tab + 1).coerceAtMost(popup.tabs.size - 1)
                    showSettingsTab(cfg, nextTab, 0)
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
                val isAddons = state.provider.equals("Addons", ignoreCase = true)
                loadHome(state.provider, tabId = if (isAddons) "addon:$idx" else "preset:$idx")
            }
            PopupMode.PROVIDER -> {
                val chosen = popup.rows.getOrNull(idx)?.label ?: return
                closePopup()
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
            PopupMode.SETTINGS -> {
                val tab = popup.tab
                when (tab) {
                    0 -> when (idx) {
                        0 -> { closePopup(); onPickPlayer() }
                        1 -> { closePopup(); onPickDownloadFolder() }
                        2 -> runSettingsActionAndRefresh("toggle_compat", "", tab, idx)
                        3 -> { closePopup(); cancelDownload() }
                        4 -> {
                            val show = !state.showHistory
                            prefs.edit().putBoolean("show_history", show).apply()
                            state = state.copy(showHistory = show)
                            home = HomeCursor()
                            cachedSettings?.let { showSettingsTab(it, tab, idx) }
                        }
                    }
                    1 -> when (idx) {
                        0 -> openSourcesPopup()
                        1 -> openAddonsPopup()
                        2 -> { closePopup(); onLiveTv() }
                    }
                    2 -> openThemePopup()
                    3 -> when (idx) {
                        0 -> { closePopup(); onCheckUpdates() }
                        1 -> runSettingsActionAndRefresh("clear_cache", "", tab, idx)
                        2 -> runSettingsActionAndRefresh("clear_history", "", tab, idx)
                    }
                }
            }
            PopupMode.SOURCES -> {
                val source = cachedSettings?.sources?.getOrNull(idx) ?: return
                io.execute {
                    val res = NativeBridge.settingsAction("toggle_source", source.key)
                    val updated = NativeBridge.settingsGet()
                    val providers = NativeBridge.providers()
                    handler.post {
                        cachedSettings = updated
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
                val addons = cachedSettings?.addons.orEmpty()
                if (idx >= addons.size) {
                    closePopup()
                    onOpenAddonInstaller()
                    return
                }
                val addon = addons[idx]
                io.execute {
                    val res = NativeBridge.settingsAction("toggle_addon", addon.url)
                    val updated = NativeBridge.settingsGet()
                    val providers = NativeBridge.providers()
                    handler.post {
                        cachedSettings = updated
                        val rows = updated.addons.map { PopupRow(it.name, if (it.enabled) "On" else "Off") } +
                            PopupRow("Add addon URL (Phone Web)", "")
                        state = state.copy(
                            providers = providers,
                            message = res.message.ifBlank { res.error },
                            popup = Popup("Addons", false, rows, emptyList(), idx, emptyList(), 0)
                        )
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

    private fun runSettingsActionAndRefresh(action: String, value: String, tab: Int, rowIdx: Int) {
        io.execute {
            val res = NativeBridge.settingsAction(action, value)
            val updated = NativeBridge.settingsGet()
            handler.post {
                cachedSettings = updated
                state = state.copy(message = res.message.ifBlank { res.error })
                showSettingsTab(updated, tab, rowIdx)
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
        val currentProvIdx = state.providers.indexOf(state.provider).coerceAtLeast(0)
        menu = MenuCursor(area = area, tab = currentProvIdx)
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
        val rows = state.home?.let { homeRows(it, state.showHistory) }.orEmpty()
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> {
                home = if (home.row > 0) home.copy(row = home.row - 1) else home.copy(row = -1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (rows.isEmpty()) return true
                home = if (home.row < 0) home.copy(row = 0) else home.copy(row = (home.row + 1).coerceAtMost(rows.size - 1))
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (home.row < 0) {
                    home = home.copy(top = (home.top - 1).coerceAtLeast(0))
                } else {
                    val r = rows.getOrNull(home.row) ?: return true
                    val cur = home.cols[r.kind] ?: 0
                    home = home.copy(cols = home.cols + (r.kind to (cur - 1).coerceAtLeast(0)))
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (home.row < 0) {
                    home = home.copy(top = (home.top + 1).coerceAtMost(4))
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
                if (details.zone != Zone.STREAMS) {
                    details = details.copy(index = (details.index - 1).coerceAtLeast(0))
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
        val rows = homeRows(state.home ?: return, state.showHistory)
        if (home.row >= 0 && rows.isNotEmpty()) {
            val r = rows[home.row.coerceAtMost(rows.size - 1)]
            val col = (home.cols[r.kind] ?: 0).coerceAtMost(r.cards.size - 1)
            r.cards.getOrNull(col)?.let(::openCard)
            return
        }
        when (home.top) {
            0 -> openMenu(MenuArea.KEYS)
            1 -> openMenu(MenuArea.TABS)
            2 -> onLiveTv()
            3 -> runSearch("/favorites")
            else -> onOpenMenuDrawer()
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

    private fun focusedCard(): Card? {
        val rows = homeRows(state.home ?: return null, state.showHistory)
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
                            focusedCard()?.let(::openCard)
                        }
                    }
                    MenuItem.HISTORY -> runSearch("/history")
                    MenuItem.LIVE_TV -> onLiveTv()
                    MenuItem.ADDONS -> openAddonsPopup()
                    MenuItem.SETTINGS -> openSettingsPopup(0)
                    MenuItem.SEARCH -> Unit
                }
            }
        }
    }

    fun destroy() {
        handler.removeCallbacks(downloadPollTask)
    }
}
