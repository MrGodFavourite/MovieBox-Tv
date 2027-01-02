package com.moviebox.tv.backend.stremio

import com.moviebox.tv.backend.NetworkModule
import com.moviebox.tv.backend.ProviderCatalogItem
import com.moviebox.tv.backend.ProviderStream
import com.moviebox.tv.backend.ProviderSubtitle
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class StremioStreamAggregation(
    val streams: List<ProviderStream>,
    val subtitles: List<ProviderSubtitle>,
    val hiddenTorrentCount: Int
)

/**
 * Manages installed Stremio addons (`config/stremio_addons.json`), bounded disk/memory caching,
 * Cinemeta default seeding (without startup network requests), meta fallback, parallel
 * catalog/stream/subtitle querying with retry and colon-encoding fallback, and TorrServe gateway probing.
 */
class StremioAddonManager(
    private val configDir: File
) {
    companion object {
        const val CINEMETA_URL = "https://v3-cinemeta.strem.io/manifest.json"
        const val CINEMETA_ID = "com.linvo.cinemeta"
        const val DEFAULT_TORRENT_SERVER_URL = "http://127.0.0.1:8090"

        private const val ADDONS_FILE_NAME = "stremio_addons.json"
        private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024 // 2 MB cap for 1 GB TV safety
        private const val MAX_TOTAL_STREAMS = 300
        private const val MAX_STREAMS_PER_ADDON = 60
        private const val ADDON_TIMEOUT_SEC = 15L
        private const val STREAM_TIMEOUT_SEC = 40L
        private const val STREAM_RETRY_DELAY_MS = 700L
        private const val CATALOG_CACHE_MAX = 24
        private const val CATALOG_CACHE_TTL_MS = 5 * 60_000L
        private const val META_CACHE_MAX = 32
        private const val META_CACHE_TTL_MS = 15 * 60_000L
        private const val TORRENT_PROBE_TTL_MS = 15_000L

        /** Same built-in addon list as Moviebox-Desktop (DEFAULT_ADDONS). */
        val DEFAULT_ADDON_URLS = listOf(
            "https://torrentio.strem.fun/manifest.json",
            "https://addon.notorrent2.workers.dev/manifest.json",
            "https://hdhub.thevolecitor.qzz.io/eyJ0b3Jib3giOiJ1bnNldCIsInF1YWxpdGllcyI6IjEwODBwLDcyMHAsNDgwcCIsInNvcnQiOiJkZXNjIn0/manifest.json",
            "https://cinema.debrid.in/manifest.json",
            "https://pengu.uk/manifest.json",
            "https://87d6a6ef6b58-webstreamrmbg.baby-beamup.club/manifest.json",
            "https://flixnest.app/flix-streams/manifest.json",
            "https://torrentclaw.com/api/stremio/manifest.json",
            "https://nebulastreams.onrender.com/manifest.json",
            "https://animestream-addon.keypop3750.workers.dev/manifest.json",
            "https://yastream.tamthai.de/manifest.json",
            "https://pipe.boringways.workers.dev/manifest.json",
            "https://cncverse.dpdns.org/manifest.json",
            "https://showbox.codiv.dpdns.org/manifest.json",
            "https://hd.plavio.site/manifest.json",
            "https://manifest.desitvhub.eu.org/manifest.json"
        )

        /** Built-in Cinemeta manifest snapshot so first launch needs zero network wait. */
        fun defaultCinemetaManifest(): StremioManifest = StremioManifest(
            id = CINEMETA_ID,
            name = "Cinemeta",
            version = "3.0.13",
            description = "The official addon for movie and series catalogs and metadata.",
            types = listOf("movie", "series"),
            idPrefixes = listOf("tt"),
            resources = listOf(
                StremioResource(name = "catalog"),
                StremioResource(name = "meta", types = listOf("movie", "series"), idPrefixes = listOf("tt"))
            ),
            catalogs = listOf(
                StremioCatalog(
                    type = "movie",
                    id = "top",
                    name = "Popular",
                    extra = listOf(
                        StremioCatalogExtra(name = "genre", options = listOf("Action", "Adventure", "Animation", "Comedy", "Crime", "Documentary", "Drama", "Family", "Fantasy", "History", "Horror", "Mystery", "Romance", "Sci-Fi", "Thriller", "War")),
                        StremioCatalogExtra(name = "skip"),
                        StremioCatalogExtra(name = "search")
                    )
                ),
                StremioCatalog(
                    type = "series",
                    id = "top",
                    name = "Popular",
                    extra = listOf(
                        StremioCatalogExtra(name = "genre", options = listOf("Action", "Adventure", "Animation", "Comedy", "Crime", "Documentary", "Drama", "Family", "Fantasy", "History", "Horror", "Mystery", "Romance", "Sci-Fi", "Thriller", "War")),
                        StremioCatalogExtra(name = "skip"),
                        StremioCatalogExtra(name = "search")
                    )
                ),
                StremioCatalog(
                    type = "movie",
                    id = "imdbRating",
                    name = "Featured",
                    extra = listOf(
                        StremioCatalogExtra(name = "genre", options = listOf("Action", "Adventure", "Animation", "Comedy", "Crime", "Documentary", "Drama", "Family", "Fantasy", "History", "Horror", "Mystery", "Romance", "Sci-Fi", "Thriller", "War")),
                        StremioCatalogExtra(name = "skip")
                    )
                ),
                StremioCatalog(
                    type = "series",
                    id = "imdbRating",
                    name = "Featured",
                    extra = listOf(
                        StremioCatalogExtra(name = "genre", options = listOf("Action", "Adventure", "Animation", "Comedy", "Crime", "Documentary", "Drama", "Family", "Fantasy", "History", "Horror", "Mystery", "Romance", "Sci-Fi", "Thriller", "War")),
                        StremioCatalogExtra(name = "skip")
                    )
                )
            )
        )
    }

    private data class CacheEntry<T>(val value: T, val expiresAtMs: Long)

    private class HttpStatusException(val code: Int) : IOException("HTTP $code")

    private val lock = Any()
    private val addonsFile = File(configDir, ADDONS_FILE_NAME)

    private val catalogCache = object : LinkedHashMap<String, CacheEntry<List<ProviderCatalogItem>>>(CATALOG_CACHE_MAX + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry<List<ProviderCatalogItem>>>?): Boolean =
            size > CATALOG_CACHE_MAX
    }

    private val metaCache = object : LinkedHashMap<String, CacheEntry<StremioMeta>>(META_CACHE_MAX + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry<StremioMeta>>?): Boolean =
            size > META_CACHE_MAX
    }

    @Volatile
    private var cachedTorrentProbe: Pair<String, CacheEntry<Boolean>>? = null

    private val threadCounter = AtomicInteger(1)
    private val queryExecutor = Executors.newFixedThreadPool(8) { runnable ->
        Thread(runnable, "stremio-q-${threadCounter.getAndIncrement()}").apply {
            isDaemon = true
        }
    }

    private val addonClient: OkHttpClient by lazy {
        NetworkModule.sharedClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(ADDON_TIMEOUT_SEC, TimeUnit.SECONDS)
            .callTimeout(ADDON_TIMEOUT_SEC, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val torrentProbeClient: OkHttpClient by lazy {
        NetworkModule.sharedClient.newBuilder()
            .connectTimeout(600, TimeUnit.MILLISECONDS)
            .readTimeout(600, TimeUnit.MILLISECONDS)
            .callTimeout(900, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .build()
    }

    private val addons = mutableListOf<InstalledStremioAddon>()

    init {
        loadFromDiskOrSeedDefault()
    }

    private fun writeAtomically(file: File, content: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(file)) {
            file.writeText(content)
            tmp.delete()
        }
    }

    private fun loadFromDiskOrSeedDefault() {
        synchronized(lock) {
            addons.clear()
            if (!addonsFile.exists()) {
                // Seed Cinemeta on first launch using the built-in snapshot (zero network wait).
                addons.add(
                    InstalledStremioAddon(
                        id = CINEMETA_ID,
                        manifestUrl = CINEMETA_URL,
                        enabled = true,
                        installedAt = System.currentTimeMillis(),
                        manifest = defaultCinemetaManifest()
                    )
                )
                saveLocked()
                return
            }

            runCatching {
                val root = JSONObject(addonsFile.readText())
                val arr = root.optJSONArray("addons") ?: JSONArray()
                val seenIds = HashSet<String>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val rawUrl = o.optString("manifestUrl", "").trim()
                    val manifestUrl = StremioUrl.normalizeManifestUrl(rawUrl) ?: continue
                    val manifestObj = o.optJSONObject("manifest") ?: continue
                    val manifest = runCatching { StremioParser.parseManifest(manifestObj.toString()) }.getOrNull() ?: continue
                    val id = o.optString("id", manifest.id).trim().ifEmpty { manifest.id }
                    if (!seenIds.add(id.lowercase(Locale.US))) continue
                    addons.add(
                        InstalledStremioAddon(
                            id = id,
                            manifestUrl = manifestUrl,
                            enabled = o.optBoolean("enabled", true),
                            installedAt = o.optLong("installedAt", 0L),
                            manifest = manifest
                        )
                    )
                }
            }
        }
    }

    private fun saveLocked() {
        val arr = JSONArray()
        for (a in addons) {
            arr.put(JSONObject().apply {
                put("id", a.id)
                put("manifestUrl", a.manifestUrl)
                put("enabled", a.enabled)
                put("installedAt", a.installedAt)
                put("manifest", StremioParser.manifestToJson(a.manifest))
            })
        }
        val root = JSONObject().apply { put("addons", arr) }
        writeAtomically(addonsFile, root.toString(2))
    }

    fun listAddons(): List<InstalledStremioAddon> = synchronized(lock) { addons.toList() }

    /**
     * Returns a [StremioProvider] for each enabled addon that provides catalogs.
     * Stream-only and subtitle-only addons are NOT returned as sources.
     */
    fun activeCatalogProviders(
        showTorrentsProvider: () -> Boolean,
        canOpenExternal: (String) -> Boolean
    ): List<StremioProvider> = synchronized(lock) {
        val usedLabels = HashSet<String>()
        val out = mutableListOf<StremioProvider>()
        for (addon in addons) {
            if (!addon.enabled) continue
            if (!addon.manifest.hasCatalogSource()) continue
            val baseName = addon.manifest.name.trim().ifEmpty { addon.id }
            val uniqueLabel = if (usedLabels.add(baseName.lowercase(Locale.US))) {
                baseName
            } else {
                var suffix = 2
                var candidate = "$baseName ($suffix)"
                while (!usedLabels.add(candidate.lowercase(Locale.US))) {
                    suffix++
                    candidate = "$baseName ($suffix)"
                }
                candidate
            }
            out.add(
                StremioProvider(
                    addon = addon,
                    displayLabel = uniqueLabel,
                    manager = this,
                    showTorrentsProvider = showTorrentsProvider,
                    canOpenExternal = canOpenExternal
                )
            )
        }
        out
    }

    fun findAddonById(addonId: String): InstalledStremioAddon? = synchronized(lock) {
        addons.firstOrNull { it.id.equals(addonId, ignoreCase = true) }
    }

    /**
     * Fetches a JSON response body with a strict byte cap so a 1 GB TV never runs out of memory.
     * Never includes the full URL (which may hold private keys) in exception messages.
     */
    private val ADDON_UA = "MovieBox-Tui/1.0 (Addon-Client)"

    fun fetchJson(
        url: String,
        timeoutSec: Long = ADDON_TIMEOUT_SEC,
        allowBadRequestJson: Boolean = false,
        userAgent: String = ADDON_UA
    ): String {
        val client = if (timeoutSec == ADDON_TIMEOUT_SEC) {
            addonClient
        } else {
            addonClient.newBuilder()
                .readTimeout(timeoutSec, TimeUnit.SECONDS)
                .callTimeout(timeoutSec, TimeUnit.SECONDS)
                .build()
        }
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", userAgent)
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            val acceptBody = resp.isSuccessful || allowBadRequestJson
            if (!acceptBody) {
                throw HttpStatusException(resp.code)
            }
            val body = resp.body ?: throw IOException("Empty response")
            val contentLength = body.contentLength()
            if (contentLength > MAX_RESPONSE_BYTES) {
                throw IOException("Response too large")
            }
            val input = body.byteStream()
            val out = ByteArrayOutputStream(minOf(contentLength.coerceAtLeast(4096L).toInt(), 64 * 1024))
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_RESPONSE_BYTES) {
                    throw IOException("Response exceeded size limit")
                }
                out.write(buf, 0, n)
            }
            val text = out.toString(Charsets.UTF_8.name())
            if (!resp.isSuccessful) {
                // Only accept HTTP 400 if it returned a valid Stremio JSON envelope.
                val trimmed = text.trim()
                val looksLikeStremioJson = trimmed.startsWith("{") &&
                    (trimmed.contains("\"streams\"") || trimmed.contains("\"metas\"") || trimmed.contains("\"subtitles\""))
                if (!looksLikeStremioJson) {
                    throw HttpStatusException(resp.code)
                }
            }
            return text
        }
    }

    /**
     * Fetches a Stremio resource JSON with `%3A` <-> `:` fallback on HTTP 400/404 and optional retry.
     */
    fun fetchJsonResilient(
        url: String,
        timeoutSec: Long = ADDON_TIMEOUT_SEC,
        retries: Int = 0,
        allowBadRequestJson: Boolean = false
    ): String {
        var attempt = 0
        var lastError: Exception? = null
        while (attempt <= retries) {
            try {
                return fetchJson(url, timeoutSec, allowBadRequestJson)
            } catch (e: HttpStatusException) {
                lastError = e
                // Some addon hosts only accept browser user agents.
                if (e.code == 403) {
                    return fetchJson(url, timeoutSec, allowBadRequestJson, NetworkModule.CHROME_UA)
                }
                if (e.code == 400 || e.code == 404) {
                    val altUrl = StremioParser.buildAlternateColonUrl(url)
                    if (altUrl != null) {
                        try {
                            return fetchJson(altUrl, timeoutSec, allowBadRequestJson)
                        } catch (altErr: Exception) {
                            lastError = altErr
                        }
                    }
                    // 400/404 is terminal after colon fallback; don't waste time retrying.
                    throw lastError ?: e
                }
            } catch (e: Exception) {
                lastError = e
            }
            attempt++
            if (attempt <= retries) {
                runCatching { Thread.sleep(STREAM_RETRY_DELAY_MS) }
            }
        }
        throw lastError ?: IOException("Request failed")
    }

    /**
     * Executes multiple catalog fetch tasks in parallel on [queryExecutor] and returns results
     * in the same order as [tasks].
     */
    fun fetchCatalogsParallel(
        tasks: List<() -> List<ProviderCatalogItem>>,
        timeoutSec: Long = ADDON_TIMEOUT_SEC
    ): List<List<ProviderCatalogItem>> {
        if (tasks.isEmpty()) return emptyList()
        if (tasks.size == 1) {
            return listOf(runCatching { tasks.first().invoke() }.getOrDefault(emptyList()))
        }
        val futures: List<Future<List<ProviderCatalogItem>>> = tasks.map { task ->
            queryExecutor.submit(Callable { task() })
        }
        return futures.map { fut ->
            runCatching { fut.get(timeoutSec, TimeUnit.SECONDS) }.getOrDefault(emptyList())
        }
    }

    /**
     * Adds each built-in addon once, one at a time in the background to stay light on 1 GB TVs.
     * Added URLs are remembered, so removed addons stay removed. Unreachable ones are retried
     * on the next app start.
     */
    fun seedDefaultAddons() {
        Thread {
            runCatching {
                val marker = File(addonsFile.parentFile, "stremio_addons_seeded.json")
                val seeded = LinkedHashSet<String>()
                runCatching {
                    val arr = JSONArray(marker.readText())
                    for (i in 0 until arr.length()) seeded.add(arr.getString(i))
                }
                for (url in DEFAULT_ADDON_URLS) {
                    if (url in seeded) continue
                    val manifest = runCatching {
                        StremioParser.parseManifest(fetchJsonResilient(url, timeoutSec = 15L))
                    }.getOrNull() ?: continue
                    synchronized(lock) {
                        // Never overwrite an addon the user already configured.
                        if (addons.none { it.id.equals(manifest.id, true) || it.manifestUrl == url }) {
                            addons.add(
                                InstalledStremioAddon(
                                    id = manifest.id,
                                    manifestUrl = url,
                                    enabled = true,
                                    installedAt = System.currentTimeMillis(),
                                    manifest = manifest
                                )
                            )
                            saveLocked()
                        }
                    }
                    seeded.add(url)
                    writeAtomically(marker, JSONArray(seeded.toList()).toString())
                }
            }
        }.apply {
            name = "stremio-seed"
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }.start()
    }

    fun installAddon(rawUrl: String): Pair<Boolean, String> {
        val normalized = StremioUrl.normalizeManifestUrl(rawUrl)
            ?: return false to "Invalid Stremio addon URL. Use https://.../manifest.json, http://... (LAN), or stremio://..."
        val json = try {
            fetchJsonResilient(normalized, timeoutSec = 15L)
        } catch (e: Exception) {
            return false to "Could not fetch addon manifest (${e.message ?: "network error"})."
        }
        val manifest = try {
            StremioParser.parseManifest(json)
        } catch (e: IllegalArgumentException) {
            return false to (e.message ?: "Invalid Stremio manifest.")
        }

        synchronized(lock) {
            val idx = addons.indexOfFirst { it.id.equals(manifest.id, ignoreCase = true) }
            val record = InstalledStremioAddon(
                id = manifest.id,
                manifestUrl = normalized,
                enabled = true,
                installedAt = System.currentTimeMillis(),
                manifest = manifest
            )
            if (idx >= 0) {
                addons[idx] = record
            } else {
                addons.add(record)
            }
            saveLocked()
        }
        clearCaches()
        return true to "Installed ${manifest.name} v${manifest.version}."
    }

    fun toggleAddon(addonId: String): Pair<Boolean, String> = synchronized(lock) {
        val idx = addons.indexOfFirst { it.id.equals(addonId, ignoreCase = true) }
        if (idx < 0) return false to "Addon not found."
        val cur = addons[idx]
        val next = cur.copy(enabled = !cur.enabled)
        addons[idx] = next
        saveLocked()
        clearCaches()
        true to "${next.manifest.name}: ${if (next.enabled) "Enabled" else "Disabled"}."
    }

    fun removeAddon(addonId: String): Pair<Boolean, String> = synchronized(lock) {
        val idx = addons.indexOfFirst { it.id.equals(addonId, ignoreCase = true) }
        if (idx < 0) return false to "Addon not found."
        val removed = addons.removeAt(idx)
        saveLocked()
        clearCaches()
        true to "Removed ${removed.manifest.name}."
    }

    fun refreshAddon(addonId: String): Pair<Boolean, String> {
        val target = findAddonById(addonId) ?: return false to "Addon not found."
        val json = try {
            fetchJson(target.manifestUrl, timeoutSec = 15L)
        } catch (e: Exception) {
            return false to "Could not refresh ${target.manifest.name} (${e.message ?: "network error"})."
        }
        val manifest = try {
            StremioParser.parseManifest(json)
        } catch (e: IllegalArgumentException) {
            return false to "${target.manifest.name}: ${e.message ?: "invalid manifest"}."
        }
        synchronized(lock) {
            val idx = addons.indexOfFirst { it.id.equals(target.id, ignoreCase = true) }
            if (idx >= 0) {
                addons[idx] = addons[idx].copy(manifest = manifest)
                saveLocked()
            }
        }
        clearCaches()
        return true to "Refreshed ${manifest.name} v${manifest.version}."
    }

    fun refreshAllAddons(): Pair<Boolean, String> {
        val snapshot = listAddons()
        if (snapshot.isEmpty()) return false to "No Stremio addons installed."
        var okCount = 0
        var failCount = 0
        for (a in snapshot) {
            val (ok, _) = refreshAddon(a.id)
            if (ok) okCount++ else failCount++
        }
        return if (okCount > 0) {
            val suffix = if (failCount > 0) " ($failCount failed)" else ""
            true to "Refreshed $okCount addon${if (okCount == 1) "" else "s"}$suffix."
        } else {
            false to "Failed to refresh addons."
        }
    }

    fun getCachedCatalog(key: String): List<ProviderCatalogItem>? = synchronized(lock) {
        val entry = catalogCache[key] ?: return null
        if (entry.expiresAtMs <= System.currentTimeMillis()) {
            catalogCache.remove(key)
            return null
        }
        entry.value
    }

    fun putCachedCatalog(key: String, items: List<ProviderCatalogItem>) = synchronized(lock) {
        catalogCache[key] = CacheEntry(items, System.currentTimeMillis() + CATALOG_CACHE_TTL_MS)
    }

    fun getCachedMeta(subjectId: String): StremioMeta? = synchronized(lock) {
        val entry = metaCache[subjectId] ?: return null
        if (entry.expiresAtMs <= System.currentTimeMillis()) {
            metaCache.remove(subjectId)
            return null
        }
        entry.value
    }

    fun putCachedMeta(subjectId: String, meta: StremioMeta) = synchronized(lock) {
        metaCache[subjectId] = CacheEntry(meta, System.currentTimeMillis() + META_CACHE_TTL_MS)
    }

    /**
     * Resolves metadata for a Stremio title. Tries [primaryAddon] first if it supports `meta`
     * for `(type, metaId)`, then falls back to any other enabled addon that accepts the id.
     */
    fun resolveMeta(
        primaryAddon: InstalledStremioAddon?,
        type: String,
        metaId: String,
        subjectId: String,
        providerLabel: String
    ): StremioMeta? {
        getCachedMeta(subjectId)?.let { return it }

        val enabled = listAddons().filter { it.enabled }
        val candidates = buildList {
            if (primaryAddon != null && primaryAddon.enabled &&
                primaryAddon.manifest.supportsResource("meta", type, metaId)
            ) {
                add(primaryAddon)
            }
            for (a in enabled) {
                if (primaryAddon != null && a.id.equals(primaryAddon.id, ignoreCase = true)) continue
                if (a.manifest.supportsResource("meta", type, metaId)) {
                    add(a)
                }
            }
        }

        for (candidate in candidates) {
            val url = StremioParser.buildMetaUrl(candidate.baseUrl, type, metaId)
            val json = runCatching { fetchJsonResilient(url, timeoutSec = ADDON_TIMEOUT_SEC) }.getOrNull() ?: continue
            val parsed = StremioParser.parseMetaResponse(
                jsonText = json,
                subjectId = subjectId,
                providerLabel = providerLabel,
                fallbackType = type,
                fallbackMetaId = metaId
            )
            if (parsed != null) {
                putCachedMeta(subjectId, parsed)
                return parsed
            }
        }
        return null
    }

    /**
     * Queries all enabled stream and subtitle addons matching `(type, videoId)` in parallel
     * (including catalog-bearing stream addons via [StremioManifest.supportsStreamFallback] for IMDb `tt` titles).
     */
    fun fetchStreamsAndSubtitles(
        type: String,
        videoId: String,
        showTorrents: Boolean,
        canOpenExternal: (String) -> Boolean,
        season: Int = 0,
        episode: Int = 0
    ): StremioStreamAggregation {
        val enabled = listAddons().filter { it.enabled }
        val liveType = type.equals("tv", true) || type.equals("channel", true)
        val genericType = if (season > 0 || episode > 0) "series" else "movie"
        val candidateTypes = if (liveType) listOf(type) else listOf(type, genericType).distinct()
        fun requestType(a: InstalledStremioAddon, resource: String): String? =
            candidateTypes.firstOrNull { a.manifest.supportsResource(resource, it, videoId) }

        val streamAddons = enabled.filter {
            requestType(it, "stream") != null || it.manifest.supportsStreamFallback(type, videoId)
        }
        val subAddons = enabled.filter { requestType(it, "subtitles") != null }

        if (streamAddons.isEmpty() && subAddons.isEmpty()) {
            return StremioStreamAggregation(emptyList(), emptyList(), 0)
        }

        val streamFutures: List<Pair<InstalledStremioAddon, Future<ParsedStreamsResult>>> = streamAddons.map { addon ->
            addon to queryExecutor.submit(Callable {
                val url = StremioParser.buildStreamUrl(addon.baseUrl, requestType(addon, "stream") ?: type, videoId)
                val json = fetchJsonResilient(
                    url = url,
                    timeoutSec = STREAM_TIMEOUT_SEC,
                    retries = 1,
                    allowBadRequestJson = true
                )
                StremioParser.parseStreamsResponse(
                    jsonText = json,
                    addonName = addon.manifest.name,
                    showTorrents = showTorrents,
                    canOpenExternal = canOpenExternal,
                    maxPerAddon = MAX_STREAMS_PER_ADDON,
                    season = season,
                    episode = episode
                )
            })
        }

        val subFutures: List<Future<List<ProviderSubtitle>>> = subAddons.map { addon ->
            queryExecutor.submit(Callable {
                val url = StremioParser.buildSubtitlesUrl(addon.baseUrl, requestType(addon, "subtitles") ?: type, videoId)
                val json = fetchJsonResilient(url, timeoutSec = ADDON_TIMEOUT_SEC)
                StremioParser.parseSubtitlesResponse(json, addon.manifest.name)
            })
        }

        val allStreams = mutableListOf<ProviderStream>()
        val seenStreamKeys = HashSet<String>()
        val allSubtitles = mutableListOf<ProviderSubtitle>()
        var hiddenTorrents = 0

        for ((_, fut) in streamFutures) {
            val res = runCatching { fut.get(STREAM_TIMEOUT_SEC + 2L, TimeUnit.SECONDS) }.getOrNull() ?: continue
            hiddenTorrents += res.hiddenTorrentCount
            allSubtitles.addAll(res.subtitles)
            val remaining = MAX_TOTAL_STREAMS - allStreams.size
            if (remaining <= 0) continue
            var addedForAddon = 0
            for (stream in res.streams) {
                if (addedForAddon >= remaining) break
                val dedupKey = if (stream.isTorrent) {
                    "t:${stream.url.substringBefore('&').lowercase(Locale.US)}:${stream.fileIdx ?: -1}"
                } else {
                    stream.url
                }
                if (seenStreamKeys.add(dedupKey)) {
                    allStreams.add(stream)
                    addedForAddon++
                }
            }
        }

        for (fut in subFutures) {
            val subs = runCatching { fut.get(ADDON_TIMEOUT_SEC, TimeUnit.SECONDS) }.getOrNull() ?: continue
            allSubtitles.addAll(subs)
        }

        return StremioStreamAggregation(
            streams = allStreams,
            subtitles = StremioParser.mergeSubtitles(allSubtitles),
            hiddenTorrentCount = hiddenTorrents
        )
    }

    /**
     * Checks whether a local TorrServe / torrent HTTP gateway is reachable (e.g. `http://127.0.0.1:8090`).
     * Cached briefly so repeated playback attempts don't stall.
     */
    fun isTorrentServerReachable(serverBaseUrl: String = DEFAULT_TORRENT_SERVER_URL): Boolean {
        val base = serverBaseUrl.trim().trimEnd('/')
        if (base.isEmpty()) return false
        val now = System.currentTimeMillis()
        cachedTorrentProbe?.let { (cachedBase, entry) ->
            if (cachedBase == base && entry.expiresAtMs > now) {
                return entry.value
            }
        }
        val reachable = runCatching {
            val req = Request.Builder()
                .url("$base/echo")
                .get()
                .build()
            torrentProbeClient.newCall(req).execute().use { resp ->
                resp.isSuccessful
            }
        }.getOrDefault(false)
        cachedTorrentProbe = base to CacheEntry(reachable, now + TORRENT_PROBE_TTL_MS)
        return reachable
    }

    /**
     * If a local TorrServe / torrent HTTP gateway is running, converts [magnet] into a direct HTTP
     * stream URL so Media3 / mpv / VLC / MX Player can stream it directly with subtitles and resume.
     * Returns null if no torrent gateway is reachable.
     */
    fun resolveTorrentStreamUrl(
        magnet: String,
        fileIdx: Int?,
        configuredServerUrl: String? = null
    ): String? {
        val base = configuredServerUrl?.trim()?.ifEmpty { null } ?: DEFAULT_TORRENT_SERVER_URL
        if (!isTorrentServerReachable(base)) return null
        return StremioParser.torrentGatewayUrl(base, magnet, fileIdx)
    }

    fun clearCaches() = synchronized(lock) {
        catalogCache.clear()
        metaCache.clear()
        cachedTorrentProbe = null
    }

    fun shutdown() {
        clearCaches()
        runCatching { queryExecutor.shutdownNow() }
    }
}
