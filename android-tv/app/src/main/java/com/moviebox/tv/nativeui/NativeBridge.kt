package com.moviebox.tv.nativeui

import android.app.ActivityManager
import android.content.Context
import android.os.Environment
import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

@Immutable
data class NativeSearchItem(
    val id: String,
    val provider: String,
    val card: Card
)

@Immutable
data class NativeSearchResponse(
    val provider: String,
    val query: String,
    val page: Int,
    val exhausted: Boolean,
    val items: List<NativeSearchItem>,
    val error: String? = null
)

@Immutable
data class NativeHomeResponse(
    val provider: String,
    val providers: List<String>,
    val home: Home,
    val error: String? = null
)

@Immutable
data class NativeDetailsResponse(
    val details: Details? = null,
    val error: String? = null
)

@Immutable
data class NativePlaybackResponse(
    val ok: Boolean,
    val url: String = "",
    val headers: List<Pair<String, String>> = emptyList(),
    val subtitleUrl: String? = null,
    val provider: String = "",
    val subjectId: String = "",
    val title: String = "",
    val year: String = "",
    val series: Boolean = false,
    val season: Int = 0,
    val episode: Int = 0,
    val coverUrl: String = "",
    val resumeSecs: Long = 0L,
    val error: String? = null
)

@Immutable
data class NativeDownloadStatus(
    val active: Boolean = false,
    val status: String = "",
    val title: String = "",
    val progress: Double = 0.0,
    val path: String? = null,
    val error: String? = null
)

@Immutable
data class NativeSourceEntry(val label: String, val key: String, val enabled: Boolean)

@Immutable
data class NativeAddonEntry(val name: String, val url: String, val enabled: Boolean)

@Immutable
data class NativeAddonCatalog(
    val label: String,
    val manifestUrl: String,
    val type: String,
    val catalogId: String
)

@Immutable
data class NativeSettingsResponse(
    val ok: Boolean,
    val autoUpdate: Boolean = true,
    val movieboxExtendedCompat: Boolean = false,
    val theme: String = "OLED",
    val downloadDir: String = "",
    val sources: List<NativeSourceEntry> = emptyList(),
    val addons: List<NativeAddonEntry> = emptyList(),
    val browsePresets: List<String> = emptyList(),
    val addonCatalogs: List<NativeAddonCatalog> = emptyList(),
    val error: String? = null
)

@Immutable
data class NativeActionResponse(
    val ok: Boolean,
    val message: String = "",
    val report: String = "",
    val passed: Boolean = false,
    val error: String? = null
)

/** Direct JNI entry point into `libmoviebox_bridge.so`. */
object NativeBridge {
    @Volatile
    private var loaded = false

    @Volatile
    private var initialized = false

    val isAvailable: Boolean
        get() = ensureLoaded()

    private fun ensureLoaded(): Boolean {
        if (loaded) return true
        return synchronized(this) {
            if (loaded) return true
            try {
                System.loadLibrary("moviebox_bridge")
                loaded = true
                true
            } catch (_: UnsatisfiedLinkError) {
                false
            }
        }
    }

    /** False until the native side has its folders; input is ignored until then. */
    val isReady: Boolean
        get() = initialized

    fun init(context: Context): Boolean {
        if (initialized) return true
        if (!ensureLoaded()) return false
        return synchronized(this) {
            if (initialized) return true
            val appCtx = context.applicationContext
            val filesDir = appCtx.filesDir
            val configDir = File(filesDir, "config").apply { mkdirs() }
            val dataDir = File(filesDir, "data").apply { mkdirs() }
            val cacheDir = File(appCtx.cacheDir, "moviebox").apply { mkdirs() }
            val appDl = (appCtx.getExternalFilesDir("Download") ?: File(filesDir, "Download"))
                .apply { mkdirs() }
            // Only the default folder. A user-picked folder is passed with each download.
            val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    ?.takeIf { it.canWrite() }?.absolutePath
                ?: appDl.absolutePath

            val memInfo = ActivityManager.MemoryInfo()
            (appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)
                ?.getMemoryInfo(memInfo)
            val totalRamMb = memInfo.totalMem / (1024L * 1024L)
            val proxyCacheMb = when {
                totalRamMb in 1..1536 -> "16"
                totalRamMb in 1537..2560 -> "32"
                else -> "64"
            }

            initialized = nativeInit(
                filesDir.absolutePath,
                configDir.absolutePath,
                dataDir.absolutePath,
                cacheDir.absolutePath,
                dlDir,
                proxyCacheMb
            )
            initialized
        }
    }

    fun home(provider: String, tabId: String = "2", page: Int = 1): NativeHomeResponse {
        if (!ensureLoaded()) {
            return NativeHomeResponse(
                provider = provider,
                providers = listOf("MovieBox"),
                home = Home("", provider, emptyList(), emptyList(), emptyList(), "Native bridge unavailable."),
                error = "Native bridge unavailable."
            )
        }
        return try {
            val root = JSONObject(nativeHome(provider, tabId, page.coerceAtLeast(1)))
            if (!root.optBoolean("ok", false)) {
                val err = root.optString("error").ifBlank { "Could not load home." }
                return NativeHomeResponse(
                    provider = provider,
                    providers = listOf(provider),
                    home = Home("", provider, emptyList(), emptyList(), emptyList(), err),
                    error = err
                )
            }
            val resolvedProv = root.optString("provider", provider)
            val providers = root.strings("providers").ifEmpty { listOf(resolvedProv) }
            val home = Home(
                query = "",
                title = root.optString("title", "Trending Now"),
                continueWatching = root.cards("continueWatching", resolvedProv),
                favorites = root.cards("favorites", resolvedProv),
                results = root.cards("results", resolvedProv),
                error = root.text("error")
            )
            NativeHomeResponse(resolvedProv, providers, home, home.error)
        } catch (t: Throwable) {
            val err = t.message ?: "Failed to load home."
            NativeHomeResponse(
                provider = provider,
                providers = listOf(provider),
                home = Home("", provider, emptyList(), emptyList(), emptyList(), err),
                error = err
            )
        }
    }

    fun search(
        provider: String,
        query: String,
        page: Int = 1,
        forceRefresh: Boolean = false
    ): NativeSearchResponse {
        val safePage = page.coerceAtLeast(1)
        if (!ensureLoaded()) {
            return NativeSearchResponse(
                provider = provider,
                query = query,
                page = safePage,
                exhausted = true,
                items = emptyList(),
                error = "Native bridge unavailable."
            )
        }
        return try {
            val root = JSONObject(nativeSearch(provider, query, safePage, forceRefresh))
            if (!root.optBoolean("ok", false)) {
                return NativeSearchResponse(
                    provider = provider,
                    query = query,
                    page = safePage,
                    exhausted = true,
                    items = emptyList(),
                    error = root.optString("error").ifBlank { "Search failed." }
                )
            }
            val resolvedProv = root.optString("provider", provider)
            val cards = root.cards("results", resolvedProv)
            val items = cards.map { card ->
                NativeSearchItem(id = card.id, provider = card.provider, card = card)
            }
            NativeSearchResponse(
                provider = resolvedProv,
                query = root.optString("query", query),
                page = root.optInt("page", safePage),
                exhausted = root.optBoolean("exhausted", false),
                items = items,
                error = null
            )
        } catch (t: Throwable) {
            NativeSearchResponse(
                provider = provider,
                query = query,
                page = safePage,
                exhausted = true,
                items = emptyList(),
                error = t.message ?: "Native search failed."
            )
        }
    }

    fun details(
        provider: String,
        subjectId: String,
        season: Int = 0,
        episode: Int = 0,
        forceRefresh: Boolean = false
    ): NativeDetailsResponse {
        if (!ensureLoaded()) return NativeDetailsResponse(error = "Native bridge unavailable.")
        return try {
            parseDetailsResponse(nativeDetails(provider, subjectId, season, episode, forceRefresh))
        } catch (t: Throwable) {
            NativeDetailsResponse(error = t.message ?: "Failed to load details.")
        }
    }

    fun switchEpisode(season: Int, episode: Int): NativeDetailsResponse {
        if (!ensureLoaded()) return NativeDetailsResponse(error = "Native bridge unavailable.")
        return try {
            parseDetailsResponse(nativeSwitchEpisode(season, episode))
        } catch (t: Throwable) {
            NativeDetailsResponse(error = t.message ?: "Failed to switch episode.")
        }
    }

    fun pollStreams(): NativeDetailsResponse {
        if (!ensureLoaded()) return NativeDetailsResponse(error = "Native bridge unavailable.")
        return try {
            parseDetailsResponse(nativePollStreams())
        } catch (t: Throwable) {
            NativeDetailsResponse(error = t.message ?: "Failed to load streams.")
        }
    }

    fun switchLanguage(languageIndex: Int): NativeDetailsResponse {
        if (!ensureLoaded()) return NativeDetailsResponse(error = "Native bridge unavailable.")
        return try {
            parseDetailsResponse(nativeSwitchLanguage(languageIndex))
        } catch (t: Throwable) {
            NativeDetailsResponse(error = t.message ?: "Failed to switch language.")
        }
    }

    fun resolvePlayback(streamIndex: Int, subtitleIndex: Int = -1): NativePlaybackResponse {
        if (!ensureLoaded()) return NativePlaybackResponse(ok = false, error = "Native bridge unavailable.")
        return try {
            val root = JSONObject(nativeResolvePlayback(streamIndex, subtitleIndex))
            if (!root.optBoolean("ok", false)) {
                return NativePlaybackResponse(
                    ok = false,
                    error = root.optString("error").ifBlank { "Failed to resolve stream." }
                )
            }
            val headersArr = root.optJSONArray("headers")
            val headers = buildList {
                if (headersArr != null) {
                    for (i in 0 until headersArr.length()) {
                        val pair = headersArr.optJSONArray(i) ?: continue
                        val k = pair.optString(0)
                        val v = pair.optString(1)
                        if (k.isNotBlank() && v.isNotBlank()) add(k to v)
                    }
                }
            }
            NativePlaybackResponse(
                ok = true,
                url = root.optString("url"),
                headers = headers,
                subtitleUrl = root.text("subtitleUrl"),
                provider = root.optString("provider"),
                subjectId = root.optString("subjectId"),
                title = root.optString("title"),
                year = root.optString("year"),
                series = root.optBoolean("series"),
                season = root.optInt("season"),
                episode = root.optInt("episode"),
                coverUrl = root.optString("coverUrl"),
                resumeSecs = root.optLong("resumeSecs")
            )
        } catch (t: Throwable) {
            NativePlaybackResponse(ok = false, error = t.message ?: "Failed to resolve stream.")
        }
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
        if (!ensureLoaded()) return false
        return try {
            nativeRecordProgress(
                provider, subjectId, title, year, series, season, episode,
                coverUrl, progressSecs, durationSecs, completed
            )
        } catch (_: Throwable) {
            false
        }
    }

    fun toggleFavorite(
        provider: String,
        subjectId: String,
        title: String,
        year: String,
        series: Boolean,
        coverUrl: String
    ): Boolean {
        if (!ensureLoaded()) return false
        return try {
            nativeToggleFavorite(provider, subjectId, title, year, series, coverUrl)
        } catch (_: Throwable) {
            false
        }
    }

    fun startDownload(streamIndex: Int, subtitleIndex: Int, customDir: String = ""): NativeActionResponse {
        if (!ensureLoaded()) return NativeActionResponse(ok = false, error = "Native bridge unavailable.")
        return try {
            val root = JSONObject(nativeStartDownload(streamIndex, subtitleIndex, customDir))
            if (root.optBoolean("ok", false)) {
                NativeActionResponse(ok = true, message = "Downloading ${root.optString("title")}")
            } else {
                NativeActionResponse(ok = false, error = root.optString("error").ifBlank { "Download failed." })
            }
        } catch (t: Throwable) {
            NativeActionResponse(ok = false, error = t.message ?: "Download failed.")
        }
    }

    fun downloadStatus(): NativeDownloadStatus {
        if (!ensureLoaded()) return NativeDownloadStatus()
        return try {
            val root = JSONObject(nativeDownloadStatus())
            NativeDownloadStatus(
                active = root.optBoolean("active", false),
                status = root.optString("status"),
                title = root.optString("title"),
                progress = root.optDouble("progress", 0.0),
                path = root.text("path"),
                error = root.text("error")
            )
        } catch (_: Throwable) {
            NativeDownloadStatus()
        }
    }

    fun cancelDownload(): Boolean {
        if (!ensureLoaded()) return false
        return try {
            nativeCancelDownload()
        } catch (_: Throwable) {
            false
        }
    }

    fun settingsGet(): NativeSettingsResponse {
        if (!ensureLoaded()) return NativeSettingsResponse(ok = false, error = "Native bridge unavailable.")
        return try {
            val root = JSONObject(nativeSettingsGet())
            if (!root.optBoolean("ok", false)) {
                return NativeSettingsResponse(ok = false, error = root.optString("error"))
            }
            val sourcesArr = root.optJSONArray("sources")
            val sources = buildList {
                if (sourcesArr != null) {
                    for (i in 0 until sourcesArr.length()) {
                        val s = sourcesArr.getJSONObject(i)
                        add(NativeSourceEntry(s.optString("label"), s.optString("key"), s.optBoolean("enabled")))
                    }
                }
            }
            val addonsArr = root.optJSONArray("addons")
            val addons = buildList {
                if (addonsArr != null) {
                    for (i in 0 until addonsArr.length()) {
                        val a = addonsArr.getJSONObject(i)
                        add(NativeAddonEntry(a.optString("name"), a.optString("url"), a.optBoolean("enabled")))
                    }
                }
            }
            val catsArr = root.optJSONArray("addonCatalogs")
            val catalogs = buildList {
                if (catsArr != null) {
                    for (i in 0 until catsArr.length()) {
                        val c = catsArr.getJSONObject(i)
                        add(
                            NativeAddonCatalog(
                                label = c.optString("label"),
                                manifestUrl = c.optString("manifestUrl"),
                                type = c.optString("type"),
                                catalogId = c.optString("catalogId")
                            )
                        )
                    }
                }
            }
            NativeSettingsResponse(
                ok = true,
                autoUpdate = root.optBoolean("autoUpdate", true),
                movieboxExtendedCompat = root.optBoolean("movieboxExtendedCompat", false),
                theme = root.optString("theme", "OLED"),
                downloadDir = root.optString("downloadDir"),
                sources = sources,
                addons = addons,
                browsePresets = root.strings("browsePresets"),
                addonCatalogs = catalogs
            )
        } catch (t: Throwable) {
            NativeSettingsResponse(ok = false, error = t.message ?: "Failed to read settings.")
        }
    }

    fun settingsAction(action: String, value: String = ""): NativeActionResponse {
        if (!ensureLoaded()) return NativeActionResponse(ok = false, error = "Native bridge unavailable.")
        return try {
            val root = JSONObject(nativeSettingsAction(action, value))
            if (root.optBoolean("ok", false)) {
                NativeActionResponse(
                    ok = true,
                    message = root.optString("message"),
                    report = root.optString("report"),
                    passed = root.optBoolean("passed", false)
                )
            } else {
                NativeActionResponse(ok = false, error = root.optString("error").ifBlank { "Action failed." })
            }
        } catch (t: Throwable) {
            NativeActionResponse(ok = false, error = t.message ?: "Action failed.")
        }
    }

    fun runSelfTest(): NativeActionResponse = settingsAction("self_test")

    fun providers(): List<String> {
        if (!ensureLoaded()) return listOf("MovieBox")
        return try {
            val arr = JSONArray(nativeProviders())
            List(arr.length()) { idx -> arr.optString(idx) }.filter { it.isNotBlank() }
                .ifEmpty { listOf("MovieBox") }
        } catch (_: Throwable) {
            listOf("MovieBox")
        }
    }

    fun stopPlayback() {
        if (!initialized) return
        try {
            nativeStopPlayback()
        } catch (_: Throwable) {
        }
    }

    fun shutdown() {
        if (!initialized) return
        try {
            nativeShutdown()
        } catch (_: Throwable) {
        }
    }

    private fun parseDetailsResponse(json: String): NativeDetailsResponse {
        val d = JSONObject(json)
        if (!d.optBoolean("ok", false)) {
            return NativeDetailsResponse(error = d.optString("error").ifBlank { "Could not load details." })
        }
        val a = d.optJSONArray("streams")
        val streams = if (a == null) {
            emptyList()
        } else {
            List(a.length()) { i ->
                val s = a.getJSONObject(i)
                val server = s.optString("server")
                val addon = s.text("addon") ?: server.substringBefore(" · ").trim().ifEmpty { server }
                val rawLang = s.text("language")
                val parsedLangs = rawLang
                    ?.split(',', '/', '|', '+')
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    ?.distinctBy { it.lowercase(Locale.US) }
                    .orEmpty()
                val normalizedLangs = parsedLangs.mapTo(HashSet(parsedLangs.size)) {
                    it.lowercase(Locale.US)
                }
                Stream(
                    index = s.optInt("index", i),
                    resolution = s.optInt("resolution"),
                    codec = s.text("codec"),
                    source = s.text("source"),
                    hdr = s.text("hdr"),
                    imax = s.optBoolean("imax"),
                    language = rawLang,
                    parsedLanguages = parsedLangs,
                    normalizedLanguages = normalizedLangs,
                    size = s.optLong("size"),
                    server = server,
                    addon = addon,
                    https = s.optBoolean("https")
                )
            }
        }
        return NativeDetailsResponse(
            details = Details(
                title = d.optString("title"),
                year = d.text("year"),
                duration = d.text("duration"),
                rating = d.text("rating"),
                genres = d.strings("genres"),
                description = d.text("description"),
                image = d.text("image"),
                series = d.optBoolean("series"),
                favorite = d.optBoolean("favorite"),
                seasons = d.ints("seasons"),
                seasonIndex = d.optInt("seasonIndex"),
                episodes = d.ints("episodes"),
                episodeIndex = d.optInt("episodeIndex"),
                languages = d.strings("languages"),
                languageIndex = d.optInt("languageIndex"),
                streams = streams,
                streamIndex = d.optInt("streamIndex"),
                fetching = d.optBoolean("fetching"),
                error = d.text("error"),
                id = d.optString("id"),
                provider = d.optString("provider"),
                subtitles = d.strings("subtitles"),
                loadingMore = d.optBoolean("loadingMore")
            )
        )
    }

    private fun JSONObject.text(key: String): String? =
        if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

    private fun JSONObject.strings(key: String): List<String> {
        val a = optJSONArray(key) ?: return emptyList()
        return List(a.length()) { a.getString(it) }
    }

    private fun JSONObject.ints(key: String): List<Int> {
        val a = optJSONArray(key) ?: return emptyList()
        return List(a.length()) { a.getInt(it) }
    }

    private fun JSONObject.cards(key: String, fallbackProvider: String): List<Card> {
        val a = optJSONArray(key) ?: return emptyList()
        return List(a.length()) { i ->
            val o = a.getJSONObject(i)
            Card(
                title = o.optString("title"),
                year = o.text("year").orEmpty(),
                series = o.optBoolean("series"),
                image = o.text("image"),
                progress = if (o.isNull("progress")) null else o.optDouble("progress").toFloat(),
                rating = o.text("rating"),
                duration = o.text("duration"),
                genres = o.text("genres"),
                season = o.optInt("season"),
                episode = o.optInt("episode"),
                id = o.optString("id"),
                provider = o.text("provider") ?: fallbackProvider
            )
        }
    }

    @JvmStatic
    private external fun nativeInit(
        filesDir: String,
        configDir: String,
        dataDir: String,
        cacheDir: String,
        downloadDir: String,
        proxyCacheMb: String
    ): Boolean

    @JvmStatic
    private external fun nativeHome(provider: String, tabId: String, page: Int): String

    @JvmStatic
    private external fun nativeSearch(
        provider: String,
        query: String,
        page: Int,
        forceRefresh: Boolean
    ): String

    @JvmStatic
    private external fun nativeDetails(
        provider: String,
        subjectId: String,
        season: Int,
        episode: Int,
        forceRefresh: Boolean
    ): String

    @JvmStatic
    private external fun nativePollStreams(): String

    @JvmStatic
    private external fun nativeSwitchEpisode(season: Int, episode: Int): String

    @JvmStatic
    private external fun nativeSwitchLanguage(languageIndex: Int): String

    @JvmStatic
    private external fun nativeResolvePlayback(streamIndex: Int, subtitleIndex: Int): String

    @JvmStatic
    private external fun nativeRecordProgress(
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
    ): Boolean

    @JvmStatic
    private external fun nativeToggleFavorite(
        provider: String,
        subjectId: String,
        title: String,
        year: String,
        series: Boolean,
        coverUrl: String
    ): Boolean

    @JvmStatic
    private external fun nativeStartDownload(
        streamIndex: Int,
        subtitleIndex: Int,
        customDir: String
    ): String

    @JvmStatic
    private external fun nativeDownloadStatus(): String

    @JvmStatic
    private external fun nativeCancelDownload(): Boolean

    @JvmStatic
    private external fun nativeSettingsGet(): String

    @JvmStatic
    private external fun nativeSettingsAction(action: String, value: String): String

    @JvmStatic
    private external fun nativeProviders(): String

    @JvmStatic
    private external fun nativeStopPlayback()

    @JvmStatic
    private external fun nativeShutdown()
}
