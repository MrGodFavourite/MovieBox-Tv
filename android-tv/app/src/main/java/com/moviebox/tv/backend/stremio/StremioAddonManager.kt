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

data class StremioStreamAggregation(
    val streams: List<ProviderStream>,
    val subtitles: List<ProviderSubtitle>,
    val hiddenTorrentCount: Int
)

/**
 * Manages installed Stremio addons (`config/stremio_addons.json`), bounded disk/memory caching,
 * Cinemeta default seeding (without startup network requests), meta fallback, and parallel
 * stream/subtitle querying with per-addon timeouts.
 */
class StremioAddonManager(
    private val configDir: File
) {
    companion object {
        const val CINEMETA_URL = "https://v3-cinemeta.strem.io/manifest.json"
        const val CINEMETA_ID = "com.linvo.cinemeta"

        private const val ADDONS_FILE_NAME = "stremio_addons.json"
        private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024 // 2 MB cap for 1 GB TV safety
        private const val MAX_TOTAL_STREAMS = 120
        private const val MAX_STREAMS_PER_ADDON = 60
        private const val ADDON_TIMEOUT_SEC = 12L
        private const val CATALOG_CACHE_MAX = 16
        private const val CATALOG_CACHE_TTL_MS = 5 * 60_000L
        private const val META_CACHE_MAX = 32
        private const val META_CACHE_TTL_MS = 15 * 60_000L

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

    private val queryExecutor = Executors.newFixedThreadPool(4)

    private val addonClient: OkHttpClient by lazy {
        NetworkModule.sharedClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(ADDON_TIMEOUT_SEC, TimeUnit.SECONDS)
            .callTimeout(ADDON_TIMEOUT_SEC, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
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
    fun fetchJson(url: String, timeoutSec: Long = ADDON_TIMEOUT_SEC): String {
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
            .header("User-Agent", NetworkModule.CHROME_UA)
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("HTTP ${resp.code}")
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
            return out.toString(Charsets.UTF_8.name())
        }
    }

    fun installAddon(rawUrl: String): Pair<Boolean, String> {
        val normalized = StremioUrl.normalizeManifestUrl(rawUrl)
            ?: return false to "Invalid Stremio addon URL. Use https://.../manifest.json, http://... (LAN), or stremio://..."
        val json = try {
            fetchJson(normalized, timeoutSec = 15L)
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
            val json = runCatching { fetchJson(url) }.getOrNull() ?: continue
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
     * with a per-addon 12 s timeout. Preserves addon order and each addon's own stream order.
     */
    fun fetchStreamsAndSubtitles(
        type: String,
        videoId: String,
        showTorrents: Boolean,
        canOpenExternal: (String) -> Boolean
    ): StremioStreamAggregation {
        val enabled = listAddons().filter { it.enabled }
        val streamAddons = enabled.filter { it.manifest.supportsResource("stream", type, videoId) }
        val subAddons = enabled.filter { it.manifest.supportsResource("subtitles", type, videoId) }

        if (streamAddons.isEmpty() && subAddons.isEmpty()) {
            return StremioStreamAggregation(emptyList(), emptyList(), 0)
        }

        val streamFutures: List<Pair<InstalledStremioAddon, Future<ParsedStreamsResult>>> = streamAddons.map { addon ->
            addon to queryExecutor.submit(Callable {
                val url = StremioParser.buildStreamUrl(addon.baseUrl, type, videoId)
                val json = fetchJson(url, timeoutSec = ADDON_TIMEOUT_SEC)
                StremioParser.parseStreamsResponse(
                    jsonText = json,
                    addonName = addon.manifest.name,
                    showTorrents = showTorrents,
                    canOpenExternal = canOpenExternal,
                    maxPerAddon = MAX_STREAMS_PER_ADDON
                )
            })
        }

        val subFutures: List<Future<List<ProviderSubtitle>>> = subAddons.map { addon ->
            queryExecutor.submit(Callable {
                val url = StremioParser.buildSubtitlesUrl(addon.baseUrl, type, videoId)
                val json = fetchJson(url, timeoutSec = ADDON_TIMEOUT_SEC)
                StremioParser.parseSubtitlesResponse(json, addon.manifest.name)
            })
        }

        val allStreams = mutableListOf<ProviderStream>()
        val allSubtitles = mutableListOf<ProviderSubtitle>()
        var hiddenTorrents = 0

        for ((_, fut) in streamFutures) {
            val res = runCatching { fut.get(ADDON_TIMEOUT_SEC, TimeUnit.SECONDS) }.getOrNull() ?: continue
            hiddenTorrents += res.hiddenTorrentCount
            allSubtitles.addAll(res.subtitles)
            val remaining = MAX_TOTAL_STREAMS - allStreams.size
            if (remaining > 0) {
                allStreams.addAll(res.streams.take(remaining))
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

    fun clearCaches() = synchronized(lock) {
        catalogCache.clear()
        metaCache.clear()
    }

    fun shutdown() {
        clearCaches()
        runCatching { queryExecutor.shutdownNow() }
    }
}
