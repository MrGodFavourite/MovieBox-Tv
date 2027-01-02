package com.moviebox.tv.backend

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import com.moviebox.tv.backend.providers.AniFamProvider
import com.moviebox.tv.backend.providers.FourKHdHubProvider
import com.moviebox.tv.backend.providers.MovieBoxProvider
import com.moviebox.tv.backend.providers.MxPlayerProvider
import com.moviebox.tv.backend.stremio.AddonsProvider
import com.moviebox.tv.backend.stremio.ProgressiveStreamSession
import com.moviebox.tv.backend.stremio.StremioAddonManager
import com.moviebox.tv.backend.stremio.StremioUrl
import com.moviebox.tv.backend.torrent.KotlinTorrentEngine
import com.moviebox.tv.nativeui.Card
import com.moviebox.tv.nativeui.Details
import com.moviebox.tv.nativeui.Home
import com.moviebox.tv.nativeui.NativeActionResponse
import com.moviebox.tv.nativeui.NativeDetailsResponse
import com.moviebox.tv.nativeui.NativeDownloadStatus
import com.moviebox.tv.nativeui.NativeHomeResponse
import com.moviebox.tv.nativeui.NativePlaybackResponse
import com.moviebox.tv.nativeui.NativeSearchItem
import com.moviebox.tv.nativeui.NativeSearchResponse
import com.moviebox.tv.nativeui.NativeSettingsResponse
import com.moviebox.tv.nativeui.NativeSourceEntry
import com.moviebox.tv.nativeui.NativeStremioAddon
import com.moviebox.tv.nativeui.Stream
import org.json.JSONObject
import java.io.File
import java.util.Locale

private data class DetailsSession(
    val provider: BackendProvider,
    val subjectId: String,
    val details: ProviderDetails,
    val season: Int,
    val episode: Int,
    val streams: List<ProviderStream>,
    val subtitles: List<ProviderSubtitle>,
    val progressiveSession: ProgressiveStreamSession? = null,
    val loadingMore: Boolean = false
)

/**
 * 100% Pure Kotlin backend implementing all NativeBridge operations directly
 * without Rust, NDK, or JNI, with built-in providers and Stremio addon support.
 */
object KotlinBackend {
    @Volatile
    private var initialized = false

    private lateinit var appContext: Context
    private lateinit var store: JsonStore
    private lateinit var movieBox: MovieBoxProvider
    private lateinit var builtInProviders: List<BackendProvider>
    private lateinit var stremio: StremioAddonManager
    private lateinit var addonsProvider: AddonsProvider
    private lateinit var appCacheDir: File

    private val proxy = LocalRelayProxy()
    private val downloader = BackendDownloadManager()
    private val sessionLock = Any()

    @Volatile
    private var lastSession: DetailsSession? = null

    @Volatile
    private var lastHomeProvider: String = "MovieBox"

    val isReady: Boolean
        get() = initialized

    fun init(context: Context): Boolean {
        if (initialized) return true
        return synchronized(this) {
            if (initialized) return true
            val appCtx = context.applicationContext
            appContext = appCtx
            val filesDir = appCtx.filesDir
            val configDir = File(filesDir, "config").apply { mkdirs() }
            val dataDir = File(filesDir, "data").apply { mkdirs() }
            val cacheDir = File(appCtx.cacheDir, "moviebox").apply { mkdirs() }
            appCacheDir = cacheDir
            val appDl = (appCtx.getExternalFilesDir("Download") ?: File(filesDir, "Download")).apply { mkdirs() }
            val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                ?.takeIf { it.canWrite() }?.absolutePath ?: appDl.absolutePath

            store = JsonStore(configDir, dataDir, cacheDir, dlDir)
            StorageMigration.runOnce(configDir, filesDir, cacheDir, store)

            val cfg = store.loadConfig()
            movieBox = MovieBoxProvider().apply { client.extendedCompat = cfg.movieboxExtendedCompat }
            builtInProviders = listOf(
                movieBox,
                FourKHdHubProvider(),
                MxPlayerProvider(),
                AniFamProvider()
            )
            // Synchronously seed Cinemeta + default stream addons (zero network wait, matching Desktop).
            stremio = StremioAddonManager(configDir)
            stremio.seedDefaultAddons()
            addonsProvider = AddonsProvider(
                manager = stremio,
                showTorrentsProvider = { store.loadConfig().showTorrentStreams },
                canOpenExternal = ::canOpenExternal
            )
            initialized = true
            true
        }
    }

    private fun canOpenExternal(url: String): Boolean = runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        val matches = appContext.packageManager.queryIntentActivities(intent, 0)
        matches.any { it.activityInfo?.packageName != appContext.packageName }
    }.getOrDefault(false)

    private fun allProviders(): List<BackendProvider> {
        if (!initialized) return emptyList()
        return builtInProviders + addonsProvider
    }

    private fun resolveProvider(nameOrKey: String): BackendProvider {
        val norm = nameOrKey.trim().lowercase(Locale.US)
        allProviders().firstOrNull {
            it.label.lowercase(Locale.US) == norm || it.key.lowercase(Locale.US) == norm
        }?.let { return it }

        if (norm.isEmpty()) return movieBox

        // Route legacy per-addon history/favorite keys (e.g. `stremio:com.linvo.cinemeta`, `Cinemeta`, `Animxe`)
        // to the unified Addons provider.
        if (initialized) {
            if (norm == "stremio" || norm.startsWith("stremio:") || norm == "cinemeta") {
                return addonsProvider
            }
            if (stremio.listAddons().any {
                    it.id.equals(norm, ignoreCase = true) ||
                        it.manifest.name.equals(norm, ignoreCase = true)
                }
            ) {
                return addonsProvider
            }
        }
        return UnavailableProvider(nameOrKey.trim())
    }

    /** Stands in for a source or addon that is disabled or not loaded, instead of silently using MovieBox. */
    private class UnavailableProvider(name: String) : BackendProvider {
        override val label: String = name
        override val key: String = name
        private fun fail(): Nothing =
            throw IllegalStateException("$label is not available. Check Sources & Addons in Settings.")
        override fun homepage(tabId: String, page: Int): List<ProviderCatalogItem> = fail()
        override fun search(query: String, page: Int): List<ProviderCatalogItem> = fail()
        override fun details(subjectId: String): ProviderDetails = fail()
        override fun streams(
            details: ProviderDetails,
            season: Int,
            episode: Int
        ): Pair<List<ProviderStream>, List<ProviderSubtitle>> = fail()
    }

    private fun isProviderEnabled(cfg: BackendConfig, p: BackendProvider): Boolean = when (p.key) {
        "moviebox" -> cfg.movieboxEnabled
        "fourkhdhub" -> cfg.fourkhdhubEnabled
        "mxplayer" -> cfg.mxplayerEnabled
        "anifam" -> cfg.anifamEnabled
        AddonsProvider.KEY -> cfg.addonsEnabled
        else -> true
    }

    fun enabledProviderLabels(): List<String> {
        if (!initialized) return listOf("MovieBox")
        val cfg = store.loadConfig()
        val labels = allProviders()
            .filter { isProviderEnabled(cfg, it) }
            .map { it.label }
            .distinctBy { it.lowercase(Locale.US) }
        return labels.ifEmpty { listOf("MovieBox") }
    }

    private fun continueWatchingCards(): List<Card> {
        return store.loadHistory()
            .filter { !it.completed }
            .take(24)
            .map { h ->
                val prog = if (h.durationSecs > 0L && h.progressSecs > 0L) {
                    (h.progressSecs.toFloat() / h.durationSecs.toFloat()).coerceIn(0f, 1f)
                } else null
                Card(
                    title = h.title,
                    year = h.year,
                    series = h.series,
                    image = MetadataParser.upgradePosterUrl(h.coverUrl),
                    progress = prog,
                    rating = null,
                    duration = null,
                    genres = null,
                    season = h.season,
                    episode = h.episode,
                    id = h.subjectId,
                    provider = resolveProvider(h.provider).label
                )
            }
    }

    private fun favoriteCards(): List<Card> {
        return store.loadFavorites().map { f ->
            Card(
                title = f.title,
                year = f.year,
                series = f.series,
                image = MetadataParser.upgradePosterUrl(f.coverUrl),
                progress = null,
                rating = null,
                duration = null,
                genres = null,
                season = 0,
                episode = 0,
                id = f.subjectId,
                provider = resolveProvider(f.provider).label
            )
        }
    }

    private fun ProviderCatalogItem.toCard(): Card = Card(
        title = title,
        year = year,
        series = series,
        image = image,
        progress = null,
        rating = rating,
        duration = null,
        genres = null,
        season = season,
        episode = episode,
        id = id,
        provider = provider
    )

    private fun withReason(message: String): String =
        NetworkModule.lastFailure?.let { "$message ($it)" } ?: message

    fun home(providerName: String, tabId: String, page: Int): NativeHomeResponse {
        val prov = resolveProvider(providerName)
        lastHomeProvider = prov.label
        val providers = enabledProviderLabels()
        val cw = continueWatchingCards()
        val favs = favoriteCards()
        val safePage = page.coerceAtLeast(1)
        val preset = tabId.removePrefix("preset:").takeIf { tabId.startsWith("preset:") }?.toIntOrNull()
        val customPresets = (prov as? AddonsProvider)?.browsePresets().orEmpty()
        val defaultTitle = when (prov.key) {
            "moviebox" -> "Trending Now"
            "fourkhdhub" -> "Latest on 4KHDHub"
            "mxplayer" -> "MX Player"
            "anifam" -> "AniFam"
            else -> customPresets.firstOrNull()?.let { "${prov.label} • $it" } ?: prov.label
        }
        val title = if (customPresets.isNotEmpty() && preset != null) {
            customPresets.getOrNull(preset)?.let { "${prov.label} • $it" } ?: defaultTitle
        } else {
            when (preset) {
                1 -> "Top Rated"
                2 -> "Newest"
                else -> defaultTitle
            }
        }
        NetworkModule.lastFailure = null
        return try {
            val found = prov.homepage(tabId, safePage)
            val items = if (customPresets.isNotEmpty()) {
                found
            } else {
                when (preset) {
                    1 -> found.sortedByDescending { it.rating?.toDoubleOrNull() ?: -1.0 }
                    2 -> found.sortedByDescending { it.year }
                    else -> found
                }
            }.map { it.toCard() }
            val err = if (items.isEmpty()) withReason("No titles returned from ${prov.label}.") else null
            NativeHomeResponse(
                provider = prov.label,
                providers = providers,
                home = Home(
                    query = "",
                    title = title,
                    continueWatching = cw,
                    favorites = favs,
                    results = items,
                    error = err
                ),
                error = err
            )
        } catch (t: Throwable) {
            val err = t.message ?: "Failed to load ${prov.label}."
            NativeHomeResponse(
                provider = prov.label,
                providers = providers,
                home = Home("", title, cw, favs, emptyList(), err),
                error = err
            )
        }
    }

    fun search(providerName: String, query: String, page: Int): NativeSearchResponse {
        val prov = resolveProvider(providerName)
        val safePage = page.coerceAtLeast(1)
        val trimmed = query.trim().lowercase(Locale.US)
        if (trimmed == "/continue" || trimmed == "/favorites" || trimmed == "/history") {
            val cards = when (trimmed) {
                "/continue" -> continueWatchingCards()
                "/favorites" -> favoriteCards()
                else -> store.loadHistory()
                    .take(50)
                    .map { h ->
                        val prog = if (h.durationSecs > 0L && h.progressSecs > 0L) {
                            (h.progressSecs.toFloat() / h.durationSecs.toFloat()).coerceIn(0f, 1f)
                        } else null
                        Card(
                            title = h.title,
                            year = h.year,
                            series = h.series,
                            image = MetadataParser.upgradePosterUrl(h.coverUrl),
                            progress = prog,
                            rating = null,
                            duration = null,
                            genres = null,
                            season = h.season,
                            episode = h.episode,
                            id = h.subjectId,
                            provider = resolveProvider(h.provider).label
                        )
                    }
            }
            return NativeSearchResponse(
                provider = prov.label,
                query = query,
                page = 1,
                exhausted = true,
                items = cards.map { c -> NativeSearchItem(id = c.id, provider = c.provider, card = c) },
                error = null
            )
        }
        NetworkModule.lastFailure = null
        return try {
            val items = prov.search(query, safePage).map { item ->
                val card = item.toCard()
                NativeSearchItem(id = card.id, provider = card.provider, card = card)
            }
            NativeSearchResponse(
                provider = prov.label,
                query = query,
                page = safePage,
                exhausted = items.isEmpty(),
                items = items,
                error = if (items.isEmpty()) NetworkModule.lastFailure else null
            )
        } catch (t: Throwable) {
            NativeSearchResponse(
                provider = prov.label,
                query = query,
                page = safePage,
                exhausted = true,
                items = emptyList(),
                error = t.message ?: "Search failed."
            )
        }
    }

    private fun buildDetailsResponse(session: DetailsSession, streamError: String? = null): NativeDetailsResponse {
        val d = session.details
        val isFav = store.isFavorite(session.provider.key, session.subjectId) ||
            store.isFavorite(session.provider.label, session.subjectId)
        val seasons = d.seasons.map { it.number }
        val seasonIdx = seasons.indexOf(session.season).coerceAtLeast(0)
        val episodes = d.seasons.getOrNull(seasonIdx)?.episodes.orEmpty()
        val episodeIdx = episodes.indexOf(session.episode).coerceAtLeast(0)
        val languages = d.dubs.map { it.label }
        val langIdx = d.dubs.indexOfFirst { it.subjectId == session.subjectId }.coerceAtLeast(0)

        val uiStreams = session.streams.mapIndexed { idx, s ->
            val parsedLangs = s.language
                ?.split(',', '/', '|', '+')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.distinctBy { it.lowercase(Locale.US) }
                .orEmpty()
            val normLangs = parsedLangs.mapTo(HashSet(parsedLangs.size)) { it.lowercase(Locale.US) }
            Stream(
                index = idx,
                resolution = s.resolution,
                codec = s.codec,
                source = s.source,
                hdr = s.hdr,
                imax = s.imax,
                language = s.language,
                parsedLanguages = parsedLangs,
                normalizedLanguages = normLangs,
                size = s.sizeBytes,
                server = s.server,
                addon = s.addon,
                https = s.isHttps,
                isTorrent = s.isTorrent,
                seeders = s.seeders,
                isExternal = s.isExternal,
                displayTitle = s.displayTitle,
                description = s.description,
                filename = s.filename
            )
        }

        val uiSubs = session.subtitles.map { MetadataParser.formatSubtitleLabel(it.name) }
        return NativeDetailsResponse(
            details = Details(
                title = d.title,
                year = d.year,
                duration = d.duration,
                rating = d.rating,
                genres = d.genres,
                description = d.description,
                image = d.image,
                series = d.series,
                favorite = isFav,
                seasons = seasons,
                seasonIndex = seasonIdx,
                episodes = episodes,
                episodeIndex = episodeIdx,
                languages = languages,
                languageIndex = langIdx,
                streams = uiStreams,
                streamIndex = 0,
                fetching = false,
                error = streamError,
                id = session.subjectId,
                provider = session.provider.label,
                subtitles = uiSubs,
                loadingMore = session.loadingMore
            )
        )
    }

    private fun emptyStreamsError(
        prov: BackendProvider,
        fallbackMessage: String,
        diagnosticError: String? = null
    ): String {
        if (!diagnosticError.isNullOrBlank()) return diagnosticError
        val addons = prov as? AddonsProvider
        if (addons != null) {
            if (!addons.lastDiagnosticError.isNullOrBlank()) return addons.lastDiagnosticError!!
            val hiddenTorrents = addons.lastHiddenTorrentCount
            if (hiddenTorrents > 0) {
                return "$hiddenTorrents torrent stream${if (hiddenTorrents == 1) "" else "s"} hidden. Enable Show Torrent Streams in Settings > Sources & Addons."
            }
        }
        return withReason(fallbackMessage)
    }

    fun details(providerName: String, subjectId: String, season: Int, episode: Int): NativeDetailsResponse {
        val prov = resolveProvider(providerName)
        NetworkModule.lastFailure = null
        return try {
            val d = prov.details(subjectId)
            val resolvedSeason = if (d.series) {
                when {
                    season > 0 -> season
                    season == 0 && episode > 0 && d.seasons.any { it.number == 0 } -> 0
                    else -> d.seasons.firstOrNull { it.number > 0 }?.number
                        ?: d.seasons.firstOrNull()?.number
                        ?: 1
                }
            } else 0
            val resolvedEpisode = if (d.series) {
                episode.takeIf { it > 0 }
                    ?: d.seasons.firstOrNull { it.number == resolvedSeason }?.episodes?.firstOrNull()
                    ?: 1
            } else 0

            synchronized(sessionLock) { lastSession?.progressiveSession?.cancel() }
            val session: DetailsSession
            val err: String?
            if (prov is AddonsProvider) {
                val prog = prov.startProgressiveStreams(d, resolvedSeason, resolvedEpisode)
                val snap = prog.awaitInitialAndSnapshot(1_500L)
                session = DetailsSession(
                    provider = prov,
                    subjectId = subjectId,
                    details = d,
                    season = resolvedSeason,
                    episode = resolvedEpisode,
                    streams = snap.streams,
                    subtitles = snap.subtitles,
                    progressiveSession = if (snap.loadingMore) prog else null,
                    loadingMore = snap.loadingMore
                )
                err = if (!snap.loadingMore && snap.streams.isEmpty()) {
                    emptyStreamsError(prov, "No playable streams found.", snap.diagnosticError)
                } else null
            } else {
                val (st, subs) = runCatching { prov.streams(d, resolvedSeason, resolvedEpisode) }
                    .onFailure { NetworkModule.lastFailure = it.message ?: it.javaClass.simpleName }
                    .getOrDefault(emptyList<ProviderStream>() to emptyList())
                session = DetailsSession(prov, subjectId, d, resolvedSeason, resolvedEpisode, st, subs)
                err = if (st.isEmpty()) emptyStreamsError(prov, "No playable streams found.") else null
            }
            synchronized(sessionLock) { lastSession = session }
            buildDetailsResponse(session, err)
        } catch (t: Throwable) {
            NativeDetailsResponse(error = t.message ?: "Could not load details.")
        }
    }

    fun switchEpisode(season: Int, episode: Int): NativeDetailsResponse {
        val cur = synchronized(sessionLock) { lastSession }
            ?: return NativeDetailsResponse(error = "No active title loaded.")
        val details = cur.details
        val ep = episode.takeIf { it > 0 }
            ?: details.seasons.firstOrNull { it.number == season }?.episodes?.firstOrNull()
            ?: 1
        NetworkModule.lastFailure = null
        synchronized(sessionLock) { lastSession?.progressiveSession?.cancel() }
        val epLabel = if (season == 0) "Specials E$ep" else "S${season}E${ep}"

        val updated: DetailsSession
        val err: String?
        if (cur.provider is AddonsProvider) {
            val prog = cur.provider.startProgressiveStreams(details, season, ep)
            val snap = prog.awaitInitialAndSnapshot(1_500L)
            updated = cur.copy(
                details = details,
                season = season,
                episode = ep,
                streams = snap.streams,
                subtitles = snap.subtitles,
                progressiveSession = if (snap.loadingMore) prog else null,
                loadingMore = snap.loadingMore
            )
            err = if (!snap.loadingMore && snap.streams.isEmpty()) {
                emptyStreamsError(cur.provider, "No playable streams found for $epLabel.", snap.diagnosticError)
            } else null
        } else {
            val (st, subs) = runCatching { cur.provider.streams(details, season, ep) }
                .onFailure { NetworkModule.lastFailure = it.message ?: it.javaClass.simpleName }
                .getOrDefault(emptyList<ProviderStream>() to emptyList())
            updated = cur.copy(
                details = details,
                season = season,
                episode = ep,
                streams = st,
                subtitles = subs,
                progressiveSession = null,
                loadingMore = false
            )
            err = if (st.isEmpty()) emptyStreamsError(cur.provider, "No playable streams found for $epLabel.") else null
        }
        synchronized(sessionLock) { lastSession = updated }
        return buildDetailsResponse(updated, err)
    }

    fun pollStreams(): NativeDetailsResponse {
        val cur = synchronized(sessionLock) { lastSession }
            ?: return NativeDetailsResponse(error = "No active title loaded.")
        val prog = cur.progressiveSession ?: return buildDetailsResponse(cur)
        val snap = prog.snapshot()
        val updated = cur.copy(
            streams = snap.streams,
            subtitles = snap.subtitles,
            progressiveSession = if (snap.loadingMore) prog else null,
            loadingMore = snap.loadingMore
        )
        synchronized(sessionLock) {
            if (lastSession?.subjectId == cur.subjectId &&
                lastSession?.season == cur.season &&
                lastSession?.episode == cur.episode
            ) {
                lastSession = updated
            }
        }
        val err = if (!snap.loadingMore && snap.streams.isEmpty()) {
            emptyStreamsError(cur.provider, "No playable streams found.", snap.diagnosticError)
        } else null
        return buildDetailsResponse(updated, err)
    }

    fun switchLanguage(languageIndex: Int): NativeDetailsResponse {
        val cur = synchronized(sessionLock) { lastSession }
            ?: return NativeDetailsResponse(error = "No active title loaded.")
        val dub = cur.details.dubs.getOrNull(languageIndex)
            ?: return buildDetailsResponse(cur)
        return details(cur.provider.label, dub.subjectId, cur.season, cur.episode)
    }

    fun resolvePlayback(streamIndex: Int, subtitleIndex: Int): NativePlaybackResponse {
        val cur = synchronized(sessionLock) { lastSession }
            ?: return NativePlaybackResponse(ok = false, error = "No active title loaded.")
        val rawStream = cur.streams.getOrNull(streamIndex)
            ?: return NativePlaybackResponse(ok = false, error = "Selected stream is no longer available.")

        val resolved = runCatching { cur.provider.resolveStream(rawStream) }.getOrElse {
            return NativePlaybackResponse(ok = false, error = it.message ?: "Could not open this source.")
        }
        val chosenSub = when {
            subtitleIndex in cur.subtitles.indices -> cur.subtitles[subtitleIndex].url
            !resolved.subtitleUrl.isNullOrBlank() -> resolved.subtitleUrl
            cur.subtitles.isNotEmpty() -> cur.subtitles.firstOrNull {
                it.name.contains("english", true) || it.name.equals("en", true)
            }?.url ?: cur.subtitles.first().url
            else -> null
        }

        val rawIsTorrent = resolved.isTorrent || resolved.url.startsWith("magnet:", true)
        val episodeHint = if (cur.details.series && cur.season > 0 && cur.episode > 0) {
            cur.season to cur.episode
        } else null
        val localTorrentUrl = if (rawIsTorrent) {
            stremio.resolveTorrentStreamUrl(resolved.url, resolved.fileIdx)
                ?: runCatching {
                    KotlinTorrentEngine.preparePlaybackUrl(
                        magnetUri = resolved.url,
                        fileIdx0Based = resolved.fileIdx,
                        episodeHint = episodeHint,
                        cacheDir = appCacheDir
                    )
                }.getOrNull()
        } else null
        val isTorrent = rawIsTorrent && localTorrentUrl == null
        val effectiveUrl = localTorrentUrl ?: resolved.url
        val isExternal = resolved.isExternal
        val playsDirect = cur.provider.key == "mxplayer" || isTorrent || isExternal || localTorrentUrl != null
        val hiddenType = resolved.streamType?.takeIf { !effectiveUrl.contains(".$it", true) }
        val needsProxy = !playsDirect && (resolved.headers.isNotEmpty() || hiddenType != null)
        val (finalUrl, finalHeaders) = if (needsProxy) {
            val proxied = proxy.start(effectiveUrl, resolved.headers, resolved.streamType ?: if (resolved.source.equals("HLS", true)) "m3u8" else null)
            if (proxied != null) proxied to emptyList() else effectiveUrl to resolved.headers
        } else {
            proxy.stop()
            effectiveUrl to resolved.headers
        }

        val historyItem = store.loadHistory().firstOrNull {
            it.subjectId == cur.subjectId && (!cur.details.series || (it.season == cur.season && it.episode == cur.episode))
        }
        val resumeSecs = if (historyItem != null && !historyItem.completed) historyItem.progressSecs else 0L

        return NativePlaybackResponse(
            ok = true,
            url = finalUrl,
            headers = finalHeaders,
            subtitleUrl = chosenSub,
            provider = cur.provider.label,
            subjectId = cur.subjectId,
            title = cur.details.title,
            year = cur.details.year.orEmpty(),
            series = cur.details.series,
            season = cur.season,
            episode = cur.episode,
            coverUrl = cur.details.image.orEmpty(),
            resumeSecs = resumeSecs,
            isTorrent = isTorrent,
            isExternal = isExternal,
            fileIdx = resolved.fileIdx
        )
    }

    fun recordProgress(
        provider: String,
        subjectId: String,
        title: String,
        year: String,
        series: Boolean,
        season: Int,
        episode: Int,
        coverUrl: String,
        progressSecs: Long,
        durationSecs: Long,
        completed: Boolean
    ): Boolean {
        if (!initialized) return false
        store.recordHistory(
            StoredHistoryItem(
                provider = resolveProvider(provider).key,
                subjectId = subjectId,
                title = title,
                year = year,
                series = series,
                season = season,
                episode = episode,
                coverUrl = coverUrl,
                progressSecs = progressSecs,
                durationSecs = durationSecs,
                completed = completed,
                updatedAt = System.currentTimeMillis()
            )
        )
        return true
    }

    fun toggleFavorite(
        provider: String,
        subjectId: String,
        title: String,
        year: String,
        series: Boolean,
        coverUrl: String
    ): Boolean {
        if (!initialized) return false
        return store.toggleFavorite(
            StoredFavoriteItem(
                provider = resolveProvider(provider).key,
                subjectId = subjectId,
                title = title,
                year = year,
                series = series,
                coverUrl = coverUrl,
                addedAt = System.currentTimeMillis()
            )
        )
    }

    fun startDownload(streamIndex: Int, subtitleIndex: Int, customDir: String): NativeActionResponse {
        val cur = synchronized(sessionLock) { lastSession }
            ?: return NativeActionResponse(ok = false, error = "No active title loaded.")
        val rawStream = cur.streams.getOrNull(streamIndex)
            ?: return NativeActionResponse(ok = false, error = "Stream unavailable.")
        val resolved = runCatching { cur.provider.resolveStream(rawStream) }.getOrElse {
            return NativeActionResponse(ok = false, error = it.message ?: "Could not open this source.")
        }
        if (resolved.isTorrent || resolved.url.startsWith("magnet:", true)) {
            return NativeActionResponse(ok = false, error = "Torrent streams can't be downloaded directly. Open in an external torrent player.")
        }
        if (resolved.isExternal) {
            return NativeActionResponse(ok = false, error = "External links can't be downloaded.")
        }
        if (!resolved.url.startsWith("http", true)) {
            return NativeActionResponse(ok = false, error = "Only HTTP/HTTPS streams can be downloaded.")
        }
        if (resolved.streamType != null) {
            return NativeActionResponse(ok = false, error = "HLS/DASH streams can't be downloaded. Pick a direct source.")
        }
        val destDir = File(customDir.ifBlank { store.resolvedDownloadDir() })
        val subUrl = cur.subtitles.getOrNull(subtitleIndex)?.url ?: resolved.subtitleUrl
        val title = if (cur.details.series) "${cur.details.title} S${cur.season}E${cur.episode}" else cur.details.title
        val (ok, msg) = downloader.start(title, resolved.url, resolved.headers, destDir, subUrl)
        return NativeActionResponse(ok = ok, message = msg)
    }

    fun downloadStatus(): NativeDownloadStatus = downloader.status()
    fun cancelDownload(): Boolean = downloader.cancel()

    fun settingsGet(): NativeSettingsResponse {
        val cfg = store.loadConfig()
        val sources = allProviders().map { p ->
            NativeSourceEntry(p.label, p.key, isProviderEnabled(cfg, p))
        }
        val stremioAddons = stremio.listAddons().map { a ->
            NativeStremioAddon(
                id = a.id,
                name = a.manifest.name,
                version = a.manifest.version,
                description = a.manifest.description,
                maskedUrl = StremioUrl.maskUrl(a.manifestUrl),
                enabled = a.enabled,
                resources = a.manifest.resources.map { it.name }.distinct(),
                hasCatalogs = a.manifest.hasCatalogSource()
            )
        }
        return NativeSettingsResponse(
            ok = true,
            autoUpdate = cfg.autoUpdate,
            movieboxExtendedCompat = cfg.movieboxExtendedCompat,
            showTorrentStreams = cfg.showTorrentStreams,
            theme = cfg.activeTheme,
            downloadDir = store.resolvedDownloadDir(cfg),
            sources = sources,
            stremioAddons = stremioAddons,
            browsePresets = when (val activeProv = resolveProvider(lastHomeProvider)) {
                is AddonsProvider -> activeProv.browsePresets().takeIf { it.isNotEmpty() }
                    ?: listOf("Trending", "Top Rated", "Newest")
                else -> listOf("Trending", "Top Rated", "Newest")
            }
        )
    }

    fun settingsAction(action: String, value: String): NativeActionResponse {
        val cfg = store.loadConfig()
        return when (action) {
            "toggle_source" -> {
                val p = resolveProvider(value)
                when (p.key) {
                    "moviebox" -> cfg.movieboxEnabled = !cfg.movieboxEnabled
                    "fourkhdhub" -> cfg.fourkhdhubEnabled = !cfg.fourkhdhubEnabled
                    "mxplayer" -> cfg.mxplayerEnabled = !cfg.mxplayerEnabled
                    "anifam" -> cfg.anifamEnabled = !cfg.anifamEnabled
                    AddonsProvider.KEY -> cfg.addonsEnabled = !cfg.addonsEnabled
                }
                store.saveConfig(cfg)
                NativeActionResponse(ok = true, message = "Updated ${p.label}")
            }
            "toggle_compat" -> {
                cfg.movieboxExtendedCompat = !cfg.movieboxExtendedCompat
                movieBox.client.extendedCompat = cfg.movieboxExtendedCompat
                store.saveConfig(cfg)
                val mode = if (cfg.movieboxExtendedCompat) "Extended" else "Classic"
                NativeActionResponse(ok = true, message = "MovieBox compatibility: $mode")
            }
            "toggle_torrent_streams" -> {
                cfg.showTorrentStreams = !cfg.showTorrentStreams
                store.saveConfig(cfg)
                val state = if (cfg.showTorrentStreams) "On" else "Off"
                NativeActionResponse(ok = true, message = "Show Torrent Streams: $state")
            }
            "set_theme" -> {
                cfg.activeTheme = value.trim().ifEmpty { "OLED" }
                store.saveConfig(cfg)
                NativeActionResponse(ok = true, message = "Theme set to ${cfg.activeTheme}")
            }
            "set_download_dir" -> {
                cfg.downloadDir = value.trim().ifBlank { null }
                store.saveConfig(cfg)
                NativeActionResponse(ok = true, message = "Download folder updated.")
            }
            "clear_cache" -> {
                store.clearCache()
                stremio.clearCaches()
                NativeActionResponse(ok = true, message = "Cache cleared.")
            }
            "clear_history" -> {
                store.clearHistory()
                NativeActionResponse(ok = true, message = "Watch history cleared.")
            }
            "remove_history_item" -> {
                runCatching {
                    val o = JSONObject(value)
                    val prov = o.optString("provider", "")
                    val sid = o.optString("subject_id", "")
                    val se = o.optInt("season", 0)
                    val ep = o.optInt("episode", 0)
                    if (sid.isNotBlank()) {
                        store.removeHistory(prov, sid, se, ep)
                        NativeActionResponse(ok = true, message = "Removed from Watch History.")
                    } else {
                        NativeActionResponse(ok = false, error = "Missing history item id.")
                    }
                }.getOrElse { NativeActionResponse(ok = false, error = "Invalid history payload.") }
            }
            "add_stremio_addon" -> {
                val (ok, msg) = stremio.installAddon(value)
                NativeActionResponse(ok = ok, message = if (ok) msg else "", error = if (ok) null else msg)
            }
            "toggle_stremio_addon" -> {
                val (ok, msg) = stremio.toggleAddon(value)
                NativeActionResponse(ok = ok, message = if (ok) msg else "", error = if (ok) null else msg)
            }
            "remove_stremio_addon" -> {
                val (ok, msg) = stremio.removeAddon(value)
                NativeActionResponse(ok = ok, message = if (ok) msg else "", error = if (ok) null else msg)
            }
            "refresh_stremio_addon" -> {
                val (ok, msg) = stremio.refreshAddon(value)
                NativeActionResponse(ok = ok, message = if (ok) msg else "", error = if (ok) null else msg)
            }
            "refresh_all_stremio_addons" -> {
                val (ok, msg) = stremio.refreshAllAddons()
                NativeActionResponse(ok = ok, message = if (ok) msg else "", error = if (ok) null else msg)
            }
            "self_test" -> {
                val (passed, report) = movieBox.client.runSelfTest()
                NativeActionResponse(ok = true, passed = passed, report = report)
            }
            else -> NativeActionResponse(ok = false, error = "Unknown settings action: $action")
        }
    }

    fun clearMemoryCaches() {
        if (initialized) {
            stremio.clearCaches()
        }
    }

    fun stopPlayback() {
        proxy.stop()
        KotlinTorrentEngine.pauseAllBackground()
    }

    fun shutdown() {
        synchronized(sessionLock) { lastSession?.progressiveSession?.cancel() }
        proxy.stop()
        KotlinTorrentEngine.shutdown()
        downloader.shutdown()
        if (initialized) {
            stremio.shutdown()
        }
    }
}
